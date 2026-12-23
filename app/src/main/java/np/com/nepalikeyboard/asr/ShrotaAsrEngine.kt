package np.com.nepalikeyboard.asr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.Build
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import np.com.nepalikeyboard.util.KeyboardLog
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.math.max
import kotlin.math.min

@Serializable
data class AsrModelMeta(
    val version: String = "swara-1.1",
    @SerialName("d_model") val dModel: Int = 288,
    @SerialName("n_layers") val nLayers: Int = 14,
    @SerialName("n_heads") val nHeads: Int = 4,
    @SerialName("conv_kernel") val convKernel: Int = 31,
    @SerialName("n_mels") val nMels: Int = 80,
    @SerialName("chunk_frames") val chunkFrames: Int = 8,
    @SerialName("left_chunks") val leftChunks: Int = 32,
    @SerialName("max_cache_len") val maxCacheLen: Int = 256,
    @SerialName("aed_onnx") val aedOnnx: String = ShrotaAsrEngine.AED_FILE,
    @SerialName("aed_size_mb") val aedSizeMb: Double = 5.49,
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
 * On-device ONNX Runtime AED rescorer backed by `aed_rescorer.int8.onnx`.
 */
internal class OnnxAedRescorer(
    private val env: OrtEnvironment,
    private val session: OrtSession,
    private val blankId: Int,
    private val maxLen: Int,
) : AedHypothesisScorer {
    private val inputNames: Set<String> = session.inputNames
    private val outputNames: Set<String> = session.outputNames

    private val encInputName: String? = inputNames.firstOrNull {
        it in setOf("enc_out", "encoder_out", "memory", "enc")
    }
    private val featsInputName: String? = inputNames.firstOrNull {
        it in setOf("feats", "mel", "x")
    }
    private val encLenInputName: String? = inputNames.firstOrNull {
        it in setOf("enc_len", "encoder_len", "memory_len", "feats_len", "x_len")
    }
    private val hypsInputName: String? = inputNames.firstOrNull {
        it in setOf("hyps", "tokens", "ys_in", "ys_in_pad", "ids", "y")
    }
    private val hypsLenInputName: String? = inputNames.firstOrNull {
        it in setOf("hyps_len", "tokens_len", "ys_len", "ys_in_lens", "lengths", "y_len")
    }

    override fun scoreHypotheses(
        hypotheses: List<CtcHypothesis>,
        encoderFrames: FloatArray?,
        encoderFrameCount: Int,
        encoderDim: Int,
        melFrames: FloatArray?,
        melFrameCount: Int,
        melDim: Int,
    ): FloatArray? {
        if (hypotheses.isEmpty()) return null
        val hypsKey = hypsInputName ?: return null

        val useEnc = encInputName != null && encoderFrames != null && encoderFrameCount > 0 && encoderDim > 0
        val useFeats = !useEnc && featsInputName != null && melFrames != null && melFrameCount > 0 && melDim > 0
        if (!useEnc && !useFeats) return null

        val batchSize = hypotheses.size
        val maxTokenLen = hypotheses.maxOf { min(it.tokenIds.size, maxLen) }.coerceAtLeast(1)

        val hypsData = LongArray(batchSize * maxTokenLen) { blankId.toLong() }
        val hypsLens = LongArray(batchSize)
        for (b in 0 until batchSize) {
            val toks = hypotheses[b].tokenIds
            val len = min(toks.size, maxLen)
            hypsLens[b] = len.toLong()
            val rowOff = b * maxTokenLen
            for (j in 0 until len) {
                hypsData[rowOff + j] = toks[j].toLong()
            }
        }

        val createdTensors = ArrayList<OnnxTensor>(4)
        return try {
            val inputs = HashMap<String, OnnxTensor>(4)

            if (useEnc) {
                val tFrames = min(encoderFrameCount, maxLen)
                val frameSize = tFrames * encoderDim
                val batched = FloatArray(batchSize * frameSize)
                for (b in 0 until batchSize) {
                    encoderFrames!!.copyInto(batched, destinationOffset = b * frameSize, startIndex = 0, endIndex = frameSize)
                }
                val encTensor = OnnxTensor.createTensor(
                    env,
                    FloatBuffer.wrap(batched),
                    longArrayOf(batchSize.toLong(), tFrames.toLong(), encoderDim.toLong()),
                )
                createdTensors.add(encTensor)
                inputs[encInputName!!] = encTensor
                if (encLenInputName != null) {
                    val lenTensor = OnnxTensor.createTensor(
                        env,
                        LongBuffer.wrap(LongArray(batchSize) { tFrames.toLong() }),
                        longArrayOf(batchSize.toLong()),
                    )
                    createdTensors.add(lenTensor)
                    inputs[encLenInputName] = lenTensor
                }
            } else {
                val tFrames = min(melFrameCount, maxLen)
                val frameSize = tFrames * melDim
                val batched = FloatArray(batchSize * frameSize)
                for (b in 0 until batchSize) {
                    melFrames!!.copyInto(batched, destinationOffset = b * frameSize, startIndex = 0, endIndex = frameSize)
                }
                val featsTensor = OnnxTensor.createTensor(
                    env,
                    FloatBuffer.wrap(batched),
                    longArrayOf(batchSize.toLong(), tFrames.toLong(), melDim.toLong()),
                )
                createdTensors.add(featsTensor)
                inputs[featsInputName!!] = featsTensor
                if (encLenInputName != null) {
                    val lenTensor = OnnxTensor.createTensor(
                        env,
                        LongBuffer.wrap(LongArray(batchSize) { tFrames.toLong() }),
                        longArrayOf(batchSize.toLong()),
                    )
                    createdTensors.add(lenTensor)
                    inputs[encLenInputName] = lenTensor
                }
            }

            val hypsTensor = OnnxTensor.createTensor(
                env,
                LongBuffer.wrap(hypsData),
                longArrayOf(batchSize.toLong(), maxTokenLen.toLong()),
            )
            createdTensors.add(hypsTensor)
            inputs[hypsKey] = hypsTensor

            if (hypsLenInputName != null) {
                val hypsLenTensor = OnnxTensor.createTensor(
                    env,
                    LongBuffer.wrap(hypsLens),
                    longArrayOf(batchSize.toLong()),
                )
                createdTensors.add(hypsLenTensor)
                inputs[hypsLenInputName] = hypsLenTensor
            }

            session.run(inputs).use { results ->
                val outName = outputNames.firstOrNull {
                    it in setOf("scores", "aed_scores", "score", "logp", "logits", "decoder_out")
                } ?: outputNames.firstOrNull() ?: return null
                val outTensor = results.get(outName).orElse(null) as? OnnxTensor ?: return null
                extractScores(outTensor, hypotheses, maxTokenLen)
            }
        } catch (_: Throwable) {
            null
        } finally {
            for (tensor in createdTensors) {
                runCatching { tensor.close() }
            }
        }
    }

    private fun extractScores(
        outTensor: OnnxTensor,
        hypotheses: List<CtcHypothesis>,
        maxTokenLen: Int,
    ): FloatArray? {
        val shape = outTensor.info.shape
        val buf = outTensor.floatBuffer
        val batchSize = hypotheses.size
        return when (shape.size) {
            1 -> {
                if (shape[0].toInt() < batchSize) return null
                FloatArray(batchSize) { b -> buf.get(b) }
            }
            2 -> {
                if (shape[0].toInt() < batchSize) return null
                val cols = shape[1].toInt()
                FloatArray(batchSize) { b ->
                    if (cols == 1) {
                        buf.get(b)
                    } else {
                        val len = min(hypotheses[b].tokenIds.size, cols)
                        var sum = 0f
                        val rowOff = b * cols
                        for (j in 0 until len) sum += buf.get(rowOff + j)
                        sum
                    }
                }
            }
            3 -> {
                if (shape[0].toInt() < batchSize) return null
                val seqLen = shape[1].toInt()
                val vocab = shape[2].toInt()
                if (seqLen <= 0 || vocab <= 0) return null
                FloatArray(batchSize) { b ->
                    val toks = hypotheses[b].tokenIds
                    val len = min(toks.size, min(seqLen, maxTokenLen))
                    var sum = 0f
                    val batchOff = b * seqLen * vocab
                    for (j in 0 until len) {
                        val tok = toks[j]
                        if (tok in 0 until vocab) {
                            sum += buf.get(batchOff + j * vocab + tok)
                        }
                    }
                    sum
                }
            }
            else -> null
        }
    }

    override fun close() {
        runCatching { session.close() }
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
)

/**
 * On-device ONNX Runtime streaming engine for Shrota Swara (`model.stream.int8.onnx`).
 *
 * Uses memory-mapped model loading from `filesDir/asr/<version>/` (downloaded on demand
 * via [AsrModelStore] or extracted once if bundled in assets), XNNPACK when available with
 * automatic CPU fallback, ALL_OPT graph optimization, and strict native tensor lifecycle
 * management so long voice dictations stay flat in RAM.
 */
class ShrotaAsrEngine private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession,
    private val aedRescorer: AedHypothesisScorer?,
    private val userVocabularyBoost: (String) -> Float,
    private val englishKeepPostprocessor: AsrEnglishKeepPostprocessor,
    val meta: AsrModelMeta,
    private val cmvn: CmvnStats,
    private val tokenizer: AsrTokenizerConfig,
    private val boundaryRules: CompiledBoundaryRules,
) : AutoCloseable {

    private val sessionLock = ReentrantReadWriteLock()

    @Volatile
    private var closed = false

    /** True when the optional on-device AED rescorer (`aed_rescorer.int8.onnx`) is loaded. */
    val hasAedRescorer: Boolean get() = aedRescorer != null && !closed

    fun openStreamingSession(
        enableWhisperAgc: Boolean = true,
        isEnglishKeepEnabled: () -> Boolean = { true },
    ): StreamingSession {
        sessionLock.read {
            check(!closed) { "ShrotaAsrEngine has been closed" }
            return StreamingSession(
                env = env,
                session = session,
                aedRescorer = aedRescorer,
                userVocabularyBoost = userVocabularyBoost,
                englishKeepPostprocessor = englishKeepPostprocessor,
                isEnglishKeepEnabled = isEnglishKeepEnabled,
                sessionLock = sessionLock,
                isEngineClosed = { closed },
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
            runCatching { session.close() }
        }
    }

    /**
     * Stateful 320 ms chunk streaming Conformer-CTC session.
     * Must be used from a single inference thread/dispatcher at a time.
     */
    class StreamingSession internal constructor(
        private val env: OrtEnvironment,
        private val session: OrtSession,
        private val aedRescorer: AedHypothesisScorer?,
        private val userVocabularyBoost: (String) -> Float,
        private val englishKeepPostprocessor: AsrEnglishKeepPostprocessor,
        private val isEnglishKeepEnabled: () -> Boolean,
        private val sessionLock: ReentrantReadWriteLock,
        private val isEngineClosed: () -> Boolean,
        private val meta: AsrModelMeta,
        cmvn: CmvnStats,
        tokenizer: AsrTokenizerConfig,
        boundaryRules: CompiledBoundaryRules,
        enableWhisperAgc: Boolean,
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
        private val encoderOutputName: String? = session.outputNames.firstOrNull {
            it in setOf("enc_out", "encoder_out", "memory", "enc")
        }

        // Reusable PCM ring/staging buffer sized to hold a chunk plus incoming read slices.
        private var pcmPending = FloatArray(chunkSamples * 2)
        private var pcmPendingLen = 0
        private val chunkScratch = FloatArray(chunkSamples)

        // Reusable direct native-order feature buffer and input map for session.run.
        private var featsDirectBuf: FloatBuffer = allocateDirectFloatBuffer(meta.chunkFrames * 4 * meta.nMels)
        private val inputsMap = HashMap<String, OnnxTensor>(8)

        // Optional feature/encoder accumulation for AED rescoring at utterance end (capped at aedMaxLen).
        private var encBuffer: FloatArray? = null
        private var encFrames = 0
        private var encDim = 0
        private var melBuffer: FloatArray? = null
        private var melFrames = 0

        // Native ONNX Runtime state caches carried across chunks.
        // Before the first chunk runs, the six cache tensors are owned directly by this session
        // (retainedResult == null). After each successful chunk, retainedResult owns the six
        // output cache tensors and is released only once the next chunk's outputs are bound.
        private var retainedResult: OrtSession.Result? = null
        private var offsetTensor: OnnxTensor? = null
        private var cacheK: OnnxTensor? = null
        private var cacheV: OnnxTensor? = null
        private var cacheConv: OnnxTensor? = null
        private var cacheSub1: OnnxTensor? = null
        private var cacheSub2: OnnxTensor? = null
        private var totalAudioSamples: Long = 0L
        private var closed: Boolean = false

        init {
            initZeroCaches()
        }

        private fun initZeroCaches() {
            closeCaches()
            val dHead = meta.dHead
            try {
                offsetTensor = OnnxTensor.createTensor(
                    env,
                    allocateDirectLongBuffer(1),
                    longArrayOf(1L),
                )
                cacheK = OnnxTensor.createTensor(
                    env,
                    allocateDirectFloatBuffer(meta.nLayers * 1 * meta.nHeads * meta.maxCacheLen * dHead),
                    longArrayOf(meta.nLayers.toLong(), 1L, meta.nHeads.toLong(), meta.maxCacheLen.toLong(), dHead.toLong()),
                )
                cacheV = OnnxTensor.createTensor(
                    env,
                    allocateDirectFloatBuffer(meta.nLayers * 1 * meta.nHeads * meta.maxCacheLen * dHead),
                    longArrayOf(meta.nLayers.toLong(), 1L, meta.nHeads.toLong(), meta.maxCacheLen.toLong(), dHead.toLong()),
                )
                cacheConv = OnnxTensor.createTensor(
                    env,
                    allocateDirectFloatBuffer(meta.nLayers * 1 * meta.dModel * meta.convCacheLen),
                    longArrayOf(meta.nLayers.toLong(), 1L, meta.dModel.toLong(), meta.convCacheLen.toLong()),
                )
                cacheSub1 = OnnxTensor.createTensor(
                    env,
                    allocateDirectFloatBuffer(1 * meta.nMels * 1),
                    longArrayOf(1L, meta.nMels.toLong(), 1L),
                )
                cacheSub2 = OnnxTensor.createTensor(
                    env,
                    allocateDirectFloatBuffer(1 * meta.dModel * 1),
                    longArrayOf(1L, meta.dModel.toLong(), 1L),
                )
            } catch (t: Throwable) {
                closeCaches()
                throw t
            }
        }

        private fun clearAedBuffers() {
            encBuffer = null
            encFrames = 0
            encDim = 0
            melBuffer = null
            melFrames = 0
        }

        fun reset() {
            check(!closed) { "StreamingSession is closed" }
            agc.reset()
            mel.reset()
            decoder.reset()
            clearAedBuffers()
            pcmPendingLen = 0
            totalAudioSamples = 0L
            initZeroCaches()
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
            val partialKeep = if (isEnglishKeepEnabled() && rawPartial.isNotEmpty()) {
                englishKeepPostprocessor.apply(rawPartial)
            } else {
                null
            }
            return StreamChunkResult(
                text = partialKeep?.text ?: rawPartial,
                emittedNewTokens = anyEmitted,
                computeMs = totalComputeMs,
                totalAudioMs = totalAudioSamples * 1000L / LogMelExtractor.SAMPLE_RATE,
                originalDevanagariText = rawPartial,
                englishKeepCount = partialKeep?.replacementCount ?: 0,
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
                    englishKeepPostprocessor.apply(deva)
                } else {
                    null
                }
                RescoredUtterance(
                    text = keep?.text ?: deva,
                    originalDevanagariText = deva,
                    englishKeepCount = keep?.replacementCount ?: 0,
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
            )
        }

        private data class RescoredUtterance(
            val text: String,
            val originalDevanagariText: String,
            val englishKeepCount: Int,
        )

        private fun decodeAndRescoreUtterance(): RescoredUtterance {
            val activeKeep = if (isEnglishKeepEnabled()) englishKeepPostprocessor else null
            val nbest = meta.aedNbest.coerceAtLeast(1)
            val hypotheses = decoder.beamSearch(nbest = nbest)
            if (hypotheses.isEmpty()) {
                val deva = SpokenPunctuationMapper.apply(decoder.currentText())
                val keep = activeKeep?.apply(deva)
                return RescoredUtterance(
                    text = keep?.text ?: deva,
                    originalDevanagariText = deva,
                    englishKeepCount = keep?.replacementCount ?: 0,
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
                            encoderDim = encDim,
                            melFrames = melBuffer,
                            melFrameCount = melFrames,
                            melDim = meta.nMels,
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
            )
        }

        private fun runChunk(pcm: FloatArray, length: Int): Pair<Boolean, Double> {
            agc.processInPlace(pcm, length, 0)
            val melChunk = mel.process(pcm, length, 0)
            val usableFrames = melChunk.frames - (melChunk.frames % 4)
            if (usableFrames < 4) return false to 0.0

            val t0 = System.nanoTime()
            val featFloats = usableFrames * meta.nMels
            if (aedRescorer != null && encoderOutputName == null) {
                appendMelFrames(melChunk.data, usableFrames, meta.nMels)
            }
            if (featsDirectBuf.capacity() < featFloats) {
                featsDirectBuf = allocateDirectFloatBuffer(featFloats)
            }
            featsDirectBuf.clear()
            featsDirectBuf.put(melChunk.data, 0, featFloats)
            featsDirectBuf.flip()

            var emitted = false
            OnnxTensor.createTensor(
                env,
                featsDirectBuf,
                longArrayOf(1L, usableFrames.toLong(), meta.nMels.toLong()),
            ).use { featsTensor ->
                sessionLock.read {
                    check(!isEngineClosed()) { "ShrotaAsrEngine has been closed" }
                    inputsMap["feats"] = featsTensor
                    inputsMap["offset"] = checkNotNull(offsetTensor)
                    inputsMap["cache_k"] = checkNotNull(cacheK)
                    inputsMap["cache_v"] = checkNotNull(cacheV)
                    inputsMap["cache_conv"] = checkNotNull(cacheConv)
                    inputsMap["cache_sub1"] = checkNotNull(cacheSub1)
                    inputsMap["cache_sub2"] = checkNotNull(cacheSub2)

                    val newResults = try {
                        session.run(inputsMap)
                    } finally {
                        inputsMap.clear()
                    }

                    var transferred = false
                    try {
                        val logpTensor = newResults.get("logp").get() as OnnxTensor
                        val shape = logpTensor.info.shape
                        val tFrames = shape[1].toInt()
                        val logpBuf = logpTensor.floatBuffer
                        emitted = decoder.decodeLogProbs(logpBuf, tFrames)

                        if (aedRescorer != null && encoderOutputName != null) {
                            val encTensor = newResults.get(encoderOutputName).orElse(null) as? OnnxTensor
                            if (encTensor != null) {
                                appendEncoderFrames(encTensor)
                            }
                        }

                        // Bind the six native cache output tensors directly from newResults for zero-copy handoff.
                        val nextOffset = newResults.get("new_offset").get() as OnnxTensor
                        val nextK = newResults.get("new_cache_k").get() as OnnxTensor
                        val nextV = newResults.get("new_cache_v").get() as OnnxTensor
                        val nextConv = newResults.get("new_cache_conv").get() as OnnxTensor
                        val nextSub1 = newResults.get("new_cache_sub1").get() as OnnxTensor
                        val nextSub2 = newResults.get("new_cache_sub2").get() as OnnxTensor

                        val prevResult = retainedResult
                        val prevOffset = offsetTensor
                        val prevK = cacheK
                        val prevV = cacheV
                        val prevConv = cacheConv
                        val prevSub1 = cacheSub1
                        val prevSub2 = cacheSub2

                        retainedResult = newResults
                        offsetTensor = nextOffset
                        cacheK = nextK
                        cacheV = nextV
                        cacheConv = nextConv
                        cacheSub1 = nextSub1
                        cacheSub2 = nextSub2
                        transferred = true

                        releaseCaches(prevResult, prevOffset, prevK, prevV, prevConv, prevSub1, prevSub2)
                    } finally {
                        if (!transferred) {
                            runCatching { newResults.close() }
                        }
                    }
                }
            }
            val computeMs = (System.nanoTime() - t0) / 1_000_000.0
            return emitted to computeMs
        }

        private fun allocateDirectFloatBuffer(count: Int): FloatBuffer =
            ByteBuffer.allocateDirect(count * Float.SIZE_BYTES)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()

        private fun appendEncoderFrames(encTensor: OnnxTensor) {
            val shape = encTensor.info.shape
            if (shape.size < 3) return
            val tFrames = shape[1].toInt()
            val dim = shape[2].toInt()
            if (tFrames <= 0 || dim <= 0) return
            val maxFrames = meta.aedMaxLen.coerceAtLeast(1)
            val remaining = maxFrames - encFrames
            if (remaining <= 0) return
            val copyFrames = min(tFrames, remaining)
            if (encDim == 0) encDim = dim
            if (encDim != dim) return

            val neededFloats = (encFrames + copyFrames) * dim
            var buf = encBuffer
            if (buf == null || buf.size < neededFloats) {
                val newCap = max(neededFloats, (buf?.size ?: (64 * dim)) * 2)
                buf = if (buf == null) FloatArray(newCap) else buf.copyOf(newCap)
                encBuffer = buf
            }
            encTensor.floatBuffer.get(buf, encFrames * dim, copyFrames * dim)
            encFrames += copyFrames
        }

        private fun appendMelFrames(data: FloatArray, frames: Int, nMels: Int) {
            val maxFrames = meta.aedMaxLen.coerceAtLeast(1)
            val remaining = maxFrames - melFrames
            if (remaining <= 0) return
            val copyFrames = min(frames, remaining)
            val neededFloats = (melFrames + copyFrames) * nMels
            var buf = melBuffer
            if (buf == null || buf.size < neededFloats) {
                val newCap = max(neededFloats, (buf?.size ?: (128 * nMels)) * 2)
                buf = if (buf == null) FloatArray(newCap) else buf.copyOf(newCap)
                melBuffer = buf
            }
            data.copyInto(buf, destinationOffset = melFrames * nMels, startIndex = 0, endIndex = copyFrames * nMels)
            melFrames += copyFrames
        }

        private fun allocateDirectLongBuffer(count: Int): LongBuffer =
            ByteBuffer.allocateDirect(count * Long.SIZE_BYTES)
                .order(ByteOrder.nativeOrder())
                .asLongBuffer()

        private fun closeCaches() {
            val prevResult = retainedResult
            val prevOffset = offsetTensor
            val prevK = cacheK
            val prevV = cacheV
            val prevConv = cacheConv
            val prevSub1 = cacheSub1
            val prevSub2 = cacheSub2

            retainedResult = null
            offsetTensor = null
            cacheK = null
            cacheV = null
            cacheConv = null
            cacheSub1 = null
            cacheSub2 = null

            releaseCaches(prevResult, prevOffset, prevK, prevV, prevConv, prevSub1, prevSub2)
        }

        private fun releaseCaches(
            result: OrtSession.Result?,
            offset: OnnxTensor?,
            k: OnnxTensor?,
            v: OnnxTensor?,
            conv: OnnxTensor?,
            sub1: OnnxTensor?,
            sub2: OnnxTensor?,
        ) {
            if (result != null) {
                // Output cache tensors belong to OrtSession.Result and are closed together with it.
                runCatching { result.close() }
            } else {
                runCatching { offset?.close() }
                runCatching { k?.close() }
                runCatching { v?.close() }
                runCatching { conv?.close() }
                runCatching { sub1?.close() }
                runCatching { sub2?.close() }
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            closeCaches()
            clearAedBuffers()
        }
    }

    companion object {
        const val ASSET_DIR = "asr"
        const val MODEL_FILE = "model.stream.int8.onnx"
        const val AED_FILE = "aed_rescorer.int8.onnx"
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
         * `filesDir/asr/<version>/model.stream.int8.onnx` (downloaded on demand via [AsrModelStore],
         * or extracted once if bundled in APK assets). Also loads the optional AED rescorer
         * (`aed_rescorer.int8.onnx`) if cached locally.
         */
        fun loadFromAssets(
            context: Context,
            userVocabularyBoost: (String) -> Float = { 0f },
            englishKeepPostprocessor: AsrEnglishKeepPostprocessor = AsrEnglishKeepPostprocessor.DEFAULT,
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
                englishKeepPostprocessor = englishKeepPostprocessor,
                meta = meta,
                cmvn = cmvn,
                tokenizer = tokenizer,
                boundaryRules = boundaryRules,
            )
        }

        /**
         * Loads Shrota Swara directly from a filesystem directory (used by JVM unit tests).
         * [modelFile] defaults to `File(dir, MODEL_FILE)` and can be overridden when the ONNX
         * weights are stored outside the APK assets directory.
         */
        fun loadFromDirectory(
            dir: File,
            modelFile: File = File(dir, MODEL_FILE),
            aedModelFile: File? = File(dir, AED_FILE).takeIf { it.isFile && it.length() > 0L },
            userVocabularyBoost: (String) -> Float = { 0f },
            englishKeepPostprocessor: AsrEnglishKeepPostprocessor = AsrEnglishKeepPostprocessor.DEFAULT,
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
                englishKeepPostprocessor = englishKeepPostprocessor,
                meta = meta,
                cmvn = cmvn,
                tokenizer = tokenizer,
                boundaryRules = boundaryRules,
            )
        }

        private fun resolveOptionalAedFile(context: Context, meta: AsrModelMeta): File? {
            val fileName = meta.aedOnnx.ifBlank { AED_FILE }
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
            englishKeepPostprocessor: AsrEnglishKeepPostprocessor,
            meta: AsrModelMeta,
            cmvn: CmvnStats,
            tokenizer: AsrTokenizerConfig,
            boundaryRules: CompiledBoundaryRules,
        ): ShrotaAsrEngine {
            val env = OrtEnvironment.getEnvironment()
            val is32Bit = is32BitDevice()
            val cores = Runtime.getRuntime().availableProcessors()
            val intraThreads = if (is32Bit) min(2, max(1, cores / 2)) else min(4, max(2, cores / 2))

            // Prefer XNNPACK on 64-bit ARM/Android if available; use safe CPU EP on 32-bit devices.
            val session = createOrtSession(env, modelFile, intraThreads, is32Bit)
            val aedRescorer: AedHypothesisScorer? = if (aedModelFile != null && aedModelFile.isFile && aedModelFile.length() > 0L) {
                runCatching {
                    val aedSession = createOrtSession(env, aedModelFile, intraThreads, is32Bit)
                    OnnxAedRescorer(
                        env = env,
                        session = aedSession,
                        blankId = tokenizer.blank,
                        maxLen = meta.aedMaxLen.coerceAtLeast(1),
                    )
                }.getOrNull()
            } else {
                null
            }
            return ShrotaAsrEngine(
                env = env,
                session = session,
                aedRescorer = aedRescorer,
                userVocabularyBoost = userVocabularyBoost,
                englishKeepPostprocessor = englishKeepPostprocessor,
                meta = meta,
                cmvn = cmvn,
                tokenizer = tokenizer,
                boundaryRules = boundaryRules,
            )
        }

        private fun createOrtSession(
            env: OrtEnvironment,
            modelFile: File,
            intraThreads: Int,
            is32Bit: Boolean,
        ): OrtSession = if (!is32Bit) {
            runCatching {
                OrtSession.SessionOptions().use { opts ->
                    configureSessionOptions(opts, intraThreads, tryXnnpack = true, is32Bit = false)
                    env.createSession(modelFile.absolutePath, opts)
                }
            }.getOrElse {
                OrtSession.SessionOptions().use { opts ->
                    configureSessionOptions(opts, intraThreads, tryXnnpack = false, is32Bit = false)
                    env.createSession(modelFile.absolutePath, opts)
                }
            }
        } else {
            OrtSession.SessionOptions().use { opts ->
                configureSessionOptions(opts, intraThreads, tryXnnpack = false, is32Bit = true)
                env.createSession(modelFile.absolutePath, opts)
            }
        }

        internal fun configureSessionOptions(
            opts: OrtSession.SessionOptions,
            intraThreads: Int,
            tryXnnpack: Boolean,
            is32Bit: Boolean = false,
        ) {
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            opts.setIntraOpNumThreads(intraThreads)
            opts.setInterOpNumThreads(1)
            // Input tensor shapes vary on the final tail chunk (4..28 frames vs 32 frames) and
            // across AED rescoring calls; ORT memory pattern optimization assumes fixed shapes
            // and can throw OrtException or corrupt native memory on dynamic shapes.
            opts.setMemoryPatternOptimization(false)
            // On 32-bit / Android Go devices, disable the CPU arena allocator so freed buffers are
            // returned to the OS promptly instead of triggering LOW_MEMORY kills or SIGBUS.
            opts.setCPUArenaAllocator(!is32Bit)
            if (tryXnnpack && !is32Bit) {
                runCatching {
                    opts.addXnnpack(mapOf("intra_op_num_threads" to intraThreads.toString()))
                }
            }
        }
    }
}
