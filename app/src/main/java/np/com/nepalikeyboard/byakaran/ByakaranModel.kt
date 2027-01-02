package np.com.nepalikeyboard.byakaran

import kotlin.math.min
import kotlin.math.sqrt

/** Options controlling Byakaran v0.1 inference. */
data class CorrectionOptions(
    val preset: String? = null,
    val gateOverride: GatePolicy? = null,
    val maxPasses: Int = 1,
    val maxNewTokens: Int = ByakaranModel.DEFAULT_MAX_NEW_TOKENS,
    val applyGuard: Boolean = true,
    val verifyWordDiffs: Boolean = true,
    val protectedWords: List<String> = emptyList(),
    val minSpanErrProb: Float? = null,
    val minEditMargin: Float? = null,
    val maxSpanCopyProb: Float? = null,
)

data class IdCorrectionResult(
    val outIds: IntArray,
    val sentProb: Float,
    val maxTokProb: Float,
    val tokErrProbs: FloatArray,
    val stepPCopy: FloatArray,
    val stepTop1Margin: FloatArray,
    val earlyExit: Boolean,
    val passes: Int,
)

data class TextCorrectionResult(
    val text: String,
    val srcIds: IntArray,
    val outIds: IntArray,
    val sentProb: Float,
    val maxTokProb: Float,
    val tokErrProbs: FloatArray,
    val stepPCopy: FloatArray,
    val stepTop1Margin: FloatArray,
    val earlyExit: Boolean,
    val passes: Int,
    val diffReport: WordDiffReport?,
)

/**
 * Pure-Kotlin Byakaran v0.1 Transformer runtime supporting:
 * - `.byk4` v1: Copy-Gated Seq2Seq with Dual-Head Error Detector and optional 2-pass refinement.
 * - `.byk4` v2: Span-Only Encoder Tagger + Local Span Infill Micro-Decoder (1-pass).
 */
class ByakaranModel private constructor(
    private val file: Byk4File,
    private val tokEmb: QuantWeight,
    private val encLayers: Array<EncLayer>,
    private val encNorm: FloatArray,
    private val decLayers: Array<DecLayer>,
    private val decNorm: FloatArray,
    private val invFreq: FloatArray,
    private val v1Heads: V1Heads?,
    private val v2Heads: V2Heads?,
) {
    private class V1Heads(
        val tokErrHead: Fp16Linear,
        val sentErr0: Fp16Linear,
        val sentErr2: Fp16Linear,
        val copyQ: Fp16Linear,
        val copyK: Fp16Linear,
        val copyGate: Fp16Linear,
    )

    private class V2Heads(
        val tagHead0: Fp16Linear,
        val tagHead2: Fp16Linear,
        val sentPoolQ: FloatArray,
        val sentErr0: Fp16Linear,
        val sentErr2: Fp16Linear,
        val spanProj: QuantWeight,
        val spanProjBias: FloatArray?,
        val spanOpEmb: FloatArray,
        val spanNorm: FloatArray,
    )

    internal data class SpanEdit(val op: Int, val start: Int, val end: Int)
    private class QuantWeight(
        val baseOffset: Int,
        val rows: Int,
        val cols: Int,
        val dtype: Byk4DType,
    )

    private class EncLayer(
        val n1: FloatArray,
        val qProj: QuantWeight,
        val kProj: QuantWeight,
        val vProj: QuantWeight,
        val oProj: QuantWeight,
        val n2: FloatArray,
        val w12: QuantWeight,
        val w3: QuantWeight,
    )

    private class DecLayer(
        val n1: FloatArray,
        val selfQ: QuantWeight,
        val selfK: QuantWeight,
        val selfV: QuantWeight,
        val selfO: QuantWeight,
        val n2: FloatArray,
        val crossQ: QuantWeight,
        val crossK: QuantWeight,
        val crossV: QuantWeight,
        val crossO: QuantWeight,
        val n3: FloatArray,
        val w12: QuantWeight,
        val w3: QuantWeight,
    )

    private class Fp16Linear(
        val weight: FloatArray,
        val bias: FloatArray?,
        val rows: Int,
        val cols: Int,
    ) {
        fun matvec(x: FloatArray, xOff: Int, out: FloatArray, outOff: Int) {
            for (r in 0 until rows) {
                var acc = Byk4Ops.dotF32(weight, r * cols, x, xOff, cols)
                if (bias != null) acc += bias[r]
                out[outOff + r] = acc
            }
        }
    }

    val config: ByakaranConfig get() = file.header.config
    val formatVersion: Int get() = file.header.formatVersion
    val modelVersion: String get() = file.header.modelVersion
    val defaultGatePolicy: GatePolicy get() = file.header.gatePolicy
    val gatePresets: Map<String, GatePolicy> get() = file.header.gatePresets
    val isSpanV2: Boolean get() = v2Heads != null

    fun resolveGatePolicy(opts: CorrectionOptions): GatePolicy {
        opts.gateOverride?.let { return it }
        opts.preset?.let { name ->
            file.header.gatePresets[name]?.let { return it }
            if (isSpanV2) {
                val mapped = V2_PRESET_ALIASES[name] ?: name
                file.header.gatePresets[mapped]?.let { return it }
                DEFAULT_V2_GATE_PRESETS[mapped]?.let { return it }
            } else {
                DEFAULT_V0_1_GATE_PRESETS[name]?.let { return it }
            }
            throw IllegalArgumentException("Unknown gate preset '$name'")
        }
        return file.header.gatePolicy
    }

    fun wrapIds(contentIds: IntArray): IntArray {
        val cfg = config
        val take = min(contentIds.size, ByakaranTokenizer.DEFAULT_MAX_INPUT_TOKENS)
        val out = IntArray(take + 2)
        out[0] = cfg.bosId
        System.arraycopy(contentIds, 0, out, 1, take)
        out[take + 1] = cfg.eosId
        return out
    }

    fun stripSpecialIds(ids: IntArray): IntArray {
        val cfg = config
        val tmp = ArrayList<Int>(ids.size)
        for (id in ids) {
            if (id != cfg.padId && id != cfg.bosId && id != cfg.eosId) tmp.add(id)
        }
        return tmp.toIntArray()
    }

    fun correctIds(srcIds: IntArray, opts: CorrectionOptions = CorrectionOptions()): IdCorrectionResult {
        val cfg = config
        val wrapped = if (srcIds.size >= 2 && srcIds[0] == cfg.bosId && srcIds[srcIds.size - 1] == cfg.eosId) {
            srcIds
        } else {
            wrapIds(srcIds)
        }
        return correctWrappedIds(wrapped, opts)
    }

    fun correctWrappedIds(
        wrappedSrcIds: IntArray,
        opts: CorrectionOptions = CorrectionOptions(),
    ): IdCorrectionResult {
        val policy = resolveGatePolicy(opts)
        if (wrappedSrcIds.isEmpty()) {
            return IdCorrectionResult(
                outIds = IntArray(0),
                sentProb = 0.0f,
                maxTokProb = 0.0f,
                tokErrProbs = FloatArray(0),
                stepPCopy = FloatArray(0),
                stepTop1Margin = FloatArray(0),
                earlyExit = true,
                passes = 1,
            )
        }

        if (isSpanV2) {
            return runSpanV2Pass(wrappedSrcIds, policy)
        }

        val maxPasses = opts.maxPasses.coerceIn(1, 2)
        val pass1 = runSinglePass(wrappedSrcIds, policy, opts.maxNewTokens)
        if (maxPasses >= 2 && !pass1.earlyExit) {
            val contentSrc = stripSpecialIds(wrappedSrcIds)
            if (!pass1.outIds.contentEquals(contentSrc) && pass1.outIds.isNotEmpty()) {
                val pass2Wrapped = wrapIds(pass1.outIds)
                val pass2 = runSinglePass(pass2Wrapped, policy, opts.maxNewTokens)
                val usePass1 = pass2.earlyExit
                return IdCorrectionResult(
                    outIds = if (usePass1) pass1.outIds else pass2.outIds,
                    sentProb = pass1.sentProb,
                    maxTokProb = pass1.maxTokProb,
                    tokErrProbs = pass1.tokErrProbs,
                    stepPCopy = if (usePass1) pass1.stepPCopy else pass2.stepPCopy,
                    stepTop1Margin = if (usePass1) pass1.stepTop1Margin else pass2.stepTop1Margin,
                    earlyExit = false,
                    passes = 2,
                )
            }
        }
        return pass1
    }

    fun correctText(
        tokenizer: ByakaranTokenizer,
        text: String,
        opts: CorrectionOptions = CorrectionOptions(),
    ): TextCorrectionResult {
        val cfg = config
        val maxInput = min(ByakaranTokenizer.DEFAULT_MAX_INPUT_TOKENS, (cfg.maxLen - 2).coerceAtLeast(1))
        val inputText = if (isSpanV2) ByakaranGuard.normalizeNe(text) else text
        val srcIds = tokenizer.encodeWrapped(inputText, cfg.bosId, cfg.eosId, maxInput)
        val res = correctWrappedIds(srcIds, opts)

        val decoded: String
        val dstTokenSpans: List<Pair<Int, Int>>
        if (res.earlyExit) {
            decoded = text
            dstTokenSpans = emptyList()
        } else {
            val pair = tokenizer.decodeWithSpans(res.outIds, skipSpecial = true)
            decoded = if (isSpanV2) ByakaranGuard.normalizeNe(pair.first) else pair.first
            dstTokenSpans = pair.second
        }

        val verified: String
        val diffReport: WordDiffReport?
        if (opts.verifyWordDiffs) {
            if (res.earlyExit || decoded == inputText) {
                diffReport = WordDiffReport.unchanged(decoded)
                verified = decoded
            } else {
                val contentSrcIds = stripSpecialIds(srcIds)
                val srcTokenSpans = tokenizer.tokenByteSpansInText(inputText, contentSrcIds)
                val signals = SpanSignals(
                    srcTokenSpans = srcTokenSpans,
                    tokErrProbs = res.tokErrProbs,
                    dstTokenSpans = dstTokenSpans,
                    stepPCopy = res.stepPCopy,
                    stepTop1Margin = res.stepTop1Margin,
                )
                val diffOpts = DiffVerifyOptions(
                    protectedWords = opts.protectedWords,
                    minSpanErrProb = opts.minSpanErrProb,
                    minEditMargin = opts.minEditMargin,
                    maxSpanCopyProb = opts.maxSpanCopyProb,
                )
                val rep = ByakaranDiffVerify.verifyWordDiffs(inputText, decoded, diffOpts, signals)
                verified = rep.verifiedText
                diffReport = rep
            }
        } else {
            verified = decoded
            diffReport = null
        }

        val guarded = restoreUnambiguousNepaliGuards(text, restoreUnambiguousPaani(text, verified))
        val finalText = if (opts.applyGuard) ByakaranGuard.byakaranGuard(guarded) else guarded
        return TextCorrectionResult(
            text = finalText,
            srcIds = srcIds,
            outIds = res.outIds,
            sentProb = res.sentProb,
            maxTokProb = res.maxTokProb,
            tokErrProbs = res.tokErrProbs,
            stepPCopy = res.stepPCopy,
            stepTop1Margin = res.stepTop1Margin,
            earlyExit = res.earlyExit,
            passes = res.passes,
            diffReport = diffReport,
        )
    }

    private fun runSpanV2Pass(srcIds: IntArray, policy: GatePolicy): IdCorrectionResult {
        val heads = checkNotNull(v2Heads) { "v2 heads not loaded" }
        val cfg = config
        val l = srcIds.size
        val d = cfg.d

        // Stage A.1: Bidirectional encoder + enc_norm
        val encOut = encode(srcIds)

        // Stage A.2: Sentence-level error probability via attention pooling + mean pooling
        val attnW = FloatArray(l)
        var validCount = 0
        for (t in 0 until l) {
            if (srcIds[t] == cfg.padId) {
                attnW[t] = Float.NEGATIVE_INFINITY
            } else {
                attnW[t] = Byk4Ops.dotF32(encOut, t * d, heads.sentPoolQ, 0, d)
                validCount++
            }
        }
        if (validCount == 0) {
            return IdCorrectionResult(
                outIds = stripSpecialIds(srcIds),
                sentProb = 0.0f,
                maxTokProb = 0.0f,
                tokErrProbs = FloatArray(0),
                stepPCopy = FloatArray(0),
                stepTop1Margin = FloatArray(0),
                earlyExit = true,
                passes = 1,
            )
        }
        Byk4Ops.softmaxInplace(attnW, l)

        val feat2d = FloatArray(2 * d)
        for (t in 0 until l) {
            if (srcIds[t] == cfg.padId) continue
            val w = attnW[t]
            val hOff = t * d
            for (j in 0 until d) {
                val hv = encOut[hOff + j]
                feat2d[j] += w * hv
                feat2d[d + j] += hv
            }
        }
        val invN = 1.0f / validCount.toFloat()
        for (j in 0 until d) feat2d[d + j] *= invN

        val sentHidden = FloatArray(heads.sentErr0.rows)
        heads.sentErr0.matvec(feat2d, 0, sentHidden, 0)
        for (j in sentHidden.indices) sentHidden[j] = Byk4Ops.silu(sentHidden[j])
        val sentLogit = FloatArray(1)
        heads.sentErr2.matvec(sentHidden, 0, sentLogit, 0)
        val sentProb = Byk4Ops.sigmoid(sentLogit[0])

        // Stage A.3: Early exit if sent_prob < sent_threshold
        if (sentProb < policy.sentThreshold) {
            return IdCorrectionResult(
                outIds = stripSpecialIds(srcIds),
                sentProb = sentProb,
                maxTokProb = 0.0f,
                tokErrProbs = FloatArray(0),
                stepPCopy = FloatArray(0),
                stepTop1Margin = FloatArray(0),
                earlyExit = true,
                passes = 1,
            )
        }

        // Stage A.4: Per-token tagger with margin gate
        val spanMargin = policy.spanMargin ?: DEFAULT_SPAN_MARGIN
        val predTags = IntArray(l)
        val tagHidden = FloatArray(heads.tagHead0.rows)
        val tagLogits = FloatArray(NUM_TAGS)
        val logP = FloatArray(NUM_TAGS)
        val tokErrList = ArrayList<Float>(l)
        var maxTokProb = 0.0f

        for (t in 0 until l) {
            heads.tagHead0.matvec(encOut, t * d, tagHidden, 0)
            for (j in tagHidden.indices) tagHidden[j] = Byk4Ops.silu(tagHidden[j])
            heads.tagHead2.matvec(tagHidden, 0, tagLogits, 0)
            Byk4Ops.logSoftmax(tagLogits, logP, NUM_TAGS)

            var bestC = 1
            var bestLogP = logP[1]
            for (c in 2 until NUM_TAGS) {
                if (logP[c] > bestLogP) {
                    bestLogP = logP[c]
                    bestC = c
                }
            }
            val margin = bestLogP - logP[TAG_KEEP]
            predTags[t] = if (margin > spanMargin) bestC else TAG_KEEP

            val id = srcIds[t]
            if (id != cfg.padId && id != cfg.bosId && id != cfg.eosId) {
                val pErr = (1.0 - kotlin.math.exp(logP[TAG_KEEP].toDouble())).toFloat().coerceIn(0.0f, 1.0f)
                tokErrList.add(pErr)
                if (pErr > maxTokProb) maxTokProb = pErr
            }
        }

        // Stage A.5: Boundary clamp
        clampBoundaryTags(predTags, srcIds, cfg.padId)

        // Stage A.6: Extract infill spans
        val spans = extractSpansFromTags(predTags, l)
        var hasDeletes = false
        for (i in 1 until l - 1) {
            if (predTags[i] == TAG_DELETE) {
                hasDeletes = true
                break
            }
        }

        val tokErrProbs = FloatArray(tokErrList.size) { tokErrList[it] }
        if (spans.isEmpty() && !hasDeletes) {
            return IdCorrectionResult(
                outIds = stripSpecialIds(srcIds),
                sentProb = sentProb,
                maxTokProb = maxTokProb,
                tokErrProbs = tokErrProbs,
                stepPCopy = FloatArray(0),
                stepTop1Margin = FloatArray(0),
                earlyExit = true,
                passes = 1,
            )
        }

        // Stage B: Local span infill micro-decoder (only if spans non-empty)
        val replacements = if (spans.isNotEmpty()) {
            val maxSpanTokens = (policy.maxSpanTokens ?: DEFAULT_MAX_SPAN_TOKENS).coerceIn(1, cfg.maxLen)
            decodeSpansV2(srcIds, encOut, spans, heads, maxSpanTokens)
        } else {
            emptyMap()
        }

        // Reconstruction
        val outIds = applySpanEdits(srcIds, predTags, replacements, cfg.padId)
        return IdCorrectionResult(
            outIds = outIds,
            sentProb = sentProb,
            maxTokProb = maxTokProb,
            tokErrProbs = tokErrProbs,
            stepPCopy = FloatArray(0),
            stepTop1Margin = FloatArray(0),
            earlyExit = false,
            passes = 1,
        )
    }

    private fun decodeSpansV2(
        srcIds: IntArray,
        encOut: FloatArray,
        spans: List<SpanEdit>,
        heads: V2Heads,
        maxSpanTokens: Int,
    ): Map<Pair<Int, Int>, IntArray> {
        val cfg = config
        val l = srcIds.size
        val d = cfg.d
        val kvDim = cfg.kvDim
        val nHeads = cfg.nHeads
        val nKvHeads = cfg.nKvHeads
        val headDim = cfg.headDim
        val groupSize = nHeads / nKvHeads
        val attnScale = 1.0f / sqrt(headDim.toFloat())
        val decFf = cfg.dDecFf
        val vocabSize = cfg.vocabSize

        // Precompute cross-attention K/V over encoder output once per decoder layer
        val crossKCache = Array(cfg.nDec) { FloatArray(l * kvDim) }
        val crossVCache = Array(cfg.nDec) { FloatArray(l * kvDim) }
        for (lIdx in decLayers.indices) {
            val layer = decLayers[lIdx]
            val ck = crossKCache[lIdx]
            val cv = crossVCache[lIdx]
            for (s in 0 until l) {
                matvecQ(layer.crossK, encOut, s * d, ck, s * kvDim)
                matvecQ(layer.crossV, encOut, s * d, cv, s * kvDim)
            }
        }

        val selfKCache = Array(cfg.nDec) { FloatArray(maxSpanTokens * kvDim) }
        val selfVCache = Array(cfg.nDec) { FloatArray(maxSpanTokens * kvDim) }

        val spanFeat = FloatArray(5 * d)
        val spanProjOut = FloatArray(d)
        val cond = FloatArray(d)
        val x = FloatArray(d)
        val normBuf = FloatArray(d)
        val q = FloatArray(d)
        val kStep = FloatArray(kvDim)
        val vStep = FloatArray(kvDim)
        val attnConcat = FloatArray(d)
        val proj = FloatArray(d)
        val w12Out = FloatArray(2 * decFf)
        val swigluBuf = FloatArray(decFf)
        val selfScores = FloatArray(maxSpanTokens)
        val crossScores = FloatArray(l)
        val yNorm = FloatArray(d)
        val logits = FloatArray(vocabSize)

        val replacements = HashMap<Pair<Int, Int>, IntArray>(spans.size * 2)

        for (span in spans) {
            val sIdx = span.start.coerceIn(0, l - 1)
            val eLast = (span.end - 1).coerceIn(0, l - 1)
            val lIdxPos = (span.start - 1).coerceIn(0, l - 1)
            val rIdx = span.end.coerceIn(0, l - 1)

            // feat = concat([h[s_idx], h[e_last], h_mean, h[l_idx], h[r_idx]])
            System.arraycopy(encOut, sIdx * d, spanFeat, 0, d)
            System.arraycopy(encOut, eLast * d, spanFeat, d, d)
            for (j in 0 until d) spanFeat[2 * d + j] = 0.0f
            val spanEndClamped = span.end.coerceAtMost(l)
            val spanStartClamped = span.start.coerceIn(0, spanEndClamped)
            val count = (spanEndClamped - spanStartClamped).coerceAtLeast(1)
            if (spanStartClamped < spanEndClamped) {
                for (t in spanStartClamped until spanEndClamped) {
                    val hOff = t * d
                    for (j in 0 until d) spanFeat[2 * d + j] += encOut[hOff + j]
                }
                val invC = 1.0f / count.toFloat()
                for (j in 0 until d) spanFeat[2 * d + j] *= invC
            } else {
                System.arraycopy(encOut, sIdx * d, spanFeat, 2 * d, d)
            }
            System.arraycopy(encOut, lIdxPos * d, spanFeat, 3 * d, d)
            System.arraycopy(encOut, rIdx * d, spanFeat, 4 * d, d)

            matvecQ(heads.spanProj, spanFeat, 0, spanProjOut, 0)
            val opOff = span.op.coerceIn(0, NUM_TAGS - 1) * d
            val bias = heads.spanProjBias
            for (j in 0 until d) {
                spanProjOut[j] += (bias?.get(j) ?: 0.0f) + heads.spanOpEmb[opOff + j]
            }
            Byk4Ops.rmsnorm(spanProjOut, 0, heads.spanNorm, cond, 0, d)

            val generated = ArrayList<Int>(maxSpanTokens)
            var prevTok = cfg.bosId

            for (step in 0 until maxSpanTokens) {
                if (step == 0) {
                    System.arraycopy(cond, 0, x, 0, d)
                } else {
                    lookupEmb(prevTok, x, 0)
                }

                for (layerIdx in decLayers.indices) {
                    val layer = decLayers[layerIdx]
                    // (a) Causal self-attention with RoPE at pos = step
                    Byk4Ops.rmsnorm(x, 0, layer.n1, normBuf, 0, d)
                    matvecQ(layer.selfQ, normBuf, 0, q, 0)
                    matvecQ(layer.selfK, normBuf, 0, kStep, 0)
                    matvecQ(layer.selfV, normBuf, 0, vStep, 0)
                    for (h in 0 until nHeads) Byk4Ops.applyRopeInterleaved(q, h * headDim, step, invFreq)
                    for (kvh in 0 until nKvHeads) Byk4Ops.applyRopeInterleaved(kStep, kvh * headDim, step, invFreq)

                    val sk = selfKCache[layerIdx]
                    val sv = selfVCache[layerIdx]
                    System.arraycopy(kStep, 0, sk, step * kvDim, kvDim)
                    System.arraycopy(vStep, 0, sv, step * kvDim, kvDim)

                    val pastLen = step + 1
                    for (h in 0 until nHeads) {
                        val kvh = h / groupSize
                        val qOff = h * headDim
                        for (tPast in 0 until pastLen) {
                            selfScores[tPast] = Byk4Ops.dotF32(q, qOff, sk, tPast * kvDim + kvh * headDim, headDim) * attnScale
                        }
                        Byk4Ops.softmaxInplace(selfScores, pastLen)
                        val outHOff = h * headDim
                        for (j in 0 until headDim) attnConcat[outHOff + j] = 0.0f
                        for (tPast in 0 until pastLen) {
                            val w = selfScores[tPast]
                            val vOff = tPast * kvDim + kvh * headDim
                            for (j in 0 until headDim) attnConcat[outHOff + j] += w * sv[vOff + j]
                        }
                    }
                    matvecQ(layer.selfO, attnConcat, 0, proj, 0)
                    for (j in 0 until d) x[j] += proj[j]

                    // (b) Cross-attention (no RoPE, cached K/V)
                    Byk4Ops.rmsnorm(x, 0, layer.n2, normBuf, 0, d)
                    matvecQ(layer.crossQ, normBuf, 0, q, 0)
                    val ck = crossKCache[layerIdx]
                    val cv = crossVCache[layerIdx]
                    for (h in 0 until nHeads) {
                        val kvh = h / groupSize
                        val qOff = h * headDim
                        for (s in 0 until l) {
                            crossScores[s] = if (srcIds[s] == cfg.padId) {
                                Float.NEGATIVE_INFINITY
                            } else {
                                Byk4Ops.dotF32(q, qOff, ck, s * kvDim + kvh * headDim, headDim) * attnScale
                            }
                        }
                        Byk4Ops.softmaxInplace(crossScores, l)
                        val outHOff = h * headDim
                        for (j in 0 until headDim) attnConcat[outHOff + j] = 0.0f
                        for (s in 0 until l) {
                            val w = crossScores[s]
                            val vOff = s * kvDim + kvh * headDim
                            for (j in 0 until headDim) attnConcat[outHOff + j] += w * cv[vOff + j]
                        }
                    }
                    matvecQ(layer.crossO, attnConcat, 0, proj, 0)
                    for (j in 0 until d) x[j] += proj[j]

                    // (c) SwiGLU FFN
                    Byk4Ops.rmsnorm(x, 0, layer.n3, normBuf, 0, d)
                    matvecQ(layer.w12, normBuf, 0, w12Out, 0)
                    for (j in 0 until decFf) swigluBuf[j] = Byk4Ops.silu(w12Out[j]) * w12Out[decFf + j]
                    matvecQ(layer.w3, swigluBuf, 0, proj, 0)
                    for (j in 0 until d) x[j] += proj[j]
                }

                Byk4Ops.rmsnorm(x, 0, decNorm, yNorm, 0, d)
                matvecQ(tokEmb, yNorm, 0, logits, 0)

                if (cfg.padId in 0 until vocabSize) logits[cfg.padId] = -1e4f
                if (cfg.bosId in 0 until vocabSize) logits[cfg.bosId] = -1e4f
                if (step == 0 && cfg.eosId in 0 until vocabSize) logits[cfg.eosId] = -1e4f

                var bestId = 0
                var bestLogit = Float.NEGATIVE_INFINITY
                for (idx in 0 until vocabSize) {
                    val v = logits[idx]
                    if (v > bestLogit) {
                        bestLogit = v
                        bestId = idx
                    }
                }
                if (bestId == cfg.eosId) break
                generated.add(bestId)
                prevTok = bestId
            }

            replacements[span.op to span.start] = generated.toIntArray()
        }

        return replacements
    }

    private fun runSinglePass(srcIds: IntArray, policy: GatePolicy, maxNewTokens: Int): IdCorrectionResult {
        val encOut = encode(srcIds)
        val det = detectErrors(srcIds, encOut)
        if (!policy.shouldDecode(det.sentProb, det.maxTokProb)) {
            return IdCorrectionResult(
                outIds = stripSpecialIds(srcIds),
                sentProb = det.sentProb,
                maxTokProb = det.maxTokProb,
                tokErrProbs = det.tokErrProbs,
                stepPCopy = FloatArray(0),
                stepTop1Margin = FloatArray(0),
                earlyExit = true,
                passes = 1,
            )
        }
        val dec = decodeGreedy(srcIds, encOut, maxNewTokens)
        return IdCorrectionResult(
            outIds = dec.outIds,
            sentProb = det.sentProb,
            maxTokProb = det.maxTokProb,
            tokErrProbs = det.tokErrProbs,
            stepPCopy = dec.stepPCopy,
            stepTop1Margin = dec.stepTop1Margin,
            earlyExit = false,
            passes = 1,
        )
    }

    private fun matvecQ(w: QuantWeight, x: FloatArray, xOff: Int, out: FloatArray, outOff: Int) {
        Byk4Quant.matvec(file.data, w.baseOffset, w.dtype, w.rows, w.cols, x, xOff, out, outOff)
    }

    private fun lookupEmb(tokenId: Int, out: FloatArray, outOff: Int) {
        val idx = tokenId.coerceIn(0, (tokEmb.rows - 1).coerceAtLeast(0))
        Byk4Quant.embedRow(file.data, tokEmb.baseOffset, tokEmb.dtype, idx, tokEmb.cols, out, outOff)
    }

    private fun encode(srcIds: IntArray): FloatArray {
        val cfg = config
        val ts = srcIds.size
        val d = cfg.d
        val kvDim = cfg.kvDim
        val nHeads = cfg.nHeads
        val nKvHeads = cfg.nKvHeads
        val headDim = cfg.headDim
        val groupSize = nHeads / nKvHeads
        val scale = 1.0f / sqrt(headDim.toFloat())
        val ff = cfg.ff

        val x = FloatArray(ts * d)
        for (t in 0 until ts) lookupEmb(srcIds[t], x, t * d)

        val normBuf = FloatArray(ts * d)
        val q = FloatArray(ts * d)
        val k = FloatArray(ts * kvDim)
        val v = FloatArray(ts * kvDim)
        val attnConcat = FloatArray(d)
        val proj = FloatArray(d)
        val scores = FloatArray(ts)
        val w12Out = FloatArray(2 * ff)
        val swigluBuf = FloatArray(ff)

        for (layer in encLayers) {
            for (t in 0 until ts) {
                val td = t * d
                val tkv = t * kvDim
                Byk4Ops.rmsnorm(x, td, layer.n1, normBuf, td, d)
                matvecQ(layer.qProj, normBuf, td, q, td)
                matvecQ(layer.kProj, normBuf, td, k, tkv)
                matvecQ(layer.vProj, normBuf, td, v, tkv)
                for (h in 0 until nHeads) {
                    Byk4Ops.applyRopeInterleaved(q, td + h * headDim, t, invFreq)
                }
                for (kvh in 0 until nKvHeads) {
                    Byk4Ops.applyRopeInterleaved(k, tkv + kvh * headDim, t, invFreq)
                }
            }

            for (t in 0 until ts) {
                val td = t * d
                for (h in 0 until nHeads) {
                    val kvh = h / groupSize
                    val qOff = td + h * headDim
                    for (s in 0 until ts) {
                        scores[s] = if (srcIds[s] == cfg.padId) {
                            Float.NEGATIVE_INFINITY
                        } else {
                            Byk4Ops.dotF32(q, qOff, k, s * kvDim + kvh * headDim, headDim) * scale
                        }
                    }
                    Byk4Ops.softmaxInplace(scores, ts)
                    val outHOff = h * headDim
                    for (j in 0 until headDim) attnConcat[outHOff + j] = 0.0f
                    for (s in 0 until ts) {
                        val w = scores[s]
                        val vOff = s * kvDim + kvh * headDim
                        for (j in 0 until headDim) {
                            attnConcat[outHOff + j] += w * v[vOff + j]
                        }
                    }
                }
                matvecQ(layer.oProj, attnConcat, 0, proj, 0)
                for (j in 0 until d) x[td + j] += proj[j]
            }

            for (t in 0 until ts) {
                val td = t * d
                Byk4Ops.rmsnorm(x, td, layer.n2, normBuf, td, d)
                matvecQ(layer.w12, normBuf, td, w12Out, 0)
                for (j in 0 until ff) {
                    swigluBuf[j] = Byk4Ops.silu(w12Out[j]) * w12Out[ff + j]
                }
                matvecQ(layer.w3, swigluBuf, 0, proj, 0)
                for (j in 0 until d) x[td + j] += proj[j]
            }
        }

        for (t in 0 until ts) {
            Byk4Ops.rmsnorm(x, t * d, encNorm, normBuf, t * d, d)
        }
        return normBuf
    }

    private class DetectResult(
        val sentProb: Float,
        val maxTokProb: Float,
        val tokErrProbs: FloatArray,
    )

    private fun detectErrors(srcIds: IntArray, encOut: FloatArray): DetectResult {
        val heads = checkNotNull(v1Heads) { "v1 heads not loaded" }
        val cfg = config
        val ts = srcIds.size
        val d = cfg.d
        val tokLogits = FloatArray(ts)
        val validIndices = IntArray(ts)
        var validCount = 0
        val tokErrList = ArrayList<Float>(ts)
        var maxTokProb = 0.0f
        val single = FloatArray(1)

        for (t in 0 until ts) {
            val id = srcIds[t]
            heads.tokErrHead.matvec(encOut, t * d, single, 0)
            val logit = single[0]
            tokLogits[t] = logit
            if (id != cfg.padId) validIndices[validCount++] = t
            if (id != cfg.padId && id != cfg.bosId && id != cfg.eosId) {
                val p = Byk4Ops.sigmoid(logit)
                tokErrList.add(p)
                if (p > maxTokProb) maxTokProb = p
            }
        }

        val tokErrProbs = FloatArray(tokErrList.size) { tokErrList[it] }
        if (validCount == 0) return DetectResult(0.0f, 0.0f, tokErrProbs)

        val meanPool = FloatArray(d)
        val maxPool = FloatArray(d) { Float.NEGATIVE_INFINITY }
        val validLogits = FloatArray(validCount)

        for (vi in 0 until validCount) {
            val t = validIndices[vi]
            val hOff = t * d
            for (j in 0 until d) {
                val hv = encOut[hOff + j]
                meanPool[j] += hv
                if (hv > maxPool[j]) maxPool[j] = hv
            }
            validLogits[vi] = tokLogits[t]
        }
        val invN = 1.0f / validCount.toFloat()
        for (j in 0 until d) meanPool[j] *= invN

        Byk4Ops.softmaxInplace(validLogits, validCount)
        val errPool = FloatArray(d)
        for (vi in 0 until validCount) {
            val t = validIndices[vi]
            val w = validLogits[vi]
            val hOff = t * d
            for (j in 0 until d) errPool[j] += w * encOut[hOff + j]
        }

        val concat = FloatArray(3 * d)
        System.arraycopy(meanPool, 0, concat, 0, d)
        System.arraycopy(maxPool, 0, concat, d, d)
        System.arraycopy(errPool, 0, concat, 2 * d, d)

        val hidden = FloatArray(heads.sentErr0.rows)
        heads.sentErr0.matvec(concat, 0, hidden, 0)
        for (j in hidden.indices) hidden[j] = Byk4Ops.silu(hidden[j])
        val sentLogit = FloatArray(1)
        heads.sentErr2.matvec(hidden, 0, sentLogit, 0)
        return DetectResult(Byk4Ops.sigmoid(sentLogit[0]), maxTokProb, tokErrProbs)
    }

    private class DecodeResult(
        val outIds: IntArray,
        val stepPCopy: FloatArray,
        val stepTop1Margin: FloatArray,
    )

    private fun decodeGreedy(srcIds: IntArray, encOut: FloatArray, maxNewTokens: Int): DecodeResult {
        val heads = checkNotNull(v1Heads) { "v1 heads not loaded" }
        val cfg = config
        val ts = srcIds.size
        val d = cfg.d
        val kvDim = cfg.kvDim
        val nHeads = cfg.nHeads
        val nKvHeads = cfg.nKvHeads
        val headDim = cfg.headDim
        val groupSize = nHeads / nKvHeads
        val attnScale = 1.0f / sqrt(headDim.toFloat())
        val copyScale = 1.0f / sqrt(d.toFloat())
        val ff = cfg.dDecFf
        val vocabSize = cfg.vocabSize

        val copyKProj = FloatArray(ts * d)
        for (s in 0 until ts) heads.copyK.matvec(encOut, s * d, copyKProj, s * d)

        val crossKCache = Array(cfg.nDec) { FloatArray(ts * kvDim) }
        val crossVCache = Array(cfg.nDec) { FloatArray(ts * kvDim) }
        for (lIdx in decLayers.indices) {
            val layer = decLayers[lIdx]
            val ck = crossKCache[lIdx]
            val cv = crossVCache[lIdx]
            for (s in 0 until ts) {
                matvecQ(layer.crossK, encOut, s * d, ck, s * kvDim)
                matvecQ(layer.crossV, encOut, s * d, cv, s * kvDim)
            }
        }

        val capSteps = min(maxNewTokens, cfg.maxLen)
        val selfKCache = Array(cfg.nDec) { FloatArray(capSteps * kvDim) }
        val selfVCache = Array(cfg.nDec) { FloatArray(capSteps * kvDim) }

        val x = FloatArray(d)
        val normBuf = FloatArray(d)
        val q = FloatArray(d)
        val kStep = FloatArray(kvDim)
        val vStep = FloatArray(kvDim)
        val attnConcat = FloatArray(d)
        val proj = FloatArray(d)
        val w12Out = FloatArray(2 * ff)
        val swigluBuf = FloatArray(ff)
        val selfScores = FloatArray(capSteps)
        val crossScores = FloatArray(ts)

        val yNorm = FloatArray(d)
        val pFinal = FloatArray(vocabSize)
        val cq = FloatArray(d)
        val copyScores = FloatArray(ts)
        val copyCtx = FloatArray(d)
        val gateIn = FloatArray(2 * d)
        val gateOut = FloatArray(1)

        val outIds = ArrayList<Int>(capSteps)
        val stepPCopy = ArrayList<Float>(capSteps)
        val stepTop1Margin = ArrayList<Float>(capSteps)
        var curTok = cfg.bosId

        for (step in 0 until capSteps) {
            lookupEmb(curTok, x, 0)

            for (lIdx in decLayers.indices) {
                val layer = decLayers[lIdx]
                // (a) Causal self-attention with RoPE at pos = step
                Byk4Ops.rmsnorm(x, 0, layer.n1, normBuf, 0, d)
                matvecQ(layer.selfQ, normBuf, 0, q, 0)
                matvecQ(layer.selfK, normBuf, 0, kStep, 0)
                matvecQ(layer.selfV, normBuf, 0, vStep, 0)
                for (h in 0 until nHeads) Byk4Ops.applyRopeInterleaved(q, h * headDim, step, invFreq)
                for (kvh in 0 until nKvHeads) Byk4Ops.applyRopeInterleaved(kStep, kvh * headDim, step, invFreq)

                val sk = selfKCache[lIdx]
                val sv = selfVCache[lIdx]
                System.arraycopy(kStep, 0, sk, step * kvDim, kvDim)
                System.arraycopy(vStep, 0, sv, step * kvDim, kvDim)

                val pastLen = step + 1
                for (h in 0 until nHeads) {
                    val kvh = h / groupSize
                    val qOff = h * headDim
                    for (tPast in 0 until pastLen) {
                        selfScores[tPast] = Byk4Ops.dotF32(q, qOff, sk, tPast * kvDim + kvh * headDim, headDim) * attnScale
                    }
                    Byk4Ops.softmaxInplace(selfScores, pastLen)
                    val outHOff = h * headDim
                    for (j in 0 until headDim) attnConcat[outHOff + j] = 0.0f
                    for (tPast in 0 until pastLen) {
                        val w = selfScores[tPast]
                        val vOff = tPast * kvDim + kvh * headDim
                        for (j in 0 until headDim) attnConcat[outHOff + j] += w * sv[vOff + j]
                    }
                }
                matvecQ(layer.selfO, attnConcat, 0, proj, 0)
                for (j in 0 until d) x[j] += proj[j]

                // (b) Cross-attention (no RoPE)
                Byk4Ops.rmsnorm(x, 0, layer.n2, normBuf, 0, d)
                matvecQ(layer.crossQ, normBuf, 0, q, 0)
                val ck = crossKCache[lIdx]
                val cv = crossVCache[lIdx]
                for (h in 0 until nHeads) {
                    val kvh = h / groupSize
                    val qOff = h * headDim
                    for (s in 0 until ts) {
                        crossScores[s] = if (srcIds[s] == cfg.padId) {
                            Float.NEGATIVE_INFINITY
                        } else {
                            Byk4Ops.dotF32(q, qOff, ck, s * kvDim + kvh * headDim, headDim) * attnScale
                        }
                    }
                    Byk4Ops.softmaxInplace(crossScores, ts)
                    val outHOff = h * headDim
                    for (j in 0 until headDim) attnConcat[outHOff + j] = 0.0f
                    for (s in 0 until ts) {
                        val w = crossScores[s]
                        val vOff = s * kvDim + kvh * headDim
                        for (j in 0 until headDim) attnConcat[outHOff + j] += w * cv[vOff + j]
                    }
                }
                matvecQ(layer.crossO, attnConcat, 0, proj, 0)
                for (j in 0 until d) x[j] += proj[j]

                // (c) SwiGLU FFN
                Byk4Ops.rmsnorm(x, 0, layer.n3, normBuf, 0, d)
                matvecQ(layer.w12, normBuf, 0, w12Out, 0)
                for (j in 0 until ff) swigluBuf[j] = Byk4Ops.silu(w12Out[j]) * w12Out[ff + j]
                matvecQ(layer.w3, swigluBuf, 0, proj, 0)
                for (j in 0 until d) x[j] += proj[j]
            }

            Byk4Ops.rmsnorm(x, 0, decNorm, yNorm, 0, d)

            // Pointer-Generator Copy Gate in f32
            matvecQ(tokEmb, yNorm, 0, pFinal, 0)
            Byk4Ops.softmaxInplace(pFinal, vocabSize)

            heads.copyQ.matvec(yNorm, 0, cq, 0)
            for (s in 0 until ts) {
                copyScores[s] = if (srcIds[s] == cfg.padId) {
                    Float.NEGATIVE_INFINITY
                } else {
                    Byk4Ops.dotF32(cq, 0, copyKProj, s * d, d) * copyScale
                }
            }
            Byk4Ops.softmaxInplace(copyScores, ts)

            for (j in 0 until d) copyCtx[j] = 0.0f
            for (s in 0 until ts) {
                val w = copyScores[s]
                val eOff = s * d
                for (j in 0 until d) copyCtx[j] += w * encOut[eOff + j]
            }

            System.arraycopy(yNorm, 0, gateIn, 0, d)
            System.arraycopy(copyCtx, 0, gateIn, d, d)
            heads.copyGate.matvec(gateIn, 0, gateOut, 0)
            val pCopy = Byk4Ops.sigmoid(gateOut[0])

            val genScale = 1.0f - pCopy
            for (idx in 0 until vocabSize) pFinal[idx] *= genScale
            for (s in 0 until ts) {
                val sid = srcIds[s]
                if (sid in 0 until vocabSize) pFinal[sid] += pCopy * copyScores[s]
            }

            var bestId = 0
            var bestP = Float.NEGATIVE_INFINITY
            var secondP = Float.NEGATIVE_INFINITY
            for (idx in 0 until vocabSize) {
                val p = pFinal[idx]
                if (p > bestP) {
                    secondP = bestP
                    bestP = p
                    bestId = idx
                } else if (p > secondP) {
                    secondP = p
                }
            }

            if (bestId == cfg.eosId) break
            val margin = if (secondP.isFinite()) (bestP - secondP).coerceAtLeast(0.0f) else bestP.coerceAtLeast(0.0f)
            outIds.add(bestId)
            stepPCopy.add(pCopy)
            stepTop1Margin.add(margin)
            curTok = bestId
        }

        return DecodeResult(
            outIds = outIds.toIntArray(),
            stepPCopy = FloatArray(stepPCopy.size) { stepPCopy[it] },
            stepTop1Margin = FloatArray(stepTop1Margin.size) { stepTop1Margin[it] },
        )
    }

    companion object {
        const val DEFAULT_MAX_NEW_TOKENS = 110
        const val DEFAULT_MAX_SPAN_TOKENS = 8
        const val DEFAULT_SPAN_MARGIN = 2.0f

        const val TAG_KEEP = 0
        const val TAG_REPLACE_B = 1
        const val TAG_REPLACE_I = 2
        const val TAG_DELETE = 3
        const val TAG_INSERT_AFTER = 4
        const val NUM_TAGS = 5

        /** Built-in calibrated gate presets for Byakaran v0.1 (`.byk4` v1). */
        val DEFAULT_V0_1_GATE_PRESETS: Map<String, GatePolicy> = linkedMapOf(
            "balanced" to GatePolicy(GateMode.SENT_ONLY, sentThreshold = 0.35f),
            "high_prec_90" to GatePolicy(GateMode.SENT_ONLY, sentThreshold = 0.8f),
            "strict_95" to GatePolicy(GateMode.WEIGHTED, sentThreshold = 0.96f, maxTokThreshold = 0.96f, weight = 0.5f),
            "ultra_safe_97" to GatePolicy(GateMode.SENT_ONLY, sentThreshold = 0.98f),
            "max_safe_98" to GatePolicy(GateMode.WEIGHTED, sentThreshold = 0.99f, maxTokThreshold = 0.99f, weight = 0.5f),
        )

        /** Built-in calibrated gate presets for Byakaran v0.1 (`.byk4` v2 span tagger). */
        val DEFAULT_V2_GATE_PRESETS: Map<String, GatePolicy> = linkedMapOf(
            "balanced" to GatePolicy(
                mode = GateMode.SPAN_TAGGER_1PASS,
                sentThreshold = 0.7f,
                spanMargin = 2.0f,
                maxSpanTokens = DEFAULT_MAX_SPAN_TOKENS,
                passes = 1,
            ),
            "max_recall" to GatePolicy(
                mode = GateMode.SPAN_TAGGER_1PASS,
                sentThreshold = 0.6f,
                spanMargin = 1.5f,
                maxSpanTokens = DEFAULT_MAX_SPAN_TOKENS,
                passes = 1,
            ),
            "high_prec_95" to GatePolicy(
                mode = GateMode.SPAN_TAGGER_1PASS,
                sentThreshold = 0.85f,
                spanMargin = 3.0f,
                maxSpanTokens = DEFAULT_MAX_SPAN_TOKENS,
                passes = 1,
            ),
            "ultra_safe_97" to GatePolicy(
                mode = GateMode.SPAN_TAGGER_1PASS,
                sentThreshold = 0.92f,
                spanMargin = 4.0f,
                maxSpanTokens = DEFAULT_MAX_SPAN_TOKENS,
                passes = 1,
            ),
        )

        private val V2_PRESET_ALIASES: Map<String, String> = mapOf(
            "high_prec_90" to "high_prec_95",
            "strict_95" to "high_prec_95",
            "max_safe_98" to "ultra_safe_97",
        )

        internal fun clampBoundaryTags(predTags: IntArray, srcIds: IntArray, padId: Int) {
            val l = predTags.size
            if (l == 0) return
            if (predTags[0] != TAG_KEEP && predTags[0] != TAG_INSERT_AFTER) {
                predTags[0] = TAG_KEEP
            }
            predTags[l - 1] = TAG_KEEP
            for (i in 0 until l) {
                if (i < srcIds.size && srcIds[i] == padId) {
                    predTags[i] = TAG_KEEP
                }
            }
        }

        internal fun extractSpansFromTags(predTags: IntArray, length: Int = predTags.size): List<SpanEdit> {
            val spans = ArrayList<SpanEdit>()
            var i = 0
            while (i < length) {
                val tag = predTags[i]
                when {
                    (tag == TAG_REPLACE_B || tag == TAG_REPLACE_I) && i > 0 && i < length - 1 -> {
                        var j = i + 1
                        while (j < length - 1 && predTags[j] == TAG_REPLACE_I) j++
                        spans.add(SpanEdit(op = TAG_REPLACE_B, start = i, end = j))
                        i = j
                    }
                    tag == TAG_INSERT_AFTER && i < length - 1 -> {
                        spans.add(SpanEdit(op = TAG_INSERT_AFTER, start = i, end = i + 1))
                        i++
                    }
                    else -> {
                        i++
                    }
                }
            }
            return spans
        }

        internal fun applySpanEdits(
            srcIds: IntArray,
            predTags: IntArray,
            replacements: Map<Pair<Int, Int>, IntArray>,
            padId: Int,
        ): IntArray {
            val l = srcIds.size
            val out = ArrayList<Int>(l)
            var i = 0
            while (i < l) {
                val tag = predTags[i]
                when (tag) {
                    TAG_KEEP -> {
                        if (i > 0 && i < l - 1 && srcIds[i] != padId) {
                            out.add(srcIds[i])
                        }
                        i++
                    }
                    TAG_DELETE -> {
                        i++
                    }
                    TAG_INSERT_AFTER -> {
                        if (i > 0 && i < l - 1 && srcIds[i] != padId) {
                            out.add(srcIds[i])
                        }
                        if (i < l - 1) {
                            val rep = replacements[TAG_INSERT_AFTER to i]
                            if (rep != null) {
                                for (tok in rep) out.add(tok)
                            }
                        }
                        i++
                    }
                    TAG_REPLACE_B, TAG_REPLACE_I -> {
                        if (i > 0 && i < l - 1) {
                            var j = i + 1
                            while (j < l - 1 && predTags[j] == TAG_REPLACE_I) j++
                            val rep = replacements[TAG_REPLACE_B to i]
                            if (rep != null && rep.isNotEmpty()) {
                                for (tok in rep) out.add(tok)
                            } else {
                                for (k in i until j) {
                                    if (srcIds[k] != padId) out.add(srcIds[k])
                                }
                            }
                            i = j
                        } else {
                            i++
                        }
                    }
                    else -> {
                        if (i > 0 && i < l - 1 && srcIds[i] != padId) {
                            out.add(srcIds[i])
                        }
                        i++
                    }
                }
            }
            return out.toIntArray()
        }

        fun fromBytes(bytes: ByteArray): ByakaranModel {
            val file = Byk4File.fromBytes(bytes)
            val cfg = file.header.config
            val d = cfg.d
            val kvDim = cfg.kvDim
            val ff = cfg.ff
            val decFf = cfg.dDecFf

            val tokEmb = loadQuantWeight(file, "tok_emb.weight", cfg.vocabSize, d, null)
            val encLayers = Array(cfg.nEnc) { i ->
                val p = "enc_layers.$i"
                EncLayer(
                    n1 = loadFloatVec(file, "$p.n1.weight", d),
                    qProj = loadQuantWeight(file, "$p.attn.q_proj.weight", d, d, null),
                    kProj = loadQuantWeight(file, "$p.attn.k_proj.weight", kvDim, d, null),
                    vProj = loadQuantWeight(file, "$p.attn.v_proj.weight", kvDim, d, null),
                    oProj = loadQuantWeight(file, "$p.attn.o_proj.weight", d, d, null),
                    n2 = loadFloatVec(file, "$p.n2.weight", d),
                    w12 = loadQuantWeight(file, "$p.ffn.w12.weight", 2 * ff, d, null),
                    w3 = loadQuantWeight(file, "$p.ffn.w3.weight", d, ff, null),
                )
            }
            val encNorm = loadFloatVec(file, "enc_norm.weight", d)

            val decLayers = Array(cfg.nDec) { i ->
                val p = "dec_layers.$i"
                DecLayer(
                    n1 = loadFloatVec(file, "$p.n1.weight", d),
                    selfQ = loadQuantWeight(file, "$p.self_attn.q_proj.weight", d, d, null),
                    selfK = loadQuantWeight(file, "$p.self_attn.k_proj.weight", kvDim, d, null),
                    selfV = loadQuantWeight(file, "$p.self_attn.v_proj.weight", kvDim, d, null),
                    selfO = loadQuantWeight(file, "$p.self_attn.o_proj.weight", d, d, null),
                    n2 = loadFloatVec(file, "$p.n2.weight", d),
                    crossQ = loadQuantWeight(file, "$p.cross_attn.q_proj.weight", d, d, null),
                    crossK = loadQuantWeight(file, "$p.cross_attn.k_proj.weight", kvDim, d, null),
                    crossV = loadQuantWeight(file, "$p.cross_attn.v_proj.weight", kvDim, d, null),
                    crossO = loadQuantWeight(file, "$p.cross_attn.o_proj.weight", d, d, null),
                    n3 = loadFloatVec(file, "$p.n3.weight", d),
                    w12 = loadQuantWeight(file, "$p.ffn.w12.weight", 2 * decFf, d, null),
                    w3 = loadQuantWeight(file, "$p.ffn.w3.weight", d, decFf, null),
                )
            }
            val decNorm = loadFloatVec(file, "dec_norm.weight", d)
            val invFreq = Byk4Ops.ropeInvFreq(cfg.headDim)

            if (file.header.formatVersion == Byk4File.FORMAT_VERSION_V2) {
                val tagHead0 = loadDenseLinear(file, "tag_head.0.weight", "tag_head.0.bias", null, d)
                val tagHead2 = loadDenseLinear(file, "tag_head.2.weight", "tag_head.2.bias", NUM_TAGS, tagHead0.rows)
                val sentPoolQ = loadFloatVec(file, "sent_pool_q.weight", d)
                val sentErr0 = loadDenseLinear(file, "sent_err_head.0.weight", "sent_err_head.0.bias", null, 2 * d)
                val sentErr2 = loadDenseLinear(file, "sent_err_head.2.weight", "sent_err_head.2.bias", 1, sentErr0.rows)
                val spanProj = loadQuantWeight(file, "span_proj.weight", d, 5 * d, null)
                val spanProjBias = if (file.tensorMeta("span_proj.bias") != null) {
                    loadFloatVec(file, "span_proj.bias", d)
                } else {
                    null
                }
                val spanOpEmb = loadFloatVec(file, "span_op_emb.weight", NUM_TAGS * d)
                val spanNorm = loadFloatVec(file, "span_norm.weight", d)
                val v2Heads = V2Heads(
                    tagHead0 = tagHead0,
                    tagHead2 = tagHead2,
                    sentPoolQ = sentPoolQ,
                    sentErr0 = sentErr0,
                    sentErr2 = sentErr2,
                    spanProj = spanProj,
                    spanProjBias = spanProjBias,
                    spanOpEmb = spanOpEmb,
                    spanNorm = spanNorm,
                )
                return ByakaranModel(
                    file = file,
                    tokEmb = tokEmb,
                    encLayers = encLayers,
                    encNorm = encNorm,
                    decLayers = decLayers,
                    decNorm = decNorm,
                    invFreq = invFreq,
                    v1Heads = null,
                    v2Heads = v2Heads,
                )
            }

            val tokErrHead = loadDenseLinear(file, "tok_err_head.weight", "tok_err_head.bias", 1, d)
            val sentErr0 = loadDenseLinear(file, "sent_err_head.0.weight", "sent_err_head.0.bias", null, 3 * d)
            val sentErr2 = loadDenseLinear(file, "sent_err_head.2.weight", "sent_err_head.2.bias", 1, sentErr0.rows)
            val copyQ = loadDenseLinear(file, "copy_q.weight", null, d, d)
            val copyK = loadDenseLinear(file, "copy_k.weight", null, d, d)
            val copyGate = loadDenseLinear(file, "copy_gate.weight", "copy_gate.bias", 1, 2 * d)
            val v1Heads = V1Heads(
                tokErrHead = tokErrHead,
                sentErr0 = sentErr0,
                sentErr2 = sentErr2,
                copyQ = copyQ,
                copyK = copyK,
                copyGate = copyGate,
            )

            return ByakaranModel(
                file = file,
                tokEmb = tokEmb,
                encLayers = encLayers,
                encNorm = encNorm,
                decLayers = decLayers,
                decNorm = decNorm,
                invFreq = invFreq,
                v1Heads = v1Heads,
                v2Heads = null,
            )
        }

        private fun loadQuantWeight(
            file: Byk4File,
            name: String,
            rows: Int,
            cols: Int,
            expectedDType: Byk4DType?,
        ): QuantWeight {
            val meta = file.requireTensorMeta(name)
            if (meta.shape.size != 2 || meta.shape[0] != rows || meta.shape[1] != cols) {
                throw Byk4Exception("Tensor '$name' shape mismatch: expected [$rows, $cols], got ${meta.shape.contentToString()}")
            }
            if (expectedDType != null && meta.dtype != expectedDType) {
                throw Byk4Exception("Tensor '$name' dtype mismatch: expected $expectedDType, got ${meta.dtype}")
            }
            val minBytes = meta.dtype.expectedNbytes(rows * cols)
            if (meta.nbytes < minBytes) {
                throw Byk4Exception("Tensor '$name' nbytes (${meta.nbytes}) < expected ($minBytes)")
            }
            return QuantWeight(file.tensorBaseOffset(meta), rows, cols, meta.dtype)
        }

        private fun loadFloatVec(file: Byk4File, name: String, expectedLen: Int): FloatArray {
            val meta = file.requireTensorMeta(name)
            val total = meta.shape.fold(1) { acc, v -> acc * v }
            if (total != expectedLen) {
                throw Byk4Exception("Tensor '$name' shape mismatch: expected $expectedLen elems, got ${meta.shape.contentToString()}")
            }
            val minBytes = meta.dtype.expectedNbytes(expectedLen)
            if (meta.nbytes < minBytes) {
                throw Byk4Exception("Tensor '$name' too short: ${meta.nbytes} < $minBytes")
            }
            return Byk4Quant.dequantTensor(file.data, file.tensorBaseOffset(meta), meta.dtype, expectedLen)
        }

        private fun loadDenseLinear(
            file: Byk4File,
            wName: String,
            bName: String?,
            expectedRows: Int?,
            expectedCols: Int,
        ): Fp16Linear {
            val meta = file.requireTensorMeta(wName)
            if (meta.shape.size != 2 || meta.shape[1] != expectedCols) {
                throw Byk4Exception("Tensor '$wName' shape mismatch: expected [*, $expectedCols], got ${meta.shape.contentToString()}")
            }
            val rows = meta.shape[0]
            if (expectedRows != null && rows != expectedRows) {
                throw Byk4Exception("Tensor '$wName' rows mismatch: expected $expectedRows, got $rows")
            }
            val nElems = rows * expectedCols
            val minBytes = meta.dtype.expectedNbytes(nElems)
            if (meta.nbytes < minBytes) {
                throw Byk4Exception("Linear '$wName' too short: ${meta.nbytes} < $minBytes")
            }
            val weight = Byk4Quant.dequantTensor(file.data, file.tensorBaseOffset(meta), meta.dtype, nElems)
            val bias = bName?.let { loadFloatVec(file, it, rows) }
            return Fp16Linear(weight, bias, rows, expectedCols)
        }

        private val PAANI_CUE_PREFIXES = arrayOf(
            "पर्", "परे", "पर्यो", "पिउ", "पिए", "पिय", "खा", "तातो", "चिसो",
            "शुद्ध", "सफा", "ग्लास", "बोतल", "धारा", "खोला", "नदी", "वर्षा",
            "झरी", "कुवा", "इनार", "ट्याङ्की", "उमाल", "बग", "हल्का", "भारी",
        )

        private val DATIVE_EXPERIENCER_CUES = arrayOf(
            "मन पर्", "मन लाग", "चाहि", "थाहा", "खानु छ", "जानु छ", "गर्नु छ",
            "भोक लाग", "तिर्खा लाग", "निद्रा लाग", "डर लाग", "दुःख लाग", "रमाइलो लाग",
        )

        private val NEPALI_GUARD_PUNCT = charArrayOf('।', ',', '?', '!', ';', ':')
        private val WHITESPACE_SPLIT = Regex("\\s+")

        private fun isPaaniWaterOrRainCue(tok: String): Boolean =
            PAANI_CUE_PREFIXES.any { tok.startsWith(it) }

        private fun hasDativeExperiencerPredicate(text: String): Boolean =
            DATIVE_EXPERIENCER_CUES.any { text.contains(it) }

        internal fun restoreUnambiguousPaani(src: String, candidate: String): String {
            val hasMisspelled = src.contains("पानि")
            val hasValidPaani = src.contains("पानी")
            if (!hasMisspelled && !hasValidPaani) return candidate

            val srcWords = src.trim().split(WHITESPACE_SPLIT).filter { it.isNotEmpty() }
            val dstWords = candidate.trim().split(WHITESPACE_SPLIT).filter { it.isNotEmpty() }
            if (srcWords.size == dstWords.size) {
                val fixed = ArrayList<String>(dstWords.size)
                var changed = false
                for (i in dstWords.indices) {
                    val sw = srcWords[i]
                    val dw = dstWords[i]
                    val sb = sw.trimEnd(*NEPALI_GUARD_PUNCT)
                    val db = dw.trimEnd(*NEPALI_GUARD_PUNCT)
                    val dp = dw.substring(db.length)
                    val restoreMisspelled = sb == "पानि" && (db == "पनि" || db == "पानि")
                    val restoreValid = sb == "पानी" && db == "पनि" && (
                        (i > 0 && isPaaniWaterOrRainCue(srcWords[i - 1].trimEnd(*NEPALI_GUARD_PUNCT))) ||
                        (i + 1 < srcWords.size && isPaaniWaterOrRainCue(srcWords[i + 1].trimEnd(*NEPALI_GUARD_PUNCT)))
                    )
                    if (restoreMisspelled || restoreValid) {
                        fixed.add("पानी$dp")
                        changed = true
                    } else {
                        fixed.add(dw)
                    }
                }
                if (changed) return fixed.joinToString(" ")
            } else if (hasMisspelled &&
                srcWords.any { it.trimEnd(*NEPALI_GUARD_PUNCT) == "पानि" } &&
                !candidate.contains("पानी")
            ) {
                val fixed = ArrayList<String>(dstWords.size)
                var changed = false
                for (dw in dstWords) {
                    val db = dw.trimEnd(*NEPALI_GUARD_PUNCT)
                    val dp = dw.substring(db.length)
                    if (!changed && (db == "पनि" || db == "पानि")) {
                        fixed.add("पानी$dp")
                        changed = true
                    } else {
                        fixed.add(dw)
                    }
                }
                if (changed) return fixed.joinToString(" ")
            }
            return candidate
        }

        internal fun restoreUnambiguousNepaliGuards(src: String, candidate: String): String {
            var out = candidate
            if (src.contains("मलाई") && out.contains("मेरो") && hasDativeExperiencerPredicate(src)) {
                val sws = src.trim().split(WHITESPACE_SPLIT).filter { it.isNotEmpty() }
                val dws = out.trim().split(WHITESPACE_SPLIT).filter { it.isNotEmpty() }
                if (sws.size == dws.size) {
                    val fixed = ArrayList<String>(dws.size)
                    var changed = false
                    for (i in dws.indices) {
                        val sb = sws[i].trimEnd(*NEPALI_GUARD_PUNCT)
                        val db = dws[i].trimEnd(*NEPALI_GUARD_PUNCT)
                        val dp = dws[i].substring(db.length)
                        if (sb == "मलाई" && db == "मेरो") {
                            fixed.add("मलाई$dp")
                            changed = true
                        } else {
                            fixed.add(dws[i])
                        }
                    }
                    if (changed) out = fixed.joinToString(" ")
                }
            }
            if (src.contains("मलाइ")) {
                val sws = src.trim().split(WHITESPACE_SPLIT).filter { it.isNotEmpty() }
                val dws = out.trim().split(WHITESPACE_SPLIT).filter { it.isNotEmpty() }
                if (sws.size == dws.size) {
                    val fixed = ArrayList<String>(dws.size)
                    var changed = false
                    var fixedMalai = false
                    for (i in dws.indices) {
                        val sb = sws[i].trimEnd(*NEPALI_GUARD_PUNCT)
                        val db = dws[i].trimEnd(*NEPALI_GUARD_PUNCT)
                        val dp = dws[i].substring(db.length)
                        if (sb == "मलाइ" && (db == "मलाइ" || db == "मैलेलाइ" || db == "मैलेलाई")) {
                            fixed.add("मलाई$dp")
                            changed = true
                            fixedMalai = true
                        } else if (fixedMalai && sb == "छ" && db == "छु" &&
                            (src.contains("खानु छ") || src.contains("जानु छ") || src.contains("गर्नु छ"))
                        ) {
                            fixed.add("छ$dp")
                            changed = true
                        } else {
                            fixed.add(dws[i])
                        }
                    }
                    if (changed) out = fixed.joinToString(" ")
                }
            }
            val swsYo = src.trim().split(WHITESPACE_SPLIT).filter { it.isNotEmpty() }
            val dwsYo = out.trim().split(WHITESPACE_SPLIT).filter { it.isNotEmpty() }
            if (swsYo.size == dwsYo.size) {
                val has2p = swsYo.any {
                    val b = it.trimEnd(*NEPALI_GUARD_PUNCT)
                    b == "तिमी" || b == "तिमीले" || b == "तिमीहरू" || b == "तिमीहरूले" || b == "तिमीहरु" || b == "तिमीहरुले"
                }
                val has1p = swsYo.any {
                    val b = it.trimEnd(*NEPALI_GUARD_PUNCT)
                    b == "हामी" || b == "हामीले" || b == "हामीहरू" || b == "हामीहरूले" || b == "हामीहरु" || b == "हामीहरुले"
                }
                val fixed = ArrayList<String>(dwsYo.size)
                var changed = false
                for (i in dwsYo.indices) {
                    val sb = swsYo[i].trimEnd(*NEPALI_GUARD_PUNCT)
                    val db = dwsYo[i].trimEnd(*NEPALI_GUARD_PUNCT)
                    val dp = dwsYo[i].substring(db.length)
                    val badYoFlip = if (sb.endsWith("यो")) {
                        val stem = sb.substring(0, sb.length - 2)
                        (!has2p && db == "${stem}यौ") ||
                            (!has1p && (db == "${stem}यौँ" || db == "${stem}यौं"))
                    } else {
                        false
                    }
                    if (badYoFlip) {
                        fixed.add("$sb$dp")
                        changed = true
                    } else {
                        fixed.add(dwsYo[i])
                    }
                }
                if (changed) out = fixed.joinToString(" ")
            }
            return out
        }
    }
}
