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
 * for the built-in pure-Kotlin geometric matcher.
 */
object StrokeNormalizer {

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
}
