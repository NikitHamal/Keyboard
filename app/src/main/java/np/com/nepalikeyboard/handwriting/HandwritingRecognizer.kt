package np.com.nepalikeyboard.handwriting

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

/** Lightweight offline recognizer backed by [DevanagariStrokeMatcher] with zero native memory. */
class FallbackHandwritingRecognizer : HandwritingRecognizer {
    override fun recognize(strokes: List<InkStroke>, maxResults: Int): List<String> =
        DevanagariStrokeMatcher.recognize(strokes, maxResults)

    override fun close() = Unit
}
