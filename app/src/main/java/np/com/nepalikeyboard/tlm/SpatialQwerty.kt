package np.com.nepalikeyboard.tlm

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln1p
import kotlin.math.max
import kotlin.math.min

/**
 * Zero-dependency 2D QWERTY spatial touch Gaussian correction and path-to-key-sequence
 * glide typing (swipe-to-type).
 *
 * Mirrored 1:1 with `transliteration` (`spatial.rs` / `docs/tlm.js`).
 */
object SpatialQwerty {
    const val GRID_WIDTH: Double = 10.0
    const val GRID_HEIGHT: Double = 3.0
    const val GLIDE_RESAMPLE_N: Int = 24
    const val GLIDE_MAX_LEX_WORDS: Int = 12_000

    /** Standard staggered 3-row QWERTY key centers on `[0..10] x [0..3]`, indexed by `'a'..'z'`. */
    val DEFAULT_QWERTY_X = doubleArrayOf(
        0.75, // a
        5.25, // b
        3.25, // c
        2.75, // d
        2.50, // e
        3.75, // f
        4.75, // g
        5.75, // h
        7.50, // i
        6.75, // j
        7.75, // k
        8.75, // l
        7.25, // m
        6.25, // n
        8.50, // o
        9.50, // p
        0.50, // q
        3.50, // r
        1.75, // s
        4.50, // t
        6.50, // u
        4.25, // v
        1.50, // w
        2.25, // x
        5.50, // y
        1.25, // z
    )

    val DEFAULT_QWERTY_Y = doubleArrayOf(
        1.5, // a
        2.5, // b
        2.5, // c
        1.5, // d
        0.5, // e
        1.5, // f
        1.5, // g
        1.5, // h
        0.5, // i
        1.5, // j
        1.5, // k
        1.5, // l
        2.5, // m
        2.5, // n
        0.5, // o
        0.5, // p
        0.5, // q
        0.5, // r
        1.5, // s
        0.5, // t
        0.5, // u
        2.5, // v
        0.5, // w
        2.5, // x
        0.5, // y
        2.5, // z
    )

    data class KeyHit(val ch: Char, val relLogProb: Double, val dist: Double)

    class QwertyLayout private constructor(
        val width: Double,
        val height: Double,
        private val keyX: DoubleArray,
        private val keyY: DoubleArray,
        private val hasKey: BooleanArray,
    ) {
        fun toGridX(x: Double, normalized: Boolean): Double =
            if (normalized) x * GRID_WIDTH else x * (GRID_WIDTH / width)

        fun toGridY(y: Double, normalized: Boolean): Double =
            if (normalized) y * GRID_HEIGHT else y * (GRID_HEIGHT / height)

        fun keyCenterGrid(ch: Char): Pair<Double, Double>? {
            val lc = ch.lowercaseChar()
            if (lc !in 'a'..'z') return null
            val idx = lc - 'a'
            return if (hasKey[idx]) keyX[idx] to keyY[idx] else null
        }

        fun keyCenter(ch: Char, normalized: Boolean = false): Pair<Double, Double>? {
            val (gx, gy) = keyCenterGrid(ch) ?: return null
            return if (normalized) {
                (gx / GRID_WIDTH) to (gy / GRID_HEIGHT)
            } else {
                (gx * (width / GRID_WIDTH)) to (gy * (height / GRID_HEIGHT))
            }
        }

        /**
         * Return up to [maxKeys] nearest keys as [KeyHit] (`ch`, `relLogProb`, `dist`).
         * Rank-0 always has `relLogProb == 0.0`.
         */
        fun nearestKeys(
            x: Double,
            y: Double,
            normalized: Boolean = false,
            sigmaX: Double = 0.55,
            sigmaY: Double = 0.65,
            maxKeys: Int = 3,
            maxDist: Double = 1.65,
        ): List<KeyHit> {
            val gx = toGridX(x, normalized)
            val gy = toGridY(y, normalized)
            val sx = if (sigmaX > 1e-6) sigmaX else 0.55
            val sy = if (sigmaY > 1e-6) sigmaY else 0.65
            val invSx2 = 1.0 / (sx * sx)
            val invSy2 = 1.0 / (sy * sy)

            data class Raw(val d2: Double, val dist: Double, val ch: Char)
            val scored = ArrayList<Raw>(26)
            for (i in 0 until 26) {
                if (!hasKey[i]) continue
                val dx = gx - keyX[i]
                val dy = gy - keyY[i]
                val dist = hypot(dx, dy)
                val d2 = dx * dx * invSx2 + dy * dy * invSy2
                scored.add(Raw(d2, dist, ('a'.code + i).toChar()))
            }
            if (scored.isEmpty()) return emptyList()
            scored.sortWith(Comparator { a, b ->
                var c = a.d2.compareTo(b.d2)
                if (c == 0) c = a.dist.compareTo(b.dist)
                if (c == 0) c = a.ch.compareTo(b.ch)
                c
            })
            val bestD2 = scored[0].d2
            val limit = max(1, maxKeys)
            val out = ArrayList<KeyHit>(limit)
            for (idx in scored.indices) {
                val r = scored[idx]
                if (idx > 0 && r.dist > maxDist) continue
                val relLp = -0.5 * (r.d2 - bestD2)
                out.add(KeyHit(r.ch, relLp, r.dist))
                if (out.size >= limit) break
            }
            return out
        }

        fun nearestString(
            taps: List<Pair<Double, Double>>,
            normalized: Boolean = false,
            sigmaX: Double = 0.55,
            sigmaY: Double = 0.65,
        ): Pair<String, Double> {
            val sb = StringBuilder(taps.size)
            var maxD = 0.0
            for ((x, y) in taps) {
                val nk = nearestKeys(x, y, normalized, sigmaX, sigmaY, 1, 1.65)
                val first = nk.firstOrNull() ?: continue
                sb.append(first.ch)
                if (first.dist > maxD) maxD = first.dist
            }
            return sb.toString() to maxD
        }

        fun isCleanTapSequence(
            taps: List<Pair<Double, Double>>,
            normalized: Boolean = false,
            eps: Double = 1e-4,
        ): Pair<Boolean, String> {
            val (s, maxD) = nearestString(taps, normalized, 0.55, 0.65)
            return (maxD <= eps) to s
        }

        companion object {
            private val STANDARD = QwertyLayout(
                width = GRID_WIDTH,
                height = GRID_HEIGHT,
                keyX = DEFAULT_QWERTY_X.copyOf(),
                keyY = DEFAULT_QWERTY_Y.copyOf(),
                hasKey = BooleanArray(26) { true },
            )

            fun standard(): QwertyLayout = STANDARD

            fun withDimensions(width: Double, height: Double): QwertyLayout = QwertyLayout(
                width = if (width > 0.0) width else GRID_WIDTH,
                height = if (height > 0.0) height else GRID_HEIGHT,
                keyX = DEFAULT_QWERTY_X.copyOf(),
                keyY = DEFAULT_QWERTY_Y.copyOf(),
                hasKey = BooleanArray(26) { true },
            )

            fun fromCustom(
                keysMap: Map<Char, Pair<Double, Double>>,
                width: Double = GRID_WIDTH,
                height: Double = GRID_HEIGHT,
            ): QwertyLayout {
                val w = if (width > 0.0) width else GRID_WIDTH
                val h = if (height > 0.0) height else GRID_HEIGHT
                val sx = GRID_WIDTH / w
                val sy = GRID_HEIGHT / h
                val kx = DoubleArray(26)
                val ky = DoubleArray(26)
                val has = BooleanArray(26)
                for ((ch, pt) in keysMap) {
                    val lc = ch.lowercaseChar()
                    if (lc in 'a'..'z') {
                        val idx = lc - 'a'
                        kx[idx] = pt.first * sx
                        ky[idx] = pt.second * sy
                        has[idx] = true
                    }
                }
                return QwertyLayout(w, h, kx, ky, has)
            }
        }
    }

    /**
     * Bounded beam search over per-tap Gaussian key probabilities.
     * Always preserves the exact nearest-key string at rank-0 with `0.0` spatial penalty.
     */
    fun spatialKeyHypotheses(
        taps: List<Pair<Double, Double>>,
        layout: QwertyLayout = QwertyLayout.standard(),
        normalized: Boolean = false,
        sigmaX: Double = 0.55,
        sigmaY: Double = 0.65,
        maxKeysPerTap: Int = 3,
        maxDist: Double = 1.65,
        beamWidth: Int = 32,
        maxHypotheses: Int = 28,
        minRelLp: Double = -6.5,
    ): List<Pair<String, Double>> {
        if (taps.isEmpty()) return emptyList()
        val perTap = ArrayList<List<Pair<Char, Double>>>(taps.size)
        val s0Builder = StringBuilder(taps.size)
        for ((x, y) in taps) {
            val nk = layout.nearestKeys(x, y, normalized, sigmaX, sigmaY, maxKeysPerTap, maxDist)
            if (nk.isEmpty()) continue
            s0Builder.append(nk[0].ch)
            val choices = ArrayList<Pair<Char, Double>>(nk.size)
            for (hit in nk) {
                if (hit.relLogProb >= minRelLp) choices.add(hit.ch to hit.relLogProb)
            }
            perTap.add(choices)
        }
        if (perTap.isEmpty()) return emptyList()
        val s0 = s0Builder.toString()

        val bw = max(1, beamWidth)
        var beam = listOf(0.0 to "")
        for (choices in perTap) {
            val nxt = HashMap<String, Double>(beam.size * choices.size * 2)
            for ((prevLp, prevS) in beam) {
                val nextLen = prevS.length + 1
                for ((ch, relLp) in choices) {
                    val newLp = prevLp + relLp
                    val cand = prevS + ch
                    if (newLp < minRelLp && !s0.startsWith(cand)) continue
                    val old = nxt[cand]
                    if (old == null || newLp > old) nxt[cand] = newLp
                }
            }
            val items = nxt.entries.map { it.value to it.key }.sortedWith(Comparator { a, b ->
                val c = b.first.compareTo(a.first)
                if (c != 0) c else a.second.compareTo(b.second)
            })
            beam = if (items.size > bw) items.subList(0, bw) else items
        }

        val byStr = HashMap<String, Double>(beam.size * 2)
        for ((lp, s) in beam) byStr[s] = lp
        byStr[s0] = 0.0
        val ordered = byStr.entries.map { it.key to it.value }.sortedWith(Comparator { a, b ->
            var c = b.second.compareTo(a.second)
            if (c == 0) {
                val aNotS0 = if (a.first != s0) 1 else 0
                val bNotS0 = if (b.first != s0) 1 else 0
                c = aNotS0.compareTo(bNotS0)
            }
            if (c == 0) c = a.first.compareTo(b.first)
            c
        })
        return ordered.take(max(1, maxHypotheses))
    }

    // ------------------------------------------------------------------------- Glide Typing

    private fun devaCons(c: Char): String? = when (c) {
        'क' -> "k"; 'ख' -> "kh"; 'ग' -> "g"; 'घ' -> "gh"; 'ङ' -> "ng"
        'च' -> "ch"; 'छ' -> "chh"; 'ज' -> "j"; 'झ' -> "jh"; 'ञ' -> "n"
        'ट' -> "t"; 'ठ' -> "th"; 'ड' -> "d"; 'ढ' -> "dh"; 'ण' -> "n"
        'त' -> "t"; 'थ' -> "th"; 'द' -> "d"; 'ध' -> "dh"; 'न' -> "n"
        'प' -> "p"; 'फ' -> "ph"; 'ब' -> "b"; 'भ' -> "bh"; 'म' -> "m"
        'य' -> "y"; 'र' -> "r"; 'ल' -> "l"; 'व' -> "b"
        'श', 'ष' -> "sh"; 'स' -> "s"; 'ह' -> "h"; 'ळ' -> "l"
        else -> null
    }

    private fun devaIndepVowel(c: Char): String? = when (c) {
        'अ', 'आ' -> "a"; 'इ', 'ई' -> "i"; 'उ', 'ऊ' -> "u"
        'ऋ' -> "ri"; 'ए' -> "e"; 'ऐ' -> "ai"; 'ओ' -> "o"; 'औ' -> "au"
        else -> null
    }

    private fun devaMatra(c: Char): String? = when (c) {
        'ा' -> "a"; 'ि', 'ी' -> "i"; 'ु', 'ू' -> "u"
        'ृ' -> "ri"; 'े' -> "e"; 'ै' -> "ai"; 'ो', 'ॉ' -> "o"; 'ौ' -> "au"
        else -> null
    }

    private fun isLabial(c: Char): Boolean = c == 'प' || c == 'फ' || c == 'ब' || c == 'भ' || c == 'म'

    /** Deterministic Devanagari -> canonical Romanized Nepali spelling (1:1 parity with Rust/JS). */
    fun devaToRoman(word: String): String {
        val chars = CharArray(word.length)
        var n = 0
        for (c in word) {
            if (c == '\u093C') continue
            chars[n++] = when (c) {
                '\u0958' -> 'क'
                '\u0959' -> 'ख'
                '\u095A' -> 'ग'
                '\u095B' -> 'ज'
                '\u095C' -> 'ड'
                '\u095D' -> 'ढ'
                '\u095E' -> 'फ'
                else -> c
            }
        }
        val out = StringBuilder(n * 2)
        var i = 0
        while (i < n) {
            val ch = chars[i]
            if (i + 2 < n && ch == 'क' && chars[i + 1] == '्' && chars[i + 2] == 'ष') {
                out.append("ksh")
                i += 3
                if (i < n) {
                    val m = devaMatra(chars[i])
                    when {
                        m != null -> { out.append(m); i++ }
                        chars[i] == '्' -> i++
                        else -> out.append('a')
                    }
                }
                continue
            }
            if (i + 2 < n && ch == 'ज' && chars[i + 1] == '्' && chars[i + 2] == 'ञ') {
                out.append("gy")
                i += 3
                if (i < n) {
                    val m = devaMatra(chars[i])
                    when {
                        m != null -> { out.append(m); i++ }
                        chars[i] == '्' -> i++
                        else -> out.append('a')
                    }
                }
                continue
            }
            val cs = devaCons(ch)
            if (cs != null) {
                out.append(cs)
                val nxt = if (i + 1 < n) chars[i + 1] else '\u0000'
                val m = if (nxt != '\u0000') devaMatra(nxt) else null
                when {
                    nxt == '्' -> i += 2
                    m != null -> { out.append(m); i += 2 }
                    else -> {
                        val isLast = (i + 1 == n) ||
                            (i + 2 == n && (chars[i + 1] == 'ं' || chars[i + 1] == 'ँ' || chars[i + 1] == 'ः'))
                        val prevWasHalant = i >= 1 && chars[i - 1] == '्'
                        if (!isLast || prevWasHalant || ch == 'य') {
                            out.append('a')
                        }
                        i++
                    }
                }
            } else {
                val v = devaIndepVowel(ch)
                if (v != null) {
                    out.append(v)
                    i++
                } else if (ch == 'ं' || ch == 'ँ') {
                    val nxt = if (i + 1 < n) chars[i + 1] else '\u0000'
                    if (ch == 'ं') {
                        out.append(if (nxt != '\u0000' && isLabial(nxt)) 'm' else 'n')
                    } else if (nxt != '\u0000' && isLabial(nxt)) {
                        out.append('m')
                    } else if (i + 1 < n) {
                        out.append('n')
                    }
                    i++
                } else if (ch == 'ः') {
                    out.append('h')
                    i++
                } else {
                    i++
                }
            }
        }
        val clean = StringBuilder(out.length)
        for (idx in 0 until out.length) {
            val c = out[idx]
            if (c in 'a'..'z') clean.append(c)
        }
        return clean.toString()
    }

    private fun dedupConsecutive(s: String): String {
        val sb = StringBuilder(s.length)
        var prev = '\u0000'
        for (c in s) {
            if (c != prev) {
                sb.append(c)
                prev = c
            }
        }
        return sb.toString()
    }

    /** Resampled 24-point polyline stored as flat `(xs, ys)` arrays for low GC overhead. */
    class ResampledPath(val xs: DoubleArray, val ys: DoubleArray, val totalLen: Double)

    fun resamplePolyline(xs: DoubleArray, ys: DoubleArray): ResampledPath {
        val outX = DoubleArray(GLIDE_RESAMPLE_N)
        val outY = DoubleArray(GLIDE_RESAMPLE_N)
        val n = min(xs.size, ys.size)
        if (n == 0) return ResampledPath(outX, outY, 0.0)

        val cleanX = DoubleArray(n)
        val cleanY = DoubleArray(n)
        cleanX[0] = xs[0]
        cleanY[0] = ys[0]
        var cleanN = 1
        for (i in 1 until n) {
            if (hypot(xs[i] - cleanX[cleanN - 1], ys[i] - cleanY[cleanN - 1]) > 1e-6) {
                cleanX[cleanN] = xs[i]
                cleanY[cleanN] = ys[i]
                cleanN++
            }
        }
        if (cleanN == 1) {
            outX.fill(cleanX[0])
            outY.fill(cleanY[0])
            return ResampledPath(outX, outY, 0.0)
        }

        val cum = DoubleArray(cleanN)
        for (i in 1 until cleanN) {
            cum[i] = cum[i - 1] + hypot(cleanX[i] - cleanX[i - 1], cleanY[i] - cleanY[i - 1])
        }
        val total = cum[cleanN - 1]
        if (total <= 1e-6) {
            outX.fill(cleanX[0])
            outY.fill(cleanY[0])
            return ResampledPath(outX, outY, 0.0)
        }

        val step = total / (GLIDE_RESAMPLE_N - 1).toDouble()
        var segIdx = 0
        for (k in 0 until GLIDE_RESAMPLE_N) {
            val target = min(k.toDouble() * step, total)
            while (segIdx + 1 < cleanN - 1 && cum[segIdx + 1] < target) {
                segIdx++
            }
            val d0 = cum[segIdx]
            val d1 = cum[segIdx + 1]
            val denom = d1 - d0
            val t = if (denom > 1e-9) (target - d0) / denom else 0.0
            outX[k] = cleanX[segIdx] + t * (cleanX[segIdx + 1] - cleanX[segIdx])
            outY[k] = cleanY[segIdx] + t * (cleanY[segIdx + 1] - cleanY[segIdx])
        }
        return ResampledPath(outX, outY, total)
    }

    fun normalizeShape(xs: DoubleArray, ys: DoubleArray): Pair<DoubleArray, DoubleArray> {
        var cx = 0.0
        var cy = 0.0
        var minX = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        for (i in 0 until GLIDE_RESAMPLE_N) {
            val x = xs[i]
            val y = ys[i]
            cx += x
            cy += y
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
        }
        val invN = 1.0 / GLIDE_RESAMPLE_N.toDouble()
        cx *= invN
        cy *= invN
        val scale = max(max(maxX - minX, maxY - minY), 1.0)
        val invS = 1.0 / scale
        val outX = DoubleArray(GLIDE_RESAMPLE_N)
        val outY = DoubleArray(GLIDE_RESAMPLE_N)
        for (i in 0 until GLIDE_RESAMPLE_N) {
            outX[i] = (xs[i] - cx) * invS
            outY[i] = (ys[i] - cy) * invS
        }
        return outX to outY
    }

    fun detectCorners(xs: DoubleArray, ys: DoubleArray, cosThresh: Double = 0.72): Pair<DoubleArray, DoubleArray> {
        val cX = DoubleArray(GLIDE_RESAMPLE_N)
        val cY = DoubleArray(GLIDE_RESAMPLE_N)
        cX[0] = xs[0]
        cY[0] = ys[0]
        var count = 1
        for (i in 2 until GLIDE_RESAMPLE_N - 2) {
            val vx1 = xs[i] - xs[i - 2]
            val vy1 = ys[i] - ys[i - 2]
            val vx2 = xs[i + 2] - xs[i]
            val vy2 = ys[i + 2] - ys[i]
            val l1 = hypot(vx1, vy1)
            val l2 = hypot(vx2, vy2)
            if (l1 > 1e-4 && l2 > 1e-4) {
                val cosA = (vx1 * vx2 + vy1 * vy2) / (l1 * l2)
                if (cosA < cosThresh) {
                    if (hypot(xs[i] - cX[count - 1], ys[i] - cY[count - 1]) >= 0.45) {
                        cX[count] = xs[i]
                        cY[count] = ys[i]
                        count++
                    }
                }
            }
        }
        val endX = xs[GLIDE_RESAMPLE_N - 1]
        val endY = ys[GLIDE_RESAMPLE_N - 1]
        if (hypot(endX - cX[count - 1], endY - cY[count - 1]) > 1e-4) {
            cX[count] = endX
            cY[count] = endY
            count++
        }
        return cX.copyOf(count) to cY.copyOf(count)
    }

    fun elasticKeyAlign(keyX: DoubleArray, keyY: DoubleArray, pathX: DoubleArray, pathY: DoubleArray): Double {
        val kLen = keyX.size
        if (kLen == 0) return 10.0
        if (kLen == 1) {
            val kx = keyX[0]
            val ky = keyY[0]
            var best = Double.POSITIVE_INFINITY
            for (j in 0 until GLIDE_RESAMPLE_N) {
                val d = hypot(kx - pathX[j], ky - pathY[j])
                if (d < best) best = d
            }
            return best
        }
        var prev = DoubleArray(GLIDE_RESAMPLE_N)
        var cur = DoubleArray(GLIDE_RESAMPLE_N)
        val kx0 = keyX[0]
        val ky0 = keyY[0]
        for (j in 0 until GLIDE_RESAMPLE_N) {
            prev[j] = hypot(kx0 - pathX[j], ky0 - pathY[j]) + 0.35 * j.toDouble()
        }
        for (k in 1 until kLen) {
            val kx = keyX[k]
            val ky = keyY[k]
            var runningMin = prev[0]
            for (j in 0 until GLIDE_RESAMPLE_N) {
                if (prev[j] < runningMin) runningMin = prev[j]
                cur[j] = runningMin + hypot(kx - pathX[j], ky - pathY[j])
            }
            val tmp = prev
            prev = cur
            cur = tmp
        }
        val best = min(prev[GLIDE_RESAMPLE_N - 1], prev[GLIDE_RESAMPLE_N - 2] + 0.35)
        return best / kLen.toDouble()
    }

    class GlideTemplate(
        val roman: String,
        val word: String,
        val freq: Int,
        val isDirect: Boolean,
        val startKey: Int,
        val endKey: Int,
        val keyX: DoubleArray,
        val keyY: DoubleArray,
        val ptsX: DoubleArray,
        val ptsY: DoubleArray,
        val normX: DoubleArray,
        val normY: DoubleArray,
        val pathLen: Double,
    )

    data class GlideHit(val word: String, val score: Double, val roman: String)

    class GlideIndex private constructor(
        private val layout: QwertyLayout,
        private val buckets: Array<ArrayList<GlideTemplate>>,
        private val singleKey: ArrayList<GlideTemplate>,
    ) {
        fun decodePath(
            path: List<Pair<Double, Double>>,
            normalized: Boolean = false,
            limit: Int = 6,
        ): List<GlideHit> {
            if (path.isEmpty()) return emptyList()
            val gx = DoubleArray(path.size)
            val gy = DoubleArray(path.size)
            for (i in path.indices) {
                gx[i] = layout.toGridX(path[i].first, normalized)
                gy[i] = layout.toGridY(path[i].second, normalized)
            }
            val res = resamplePolyline(gx, gy)
            val sx0 = res.xs[0]
            val sy0 = res.ys[0]
            val ex0 = res.xs[GLIDE_RESAMPLE_N - 1]
            val ey0 = res.ys[GLIDE_RESAMPLE_N - 1]

            val startKeys = layout.nearestKeys(sx0, sy0, false, 0.55, 0.65, 4, 1.85)
            val endKeys = layout.nearestKeys(ex0, ey0, false, 0.55, 0.65, 4, 1.85)
            if (startKeys.isEmpty() || endKeys.isEmpty()) return emptyList()

            val cands = ArrayList<GlideTemplate>(256)
            if (res.totalLen < 0.75) {
                val top2 = min(2, startKeys.size)
                for (tpl in singleKey) {
                    var match = false
                    for (i in 0 until top2) {
                        if ((startKeys[i].ch - 'a') == tpl.startKey) { match = true; break }
                    }
                    if (match) cands.add(tpl)
                }
            }
            for (sk in startKeys) {
                val si = (sk.ch - 'a') * 26
                for (ek in endKeys) {
                    val ei = ek.ch - 'a'
                    cands.addAll(buckets[si + ei])
                }
            }
            if (cands.isEmpty()) return emptyList()

            // Stage 1: Fast location + endpoint + length-ratio pruning to top 36 templates.
            val invN = 1.0 / GLIDE_RESAMPLE_N.toDouble()
            data class Stage1(
                val s1: Double,
                val tpl: GlideTemplate,
                val dAnchor2: Double,
                val locDist: Double,
                val lenRatio: Double,
            )
            val stage1 = ArrayList<Stage1>(cands.size)
            for (tpl in cands) {
                val t0x = tpl.keyX[0]
                val t0y = tpl.keyY[0]
                val lastK = tpl.keyX.size - 1
                val t1x = tpl.keyX[lastK]
                val t1y = tpl.keyY[lastK]
                val dx0 = sx0 - t0x
                val dy0 = sy0 - t0y
                val dx1 = ex0 - t1x
                val dy1 = ey0 - t1y
                val dAnchor2 = dx0 * dx0 + dy0 * dy0 + dx1 * dx1 + dy1 * dy1
                var locSum = 0.0
                for (i in 0 until GLIDE_RESAMPLE_N) {
                    locSum += hypot(res.xs[i] - tpl.ptsX[i], res.ys[i] - tpl.ptsY[i])
                }
                val locDist = locSum * invN
                val denom = max(max(res.totalLen, tpl.pathLen), 1.0)
                val lenRatio = abs(res.totalLen - tpl.pathLen) / denom
                val s1 = -1.6 * dAnchor2 -
                    2.2 * locDist -
                    3.5 * lenRatio +
                    0.22 * ln1p(tpl.freq.toDouble()) +
                    if (tpl.isDirect) 0.6 else 0.0
                stage1.add(Stage1(s1, tpl, dAnchor2, locDist, lenRatio))
            }
            stage1.sortWith(Comparator { a, b ->
                val c = b.s1.compareTo(a.s1)
                if (c != 0) c else a.tpl.word.compareTo(b.tpl.word)
            })
            val topS1 = if (stage1.size > 36) stage1.subList(0, 36) else stage1

            // Stage 2: Precise elastic key alignment + reverse corner coverage + shape channel.
            val (qNormX, qNormY) = normalizeShape(res.xs, res.ys)
            val (cornX, cornY) = detectCorners(res.xs, res.ys, 0.72)
            val bestByWord = HashMap<String, Pair<Double, String>>(topS1.size * 2)

            for (item in topS1) {
                val tpl = item.tpl
                val elDist = elasticKeyAlign(tpl.keyX, tpl.keyY, res.xs, res.ys)
                val cornerDist = if (cornX.isEmpty()) {
                    0.0
                } else {
                    var cSum = 0.0
                    for (ci in cornX.indices) {
                        val cx = cornX[ci]
                        val cy = cornY[ci]
                        var minD = Double.POSITIVE_INFINITY
                        for (ki in tpl.keyX.indices) {
                            val d = hypot(cx - tpl.keyX[ki], cy - tpl.keyY[ki])
                            if (d < minD) minD = d
                        }
                        cSum += minD
                    }
                    cSum / cornX.size.toDouble()
                }
                var shSum = 0.0
                for (i in 0 until GLIDE_RESAMPLE_N) {
                    shSum += hypot(qNormX[i] - tpl.normX[i], qNormY[i] - tpl.normY[i])
                }
                val shapeDist = shSum * invN

                val score = -1.8 * item.dAnchor2 -
                    1.9 * item.locDist -
                    2.8 * elDist -
                    2.0 * cornerDist -
                    1.5 * shapeDist -
                    3.4 * item.lenRatio +
                    0.22 * ln1p(tpl.freq.toDouble()) +
                    if (tpl.isDirect) 0.75 else 0.0

                val prev = bestByWord[tpl.word]
                if (prev == null || score > prev.first) {
                    bestByWord[tpl.word] = score to tpl.roman
                }
            }

            val ranked = bestByWord.entries.map { GlideHit(it.key, it.value.first, it.value.second) }
                .sortedWith(Comparator { a, b ->
                    val c = b.score.compareTo(a.score)
                    if (c != 0) c else a.word.compareTo(b.word)
                })
            return ranked.take(max(1, limit))
        }

        companion object {
            /**
             * Lazily build a bounded [GlideIndex] directly from [TlmLexiconLookup] without
             * materializing the full 147K lexicon into JVM heap.
             */
            fun build(
                lex: TlmLexiconLookup,
                direct: Map<String, List<String>>,
                layout: QwertyLayout = QwertyLayout.standard(),
                maxLexWords: Int = GLIDE_MAX_LEX_WORDS,
            ): GlideIndex {
                val buckets = Array(26 * 26) { ArrayList<GlideTemplate>() }
                val singleKey = ArrayList<GlideTemplate>()
                val seen = HashSet<String>(maxLexWords)

                fun add(roman: String, word: String, freq: Int, isDirect: Boolean) {
                    val rlBuf = StringBuilder(roman.length)
                    for (c in roman) {
                        val lc = c.lowercaseChar()
                        if (lc in 'a'..'z') rlBuf.append(lc)
                    }
                    if (rlBuf.isEmpty()) return
                    val rl = rlBuf.toString()
                    val geom = dedupConsecutive(rl)
                    if (geom.isEmpty()) return
                    val kLen = geom.length
                    val kx = DoubleArray(kLen)
                    val ky = DoubleArray(kLen)
                    for (i in 0 until kLen) {
                        val pt = layout.keyCenterGrid(geom[i]) ?: return
                        kx[i] = pt.first
                        ky[i] = pt.second
                    }
                    val seenKey = "$geom\u0000$word"
                    if (!seen.add(seenKey)) return

                    val startKey = geom[0] - 'a'
                    val endKey = geom[kLen - 1] - 'a'
                    val res = resamplePolyline(kx, ky)
                    val (normX, normY) = normalizeShape(res.xs, res.ys)
                    val tpl = GlideTemplate(
                        roman = rl,
                        word = word,
                        freq = freq,
                        isDirect = isDirect,
                        startKey = startKey,
                        endKey = endKey,
                        keyX = kx,
                        keyY = ky,
                        ptsX = res.xs,
                        ptsY = res.ys,
                        normX = normX,
                        normY = normY,
                        pathLen = res.totalLen,
                    )
                    if (kLen == 1) {
                        singleKey.add(tpl)
                    } else {
                        buckets[startKey * 26 + endKey].add(tpl)
                    }
                }

                // 1. Direct dictionary entries in deterministic sorted key order.
                val directKeys = direct.keys.sorted()
                for (rom in directKeys) {
                    var allAlpha = rom.isNotEmpty()
                    for (c in rom) {
                        if (c !in 'a'..'z' && c !in 'A'..'Z') { allAlpha = false; break }
                    }
                    if (!allAlpha) continue
                    val w0 = direct[rom]?.firstOrNull() ?: continue
                    if (' ' in w0) continue
                    val f0 = max(lex.frequency(w0) ?: 500, 500)
                    add(rom, w0, f0, true)
                }

                // 2. Top-N lexicon words converted via deterministic devaToRoman.
                lex.forEachTopWords(maxLexWords) { w, f ->
                    if (w.length < 2) return@forEachTopWords
                    val rom = devaToRoman(w)
                    if (rom.length >= 2) {
                        add(rom, w, f, false)
                        if ('व' in w && 'b' in rom) {
                            add(rom.replace('b', 'w'), w, f, false)
                        }
                        if ('फ' in w && "ph" in rom) {
                            add(rom.replace("ph", "f"), w, f, false)
                        }
                    }
                }

                return GlideIndex(layout, buckets, singleKey)
            }
        }
    }
}
