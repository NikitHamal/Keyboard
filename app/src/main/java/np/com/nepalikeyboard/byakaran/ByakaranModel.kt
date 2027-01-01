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
 * Pure-Kotlin Byakaran v0.1 Transformer encoder-decoder with Dual-Head Error Detector,
 * KV-cached greedy decoder, Pointer-Generator copy gate, and optional 2-pass refinement.
 */
class ByakaranModel private constructor(
    private val file: Byk4File,
    private val tokEmb: QuantWeight,
    private val encLayers: Array<EncLayer>,
    private val encNorm: FloatArray,
    private val tokErrHead: Fp16Linear,
    private val sentErr0: Fp16Linear,
    private val sentErr2: Fp16Linear,
    private val decLayers: Array<DecLayer>,
    private val decNorm: FloatArray,
    private val copyQ: Fp16Linear,
    private val copyK: Fp16Linear,
    private val copyGate: Fp16Linear,
    private val invFreq: FloatArray,
) {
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
    val modelVersion: String get() = file.header.modelVersion
    val defaultGatePolicy: GatePolicy get() = file.header.gatePolicy
    val gatePresets: Map<String, GatePolicy> get() = file.header.gatePresets

    fun resolveGatePolicy(opts: CorrectionOptions): GatePolicy {
        opts.gateOverride?.let { return it }
        opts.preset?.let { name ->
            file.header.gatePresets[name]?.let { return it }
            DEFAULT_V0_1_GATE_PRESETS[name]?.let { return it }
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
        val srcIds = tokenizer.encodeWrapped(text, cfg.bosId, cfg.eosId, ByakaranTokenizer.DEFAULT_MAX_INPUT_TOKENS)
        val res = correctWrappedIds(srcIds, opts)

        val decoded: String
        val dstTokenSpans: List<Pair<Int, Int>>
        if (res.earlyExit) {
            decoded = text
            dstTokenSpans = emptyList()
        } else {
            val pair = tokenizer.decodeWithSpans(res.outIds, skipSpecial = true)
            decoded = pair.first
            dstTokenSpans = pair.second
        }

        val verified: String
        val diffReport: WordDiffReport?
        if (opts.verifyWordDiffs) {
            if (res.earlyExit || decoded == text) {
                diffReport = WordDiffReport.unchanged(decoded)
                verified = decoded
            } else {
                val contentSrcIds = stripSpecialIds(srcIds)
                val srcTokenSpans = tokenizer.tokenByteSpansInText(text, contentSrcIds)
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
                val rep = ByakaranDiffVerify.verifyWordDiffs(text, decoded, diffOpts, signals)
                verified = rep.verifiedText
                diffReport = rep
            }
        } else {
            verified = decoded
            diffReport = null
        }

        val finalText = if (opts.applyGuard) ByakaranGuard.byakaranGuard(verified) else verified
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
            tokErrHead.matvec(encOut, t * d, single, 0)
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

        val hidden = FloatArray(sentErr0.rows)
        sentErr0.matvec(concat, 0, hidden, 0)
        for (j in hidden.indices) hidden[j] = Byk4Ops.silu(hidden[j])
        val sentLogit = FloatArray(1)
        sentErr2.matvec(hidden, 0, sentLogit, 0)
        return DetectResult(Byk4Ops.sigmoid(sentLogit[0]), maxTokProb, tokErrProbs)
    }

    private class DecodeResult(
        val outIds: IntArray,
        val stepPCopy: FloatArray,
        val stepTop1Margin: FloatArray,
    )

    private fun decodeGreedy(srcIds: IntArray, encOut: FloatArray, maxNewTokens: Int): DecodeResult {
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
        val ff = cfg.ff
        val vocabSize = cfg.vocabSize

        val copyKProj = FloatArray(ts * d)
        for (s in 0 until ts) copyK.matvec(encOut, s * d, copyKProj, s * d)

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

            copyQ.matvec(yNorm, 0, cq, 0)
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
            copyGate.matvec(gateIn, 0, gateOut, 0)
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

        /** Built-in calibrated gate presets for Byakaran v0.1. */
        val DEFAULT_V0_1_GATE_PRESETS: Map<String, GatePolicy> = linkedMapOf(
            "balanced" to GatePolicy(GateMode.SENT_ONLY, sentThreshold = 0.35f),
            "high_prec_90" to GatePolicy(GateMode.SENT_ONLY, sentThreshold = 0.8f),
            "strict_95" to GatePolicy(GateMode.WEIGHTED, sentThreshold = 0.96f, maxTokThreshold = 0.96f, weight = 0.5f),
            "ultra_safe_97" to GatePolicy(GateMode.SENT_ONLY, sentThreshold = 0.98f),
            "max_safe_98" to GatePolicy(GateMode.WEIGHTED, sentThreshold = 0.99f, maxTokThreshold = 0.99f, weight = 0.5f),
        )

        fun fromBytes(bytes: ByteArray): ByakaranModel {
            val file = Byk4File.fromBytes(bytes)
            val cfg = file.header.config
            val d = cfg.d
            val kvDim = cfg.kvDim
            val ff = cfg.ff

            val tokEmb = loadQuantWeight(file, "tok_emb.weight", cfg.vocabSize, d, file.header.embQuant.dtype)
            val encLayers = Array(cfg.nEnc) { i ->
                val p = "enc_layers.$i"
                EncLayer(
                    n1 = loadFp16Vec(file, "$p.n1.weight", d),
                    qProj = loadQuantWeight(file, "$p.attn.q_proj.weight", d, d, Byk4DType.Q4_B128),
                    kProj = loadQuantWeight(file, "$p.attn.k_proj.weight", kvDim, d, Byk4DType.Q4_B128),
                    vProj = loadQuantWeight(file, "$p.attn.v_proj.weight", kvDim, d, Byk4DType.Q4_B128),
                    oProj = loadQuantWeight(file, "$p.attn.o_proj.weight", d, d, Byk4DType.Q4_B128),
                    n2 = loadFp16Vec(file, "$p.n2.weight", d),
                    w12 = loadQuantWeight(file, "$p.ffn.w12.weight", 2 * ff, d, Byk4DType.Q4_B128),
                    w3 = loadQuantWeight(file, "$p.ffn.w3.weight", d, ff, Byk4DType.Q4_B128),
                )
            }
            val encNorm = loadFp16Vec(file, "enc_norm.weight", d)
            val tokErrHead = loadFp16Linear(file, "tok_err_head.weight", "tok_err_head.bias", 1, d)
            val sentErr0 = loadFp16Linear(file, "sent_err_head.0.weight", "sent_err_head.0.bias", null, 3 * d)
            val sentErr2 = loadFp16Linear(file, "sent_err_head.2.weight", "sent_err_head.2.bias", 1, sentErr0.rows)

            val decLayers = Array(cfg.nDec) { i ->
                val p = "dec_layers.$i"
                DecLayer(
                    n1 = loadFp16Vec(file, "$p.n1.weight", d),
                    selfQ = loadQuantWeight(file, "$p.self_attn.q_proj.weight", d, d, Byk4DType.Q4_B128),
                    selfK = loadQuantWeight(file, "$p.self_attn.k_proj.weight", kvDim, d, Byk4DType.Q4_B128),
                    selfV = loadQuantWeight(file, "$p.self_attn.v_proj.weight", kvDim, d, Byk4DType.Q4_B128),
                    selfO = loadQuantWeight(file, "$p.self_attn.o_proj.weight", d, d, Byk4DType.Q4_B128),
                    n2 = loadFp16Vec(file, "$p.n2.weight", d),
                    crossQ = loadQuantWeight(file, "$p.cross_attn.q_proj.weight", d, d, Byk4DType.Q4_B128),
                    crossK = loadQuantWeight(file, "$p.cross_attn.k_proj.weight", kvDim, d, Byk4DType.Q4_B128),
                    crossV = loadQuantWeight(file, "$p.cross_attn.v_proj.weight", kvDim, d, Byk4DType.Q4_B128),
                    crossO = loadQuantWeight(file, "$p.cross_attn.o_proj.weight", d, d, Byk4DType.Q4_B128),
                    n3 = loadFp16Vec(file, "$p.n3.weight", d),
                    w12 = loadQuantWeight(file, "$p.ffn.w12.weight", 2 * ff, d, Byk4DType.Q4_B128),
                    w3 = loadQuantWeight(file, "$p.ffn.w3.weight", d, ff, Byk4DType.Q4_B128),
                )
            }
            val decNorm = loadFp16Vec(file, "dec_norm.weight", d)
            val copyQ = loadFp16Linear(file, "copy_q.weight", null, d, d)
            val copyK = loadFp16Linear(file, "copy_k.weight", null, d, d)
            val copyGate = loadFp16Linear(file, "copy_gate.weight", "copy_gate.bias", 1, 2 * d)
            val invFreq = Byk4Ops.ropeInvFreq(cfg.headDim)

            return ByakaranModel(
                file = file,
                tokEmb = tokEmb,
                encLayers = encLayers,
                encNorm = encNorm,
                tokErrHead = tokErrHead,
                sentErr0 = sentErr0,
                sentErr2 = sentErr2,
                decLayers = decLayers,
                decNorm = decNorm,
                copyQ = copyQ,
                copyK = copyK,
                copyGate = copyGate,
                invFreq = invFreq,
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

        private fun loadFp16Vec(file: Byk4File, name: String, expectedLen: Int): FloatArray {
            val meta = file.requireTensorMeta(name)
            if (meta.dtype != Byk4DType.FP16) {
                throw Byk4Exception("Tensor '$name' dtype mismatch: expected FP16, got ${meta.dtype}")
            }
            val total = meta.shape.fold(1) { acc, v -> acc * v }
            if (total != expectedLen) {
                throw Byk4Exception("Tensor '$name' shape mismatch: expected $expectedLen elems, got ${meta.shape.contentToString()}")
            }
            if (meta.nbytes < expectedLen * 2) {
                throw Byk4Exception("FP16 tensor '$name' too short: ${meta.nbytes} < ${expectedLen * 2}")
            }
            return Byk4Quant.dequantFp16(file.data, file.tensorBaseOffset(meta), expectedLen)
        }

        private fun loadFp16Linear(
            file: Byk4File,
            wName: String,
            bName: String?,
            expectedRows: Int?,
            expectedCols: Int,
        ): Fp16Linear {
            val meta = file.requireTensorMeta(wName)
            if (meta.dtype != Byk4DType.FP16) {
                throw Byk4Exception("Tensor '$wName' dtype mismatch: expected FP16, got ${meta.dtype}")
            }
            if (meta.shape.size != 2 || meta.shape[1] != expectedCols) {
                throw Byk4Exception("Tensor '$wName' shape mismatch: expected [*, $expectedCols], got ${meta.shape.contentToString()}")
            }
            val rows = meta.shape[0]
            if (expectedRows != null && rows != expectedRows) {
                throw Byk4Exception("Tensor '$wName' rows mismatch: expected $expectedRows, got $rows")
            }
            val nElems = rows * expectedCols
            if (meta.nbytes < nElems * 2) {
                throw Byk4Exception("FP16 linear '$wName' too short: ${meta.nbytes} < ${nElems * 2}")
            }
            val weight = Byk4Quant.dequantFp16(file.data, file.tensorBaseOffset(meta), nElems)
            val bias = bName?.let { loadFp16Vec(file, it, rows) }
            return Fp16Linear(weight, bias, rows, expectedCols)
        }
    }
}
