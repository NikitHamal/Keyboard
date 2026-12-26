package np.com.nepalikeyboard.asr

import android.content.Context
import android.os.Build
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import np.com.nepalikeyboard.util.KeyboardLog
import java.io.File
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.math.max
import kotlin.math.min

@Serializable
data class AsrModelMeta(
    val version: String = "swara-1.1-gguf",
    @SerialName("d_model") val dModel: Int = 288,
    @SerialName("n_layers") val nLayers: Int = 14,
    @SerialName("n_heads") val nHeads: Int = 4,
    @SerialName("conv_kernel") val convKernel: Int = 31,
    @SerialName("n_mels") val nMels: Int = 80,
    @SerialName("chunk_frames") val chunkFrames: Int = 8,
    @SerialName("left_chunks") val leftChunks: Int = 32,
    @SerialName("max_cache_len") val maxCacheLen: Int = 256,
    @SerialName("stream_gguf") val streamGguf: String = ShrotaAsrEngine.MODEL_FILE,
    @SerialName("aed_gguf") val aedGguf: String = ShrotaAsrEngine.AED_FILE,
    @SerialName("aed_size_mb") val aedSizeMb: Double = 4.8,
    @SerialName("aed_lambda") val aedLambda: Float = 0.35f,
    @SerialName("aed_nbest") val aedNbest: Int = 8,
    @SerialName("aed_max_len") val aedMaxLen: Int = 512,
) {
    val dHead: Int get() = dModel / nHeads
    val convCacheLen: Int get() = convKernel - 1
    val subSamples: Int get() = 4 * LogMelExtractor.HOP_LENGTH // 640
    val chunkSamples: Int get() = chunkFrames * subSamples // 5120 (320 ms at 16 kHz)
}

/**
 * On-device AED rescorer contract for scoring N-best CTC beam hypotheses at utterance end.
 */
interface AedHypothesisScorer : AutoCloseable {
    /**
     * Returns an AED log-probability score for each hypothesis in [hypotheses], or null
     * if rescoring cannot run (e.g. model unavailable or incompatible inputs).
     */
    fun scoreHypotheses(
        hypotheses: List<CtcHypothesis>,
        encoderFrames: FloatArray?,
        encoderFrameCount: Int,
        encoderDim: Int,
        melFrames: FloatArray?,
        melFrameCount: Int,
        melDim: Int,
    ): FloatArray?
}

/**
 * Small bounded log-score booster using the user's on-device personal and learned vocabulary
 * to help break ties for Nepali-accented proper nouns and mixed Nepali-English terms
 * (e.g. `shrawan`, `worldlink`).
 */
class LocalVocabularyBooster(
    private val isPersonalWord: (String) -> Boolean,
    private val isKeptLatinWord: (String) -> Boolean = { false },
    private val learnedHitCount: (String) -> Int = { 0 },
) {
    fun score(text: String): Float {
        if (text.isBlank()) return 0f
        var boost = 0f
        var i = 0
        val n = text.length
        while (i < n) {
            while (i < n && text[i].isWhitespace()) i++
            if (i >= n) break
            val start = i
            while (i < n && !text[i].isWhitespace()) i++
            val word = text.substring(start, i)
            if (word.length < 2) continue
            val lower = word.lowercase()
            boost += when {
                isPersonalWord(word) || (lower != word && isPersonalWord(lower)) -> PERSONAL_WORD_BOOST
                isKeptLatinWord(word) || (lower != word && isKeptLatinWord(lower)) -> KEPT_LATIN_BOOST
                else -> {
                    val hits = max(learnedHitCount(word), if (lower != word) learnedHitCount(lower) else 0)
                    if (hits > 0) {
                        min(MAX_LEARNED_WORD_BOOST, LEARNED_WORD_SCALE * kotlin.math.ln(1.0 + hits).toFloat())
                    } else {
                        0f
                    }
                }
            }
            if (boost >= MAX_HYPOTHESIS_BOOST) return MAX_HYPOTHESIS_BOOST
        }
        return min(MAX_HYPOTHESIS_BOOST, boost)
    }

    companion object {
        const val PERSONAL_WORD_BOOST = 0.75f
        const val KEPT_LATIN_BOOST = 0.60f
        const val LEARNED_WORD_SCALE = 0.15f
        const val MAX_LEARNED_WORD_BOOST = 0.45f
        const val MAX_HYPOTHESIS_BOOST = 2.5f

        val NONE = LocalVocabularyBooster(isPersonalWord = { false })
    }
}

/**
 * Combines CTC prefix beam scores with optional AED rescorer log-probabilities (weight [aedLambda]),
 * optional post-ASR English-keep restoration boost ([englishKeep]), and a small local dictionary
 * boost for user vocabulary, returning the highest-scoring hypothesis.
 *
 * When [englishKeep] is provided, the returned [CtcHypothesis.text] contains the restored
 * mixed Nepali-English text while [CtcHypothesis.rawText] preserves the pre-restoration
 * Devanagari text.
 */
fun rescoreHypotheses(
    hypotheses: List<CtcHypothesis>,
    aedScores: FloatArray?,
    aedLambda: Float = 0.35f,
    userVocabularyBoost: (String) -> Float = { 0f },
    englishKeep: AsrEnglishKeepPostprocessor? = null,
): CtcHypothesis? {
    if (hypotheses.isEmpty()) return null
    val lambda = aedLambda.coerceIn(0f, 1f)
    val useAed = aedScores != null && aedScores.size == hypotheses.size && aedScores.all { it.isFinite() }

    var best = hypotheses[0]
    var bestScore = Float.NEGATIVE_INFINITY
    for (i in hypotheses.indices) {
        val h = hypotheses[i]
        val baseScore = if (useAed) {
            (1f - lambda) * h.ctcScore + lambda * aedScores!![i]
        } else {
            h.ctcScore
        }
        val keepResult = englishKeep?.apply(h.text)
        val candidateText = keepResult?.text ?: h.text
        val keepBoost = if (keepResult != null) englishKeep.scoreBoost(keepResult) else 0f
        val vocabBoost = max(
            userVocabularyBoost(h.text),
            if (candidateText != h.text) userVocabularyBoost(candidateText) else Float.NEGATIVE_INFINITY,
        )
        val total = baseScore + keepBoost + vocabBoost
        if (total > bestScore) {
            bestScore = total
            best = if (keepResult != null && keepResult.hasReplacements) {
                h.copy(rawText = h.text, text = keepResult.text)
            } else {
                h
            }
        }
    }
    return best
}

/**
 * On-device custom C++17/NEON GGUF v3 AED rescorer backed by `aed.q8_0.gguf`.
 */
internal class GgufAedRescorer(
    handle: Long,
    private val bosId: Int,
    private val padId: Int,
    private val maxLen: Int,
) : AedHypothesisScorer {
    @Volatile
    private var aedHandle: Long = handle

    override fun scoreHypotheses(
        hypotheses: List<CtcHypothesis>,
        encoderFrames: FloatArray?,
        encoderFrameCount: Int,
        encoderDim: Int,
        melFrames: FloatArray?,
        melFrameCount: Int,
        melDim: Int,
    ): FloatArray? {
        val h = aedHandle
        if (h == 0L || hypotheses.isEmpty()) return null
        if (encoderFrames == null || encoderFrameCount <= 0 || encoderDim <= 0) return null

        val batchSize = hypotheses.size
        val maxContentLen = (maxLen - 1).coerceAtLeast(1)
        val maxTokLen = hypotheses.maxOf { min(it.tokenIds.size, maxContentLen) }
        val seqLen = (1 + maxTokLen).coerceAtLeast(1)

        // Each row is [bosId, tok_0, ..., tok_{len-1}, padId, ...] with mask 1f on valid positions.
        val ysIn = IntArray(batchSize * seqLen) { padId }
        val ysMask = FloatArray(batchSize * seqLen)
        for (b in 0 until batchSize) {
            val rowOff = b * seqLen
            ysIn[rowOff] = bosId
            ysMask[rowOff] = 1f
            val toks = hypotheses[b].tokenIds
            val len = min(toks.size, maxContentLen)
            for (j in 0 until len) {
                ysIn[rowOff + 1 + j] = toks[j]
                ysMask[rowOff + 1 + j] = 1f
            }
        }

        val outScores = FloatArray(batchSize)
        val tEnc = min(encoderFrameCount, maxLen)
        val rc = ShrotaGgufNative.nativeAedScore(
            handle = h,
            encHidden = encoderFrames,
            tEnc = tEnc,
            ysIn = ysIn,
            ysMask = ysMask,
            n = batchSize,
            s = seqLen,
            outScores = outScores,
        )
        return if (rc == 0) outScores else null
    }

    @Synchronized
    override fun close() {
        val h = aedHandle
        if (h != 0L) {
            aedHandle = 0L
            runCatching { ShrotaGgufNative.nativeFreeAed(h) }
        }
    }
}

@Serializable
private data class CmvnJson(
    val mean: List<Float>,
    val std: List<Float>,
)

data class StreamChunkResult(
    val text: String,
    val emittedNewTokens: Boolean,
    val computeMs: Double,
    val totalAudioMs: Long,
    val originalDevanagariText: String = text,
    val englishKeepCount: Int = 0,
    val englishKeepApplied: Boolean = false,
)

/**
 * On-device custom C++17/NEON GGUF v3 streaming engine for Shrota Swara (`model.q8_0.gguf`).
 *
 * Loads Q8_0 GGUF weights from `filesDir/asr/<version>/` (downloaded on demand from
 * HuggingFace via [AsrModelStore]) into 32-byte aligned buffers so 32-bit `armeabi-v7a`
 * Android Go devices never hit unaligned `SIGBUS` crashes.
 */
class ShrotaAsrEngine private constructor(
    conformerHandle: Long,
    private val dModel: Int,
    private val vocabSize: Int,
    private val nMels: Int,
    private val aedRescorer: AedHypothesisScorer?,
    private val userVocabularyBoost: (String) -> Float,
    private val englishKeepPostprocessorProvider: () -> AsrEnglishKeepPostprocessor,
    val meta: AsrModelMeta,
    private val cmvn: CmvnStats,
    private val tokenizer: AsrTokenizerConfig,
    private val boundaryRules: CompiledBoundaryRules,
) : AutoCloseable {

    private val sessionLock = ReentrantReadWriteLock()

    @Volatile
    private var conformerHandle: Long = conformerHandle

    @Volatile
    private var closed = false

    /** True when the optional on-device AED rescorer (`aed.q8_0.gguf`) is loaded. */
    val hasAedRescorer: Boolean get() = aedRescorer != null && !closed

    fun openStreamingSession(
        enableWhisperAgc: Boolean = true,
        isEnglishKeepEnabled: () -> Boolean = { true },
    ): StreamingSession {
        sessionLock.read {
            check(!closed && conformerHandle != 0L) { "ShrotaAsrEngine has been closed" }
            return StreamingSession(
                conformerHandleProvider = { conformerHandle },
                dModel = dModel,
                vocabSize = vocabSize,
                nMels = nMels,
                aedRescorer = aedRescorer,
                userVocabularyBoost = userVocabularyBoost,
                englishKeepPostprocessorProvider = englishKeepPostprocessorProvider,
                isEnglishKeepEnabled = isEnglishKeepEnabled,
                sessionLock = sessionLock,
                isEngineClosed = { closed || conformerHandle == 0L },
                meta = meta,
                cmvn = cmvn,
                tokenizer = tokenizer,
                boundaryRules = boundaryRules,
                enableWhisperAgc = enableWhisperAgc,
            )
        }
    }

    override fun close() {
        sessionLock.write {
            if (closed) return
            closed = true
            runCatching { aedRescorer?.close() }
            val h = conformerHandle
            conformerHandle = 0L
            if (h != 0L) {
                runCatching { ShrotaGgufNative.nativeFreeConformer(h) }
            }
        }
    }

    /**
     * Stateful 320 ms chunk streaming Conformer-CTC session.
     * Must be used from a single inference thread/dispatcher at a time.
     */
    class StreamingSession internal constructor(
        private val conformerHandleProvider: () -> Long,
        private val dModel: Int,
        private val vocabSize: Int,
        private val nMels: Int,
        private val aedRescorer: AedHypothesisScorer?,
        private val userVocabularyBoost: (String) -> Float,
        private val englishKeepPostprocessorProvider: () -> AsrEnglishKeepPostprocessor,
        private val isEnglishKeepEnabled: () -> Boolean,
        private val sessionLock: ReentrantReadWriteLock,
        private val isEngineClosed: () -> Boolean,
        private val meta: AsrModelMeta,
        cmvn: CmvnStats,
        tokenizer: AsrTokenizerConfig,
        boundaryRules: CompiledBoundaryRules,
        enableWhisperAgc: Boolean,
        private val conformerStreamStep: ((feats: FloatArray, tMel: Int, outLogp: FloatArray, outHidden: FloatArray?) -> Int)? = null,
    ) : AutoCloseable {

        private val agc = StreamingWhisperAGC(enabled = enableWhisperAgc)
        private val mel = StreamingLogMel(cmvn)
        private val decoder = StreamingCtcDecoder(
            pieces = tokenizer.pieces,
            blankId = tokenizer.blank,
            boundaryRules = boundaryRules,
        )

        private val chunkSamples = meta.chunkSamples // 5120
        private val subSamples = meta.subSamples // 640

        // Reusable PCM ring/staging buffer sized to hold a chunk plus incoming read slices.
        private var pcmPending = FloatArray(chunkSamples * 2)
        private var pcmPendingLen = 0
        private val chunkScratch = FloatArray(chunkSamples)

        // Reusable output scratch buffers for nativeConformerStreamStep (zero steady-state alloc).
        private var logpScratch = FloatArray(meta.chunkFrames * vocabSize)
        private var hiddenScratch: FloatArray? =
            if (aedRescorer != null) FloatArray(meta.chunkFrames * dModel) else null

        // Optional encoder hidden-state accumulation for AED rescoring at utterance end.
        private var encBuffer: FloatArray? = null
        private var encFrames = 0
        private var totalAudioSamples: Long = 0L
        private var closed: Boolean = false

        // Memoized live-partial English-keep postprocessing result keyed by
        // (raw partial text, isEnglishKeepEnabled, postprocessor instance reference).
        private var cachedPartialRawText: String? = null
        private var cachedPartialKeepEnabled: Boolean = false
        private var cachedPartialPostprocessor: AsrEnglishKeepPostprocessor? = null
        private var cachedPartialKeepResult: EnglishKeepResult? = null

        init {
            resetNativeStreamState()
        }

        private fun resetNativeStreamState() {
            if (conformerStreamStep != null) return
            sessionLock.read {
                if (!isEngineClosed()) {
                    val h = conformerHandleProvider()
                    if (h != 0L) {
                        ShrotaGgufNative.nativeConformerStreamReset(h)
                    }
                }
            }
        }

        private fun clearAedBuffers() {
            encBuffer = null
            encFrames = 0
        }

        private fun clearPartialKeepCache() {
            cachedPartialRawText = null
            cachedPartialKeepEnabled = false
            cachedPartialPostprocessor = null
            cachedPartialKeepResult = null
        }

        fun reset() {
            check(!closed) { "StreamingSession is closed" }
            agc.reset()
            mel.reset()
            decoder.reset()
            clearAedBuffers()
            clearPartialKeepCache()
            pcmPendingLen = 0
            totalAudioSamples = 0L
            resetNativeStreamState()
        }

        /**
         * Appends 16 kHz mono float PCM in [-1, 1], running zero or more 320 ms
         * Conformer-CTC chunks as soon as 5120 samples accumulate.
         * Live partial text uses fast greedy CTC decoding without waiting for AED rescoring.
         */
        fun feedPcm(pcm: FloatArray, length: Int = pcm.size, offset: Int = 0): StreamChunkResult {
            check(!closed) { "StreamingSession is closed" }
            if (length <= 0) {
                return StreamChunkResult(decoder.currentText(), false, 0.0, totalAudioSamples * 1000L / LogMelExtractor.SAMPLE_RATE)
            }

            if (pcmPendingLen + length > pcmPending.size) {
                pcmPending = pcmPending.copyOf(max(pcmPending.size * 2, pcmPendingLen + length))
            }
            pcm.copyInto(pcmPending, destinationOffset = pcmPendingLen, startIndex = offset, endIndex = offset + length)
            pcmPendingLen += length
            totalAudioSamples += length

            var anyEmitted = false
            var totalComputeMs = 0.0
            while (pcmPendingLen >= chunkSamples) {
                pcmPending.copyInto(chunkScratch, destinationOffset = 0, startIndex = 0, endIndex = chunkSamples)
                val remaining = pcmPendingLen - chunkSamples
                if (remaining > 0) {
                    pcmPending.copyInto(pcmPending, destinationOffset = 0, startIndex = chunkSamples, endIndex = pcmPendingLen)
                }
                pcmPendingLen = remaining

                val (emitted, ms) = runChunk(chunkScratch, chunkSamples)
                if (emitted) anyEmitted = true
                totalComputeMs += ms
            }

            val rawPartial = decoder.currentText()
            val keepEnabled = isEnglishKeepEnabled()
            val partialKeep = if (keepEnabled && rawPartial.isNotEmpty()) {
                val postprocessor = englishKeepPostprocessorProvider()
                val cached = cachedPartialKeepResult
                if (
                    cached != null &&
                    cachedPartialKeepEnabled &&
                    cachedPartialRawText == rawPartial &&
                    cachedPartialPostprocessor === postprocessor
                ) {
                    cached
                } else {
                    postprocessor.apply(rawPartial).also { result ->
                        cachedPartialRawText = rawPartial
                        cachedPartialKeepEnabled = true
                        cachedPartialPostprocessor = postprocessor
                        cachedPartialKeepResult = result
                    }
                }
            } else {
                if (cachedPartialKeepEnabled != keepEnabled || cachedPartialRawText != rawPartial) {
                    cachedPartialRawText = rawPartial
                    cachedPartialKeepEnabled = keepEnabled
                    cachedPartialPostprocessor = null
                    cachedPartialKeepResult = null
                }
                null
            }
            return StreamChunkResult(
                text = partialKeep?.text ?: rawPartial,
                emittedNewTokens = anyEmitted,
                computeMs = totalComputeMs,
                totalAudioMs = totalAudioSamples * 1000L / LogMelExtractor.SAMPLE_RATE,
                originalDevanagariText = rawPartial,
                englishKeepCount = partialKeep?.replacementCount ?: 0,
                englishKeepApplied = partialKeep != null,
            )
        }

        /**
         * Flushes residual PCM, runs top-N CTC prefix beam search + optional AED rescoring +
         * spoken punctuation mapping, and resets session state so continuous multi-sentence
         * dictation can immediately proceed without reopening the session.
         */
        fun finalizeUtterance(): StreamChunkResult {
            if (closed) {
                return StreamChunkResult("", false, 0.0, totalAudioSamples * 1000L / LogMelExtractor.SAMPLE_RATE)
            }
            val result = finalizeCurrentBuffer()
            reset()
            return result
        }

        /**
         * Zero-pads any residual PCM to the next 640-sample subsampling boundary,
         * runs the final encoder chunk, runs top-N CTC beam search + optional AED rescoring +
         * spoken punctuation mapping, and closes this streaming session.
         */
        fun finish(): StreamChunkResult {
            if (closed) {
                return StreamChunkResult(SpokenPunctuationMapper.apply(decoder.currentText()), false, 0.0, totalAudioSamples * 1000L / LogMelExtractor.SAMPLE_RATE)
            }
            val finalResult = finalizeCurrentBuffer()
            close()
            return finalResult
        }

        private fun finalizeCurrentBuffer(): StreamChunkResult {
            var emitted = false
            var computeMs = 0.0
            if (pcmPendingLen > 0) {
                val paddedLen = ((pcmPendingLen + subSamples - 1) / subSamples) * subSamples
                val tailBuf = FloatArray(paddedLen)
                pcmPending.copyInto(tailBuf, destinationOffset = 0, startIndex = 0, endIndex = pcmPendingLen)
                pcmPendingLen = 0
                runCatching {
                    runChunk(tailBuf, paddedLen)
                }.onSuccess { (e, ms) ->
                    emitted = e
                    computeMs = ms
                }.onFailure { error ->
                    KeyboardLog.w("Shrota Swara tail-chunk flush failed; keeping live transcript: ${error.message}")
                }
            }

            val tRescore0 = System.nanoTime()
            val rescored = runCatching {
                decodeAndRescoreUtterance()
            }.getOrElse { error ->
                KeyboardLog.w("Shrota Swara final rescore failed; falling back to greedy transcript: ${error.message}")
                val deva = SpokenPunctuationMapper.apply(decoder.currentText())
                val keep = if (isEnglishKeepEnabled() && deva.isNotEmpty()) {
                    englishKeepPostprocessorProvider().apply(deva)
                } else {
                    null
                }
                RescoredUtterance(
                    text = keep?.text ?: deva,
                    originalDevanagariText = deva,
                    englishKeepCount = keep?.replacementCount ?: 0,
                    englishKeepApplied = keep != null,
                )
            }
            computeMs += (System.nanoTime() - tRescore0) / 1_000_000.0

            return StreamChunkResult(
                text = rescored.text,
                emittedNewTokens = emitted,
                computeMs = computeMs,
                totalAudioMs = totalAudioSamples * 1000L / LogMelExtractor.SAMPLE_RATE,
                originalDevanagariText = rescored.originalDevanagariText,
                englishKeepCount = rescored.englishKeepCount,
                englishKeepApplied = rescored.englishKeepApplied,
            )
        }

        private data class RescoredUtterance(
            val text: String,
            val originalDevanagariText: String,
            val englishKeepCount: Int,
            val englishKeepApplied: Boolean,
        )

        private fun decodeAndRescoreUtterance(): RescoredUtterance {
            val activeKeep = if (isEnglishKeepEnabled()) englishKeepPostprocessorProvider() else null
            val nbest = meta.aedNbest.coerceAtLeast(1)
            val hypotheses = decoder.beamSearch(nbest = nbest)
            if (hypotheses.isEmpty()) {
                val deva = SpokenPunctuationMapper.apply(decoder.currentText())
                val keep = activeKeep?.apply(deva)
                return RescoredUtterance(
                    text = keep?.text ?: deva,
                    originalDevanagariText = deva,
                    englishKeepCount = keep?.replacementCount ?: 0,
                    englishKeepApplied = keep != null,
                )
            }

            val aedScores = if (aedRescorer != null && !isEngineClosed()) {
                sessionLock.read {
                    if (isEngineClosed()) {
                        null
                    } else {
                        aedRescorer.scoreHypotheses(
                            hypotheses = hypotheses,
                            encoderFrames = encBuffer,
                            encoderFrameCount = encFrames,
                            encoderDim = dModel,
                            melFrames = null,
                            melFrameCount = 0,
                            melDim = nMels,
                        )
                    }
                }
            } else {
                null
            }

            val best = rescoreHypotheses(
                hypotheses = hypotheses,
                aedScores = aedScores,
                aedLambda = meta.aedLambda,
                userVocabularyBoost = userVocabularyBoost,
                englishKeep = activeKeep,
            )
            val chosenDevanagari = SpokenPunctuationMapper.apply(
                best?.rawText?.takeIf { activeKeep != null && best.text != best.rawText }
                    ?: best?.text
                    ?: decoder.currentText(),
            )
            val finalKeep = activeKeep?.apply(chosenDevanagari)
            return RescoredUtterance(
                text = finalKeep?.text ?: chosenDevanagari,
                originalDevanagariText = chosenDevanagari,
                englishKeepCount = finalKeep?.replacementCount ?: 0,
                englishKeepApplied = finalKeep != null,
            )
        }

        private fun runChunk(pcm: FloatArray, length: Int): Pair<Boolean, Double> {
            agc.processInPlace(pcm, length, 0)
            val melChunk = mel.process(pcm, length, 0)
            val usableFrames = melChunk.frames - (melChunk.frames % 4)
            if (usableFrames < 4) return false to 0.0

            val expectedOutFrames = usableFrames / 4
            val neededLogp = expectedOutFrames * vocabSize
            if (logpScratch.size < neededLogp) {
                logpScratch = FloatArray(neededLogp)
            }
            val wantHidden = aedRescorer != null
            var hiddenOut = hiddenScratch
            if (wantHidden) {
                val neededHidden = expectedOutFrames * dModel
                if (hiddenOut == null || hiddenOut.size < neededHidden) {
                    hiddenOut = FloatArray(neededHidden)
                    hiddenScratch = hiddenOut
                }
            }

            val t0 = System.nanoTime()
            var emitted = false
            sessionLock.read {
                check(!isEngineClosed()) { "ShrotaAsrEngine has been closed" }
                val stepOverride = conformerStreamStep
                val outFrames = if (stepOverride != null) {
                    stepOverride(
                        melChunk.data,
                        usableFrames,
                        logpScratch,
                        if (wantHidden) hiddenOut else null,
                    )
                } else {
                    val h = conformerHandleProvider()
                    check(h != 0L) { "ShrotaAsrEngine handle is closed" }
                    ShrotaGgufNative.nativeConformerStreamStep(
                        handle = h,
                        feats = melChunk.data,
                        tMel = usableFrames,
                        outLogp = logpScratch,
                        outHidden = if (wantHidden) hiddenOut else null,
                    )
                }
                if (outFrames > 0) {
                    emitted = decoder.decodeLogProbs(logpScratch, outFrames)
                    if (wantHidden && hiddenOut != null) {
                        appendEncoderFrames(hiddenOut, outFrames, dModel)
                    }
                }
            }
            val computeMs = (System.nanoTime() - t0) / 1_000_000.0
            return emitted to computeMs
        }

        private fun appendEncoderFrames(data: FloatArray, frames: Int, dim: Int) {
            if (frames <= 0 || dim <= 0) return
            val maxFrames = meta.aedMaxLen.coerceAtLeast(1)
            val remaining = maxFrames - encFrames
            if (remaining <= 0) return
            val copyFrames = min(frames, remaining)
            val neededFloats = (encFrames + copyFrames) * dim
            var buf = encBuffer
            if (buf == null || buf.size < neededFloats) {
                val newCap = max(neededFloats, (buf?.size ?: (64 * dim)) * 2)
                buf = if (buf == null) FloatArray(newCap) else buf.copyOf(newCap)
                encBuffer = buf
            }
            data.copyInto(buf, destinationOffset = encFrames * dim, startIndex = 0, endIndex = copyFrames * dim)
            encFrames += copyFrames
        }

        override fun close() {
            if (closed) return
            closed = true
            clearAedBuffers()
            clearPartialKeepCache()
        }
    }

    companion object {
        const val ASSET_DIR = "asr"
        const val MODEL_FILE = "model.q8_0.gguf"
        const val AED_FILE = "aed.q8_0.gguf"
        const val TOKENIZER_FILE = "tokenizer.json"
        const val CMVN_FILE = "cmvn.json"
        const val META_FILE = "meta.json"
        const val BOUNDARY_RULES_FILE = "boundary-rules.v1.json"

        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Fast check whether the Shrota Swara metadata + weights are ready (downloaded or bundled).
         */
        fun isBundledInAssets(context: Context): Boolean =
            AsrModelStore.hasMetadataAssets(context) && AsrModelStore.isModelReady(context)

        /**
         * Loads Shrota Swara using metadata from Android assets and weights from
         * `filesDir/asr/<version>/model.q8_0.gguf` (downloaded on demand via [AsrModelStore]).
         * Also loads the optional AED rescorer (`aed.q8_0.gguf`) if cached locally.
         */
        fun loadFromAssets(
            context: Context,
            userVocabularyBoost: (String) -> Float = { 0f },
            englishKeepPostprocessor: AsrEnglishKeepPostprocessor = AsrEnglishKeepPostprocessor.DEFAULT,
            englishKeepPostprocessorProvider: () -> AsrEnglishKeepPostprocessor = { englishKeepPostprocessor },
        ): ShrotaAsrEngine {
            val assets = context.assets
            val metaText = assets.open("$ASSET_DIR/$META_FILE").bufferedReader().use { it.readText() }
            val meta = json.decodeFromString(AsrModelMeta.serializer(), metaText)
            val cmvnText = assets.open("$ASSET_DIR/$CMVN_FILE").bufferedReader().use { it.readText() }
            val cmvnRaw = json.decodeFromString(CmvnJson.serializer(), cmvnText)
            val cmvn = CmvnStats.fromMeanAndStd(cmvnRaw.mean.toFloatArray(), cmvnRaw.std.toFloatArray())
            val tokText = assets.open("$ASSET_DIR/$TOKENIZER_FILE").bufferedReader().use { it.readText() }
            val tokenizer = json.decodeFromString(AsrTokenizerConfig.serializer(), tokText)
            val boundaryRules = runCatching {
                val raw = assets.open("$ASSET_DIR/$BOUNDARY_RULES_FILE").bufferedReader().use { it.readText() }
                CompiledBoundaryRules.parseJson(raw)
            }.getOrDefault(CompiledBoundaryRules.EMPTY)

            val modelFile = ensureExtractedModel(context, meta.version)
            val aedFile = resolveOptionalAedFile(context, meta)
            return createEngine(
                modelFile = modelFile,
                aedModelFile = aedFile,
                userVocabularyBoost = userVocabularyBoost,
                englishKeepPostprocessorProvider = englishKeepPostprocessorProvider,
                meta = meta,
                cmvn = cmvn,
                tokenizer = tokenizer,
                boundaryRules = boundaryRules,
            )
        }

        /**
         * Loads Shrota Swara directly from a filesystem directory (used by JVM/native tests).
         */
        fun loadFromDirectory(
            dir: File,
            modelFile: File = File(dir, MODEL_FILE),
            aedModelFile: File? = File(dir, AED_FILE).takeIf { it.isFile && it.length() > 0L },
            userVocabularyBoost: (String) -> Float = { 0f },
            englishKeepPostprocessor: AsrEnglishKeepPostprocessor = AsrEnglishKeepPostprocessor.DEFAULT,
            englishKeepPostprocessorProvider: () -> AsrEnglishKeepPostprocessor = { englishKeepPostprocessor },
        ): ShrotaAsrEngine {
            val meta = json.decodeFromString(AsrModelMeta.serializer(), File(dir, META_FILE).readText())
            val cmvnRaw = json.decodeFromString(CmvnJson.serializer(), File(dir, CMVN_FILE).readText())
            val cmvn = CmvnStats.fromMeanAndStd(cmvnRaw.mean.toFloatArray(), cmvnRaw.std.toFloatArray())
            val tokenizer = json.decodeFromString(AsrTokenizerConfig.serializer(), File(dir, TOKENIZER_FILE).readText())
            val boundaryFile = File(dir, BOUNDARY_RULES_FILE)
            val boundaryRules = if (boundaryFile.isFile) {
                CompiledBoundaryRules.parseJson(boundaryFile.readText())
            } else {
                CompiledBoundaryRules.EMPTY
            }
            return createEngine(
                modelFile = modelFile,
                aedModelFile = aedModelFile,
                userVocabularyBoost = userVocabularyBoost,
                englishKeepPostprocessorProvider = englishKeepPostprocessorProvider,
                meta = meta,
                cmvn = cmvn,
                tokenizer = tokenizer,
                boundaryRules = boundaryRules,
            )
        }

        private fun resolveOptionalAedFile(context: Context, meta: AsrModelMeta): File? {
            val fileName = meta.aedGguf.ifBlank { AED_FILE }
            val cached = AsrModelStore.aedFile(context, meta.version, fileName)
            val marker = AsrModelStore.aedReadyMarker(context, meta.version)
            if (cached.isFile && marker.isFile && cached.length() > 0L) {
                return cached
            }
            return null
        }

        private fun ensureExtractedModel(context: Context, version: String): File {
            val targetDir = AsrModelStore.modelDir(context, version)
            val targetFile = AsrModelStore.modelFile(context, version)
            val markerFile = AsrModelStore.readyMarker(context, version)
            if (targetFile.isFile && markerFile.isFile && targetFile.length() > 0L) {
                return targetFile
            }
            check(AsrModelStore.isWeightBundledInAssets(context)) {
                "Shrota Swara model ($version) is not downloaded yet"
            }
            targetDir.mkdirs()
            val tmpFile = File(targetDir, "$MODEL_FILE.tmp")
            context.assets.open("$ASSET_DIR/$MODEL_FILE").use { input ->
                tmpFile.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            }
            if (targetFile.exists()) targetFile.delete()
            if (!tmpFile.renameTo(targetFile)) {
                tmpFile.copyTo(targetFile, overwrite = true)
                tmpFile.delete()
            }
            markerFile.writeText(version)
            return targetFile
        }

        internal fun is32BitDevice(): Boolean = runCatching {
            val abis64 = Build.SUPPORTED_64_BIT_ABIS
            val abis32 = Build.SUPPORTED_32_BIT_ABIS
            (abis64 == null || abis64.isEmpty()) && (abis32 != null && abis32.isNotEmpty())
        }.getOrDefault(false)

        private fun createEngine(
            modelFile: File,
            aedModelFile: File?,
            userVocabularyBoost: (String) -> Float,
            englishKeepPostprocessorProvider: () -> AsrEnglishKeepPostprocessor,
            meta: AsrModelMeta,
            cmvn: CmvnStats,
            tokenizer: AsrTokenizerConfig,
            boundaryRules: CompiledBoundaryRules,
        ): ShrotaAsrEngine {
            check(ShrotaGgufNative.available) {
                "Native Shrota GGUF runtime (libshrota_gguf.so) is not loaded"
            }
            check(modelFile.isFile && modelFile.length() > 0L) {
                "Shrota Swara GGUF weights not found at ${modelFile.absolutePath}"
            }
            val is32Bit = is32BitDevice()
            val cores = Runtime.getRuntime().availableProcessors()
            val numThreads = if (is32Bit) min(2, max(1, cores / 2)) else min(4, max(2, cores / 2))

            val handle = ShrotaGgufNative.nativeLoadConformer(modelFile.absolutePath, numThreads)
            check(handle != 0L) {
                "Failed to load Shrota Swara GGUF model from ${modelFile.name}"
            }

            val dModel = ShrotaGgufNative.nativeConformerGetDModel(handle).takeIf { it > 0 } ?: meta.dModel
            val vocabSize = ShrotaGgufNative.nativeConformerGetVocabSize(handle).takeIf { it > 0 } ?: tokenizer.vocabSize
            val nMels = ShrotaGgufNative.nativeConformerGetNMels(handle).takeIf { it > 0 } ?: meta.nMels

            val aedRescorer: AedHypothesisScorer? = if (aedModelFile != null && aedModelFile.isFile && aedModelFile.length() > 0L) {
                runCatching {
                    val aedHandle = ShrotaGgufNative.nativeLoadAed(aedModelFile.absolutePath, numThreads)
                    if (aedHandle != 0L) {
                        val bosId = ShrotaGgufNative.nativeAedGetBosId(aedHandle)
                        val padId = ShrotaGgufNative.nativeAedGetPadId(aedHandle)
                        val aedMax = ShrotaGgufNative.nativeAedGetMaxLen(aedHandle).takeIf { it > 0 }
                            ?: meta.aedMaxLen.coerceAtLeast(1)
                        GgufAedRescorer(
                            handle = aedHandle,
                            bosId = bosId,
                            padId = padId,
                            maxLen = min(aedMax, meta.aedMaxLen.coerceAtLeast(1)),
                        )
                    } else {
                        null
                    }
                }.getOrNull()
            } else {
                null
            }
            return ShrotaAsrEngine(
                conformerHandle = handle,
                dModel = dModel,
                vocabSize = vocabSize,
                nMels = nMels,
                aedRescorer = aedRescorer,
                userVocabularyBoost = userVocabularyBoost,
                englishKeepPostprocessorProvider = englishKeepPostprocessorProvider,
                meta = meta,
                cmvn = cmvn,
                tokenizer = tokenizer,
                boundaryRules = boundaryRules,
            )
        }
    }
}
