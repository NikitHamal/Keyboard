package np.com.nepalikeyboard.engine

import androidx.compose.runtime.Immutable
import np.com.nepalikeyboard.keyboard.LayoutId

/**
 * Normalized multi-key swipe trajectory captured from `KeyboardSurface` and handed
 * to `CandidateEngine` for offline spatial decoding.
 *
 * All coordinates are isotropic (divided by keyboard width in pixels) so Euclidean
 * distances reflect true screen geometry regardless of aspect ratio or screen density.
 */
@Immutable
class GlidePath(
    val xs: FloatArray,
    val ys: FloatArray,
    val keyCentersX: FloatArray,
    val keyCentersY: FloatArray,
    val keyWidthNorm: Float,
    val keyHeightNorm: Float,
    val layoutId: LayoutId,
) {
    val pointCount: Int get() = minOf(xs.size, ys.size)
}

/** A single word ranked by [SpatialGlideDecoder]. */
internal data class GlideMatch(
    val key: String,
    val word: String,
    val frequency: Int,
    val score: Float,
)
