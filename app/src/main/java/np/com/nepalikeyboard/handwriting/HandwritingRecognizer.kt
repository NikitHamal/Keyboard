package np.com.nepalikeyboard.handwriting

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import kotlinx.serialization.json.Json
import np.com.nepalikeyboard.util.KeyboardLog
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.exp
import kotlin.math.ln

/** Offline Devanagari digital-ink recognizer contract. */
interface HandwritingRecognizer : AutoCloseable {
    /** Recognizes [strokes] and returns up to [maxResults] ranked Devanagari candidates. */
    fun recognize(strokes: List<InkStroke>, maxResults: Int = 5): List<String>
}

/**
 * Pure-Kotlin CTC prefix beam decoder for sequence handwriting models.
 *
 * Expects `[T][V]` logits where index `0` is the CTC blank token and indices
 * `1..V-1` correspond to entries in [labels].
 */
object CtcInkDecoder {

    private const val NEG_INF = -1e30f

    private fun logAddExp(a: Float, b: Float): Float {
        if (a <= NEG_INF * 0.5f) return b
        if (b <= NEG_INF * 0.5f) return a
        val hi = if (a > b) a else b
        val lo = if (a > b) b else a
        return hi + ln(1.0 + exp((lo - hi).toDouble())).toFloat()
    }

    private data class BeamProb(
        var blank: Float = NEG_INF,
        var nonBlank: Float = NEG_INF,
    ) {
        val total: Float get() = logAddExp(blank, nonBlank)
    }

    /**
     * Decodes `[T][V]` frame logits into up to [maxResults] top Devanagari strings.
     */
    fun decodeTopK(
        logits: Array<FloatArray>,
        labels: List<String>,
        beamWidth: Int = 8,
        maxResults: Int = 5,
    ): List<String> {
        if (logits.isEmpty() || labels.isEmpty() || maxResults <= 0) return emptyList()
        val vocabSize = minOf(logits[0].size, labels.size)
        if (vocabSize <= 1) return emptyList()

        var beams = HashMap<String, BeamProb>()
        beams[""] = BeamProb(blank = 0f, nonBlank = NEG_INF)

        val logProbs = FloatArray(vocabSize)
        for (frame in logits) {
            // Log-softmax over the active vocab slice.
            var maxLogit = Float.NEGATIVE_INFINITY
            for (v in 0 until vocabSize) {
                if (frame[v] > maxLogit) maxLogit = frame[v]
            }
            var sumExp = 0.0
            for (v in 0 until vocabSize) {
                sumExp += exp((frame[v] - maxLogit).toDouble())
            }
            val logZ = maxLogit + ln(sumExp).toFloat()
            for (v in 0 until vocabSize) {
                logProbs[v] = frame[v] - logZ
            }

            // Keep only top-K tokens per frame for fast mobile decoding.
            val topTokens = IntArray(minOf(beamWidth + 2, vocabSize)) { it }
            if (vocabSize > topTokens.size) {
                val sortedIndices = (0 until vocabSize).sortedByDescending { logProbs[it] }
                for (i in topTokens.indices) topTokens[i] = sortedIndices[i]
            }

            val nextBeams = HashMap<String, BeamProb>()
            for ((prefix, prob) in beams) {
                val pTotal = prob.total
                // 1. Blank transition (index 0)
                val blankEntry = nextBeams.getOrPut(prefix) { BeamProb() }
                blankEntry.blank = logAddExp(blankEntry.blank, pTotal + logProbs[0])

                // 2. Non-blank transitions
                for (tokenId in topTokens) {
                    if (tokenId == 0) continue
                    val token = labels[tokenId]
                    if (token.isEmpty()) continue
                    val lp = logProbs[tokenId]
                    if (prefix.endsWith(token)) {
                        // Extending the same token stays on prefix via non-blank,
                        // and appends a new copy only from blank.
                        val sameEntry = nextBeams.getOrPut(prefix) { BeamProb() }
                        sameEntry.nonBlank = logAddExp(sameEntry.nonBlank, prob.nonBlank + lp)

                        val extended = prefix + token
                        val extEntry = nextBeams.getOrPut(extended) { BeamProb() }
                        extEntry.nonBlank = logAddExp(extEntry.nonBlank, prob.blank + lp)
                    } else {
                        val extended = prefix + token
                        val extEntry = nextBeams.getOrPut(extended) { BeamProb() }
                        extEntry.nonBlank = logAddExp(extEntry.nonBlank, pTotal + lp)
                    }
                }
            }

            // Prune to beamWidth.
            beams = if (nextBeams.size <= beamWidth) {
                nextBeams
            } else {
                val pruned = HashMap<String, BeamProb>(beamWidth)
                nextBeams.entries
                    .sortedByDescending { it.value.total }
                    .take(beamWidth)
                    .forEach { pruned[it.key] = it.value }
                pruned
            }
        }

        return beams.entries
            .filter { it.key.isNotBlank() }
            .sortedByDescending { it.value.total }
            .map { it.key }
            .distinct()
            .take(maxResults)
    }
}

/**
 * On-device ONNX Runtime recognizer for the downloaded Devanagari digital-ink model.
 *
 * Feeds `[1, T, 4]` stroke features from [StrokeNormalizer] into the cached ONNX
 * session and decodes top-5 Devanagari candidates with [CtcInkDecoder].
 */
class OnnxHandwritingRecognizer private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession,
    private val inputName: String,
    private val labels: List<String>,
) : HandwritingRecognizer {

    private val lock = Any()
    @Volatile
    private var closed = false

    override fun recognize(strokes: List<InkStroke>, maxResults: Int): List<String> {
        if (closed || strokes.isEmpty() || maxResults <= 0) return emptyList()
        val (features, steps) = StrokeNormalizer.extractFeatureTensor(strokes)
        if (steps <= 0 || features.isEmpty()) return emptyList()

        return synchronized(lock) {
            if (closed) return emptyList()
            val shape = longArrayOf(1L, steps.toLong(), StrokeNormalizer.FEATURE_DIM.toLong())
            OnnxTensor.createTensor(env, FloatBuffer.wrap(features), shape).use { inputTensor ->
                session.run(mapOf(inputName to inputTensor)).use { result ->
                    val raw = result[0].value
                    val logits: Array<FloatArray> = when (raw) {
                        is Array<*> -> extractLogits(raw)
                        else -> emptyArray()
                    }
                    if (logits.isEmpty()) {
                        DevanagariStrokeMatcher.recognize(strokes, maxResults)
                    } else {
                        val decoded = CtcInkDecoder.decodeTopK(logits, labels, maxResults = maxResults)
                        if (decoded.isEmpty()) {
                            DevanagariStrokeMatcher.recognize(strokes, maxResults)
                        } else {
                            decoded
                        }
                    }
                }
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            runCatching { session.close() }
                .onFailure { error -> KeyboardLog.w("Handwriting ONNX session close failed: ${error.message}") }
        }
    }

    companion object {
        /** Default Devanagari CTC vocabulary (index 0 = blank) used when no external `labels.json` is present. */
        val DEFAULT_DEVANAGARI_LABELS: List<String> = buildList {
            add("") // 0: CTC blank
            // Independent vowels, consonants, signs, matras, danda, and Devanagari digits
            val chars =
                "अआइईउऊऋएऐओऔकखगघङचछजझञटठडढणतथदधनपफबभमयरलवशषसहक्षत्रज्ञ" +
                    "ािीुूृेैोौंःँ्।" +
                    "०१२३४५६७८९"
            for (ch in chars) add(ch.toString())
        }

        fun loadFromFile(modelFile: File, labelsFile: File? = null): OnnxHandwritingRecognizer {
            val env = OrtEnvironment.getEnvironment()
            val options = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
                setInterOpNumThreads(1)
            }
            val session = env.createSession(modelFile.absolutePath, options)
            val inputName = session.inputNames.firstOrNull() ?: "strokes"
            val labels = loadLabels(labelsFile)
            return OnnxHandwritingRecognizer(env, session, inputName, labels)
        }

        private fun loadLabels(labelsFile: File?): List<String> {
            if (labelsFile != null && labelsFile.isFile) {
                val parsed = runCatching {
                    Json.decodeFromString<List<String>>(labelsFile.readText(Charsets.UTF_8))
                }.getOrNull()
                if (!parsed.isNullOrEmpty()) return parsed
            }
            return DEFAULT_DEVANAGARI_LABELS
        }

        @Suppress("UNCHECKED_CAST")
        private fun extractLogits(raw: Array<*>): Array<FloatArray> {
            if (raw.isEmpty()) return emptyArray()
            val first = raw[0]
            // Shape [1, T, V]
            if (first is Array<*> && first.isNotEmpty() && first[0] is FloatArray) {
                return first as Array<FloatArray>
            }
            // Shape [T, V]
            if (first is FloatArray) {
                return raw as Array<FloatArray>
            }
            return emptyArray()
        }
    }
}

/** Lightweight offline recognizer backed by [DevanagariStrokeMatcher] with zero native memory. */
class FallbackHandwritingRecognizer : HandwritingRecognizer {
    override fun recognize(strokes: List<InkStroke>, maxResults: Int): List<String> =
        DevanagariStrokeMatcher.recognize(strokes, maxResults)

    override fun close() = Unit
}
