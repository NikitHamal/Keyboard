package np.com.nepalikeyboard.handwriting

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * Compact, zero-dependency pure-Kotlin Devanagari stroke matcher.
 *
 * Uses normalized uniform resampling and bidirectional point-cloud + ordered
 * directional distance against canonical Devanagari character stroke templates.
 * Serves as an instant offline fallback ("Basic mode") before the ONNX model
 * is downloaded and as a deterministic baseline for unit tests.
 */
object DevanagariStrokeMatcher {

    private const val SAMPLE_POINTS = 24

    private data class Prototype(
        val label: String,
        val strokes: List<List<InkPoint>>,
        val resampled: List<InkPoint>,
        val strokeCount: Int,
        val aspectRatio: Float,
    )

    private val prototypes: List<Prototype> by lazy { buildPrototypes() }

    /** Returns up to [maxResults] ranked Devanagari candidates for [strokes]. */
    fun recognize(strokes: List<InkStroke>, maxResults: Int = 5): List<String> {
        if (strokes.isEmpty() || maxResults <= 0) return emptyList()
        val nonEmpty = strokes.filter { it.points.isNotEmpty() }
        if (nonEmpty.isEmpty()) return emptyList()

        val bounds = StrokeNormalizer.boundsOf(nonEmpty) ?: return emptyList()
        val aspect = bounds.width / bounds.height
        val normalized = StrokeNormalizer.normalize(nonEmpty)
        val inputPoints = flattenResampled(normalized, SAMPLE_POINTS)
        if (inputPoints.isEmpty()) return emptyList()

        val scored = ArrayList<Pair<String, Float>>(prototypes.size)
        for (proto in prototypes) {
            val orderedDist = orderedDistance(inputPoints, proto.resampled)
            val cloudDist = symmetricCloudDistance(inputPoints, proto.resampled)
            val strokePenalty = abs(normalized.size - proto.strokeCount) * 0.08f
            val aspectPenalty = abs(aspect - proto.aspectRatio).coerceAtMost(2f) * 0.06f
            val cost = 0.55f * orderedDist + 0.45f * cloudDist + strokePenalty + aspectPenalty
            scored.add(proto.label to cost)
        }
        scored.sortBy { it.second }

        val out = ArrayList<String>(maxResults)
        for ((label, _) in scored) {
            if (label !in out) {
                out.add(label)
                if (out.size >= maxResults) break
            }
        }
        return out
    }

    private fun flattenResampled(strokes: List<InkStroke>, totalPoints: Int): List<InkPoint> {
        if (strokes.isEmpty()) return emptyList()
        val lengths = FloatArray(strokes.size) { StrokeNormalizer.pathLength(strokes[it].points).coerceAtLeast(0.05f) }
        val totalLen = lengths.sum().coerceAtLeast(1e-3f)
        val out = ArrayList<InkPoint>(totalPoints)
        var remaining = totalPoints.coerceAtLeast(strokes.size * 2)
        for (i in strokes.indices) {
            val left = strokes.size - i - 1
            val share = if (i == strokes.lastIndex) {
                remaining.coerceAtLeast(2)
            } else {
                ((lengths[i] / totalLen) * totalPoints).toInt()
                    .coerceIn(2, (remaining - left * 2).coerceAtLeast(2))
            }
            out.addAll(StrokeNormalizer.resampleStroke(strokes[i], share))
            remaining -= share
        }
        return out
    }

    private fun orderedDistance(a: List<InkPoint>, b: List<InkPoint>): Float {
        val n = min(a.size, b.size)
        if (n == 0) return Float.POSITIVE_INFINITY
        var sum = 0f
        for (i in 0 until n) {
            sum += hypot((a[i].x - b[i].x).toDouble(), (a[i].y - b[i].y).toDouble()).toFloat()
        }
        return sum / n
    }

    private fun symmetricCloudDistance(a: List<InkPoint>, b: List<InkPoint>): Float =
        0.5f * (directedCloudDistance(a, b) + directedCloudDistance(b, a))

    private fun directedCloudDistance(from: List<InkPoint>, to: List<InkPoint>): Float {
        var total = 0f
        for (p in from) {
            var best = Float.POSITIVE_INFINITY
            for (q in to) {
                val d = hypot((p.x - q.x).toDouble(), (p.y - q.y).toDouble()).toFloat()
                if (d < best) best = d
            }
            total += best
        }
        return total / from.size.coerceAtLeast(1)
    }

    private fun pts(vararg coords: Float): InkStroke {
        val list = ArrayList<InkPoint>(coords.size / 2)
        var i = 0
        while (i + 1 < coords.size) {
            list.add(InkPoint(coords[i], coords[i + 1]))
            i += 2
        }
        return InkStroke(list)
    }

    private fun proto(label: String, vararg strokes: InkStroke): Prototype {
        val raw = strokes.toList()
        val bounds = StrokeNormalizer.boundsOf(raw)
        val aspect = if (bounds != null) bounds.width / bounds.height else 1f
        val norm = StrokeNormalizer.normalize(raw)
        val flat = flattenResampled(norm, SAMPLE_POINTS)
        return Prototype(
            label = label,
            strokes = norm.map { it.points },
            resampled = flat,
            strokeCount = norm.size,
            aspectRatio = aspect,
        )
    }

    private fun buildPrototypes(): List<Prototype> = listOf(
        // Punctuation: Purna Biram (danda)
        proto("।", pts(0.5f, 0.1f, 0.5f, 0.9f)),
        // Numerals
        proto("०", pts(0.5f, 0.15f, 0.25f, 0.35f, 0.25f, 0.7f, 0.5f, 0.88f, 0.75f, 0.7f, 0.75f, 0.35f, 0.5f, 0.15f)),
        proto("१", pts(0.45f, 0.2f, 0.55f, 0.25f, 0.45f, 0.35f, 0.55f, 0.65f, 0.5f, 0.9f)),
        proto("२", pts(0.25f, 0.25f, 0.55f, 0.15f, 0.7f, 0.35f, 0.45f, 0.6f, 0.25f, 0.75f, 0.75f, 0.9f)),
        proto("३", pts(0.25f, 0.2f, 0.65f, 0.2f, 0.45f, 0.48f, 0.7f, 0.65f, 0.45f, 0.85f, 0.25f, 0.8f)),
        // Common vowels
        proto(
            "अ",
            pts(0.15f, 0.25f, 0.45f, 0.22f, 0.32f, 0.48f, 0.52f, 0.68f, 0.3f, 0.85f, 0.15f, 0.72f),
            pts(0.48f, 0.5f, 0.72f, 0.5f),
            pts(0.72f, 0.18f, 0.72f, 0.88f),
            pts(0.1f, 0.16f, 0.85f, 0.16f),
        ),
        proto(
            "आ",
            pts(0.12f, 0.25f, 0.4f, 0.22f, 0.28f, 0.48f, 0.46f, 0.68f, 0.26f, 0.85f, 0.12f, 0.72f),
            pts(0.44f, 0.5f, 0.64f, 0.5f),
            pts(0.64f, 0.18f, 0.64f, 0.88f),
            pts(0.82f, 0.18f, 0.82f, 0.88f),
            pts(0.08f, 0.16f, 0.9f, 0.16f),
        ),
        proto(
            "इ",
            pts(0.5f, 0.18f, 0.5f, 0.3f, 0.28f, 0.38f, 0.32f, 0.52f, 0.68f, 0.62f, 0.55f, 0.8f, 0.3f, 0.78f, 0.62f, 0.92f),
            pts(0.15f, 0.16f, 0.85f, 0.16f),
        ),
        proto(
            "उ",
            pts(0.22f, 0.25f, 0.65f, 0.22f, 0.42f, 0.48f, 0.7f, 0.68f, 0.45f, 0.88f, 0.2f, 0.75f),
            pts(0.15f, 0.16f, 0.85f, 0.16f),
        ),
        proto(
            "ए",
            pts(0.32f, 0.18f, 0.32f, 0.62f, 0.58f, 0.88f),
            pts(0.68f, 0.18f, 0.68f, 0.56f, 0.48f, 0.62f),
            pts(0.15f, 0.16f, 0.85f, 0.16f),
        ),
        // High-frequency Nepali consonants
        proto(
            "क",
            pts(0.5f, 0.18f, 0.5f, 0.88f),
            pts(0.5f, 0.45f, 0.22f, 0.4f, 0.18f, 0.62f, 0.45f, 0.65f, 0.78f, 0.48f, 0.82f, 0.68f, 0.68f, 0.78f),
            pts(0.12f, 0.16f, 0.88f, 0.16f),
        ),
        proto(
            "ख",
            pts(0.2f, 0.22f, 0.38f, 0.35f, 0.22f, 0.55f, 0.45f, 0.8f, 0.75f, 0.72f),
            pts(0.75f, 0.18f, 0.75f, 0.88f),
            pts(0.75f, 0.52f, 0.52f, 0.48f, 0.52f, 0.68f, 0.75f, 0.66f),
            pts(0.12f, 0.16f, 0.88f, 0.16f),
        ),
        proto(
            "ग",
            pts(0.35f, 0.18f, 0.35f, 0.72f, 0.22f, 0.68f, 0.35f, 0.58f),
            pts(0.72f, 0.18f, 0.72f, 0.88f),
            pts(0.15f, 0.16f, 0.88f, 0.16f),
        ),
        proto(
            "च",
            pts(0.18f, 0.42f, 0.48f, 0.42f, 0.38f, 0.66f, 0.58f, 0.76f, 0.74f, 0.62f),
            pts(0.74f, 0.18f, 0.74f, 0.88f),
            pts(0.12f, 0.16f, 0.88f, 0.16f),
        ),
        proto(
            "ज",
            pts(0.22f, 0.42f, 0.22f, 0.7f, 0.44f, 0.78f, 0.58f, 0.58f, 0.48f, 0.46f, 0.74f, 0.46f),
            pts(0.74f, 0.18f, 0.74f, 0.88f),
            pts(0.12f, 0.16f, 0.88f, 0.16f),
        ),
        proto(
            "त",
            pts(0.72f, 0.18f, 0.72f, 0.88f),
            pts(0.72f, 0.46f, 0.34f, 0.46f, 0.28f, 0.68f, 0.36f, 0.86f),
            pts(0.15f, 0.16f, 0.88f, 0.16f),
        ),
        proto(
            "द",
            pts(0.55f, 0.18f, 0.55f, 0.34f, 0.28f, 0.44f, 0.28f, 0.68f, 0.58f, 0.74f, 0.62f, 0.6f, 0.56f, 0.9f),
            pts(0.15f, 0.16f, 0.85f, 0.16f),
        ),
        proto(
            "न",
            pts(0.72f, 0.18f, 0.72f, 0.88f),
            pts(0.72f, 0.46f, 0.3f, 0.46f, 0.24f, 0.58f, 0.34f, 0.64f, 0.38f, 0.48f),
            pts(0.15f, 0.16f, 0.88f, 0.16f),
        ),
        proto(
            "प",
            pts(0.28f, 0.18f, 0.28f, 0.62f, 0.48f, 0.68f, 0.72f, 0.56f),
            pts(0.72f, 0.18f, 0.72f, 0.88f),
            pts(0.15f, 0.16f, 0.88f, 0.16f),
        ),
        proto(
            "ब",
            pts(0.72f, 0.18f, 0.72f, 0.88f),
            pts(0.72f, 0.44f, 0.36f, 0.36f, 0.24f, 0.56f, 0.42f, 0.76f, 0.72f, 0.64f),
            pts(0.36f, 0.44f, 0.58f, 0.66f),
            pts(0.15f, 0.16f, 0.88f, 0.16f),
        ),
        proto(
            "म",
            pts(0.32f, 0.18f, 0.32f, 0.68f, 0.2f, 0.62f, 0.34f, 0.52f, 0.72f, 0.52f),
            pts(0.72f, 0.18f, 0.72f, 0.88f),
            pts(0.15f, 0.16f, 0.88f, 0.16f),
        ),
        proto(
            "य",
            pts(0.28f, 0.2f, 0.44f, 0.36f, 0.26f, 0.58f, 0.46f, 0.74f, 0.74f, 0.62f),
            pts(0.74f, 0.18f, 0.74f, 0.88f),
            pts(0.15f, 0.16f, 0.88f, 0.16f),
        ),
        proto(
            "र",
            pts(0.3f, 0.2f, 0.56f, 0.34f, 0.32f, 0.56f, 0.64f, 0.88f),
            pts(0.15f, 0.16f, 0.85f, 0.16f),
        ),
        proto(
            "ल",
            pts(0.74f, 0.18f, 0.74f, 0.88f),
            pts(0.74f, 0.54f, 0.56f, 0.44f, 0.46f, 0.58f, 0.32f, 0.46f, 0.2f, 0.62f, 0.34f, 0.82f),
            pts(0.12f, 0.16f, 0.88f, 0.16f),
        ),
        proto(
            "व",
            pts(0.72f, 0.18f, 0.72f, 0.88f),
            pts(0.72f, 0.44f, 0.36f, 0.36f, 0.24f, 0.56f, 0.42f, 0.76f, 0.72f, 0.64f),
            pts(0.15f, 0.16f, 0.88f, 0.16f),
        ),
        proto(
            "स",
            pts(0.24f, 0.22f, 0.44f, 0.36f, 0.24f, 0.58f, 0.48f, 0.86f),
            pts(0.4f, 0.52f, 0.74f, 0.52f),
            pts(0.74f, 0.18f, 0.74f, 0.88f),
            pts(0.12f, 0.16f, 0.88f, 0.16f),
        ),
        proto(
            "ह",
            pts(0.52f, 0.18f, 0.52f, 0.32f, 0.3f, 0.42f, 0.56f, 0.54f, 0.32f, 0.68f, 0.48f, 0.88f, 0.72f, 0.86f),
            pts(0.15f, 0.16f, 0.85f, 0.16f),
        ),
    )
}
