package np.com.nepalikeyboard.keyboard

import androidx.compose.runtime.Stable
import kotlin.math.roundToInt

/**
 * Pixel geometry of the keyboard, kept in primitive arrays.
 *
 * Compose lays the keys out once per size change and records the resulting
 * rectangles here; pointer dispatch then hit-tests against these arrays with
 * integer comparisons only. That is what allows the whole-keyboard pointer
 * handler to run without allocating (no Rect, no Offset, no lambda capture per
 * event, no recomposition).
 *
 * The instance is [Stable] and reused for the lifetime of the input view.
 */
@Stable
class KeyboardGeometry {

    private var xs = IntArray(64)
    private var ys = IntArray(64)
    private var hs = IntArray(64)
    private var ws = IntArray(64)

    private var rowTops = IntArray(8)
    private var rowBottoms = IntArray(8)
    private var rowStarts = IntArray(8)
    private var rowCounts = IntArray(8)

    var keyCount: Int = 0
        private set

    var rowCount: Int = 0
        private set

    var widthPx: Int = 0
        private set

    var heightPx: Int = 0
        private set

    /**
     * Recomputes every key rectangle. Called from the Compose measure policy, so
     * it runs only when the layout or the available size actually changes.
     */
    fun update(layout: KeyboardLayout, width: Int, height: Int) {
        widthPx = width
        heightPx = height
        rowCount = layout.rows.size
        keyCount = layout.keyCount
        ensureKeyCapacity(keyCount)
        ensureRowCapacity(rowCount)

        val rows = layout.rows
        var keyCursor = 0
        var yCursor = 0
        // Distribute the height evenly; the final row absorbs rounding error so
        // the keyboard always ends exactly at `height`.
        val baseRowHeight = if (rowCount == 0) 0 else height / rowCount

        for (rowIndex in 0 until rowCount) {
            val row = rows[rowIndex]
            val rowHeight = if (rowIndex == rowCount - 1) height - yCursor else baseRowHeight
            val totalWeight = if (row.totalWeight <= 0f) 1f else row.totalWeight
            val unit = width / totalWeight
            var xCursor = (row.indentLeft * unit).roundToInt()

            rowStarts[rowIndex] = keyCursor
            rowCounts[rowIndex] = row.keys.size
            rowTops[rowIndex] = yCursor
            rowBottoms[rowIndex] = yCursor + rowHeight

            var rowX = xCursor
            for (keyIndex in row.keys.indices) {
                val key = row.keys[keyIndex]
                val isLastInRow = keyIndex == row.keys.lastIndex
                val keyWidth = if (isLastInRow) {
                    (width - rowX).coerceAtLeast(0)
                } else {
                    (key.weight * unit).roundToInt()
                }
                val slot = keyCursor + keyIndex
                xs[slot] = rowX
                ys[slot] = yCursor
                ws[slot] = keyWidth
                hs[slot] = rowHeight
                rowX += keyWidth
            }

            keyCursor += row.keys.size
            yCursor += rowHeight
        }
    }

    /** Index of the key under the pointer, or -1 when the point is between keys. */
    fun hitTest(x: Float, y: Float): Int {
        if (keyCount == 0) return -1
        var rowIndex = -1
        for (index in 0 until rowCount) {
            if (y.toInt() >= rowTops[index] && y < rowBottoms[index]) {
                rowIndex = index
                break
            }
        }
        if (rowIndex < 0) return -1
        val start = rowStarts[rowIndex]
        val count = rowCounts[rowIndex]
        val px = x.toInt()
        for (offset in 0 until count) {
            val slot = start + offset
            if (px >= xs[slot] && px < xs[slot] + ws[slot]) return slot
        }
        return -1
    }

    fun left(index: Int): Int = if (index in 0 until keyCount) xs[index] else 0

    fun top(index: Int): Int = if (index in 0 until keyCount) ys[index] else 0

    fun width(index: Int): Int = if (index in 0 until keyCount) ws[index] else 0

    fun height(index: Int): Int = if (index in 0 until keyCount) hs[index] else 0

    fun centerX(index: Int): Float = if (index in 0 until keyCount) xs[index] + ws[index] * 0.5f else 0f

    fun centerY(index: Int): Float = if (index in 0 until keyCount) ys[index] + hs[index] * 0.5f else 0f

    /**
     * Normalized horizontal coordinate in `[0..1]` over the keyboard width for 2D QWERTY spatial
     * decoding, or `Float.NaN` if geometry is uninitialized. Allocation-free.
     */
    fun normalizedLetterX(px: Float): Float =
        if (widthPx > 0) (px / widthPx.toFloat()).coerceIn(0f, 1f) else Float.NaN

    /**
     * Normalized vertical coordinate in `[0..1]` over the 3-row letter grid (`rows[0..2]` for
     * 4-row layouts, `rows[1..3]` when a number row is present), or `Float.NaN` if unavailable.
     * Allocation-free.
     */
    fun normalizedLetterY(py: Float): Float {
        if (rowCount < 3 || heightPx <= 0) return Float.NaN
        val firstLetterRow = if (rowCount >= 5) 1 else 0
        val lastLetterRow = firstLetterRow + 2
        if (lastLetterRow >= rowCount) return Float.NaN
        val top = rowTops[firstLetterRow].toFloat()
        val span = (rowBottoms[lastLetterRow] - rowTops[firstLetterRow]).toFloat()
        if (span <= 1f) return Float.NaN
        return ((py - top) / span).coerceIn(0f, 1f)
    }

    /**
     * Builds an isotropic normalized [np.com.nepalikeyboard.engine.GlidePath] from raw pixel
     * pointer samples and the current QWERTY letter key centers.
     *
     * Called once on finger-up when glide mode completes (never inside pointer move dispatch).
     */
    fun buildGlidePath(
        layout: KeyboardLayout,
        rawXs: FloatArray,
        rawYs: FloatArray,
        count: Int,
    ): np.com.nepalikeyboard.engine.GlidePath? {
        if (count < 2 || widthPx <= 0 || heightPx <= 0 || keyCount <= 0) return null
        val invW = 1f / widthPx.toFloat()
        val keyCentersX = FloatArray(26) { Float.NaN }
        val keyCentersY = FloatArray(26) { Float.NaN }
        var letterCount = 0
        var sumKeyW = 0f
        var sumKeyH = 0f
        val limit = minOf(keyCount, layout.keyCount)
        for (i in 0 until limit) {
            val key = layout.keyAt(i) ?: continue
            if (key.kind != KeyKind.CHARACTER || key.output.length != 1) continue
            val ch = key.output[0]
            val idx = when (ch) {
                in 'a'..'z' -> ch - 'a'
                in 'A'..'Z' -> ch - 'A'
                else -> -1
            }
            if (idx !in 0..25) continue
            keyCentersX[idx] = centerX(i) * invW
            keyCentersY[idx] = centerY(i) * invW
            sumKeyW += ws[i] * invW
            sumKeyH += hs[i] * invW
            letterCount++
        }
        if (letterCount == 0) return null
        val normXs = FloatArray(count)
        val normYs = FloatArray(count)
        for (i in 0 until count) {
            normXs[i] = rawXs[i] * invW
            normYs[i] = rawYs[i] * invW
        }
        return np.com.nepalikeyboard.engine.GlidePath(
            xs = normXs,
            ys = normYs,
            keyCentersX = keyCentersX,
            keyCentersY = keyCentersY,
            keyWidthNorm = (sumKeyW / letterCount).coerceAtLeast(0.02f),
            keyHeightNorm = (sumKeyH / letterCount).coerceAtLeast(0.02f),
            layoutId = layout.id,
        )
    }

    /**
     * Nearest key index for a pointer that left its original key during a slide
     * (used while a long-press popup is open, where the finger is below the
     * keyboard). Returns the original index when the point matches nothing.
     */
    fun nearestKeyIndex(x: Float, y: Float, fallback: Int): Int {
        val hit = hitTest(x, y)
        return if (hit >= 0) hit else fallback
    }

    private fun ensureKeyCapacity(required: Int) {
        if (required <= xs.size) return
        var capacity = xs.size
        while (capacity < required) capacity = capacity shl 1
        xs = xs.copyOf(capacity)
        ys = ys.copyOf(capacity)
        ws = ws.copyOf(capacity)
        hs = hs.copyOf(capacity)
    }

    private fun ensureRowCapacity(required: Int) {
        if (required <= rowTops.size) return
        var capacity = rowTops.size
        while (capacity < required) capacity = capacity shl 1
        rowTops = rowTops.copyOf(capacity)
        rowBottoms = rowBottoms.copyOf(capacity)
        rowStarts = rowStarts.copyOf(capacity)
        rowCounts = rowCounts.copyOf(capacity)
    }
}
