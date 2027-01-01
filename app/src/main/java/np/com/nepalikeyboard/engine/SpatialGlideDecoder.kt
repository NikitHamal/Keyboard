package np.com.nepalikeyboard.engine

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin offline spatial glide decoder (SHARK2-inspired location + shape + endpoint +
 * corner-coverage + frequency scoring).
 *
 * Runs on `WorkerThreads.inference` via [CandidateEngine]. All scratch arrays are allocated
 * once per decode call rather than per candidate word, keeping latency in the low-millisecond
 * range over both the 8,425-word [EnglishLexicon] and the Romanized Nepali [Lexicon].
 */
internal object SpatialGlideDecoder {

    private const val RESAMPLE_COUNT = 32
    private const val MAX_TEMPLATE_KEYS = 32
    private const val BAND_WIDTH = 3
    private const val SHAPE_BAND_WIDTH = 2
    private const val MIN_PATH_KEY_WIDTHS = 0.35f
    private const val START_END_RADIUS_KEYS = 1.9f
    private const val NEAREST_KEY_FALLBACK_COUNT = 4
    private const val MIN_LENGTH_RATIO = 0.40f
    private const val MAX_LENGTH_RATIO = 2.40f

    private const val WEIGHT_LOCATION = 1.0f
    private const val WEIGHT_SHAPE = 0.55f
    private const val WEIGHT_ENDPOINT = 0.65f
    private const val WEIGHT_CORNER = 0.45f
    private const val WEIGHT_LENGTH = 0.35f
    private const val WEIGHT_FREQUENCY = 0.085f
    private const val MAX_ACCEPTED_COST = 3.2f

    /** Decodes a normalized QWERTY swipe path against [englishLexicon]. */
    fun decodeEnglish(
        path: GlidePath,
        englishLexicon: EnglishLexicon?,
        limit: Int = 6,
    ): List<GlideMatch> {
        if (englishLexicon == null || limit <= 0 || englishLexicon.size == 0) return emptyList()
        val prepared = prepareObservedPath(path) ?: return emptyList()
        val collector = TopMatches(limit)
        val scratch = Scratch()

        englishLexicon.forEachGlideCandidate(prepared.startMask, prepared.endMask) { word, frequency ->
            val score = scoreWord(word, frequency, path, prepared, scratch)
            if (score > Float.NEGATIVE_INFINITY) {
                collector.offer(key = word, word = word, frequency = frequency, score = score)
            }
        }
        return collector.toList()
    }

    /** Decodes a normalized QWERTY swipe path against the Romanized Nepali [lexicon]. */
    fun decodeRoman(
        path: GlidePath,
        lexicon: Lexicon?,
        limit: Int = 6,
    ): List<GlideMatch> {
        if (lexicon == null || limit <= 0 || lexicon.size == 0) return emptyList()
        val prepared = prepareObservedPath(path) ?: return emptyList()
        val collector = TopMatches(limit)
        val scratch = Scratch()

        lexicon.forEachRomanGlideCandidate(prepared.startMask, prepared.endMask) { romanKey, entry ->
            val score = scoreWord(romanKey, entry.frequency, path, prepared, scratch)
            if (score > Float.NEGATIVE_INFINITY) {
                collector.offer(key = romanKey, word = entry.word, frequency = entry.frequency, score = score)
            }
        }
        return collector.toList()
    }

    private class PreparedPath(
        val obsX: FloatArray,
        val obsY: FloatArray,
        val obsShapeX: FloatArray,
        val obsShapeY: FloatArray,
        val obsLen: Float,
        val startMask: Int,
        val endMask: Int,
        val startDists: FloatArray,
        val endDists: FloatArray,
    )

    private class Scratch {
        val rawTplX = FloatArray(MAX_TEMPLATE_KEYS)
        val rawTplY = FloatArray(MAX_TEMPLATE_KEYS)
        val rawTplCumLen = FloatArray(MAX_TEMPLATE_KEYS)
        val tplX = FloatArray(RESAMPLE_COUNT)
        val tplY = FloatArray(RESAMPLE_COUNT)
        val tplShapeX = FloatArray(RESAMPLE_COUNT)
        val tplShapeY = FloatArray(RESAMPLE_COUNT)
    }

    private fun prepareObservedPath(path: GlidePath): PreparedPath? {
        val count = path.pointCount
        if (count < 2) return null
        val kw = path.keyWidthNorm.coerceAtLeast(0.02f)

        val obsLen = polylineLength(path.xs, path.ys, count)
        if (obsLen < kw * MIN_PATH_KEY_WIDTHS) return null

        val obsX = FloatArray(RESAMPLE_COUNT)
        val obsY = FloatArray(RESAMPLE_COUNT)
        resample(path.xs, path.ys, count, obsLen, obsX, obsY)

        val obsShapeX = FloatArray(RESAMPLE_COUNT)
        val obsShapeY = FloatArray(RESAMPLE_COUNT)
        normalizeShape(obsX, obsY, kw * 0.5f, obsShapeX, obsShapeY)

        val sx = path.xs[0]
        val sy = path.ys[0]
        val ex = path.xs[count - 1]
        val ey = path.ys[count - 1]

        val startDists = FloatArray(26) { Float.POSITIVE_INFINITY }
        val endDists = FloatArray(26) { Float.POSITIVE_INFINITY }
        var startMask = 0
        var endMask = 0

        for (i in 0..25) {
            val kx = path.keyCentersX[i]
            val ky = path.keyCentersY[i]
            if (kx.isNaN() || ky.isNaN()) continue
            val ds = hypot(sx - kx, sy - ky) / kw
            val de = hypot(ex - kx, ey - ky) / kw
            startDists[i] = ds
            endDists[i] = de
            if (ds <= START_END_RADIUS_KEYS) startMask = startMask or (1 shl i)
            if (de <= START_END_RADIUS_KEYS) endMask = endMask or (1 shl i)
        }

        // Always include the nearest few keys even if the swipe started/ended near a border.
        startMask = startMask or nearestKeysMask(startDists, NEAREST_KEY_FALLBACK_COUNT)
        endMask = endMask or nearestKeysMask(endDists, NEAREST_KEY_FALLBACK_COUNT)
        if (startMask == 0 || endMask == 0) return null

        return PreparedPath(
            obsX = obsX,
            obsY = obsY,
            obsShapeX = obsShapeX,
            obsShapeY = obsShapeY,
            obsLen = obsLen,
            startMask = startMask,
            endMask = endMask,
            startDists = startDists,
            endDists = endDists,
        )
    }

    private fun nearestKeysMask(dists: FloatArray, count: Int): Int {
        var mask = 0
        for (k in 0 until count) {
            var bestIdx = -1
            var bestDist = Float.POSITIVE_INFINITY
            for (i in 0..25) {
                if ((mask and (1 shl i)) != 0) continue
                val d = dists[i]
                if (d < bestDist) {
                    bestDist = d
                    bestIdx = i
                }
            }
            if (bestIdx >= 0) mask = mask or (1 shl bestIdx) else break
        }
        return mask
    }

    private fun scoreWord(
        word: String,
        frequency: Int,
        path: GlidePath,
        prepared: PreparedPath,
        scratch: Scratch,
    ): Float {
        val kw = path.keyWidthNorm.coerceAtLeast(0.02f)
        val rawX = scratch.rawTplX
        val rawY = scratch.rawTplY
        val cumLen = scratch.rawTplCumLen

        var k = 0
        var prevLetterIdx = -1
        var firstIdx = -1
        var lastIdx = -1

        for (i in 0 until word.length) {
            val ch = word[i]
            val idx = when (ch) {
                in 'a'..'z' -> ch - 'a'
                in 'A'..'Z' -> ch - 'A'
                else -> -1
            }
            if (idx < 0) continue
            val kx = path.keyCentersX[idx]
            val ky = path.keyCentersY[idx]
            if (kx.isNaN() || ky.isNaN()) return Float.NEGATIVE_INFINITY
            if (firstIdx < 0) firstIdx = idx
            lastIdx = idx
            if (idx == prevLetterIdx) continue // Collapse consecutive duplicate letters (e.g., "ll" -> "l")
            if (k >= MAX_TEMPLATE_KEYS) return Float.NEGATIVE_INFINITY
            rawX[k] = kx
            rawY[k] = ky
            cumLen[k] = if (k == 0) 0f else cumLen[k - 1] + hypot(kx - rawX[k - 1], ky - rawY[k - 1])
            prevLetterIdx = idx
            k++
        }

        if (firstIdx < 0 || lastIdx < 0 || k < 2) return Float.NEGATIVE_INFINITY

        val tplLen = cumLen[k - 1]
        if (tplLen <= 1e-5f) return Float.NEGATIVE_INFINITY

        val ratio = prepared.obsLen / tplLen
        if (ratio < MIN_LENGTH_RATIO || ratio > MAX_LENGTH_RATIO) return Float.NEGATIVE_INFINITY

        val endCost = (prepared.startDists[firstIdx] + prepared.endDists[lastIdx]) * 0.5f

        resample(rawX, rawY, k, tplLen, scratch.tplX, scratch.tplY)
        normalizeShape(scratch.tplX, scratch.tplY, kw * 0.5f, scratch.tplShapeX, scratch.tplShapeY)

        val locCost = symmetricBandedDistance(
            prepared.obsX,
            prepared.obsY,
            scratch.tplX,
            scratch.tplY,
            BAND_WIDTH,
        ) / kw

        val shapeCost = symmetricBandedDistance(
            prepared.obsShapeX,
            prepared.obsShapeY,
            scratch.tplShapeX,
            scratch.tplShapeY,
            SHAPE_BAND_WIDTH,
        )

        val cornerCost = cornerCoverageDistance(
            rawX = rawX,
            rawY = rawY,
            cumLen = cumLen,
            k = k,
            tplLen = tplLen,
            obsX = prepared.obsX,
            obsY = prepared.obsY,
            kw = kw,
        )

        val lenPenalty = abs(ln(ratio))
        val spatialCost = WEIGHT_LOCATION * locCost +
            WEIGHT_SHAPE * shapeCost +
            WEIGHT_ENDPOINT * endCost +
            WEIGHT_CORNER * cornerCost +
            WEIGHT_LENGTH * lenPenalty

        if (spatialCost > MAX_ACCEPTED_COST) return Float.NEGATIVE_INFINITY

        val freqBonus = if (frequency > 0) ln(frequency.toFloat() + 1f) * WEIGHT_FREQUENCY else 0f
        return -spatialCost + freqBonus
    }

    private fun polylineLength(xs: FloatArray, ys: FloatArray, count: Int): Float {
        var total = 0f
        for (i in 1 until count) {
            total += hypot(xs[i] - xs[i - 1], ys[i] - ys[i - 1])
        }
        return total
    }

    private fun resample(
        srcX: FloatArray,
        srcY: FloatArray,
        srcCount: Int,
        totalLen: Float,
        dstX: FloatArray,
        dstY: FloatArray,
    ) {
        val n = dstX.size
        dstX[0] = srcX[0]
        dstY[0] = srcY[0]
        dstX[n - 1] = srcX[srcCount - 1]
        dstY[n - 1] = srcY[srcCount - 1]
        if (totalLen <= 1e-6f || srcCount < 2) {
            for (i in 1 until n - 1) {
                dstX[i] = srcX[0]
                dstY[i] = srcY[0]
            }
            return
        }
        val step = totalLen / (n - 1)
        var segIdx = 0
        var segStartDist = 0f
        var segLen = hypot(srcX[1] - srcX[0], srcY[1] - srcY[0])

        for (i in 1 until n - 1) {
            val target = i * step
            while (segIdx < srcCount - 2 && segStartDist + segLen < target) {
                segStartDist += segLen
                segIdx++
                segLen = hypot(srcX[segIdx + 1] - srcX[segIdx], srcY[segIdx + 1] - srcY[segIdx])
            }
            val t = if (segLen > 1e-6f) ((target - segStartDist) / segLen).coerceIn(0f, 1f) else 0f
            dstX[i] = srcX[segIdx] + (srcX[segIdx + 1] - srcX[segIdx]) * t
            dstY[i] = srcY[segIdx] + (srcY[segIdx + 1] - srcY[segIdx]) * t
        }
    }

    private fun normalizeShape(
        srcX: FloatArray,
        srcY: FloatArray,
        minScale: Float,
        dstX: FloatArray,
        dstY: FloatArray,
    ) {
        val n = srcX.size
        var sumX = 0f
        var sumY = 0f
        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (i in 0 until n) {
            val x = srcX[i]
            val y = srcY[i]
            sumX += x
            sumY += y
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
        }
        val cx = sumX / n
        val cy = sumY / n
        val scale = max(max(maxX - minX, maxY - minY), minScale)
        val invScale = 1f / scale
        for (i in 0 until n) {
            dstX[i] = (srcX[i] - cx) * invScale
            dstY[i] = (srcY[i] - cy) * invScale
        }
    }

    private fun symmetricBandedDistance(
        ax: FloatArray,
        ay: FloatArray,
        bx: FloatArray,
        by: FloatArray,
        band: Int,
    ): Float {
        val n = ax.size
        var sumAB = 0f
        var sumBA = 0f
        for (i in 0 until n) {
            val lo = max(0, i - band)
            val hi = min(n - 1, i + band)
            val xi = ax[i]
            val yi = ay[i]
            var bestAB = Float.POSITIVE_INFINITY
            val bxi = bx[i]
            val byi = by[i]
            var bestBA = Float.POSITIVE_INFINITY
            for (j in lo..hi) {
                val dx1 = xi - bx[j]
                val dy1 = yi - by[j]
                val d1 = dx1 * dx1 + dy1 * dy1
                if (d1 < bestAB) bestAB = d1

                val dx2 = bxi - ax[j]
                val dy2 = byi - ay[j]
                val d2 = dx2 * dx2 + dy2 * dy2
                if (d2 < bestBA) bestBA = d2
            }
            sumAB += kotlin.math.sqrt(bestAB)
            sumBA += kotlin.math.sqrt(bestBA)
        }
        return (sumAB + sumBA) / (2f * n)
    }

    private fun cornerCoverageDistance(
        rawX: FloatArray,
        rawY: FloatArray,
        cumLen: FloatArray,
        k: Int,
        tplLen: Float,
        obsX: FloatArray,
        obsY: FloatArray,
        kw: Float,
    ): Float {
        val n = obsX.size
        var sum = 0f
        var minJ = 0
        for (t in 0 until k) {
            val expected = ((cumLen[t] / tplLen) * (n - 1)).toInt().coerceIn(0, n - 1)
            val lo = max(minJ, expected - 7)
            val hi = min(n - 1, expected + 7)
            val kx = rawX[t]
            val ky = rawY[t]
            var bestD2 = Float.POSITIVE_INFINITY
            var bestJ = lo
            for (j in lo..hi) {
                val dx = kx - obsX[j]
                val dy = ky - obsY[j]
                val d2 = dx * dx + dy * dy
                if (d2 < bestD2) {
                    bestD2 = d2
                    bestJ = j
                }
            }
            minJ = bestJ
            sum += kotlin.math.sqrt(bestD2) / kw
        }
        return sum / k
    }

    /** Insertion-sorted fixed-capacity top-K collector, deduplicating by [GlideMatch.word]. */
    private class TopMatches(private val capacity: Int) {
        private val items = arrayOfNulls<GlideMatch>(capacity)
        private var size = 0

        fun offer(key: String, word: String, frequency: Int, score: Float) {
            for (i in 0 until size) {
                val existing = items[i]!!
                if (existing.word == word) {
                    if (score <= existing.score) return
                    // Remove old slot and re-insert with higher score.
                    for (j in i until size - 1) items[j] = items[j + 1]
                    items[size - 1] = null
                    size--
                    break
                }
            }
            if (size == capacity && score <= items[capacity - 1]!!.score) return
            var insertAt = size
            for (i in 0 until size) {
                if (score > items[i]!!.score) {
                    insertAt = i
                    break
                }
            }
            if (insertAt >= capacity) return
            var cursor = if (size < capacity) size else capacity - 1
            while (cursor > insertAt) {
                items[cursor] = items[cursor - 1]
                cursor--
            }
            items[insertAt] = GlideMatch(key = key, word = word, frequency = frequency, score = score)
            if (size < capacity) size++
        }

        fun toList(): List<GlideMatch> {
            if (size == 0) return emptyList()
            val out = ArrayList<GlideMatch>(size)
            for (i in 0 until size) {
                items[i]?.let { out += it }
            }
            return out
        }
    }
}
