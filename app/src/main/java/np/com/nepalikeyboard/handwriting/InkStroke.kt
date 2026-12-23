package np.com.nepalikeyboard.handwriting

import androidx.compose.runtime.Immutable
import kotlin.math.hypot
import kotlin.math.max

/** A single sampled touch point on the handwriting canvas. */
@Immutable
data class InkPoint(
    val x: Float,
    val y: Float,
    val t: Long = 0L,
)

/** A continuous finger-down to finger-up stroke. */
@Immutable
data class InkStroke(
    val points: List<InkPoint>,
) {
    val isEmpty: Boolean get() = points.isEmpty()
}

/**
 * Bounding-box normalizer and uniform arc-length resampler for digital ink strokes.
 *
 * Converts raw pixel strokes into a scale- and translation-invariant representation
 * suitable for both the on-demand ONNX stroke recognizer (`[1, T, 4]` float tensor of
 * `(x, y, dx, dy)` / pen-up flags) and the built-in pure-Kotlin geometric matcher.
 */
object StrokeNormalizer {

    const val DEFAULT_MAX_STEPS = 96
    const val FEATURE_DIM = 4
    private const val MIN_SPAN = 1e-3f

    data class NormalizedBounds(
        val minX: Float,
        val minY: Float,
        val maxX: Float,
        val maxY: Float,
    ) {
        val width: Float get() = max(maxX - minX, MIN_SPAN)
        val height: Float get() = max(maxY - minY, MIN_SPAN)
        val scale: Float get() = max(width, height)
    }

    /** Computes the bounding box across all strokes, or null if there are no points. */
    fun boundsOf(strokes: List<InkStroke>): NormalizedBounds? {
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var any = false
        for (stroke in strokes) {
            for (pt in stroke.points) {
                any = true
                if (pt.x < minX) minX = pt.x
                if (pt.y < minY) minY = pt.y
                if (pt.x > maxX) maxX = pt.x
                if (pt.y > maxY) maxY = pt.y
            }
        }
        return if (any) NormalizedBounds(minX, minY, maxX, maxY) else null
    }

    /**
     * Normalizes all strokes into `[0, 1]` preserving aspect ratio and centering the
     * shorter axis around `0.5`.
     */
    fun normalize(strokes: List<InkStroke>): List<InkStroke> {
        val bounds = boundsOf(strokes) ?: return emptyList()
        val scale = bounds.scale
        val offsetX = (scale - bounds.width) * 0.5f
        val offsetY = (scale - bounds.height) * 0.5f
        val out = ArrayList<InkStroke>(strokes.size)
        for (stroke in strokes) {
            if (stroke.points.isEmpty()) continue
            val pts = ArrayList<InkPoint>(stroke.points.size)
            for (pt in stroke.points) {
                val nx = ((pt.x - bounds.minX) + offsetX) / scale
                val ny = ((pt.y - bounds.minY) + offsetY) / scale
                pts.add(InkPoint(nx.coerceIn(0f, 1f), ny.coerceIn(0f, 1f), pt.t))
            }
            out.add(InkStroke(pts))
        }
        return out
    }

    /** Computes the total polyline length of [points]. */
    fun pathLength(points: List<InkPoint>): Float {
        if (points.size < 2) return 0f
        var total = 0f
        for (i in 1 until points.size) {
            total += hypot(
                (points[i].x - points[i - 1].x).toDouble(),
                (points[i].y - points[i - 1].y).toDouble(),
            ).toFloat()
        }
        return total
    }

    /**
     * Uniformly resamples a single stroke to exactly [targetCount] points spaced by
     * equal arc length.
     */
    fun resampleStroke(stroke: InkStroke, targetCount: Int): List<InkPoint> {
        require(targetCount >= 2) { "targetCount must be >= 2" }
        val src = stroke.points
        if (src.isEmpty()) return emptyList()
        if (src.size == 1) {
            val p = src[0]
            return List(targetCount) { p }
        }
        val totalLen = pathLength(src)
        if (totalLen <= MIN_SPAN) {
            val p = src[0]
            return List(targetCount) { p }
        }
        val step = totalLen / (targetCount - 1)
        val result = ArrayList<InkPoint>(targetCount)
        result.add(src[0])

        var accumulated = 0f
        var prev = src[0]
        var idx = 1
        while (idx < src.size && result.size < targetCount) {
            val curr = src[idx]
            val seg = hypot((curr.x - prev.x).toDouble(), (curr.y - prev.y).toDouble()).toFloat()
            if (seg > 0f && accumulated + seg >= step) {
                val t = ((step - accumulated) / seg).coerceIn(0f, 1f)
                val nx = prev.x + t * (curr.x - prev.x)
                val ny = prev.y + t * (curr.y - prev.y)
                val nt = prev.t + (t * (curr.t - prev.t)).toLong()
                val interpolated = InkPoint(nx, ny, nt)
                result.add(interpolated)
                prev = interpolated
                accumulated = 0f
            } else {
                accumulated += seg
                prev = curr
                idx++
            }
        }
        val last = src.last()
        while (result.size < targetCount) {
            result.add(last)
        }
        return result
    }

    /**
     * Extracts a flat `[T * 4]` float feature array (representing shape `[1, T, 4]`)
     * for ONNX sequence recognition.
     *
     * Each step `t` encodes `(dx, dy, penDown, penUp)`:
     * - `dx, dy`: delta from the previous point in normalized `[0, 1]` space
     * - `penDown`: `1f` while the pen stays down, `0f` at the last point of a stroke
     * - `penUp`: `1f` at the last point of a stroke, `0f` otherwise
     */
    fun extractFeatureTensor(
        strokes: List<InkStroke>,
        maxSteps: Int = DEFAULT_MAX_STEPS,
    ): Pair<FloatArray, Int> {
        val normalized = normalize(strokes)
        if (normalized.isEmpty()) return FloatArray(0) to 0

        val lengths = FloatArray(normalized.size) { idx -> max(pathLength(normalized[idx].points), 0.05f) }
        val totalLen = lengths.sum().coerceAtLeast(MIN_SPAN)

        val resampled = ArrayList<List<InkPoint>>(normalized.size)
        var remaining = maxSteps.coerceAtLeast(normalized.size * 2)
        for (i in normalized.indices) {
            val strokesLeft = normalized.size - i - 1
            val share = if (i == normalized.lastIndex) {
                remaining.coerceAtLeast(2)
            } else {
                ((lengths[i] / totalLen) * maxSteps).toInt()
                    .coerceIn(2, (remaining - strokesLeft * 2).coerceAtLeast(2))
            }
            resampled.add(resampleStroke(normalized[i], share))
            remaining -= share
        }

        val totalSteps = resampled.sumOf { it.size }
        val features = FloatArray(totalSteps * FEATURE_DIM)
        var stepIdx = 0
        var prevX = 0f
        var prevY = 0f
        var hasPrev = false

        for (strokePts in resampled) {
            for (i in strokePts.indices) {
                val pt = strokePts[i]
                val dx = if (hasPrev) pt.x - prevX else 0f
                val dy = if (hasPrev) pt.y - prevY else 0f
                val isEndOfStroke = i == strokePts.lastIndex
                val base = stepIdx * FEATURE_DIM
                features[base] = dx
                features[base + 1] = dy
                features[base + 2] = if (isEndOfStroke) 0f else 1f
                features[base + 3] = if (isEndOfStroke) 1f else 0f
                prevX = pt.x
                prevY = pt.y
                hasPrev = true
                stepIdx++
            }
        }
        return features to totalSteps
    }
}
