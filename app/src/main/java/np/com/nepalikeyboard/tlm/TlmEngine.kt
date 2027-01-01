// Port of the transliterationlm hybrid engine (docs/tlm.js, model/hybrid.py), synced with NikitHamal/transliterationlm session 42.
// Layers: 1 lexicon + morphology candidates, 2 seq2seq model, 2b sentence context scorer, 3 Byakaran rules.
package np.com.nepalikeyboard.tlm

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.max
import kotlin.math.min

/** Neural layer abstraction so the engine logic is testable without a model. */
interface Neural {
    fun encode(word: String, lang: String): Any

    /** teacher-forced log P(candidate | roman); -1e9 if not representable */
    fun score(enc: Any, cands: List<String>): FloatArray
    fun beam(enc: Any, k: Int): List<Pair<String, Float>>

    /** Releases any native resources owned by an [encode] handle. */
    fun releaseEnc(enc: Any?) {}

    /** When set and it returns true, long computations abort with [TlmStale] (a newer keystroke superseded the request). */
    var stale: (() -> Boolean)?
        get() = null
        set(_) {}

    /** Native pointer to an atomic generation counter polled lock-free by C++ loops (0L disables native polling). */
    var cancelFlagPtr: Long
        get() = 0L
        set(_) {}

    /** Expected generation value for [cancelFlagPtr]; mismatch triggers [TlmStale]. */
    var expectedGeneration: Long
        get() = 0L
        set(_) {}
}

/** Stage-2 context scorer: logits for candidate ids at the masked centre of an 11-word window */
interface CtxScorer {
    val vocab: Map<String, Int>
    fun score(win: IntArray, cand: IntArray): FloatArray

    /** When set and it returns true, long computations abort with [TlmStale] (a newer keystroke superseded the request). */
    var stale: (() -> Boolean)?
        get() = null
        set(_) {}

    /** Native pointer to an atomic generation counter polled lock-free by C++ loops (0L disables native polling). */
    var cancelFlagPtr: Long
        get() = 0L
        set(_) {}

    /** Expected generation value for [cancelFlagPtr]; mismatch triggers [TlmStale]. */
    var expectedGeneration: Long
        get() = 0L
        set(_) {}
}

object Keys {
    private val DC = mapOf('क' to "k", 'ख' to "K", 'ग' to "g", 'घ' to "G", 'ङ' to "n", 'च' to "C", 'छ' to "C", 'ज' to "j", 'झ' to "Z", 'ञ' to "n",
        'ट' to "t", 'ठ' to "T", 'ड' to "d", 'ढ' to "D", 'ण' to "n", 'त' to "t", 'थ' to "T", 'द' to "d", 'ध' to "D", 'न' to "n", 'प' to "p", 'फ' to "P",
        'ब' to "b", 'भ' to "B", 'म' to "m", 'य' to "y", 'र' to "r", 'ल' to "l", 'व' to "b", 'श' to "s", 'ष' to "s", 'स' to "s", 'ह' to "h", 'ळ' to "l")
    private val DV = mapOf('अ' to "a", 'आ' to "a", 'इ' to "i", 'ई' to "i", 'उ' to "u", 'ऊ' to "u", 'ऋ' to "ri", 'ए' to "e", 'ऐ' to "ai", 'ओ' to "o", 'औ' to "au",
        'ा' to "a", 'ि' to "i", 'ी' to "i", 'ु' to "u", 'ू' to "u", 'ृ' to "ri", 'े' to "e", 'ै' to "ai", 'ो' to "o", 'ौ' to "au", 'ॉ' to "o")
    private const val LAB = "पफबभम"
    private val NUK = listOf("क़" to "क", "ख़" to "ख", "ग़" to "ग", "ज़" to "ज", "ड़" to "ड", "ढ़" to "ढ", "फ़" to "फ")
    private fun nfc(s: String): String =
        if (java.text.Normalizer.isNormalized(s, java.text.Normalizer.Form.NFC)) s else java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFC)

    /** Drops every 'a' after the first char and collapses runs of identical chars (same as the old `(.)\\1+` regex pass). */
    private fun finish(s: String): String {
        if (s.isEmpty()) return s
        val sb = StringBuilder(s.length)
        sb.append(s[0])
        for (i in 1 until s.length) {
            val c = s[i]
            if (c == 'a') continue
            if (sb[sb.length - 1] != c) sb.append(c)
        }
        return sb.toString()
    }

    private fun hasNukta(w: String): Boolean {
        for (ch in w) if (ch == '\u093C' || ch in '\u0958'..'\u095F') return true
        return false
    }

    fun dkey(w0: String): String {
        var w = nfc(w0)
        if (w.indexOf('्') >= 0) w = w.replace("क्ष", "C").replace("ज्ञ", "J")
        if (hasNukta(w)) for ((a, b) in NUK) w = w.replace(a, b)
        val sb = StringBuilder(w.length + 2)
        for (i in w.indices) {
            val ch = w[i]
            val dc = DC[ch]
            if (dc != null) { sb.append(dc); continue }
            val dv = DV[ch]
            when {
                dv != null -> sb.append(dv)
                ch == 'ं' || ch == 'ँ' -> sb.append(if (i + 1 < w.length && LAB.indexOf(w[i + 1]) >= 0) 'm' else 'n')
                ch == 'ः' -> sb.append('h')
                ch == 'C' || ch == 'J' -> sb.append(ch)
            }
        }
        return finish(sb.toString())
    }

    fun rkey(r: String): String {
        val len = r.length
        if (len == 0) return ""
        var hasLetter = false
        for (i in 0 until len) {
            val c = r[i]
            if (c in 'a'..'z' || c in 'A'..'Z') {
                hasLetter = true
                break
            }
        }
        if (!hasLetter) return ""

        // Filter to lowercase ASCII letters (plus '6' since hasLetter is true)
        // and collapse runs of 3+ identical lowercase ASCII letters to one character.
        val clean = CharArray(len)
        var n = 0
        var runChar = '\u0000'
        var runLen = 0
        for (i in 0 until len) {
            val raw = r[i]
            val c = when {
                raw in 'a'..'z' -> raw
                raw in 'A'..'Z' -> (raw.code + 32).toChar()
                raw == '6' -> '6'
                else -> continue
            }
            if (c in 'a'..'z' && c == runChar) {
                runLen++
                if (runLen == 3) {
                    n--
                } else if (runLen < 3) {
                    clean[n++] = c
                }
            } else {
                runChar = c
                runLen = 1
                clean[n++] = c
            }
        }
        if (n == 0) return ""

        val sb = StringBuilder(n)
        fun emit(ch: Char) {
            if (sb.isEmpty()) {
                sb.append(ch)
            } else if (ch != 'a' && sb[sb.length - 1] != ch) {
                sb.append(ch)
            }
        }

        var i = 0
        while (i < n) {
            val c0 = clean[i]
            val c1 = if (i + 1 < n) clean[i + 1] else '\u0000'
            val c2 = if (i + 2 < n) clean[i + 2] else '\u0000'
            val c3 = if (i + 3 < n) clean[i + 3] else '\u0000'
            when {
                c0 == 'k' && c1 == 's' && c2 == 'h' && c3 == 'y' -> { emit('C'); i += 4 }
                c0 == 'k' && c1 == 's' && c2 == 'h' -> { emit('C'); i += 3 }
                c0 == 'c' && c1 == 'h' && c2 == 'h' -> { emit('C'); i += 3 }
                c0 == 'c' && c1 == 'h' -> { emit('C'); i += 2 }
                c0 == 'g' && c1 == 'n' && c2 == 'y' -> { emit('J'); i += 3 }
                c0 == 'g' && c1 == 'y' -> { emit('J'); i += 2 }
                c0 == 'j' && c1 == 'n' && c2 == 'y' -> { emit('J'); i += 3 }
                c0 == 'j' && c1 == 'n' -> { emit('J'); i += 2 }
                c0 == 's' && c1 == 'h' -> { emit('s'); i += 2 }
                c0 == 'k' && c1 == 'h' -> { emit('K'); i += 2 }
                c0 == 'g' && c1 == 'h' -> { emit('G'); i += 2 }
                c0 == 't' && c1 == 'h' -> { emit('T'); i += 2 }
                c0 == 'd' && c1 == 'h' -> { emit('D'); i += 2 }
                c0 == 'p' && c1 == 'h' -> { emit('P'); i += 2 }
                c0 == 'b' && c1 == 'h' -> { emit('B'); i += 2 }
                c0 == 'j' && c1 == 'h' -> { emit('Z'); i += 2 }
                c0 == 'e' && c1 == 'e' -> { emit('i'); i += 2 }
                c0 == 'i' && c1 == 'i' -> { emit('i'); i += 2 }
                c0 == 'o' && c1 == 'o' -> { emit('u'); i += 2 }
                c0 == 'u' && c1 == 'u' -> { emit('u'); i += 2 }
                c0 == 'k' && c1 == 's' -> { emit('C'); i += 2 }
                else -> {
                    val mapped = when (c0) {
                        'x', 'c', '6' -> 'C'
                        'f' -> 'P'
                        'w', 'v' -> 'b'
                        'z' -> 'j'
                        'q' -> 'k'
                        else -> c0
                    }
                    emit(mapped)
                    i++
                }
            }
        }
        return sb.toString()
    }

    fun nokey(k: String) = k.replace("n", "")

    private val HD_NASAL_RE = Regex("[ङञणन]्")

    fun hdkey(w0: String): String {
        val w = nfc(w0)
        val sb = StringBuilder(w.length)
        for (ch in w) {
            sb.append(
                when (ch) {
                    'ी' -> 'ि'; 'ू' -> 'ु'; 'ई' -> 'इ'; 'ऊ' -> 'उ'; 'ँ' -> 'ं'; 'श', 'ष' -> 'स'
                    else -> ch
                },
            )
        }
        val m = sb.toString()
        return if (m.indexOf('्') >= 0) HD_NASAL_RE.replace(m, "ं") else m
    }
}

class TlmLexicon : TlmLexiconLookup {
    val freq: HashMap<String, Int>
    val full: HashMap<String, MutableList<String>>
    val nn: HashMap<String, MutableList<String>>
    val snap: HashMap<String, String>

    /** sorted phonetic skeleton keys for prefix completion */
    val sortedKeys: Array<String>

    override val wordCount: Int get() = freq.size
    override fun frequency(word: String): Int? = freq[word]
    override fun fullWords(key: String, limit: Int): List<String> =
        if (limit <= 0) emptyList() else full[key]?.take(limit) ?: emptyList()
    override fun nnWords(key: String, limit: Int): List<String> =
        if (limit <= 0) emptyList() else nn[key]?.take(limit) ?: emptyList()
    override fun snapWord(key: String): String? = snap[key]
    override fun forEachHighFreq(minFreq: Int, action: (word: String, freq: Int) -> Unit) {
        val rows = freq.entries
            .filter { it.value >= minFreq }
            .sortedWith(compareBy<Map.Entry<String, Int>>({ -it.value }, { it.key }))
        for (e in rows) {
            action(e.key, e.value)
        }
    }

    constructor(text: String) {
        val rows = ArrayList<Pair<String, Int>>()
        val freqMap = HashMap<String, Int>()
        for (l in text.lineSequence()) {
            val p = l.split('\t')
            if (p.size < 2) continue
            val c = p[1].toIntOrNull() ?: continue
            freqMap[p[0]] = c
            rows.add(p[0] to c)
        }
        rows.sortWith(compareBy<Pair<String, Int>>({ -it.second }, { it.first }))
        val fullMap = HashMap<String, MutableList<String>>()
        val nnMap = HashMap<String, MutableList<String>>()
        val snapMap = HashMap<String, String>()
        for ((w, _) in rows) {
            val k = Keys.dkey(w)
            fullMap.getOrPut(k) { ArrayList() }.add(w)
            nnMap.getOrPut(Keys.nokey(k)) { ArrayList() }.add(w)
            snapMap.putIfAbsent(Keys.hdkey(w), w)
        }
        freq = freqMap
        full = fullMap
        nn = nnMap
        snap = snapMap
        sortedKeys = fullMap.keys.toTypedArray().also { it.sort() }
    }

    /**
     * Loads a pre-compiled `TLX1` binary lexicon index directly into pre-sized collections
     * without TSV splitting, sorting, or phonetic key computation.
     */
    constructor(bytes: ByteArray, expectedSourceSize: Int = -1, expectedSourceCrc32: Int = 0) {
        require(bytes.size >= 16) { "Truncated binary lexicon (${bytes.size} bytes)" }
        require(
            bytes[0] == 'T'.code.toByte() &&
                bytes[1] == 'L'.code.toByte() &&
                bytes[2] == 'X'.code.toByte() &&
                bytes[3] == '1'.code.toByte(),
        ) { "Unsupported binary lexicon header" }

        val limit = bytes.size - 4
        val storedCrc = readIntLe(bytes, limit)
        val computedCrc = java.util.zip.CRC32().apply { update(bytes, 0, limit) }.value.toInt()
        require(storedCrc == computedCrc) { "Invalid binary lexicon checksum" }

        val sourceSize = readIntLe(bytes, 4)
        val sourceCrc = readIntLe(bytes, 8)
        if (expectedSourceSize >= 0) {
            require(sourceSize == expectedSourceSize && sourceCrc == expectedSourceCrc32) {
                "Binary lexicon fingerprint mismatch with source TSV"
            }
        }

        val cursor = TlxCursor(bytes, limit)

        val wordCount = cursor.varInt()
        require(wordCount in 0..MAX_ENTRIES) { "Invalid word count: $wordCount" }
        val words = arrayOfNulls<String>(wordCount)
        val freqMap = HashMap<String, Int>(hashCapacity(wordCount))
        if (wordCount > 0) {
            var curFreq = cursor.varInt()
            for (i in 0 until wordCount) {
                val w = cursor.utf8(cursor.varInt())
                if (i > 0) curFreq -= cursor.varInt()
                words[i] = w
                freqMap[w] = curFreq
            }
        }

        val fullCount = cursor.varInt()
        val nnCount = cursor.varInt()
        require(fullCount in 0..MAX_ENTRIES && nnCount in 0..MAX_ENTRIES) {
            "Invalid index counts: full=$fullCount nn=$nnCount"
        }
        val fullMap = HashMap<String, MutableList<String>>(hashCapacity(fullCount))
        val nnMap = HashMap<String, MutableList<String>>(hashCapacity(nnCount))
        val keys = Array(fullCount) { "" }

        for (i in 0 until fullCount) {
            val key = cursor.utf8(cursor.varInt())
            keys[i] = key
            val sizeAndFlag = cursor.varInt()
            val sameAsNn = (sizeAndFlag and 1) != 0
            val bucketSize = sizeAndFlag ushr 1
            val list = ArrayList<String>(bucketSize)
            var prev = 0
            for (j in 0 until bucketSize) {
                val wid = prev + cursor.varInt()
                require(wid in 0 until wordCount) { "Word id out of bounds: $wid" }
                list.add(words[wid]!!)
                prev = wid
            }
            fullMap[key] = list
            if (sameAsNn) nnMap[key] = list
        }

        val extraNnCount = cursor.varInt()
        require(extraNnCount in 0..nnCount) { "Invalid extra nn count: $extraNnCount" }
        for (i in 0 until extraNnCount) {
            val key = cursor.utf8(cursor.varInt())
            val bucketSize = cursor.varInt()
            val list = ArrayList<String>(bucketSize)
            var prev = 0
            for (j in 0 until bucketSize) {
                val wid = prev + cursor.varInt()
                require(wid in 0 until wordCount) { "Word id out of bounds: $wid" }
                list.add(words[wid]!!)
                prev = wid
            }
            nnMap[key] = list
        }

        val snapCount = cursor.varInt()
        require(snapCount in 0..wordCount) { "Invalid snap count: $snapCount" }
        val snapMap = HashMap<String, String>(hashCapacity(snapCount))
        var prevWid = -1
        for (i in 0 until snapCount) {
            val wid = prevWid + 1 + cursor.varInt()
            require(wid in 0 until wordCount) { "Snap word id out of bounds: $wid" }
            prevWid = wid
            val word = words[wid]!!
            val keyLen = cursor.varInt()
            val key = if (keyLen == 0) word else cursor.utf8(keyLen)
            snapMap[key] = word
        }

        require(cursor.pos == limit) { "Unexpected trailing bytes in binary lexicon (${cursor.pos} != $limit)" }
        freq = freqMap
        full = fullMap
        nn = nnMap
        snap = snapMap
        sortedKeys = keys
    }

    /**
     * Encodes this lexicon into the versioned `TLX1` binary format verified by
     * [TlmLexicon] (bytes, expectedSourceSize, expectedSourceCrc32).
     */
    fun encodeTlx1(sourceSize: Int, sourceCrc32: Int): ByteArray {
        val rows = freq.entries
            .map { it.key to it.value }
            .sortedWith(compareBy<Pair<String, Int>>({ -it.second }, { it.first }))
        val wordToId = HashMap<String, Int>(hashCapacity(rows.size))
        for (i in rows.indices) {
            wordToId[rows[i].first] = i
        }

        val initialCapacity = if (sourceSize > 0) (sourceSize * 2).coerceAtLeast(1024) else 4096
        val out = TlxByteBuffer(initialCapacity)

        fun writeIntLe(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 24) and 0xFF)
        }

        fun writeVarInt(v0: Int) {
            require(v0 >= 0) { "Negative varint value: $v0" }
            var v = v0
            while (v >= 0x80) {
                out.write((v and 0x7F) or 0x80)
                v = v ushr 7
            }
            out.write(v)
        }

        fun writeUtf8(s: String) {
            val b = s.toByteArray(Charsets.UTF_8)
            writeVarInt(b.size)
            out.write(b)
        }

        // Header: magic "TLX1" + sourceSize + sourceCrc32
        out.write('T'.code)
        out.write('L'.code)
        out.write('X'.code)
        out.write('1'.code)
        writeIntLe(sourceSize)
        writeIntLe(sourceCrc32)

        // Word table (sorted by -freq, word)
        writeVarInt(rows.size)
        if (rows.isNotEmpty()) {
            var prevFreq = rows[0].second
            writeVarInt(prevFreq)
            for (i in rows.indices) {
                val (w, f) = rows[i]
                writeUtf8(w)
                if (i > 0) {
                    writeVarInt(prevFreq - f)
                    prevFreq = f
                }
            }
        }

        // full + sortedKeys
        val sortedFullKeys = sortedKeys
        val sameAsFullKeys = HashSet<String>(hashCapacity(sortedFullKeys.size))
        for (k in sortedFullKeys) {
            if ('n' !in k && nn[k] == full[k]) sameAsFullKeys.add(k)
        }
        writeVarInt(sortedFullKeys.size)
        writeVarInt(nn.size)
        for (k in sortedFullKeys) {
            writeUtf8(k)
            val words = full.getValue(k)
            val same = k in sameAsFullKeys
            writeVarInt((words.size shl 1) or (if (same) 1 else 0))
            var prev = 0
            for (w in words) {
                val wid = wordToId.getValue(w)
                writeVarInt(wid - prev)
                prev = wid
            }
        }

        // Remaining nn entries not identical to full[k]
        val extraNnKeys = nn.keys.filter { it !in sameAsFullKeys }.sorted()
        writeVarInt(extraNnKeys.size)
        for (k in extraNnKeys) {
            writeUtf8(k)
            val words = nn.getValue(k)
            writeVarInt(words.size)
            var prev = 0
            for (w in words) {
                val wid = wordToId.getValue(w)
                writeVarInt(wid - prev)
                prev = wid
            }
        }

        // snap entries ordered by ascending wordId
        val snapEntries = snap.entries
            .map { (k, w) -> k to wordToId.getValue(w) }
            .sortedBy { it.second }
        writeVarInt(snapEntries.size)
        var prevWid = -1
        for ((k, wid) in snapEntries) {
            writeVarInt(wid - prevWid - 1)
            prevWid = wid
            if (k == rows[wid].first) {
                writeVarInt(0)
            } else {
                writeUtf8(k)
            }
        }

        // Footer CRC32 computed in-place over the buffer to avoid an extra full copy
        val crc = out.crc32()
        writeIntLe(crc)
        return out.toByteArray()
    }

    private class TlxByteBuffer(initialCapacity: Int) : java.io.ByteArrayOutputStream(initialCapacity) {
        fun crc32(): Int = java.util.zip.CRC32().apply { update(buf, 0, count) }.value.toInt()
    }

    private class TlxCursor(private val bytes: ByteArray, private val limit: Int) {
        var pos = 12

        fun varInt(): Int {
            if (pos >= limit) throw IllegalArgumentException("Malformed varint in binary lexicon")
            val b0 = bytes[pos++].toInt()
            if (b0 >= 0) return b0
            var result = b0 and 0x7F
            var shift = 7
            while (true) {
                if (pos >= limit || shift > 28) throw IllegalArgumentException("Malformed varint in binary lexicon")
                val b = bytes[pos++].toInt()
                result = result or ((b and 0x7F) shl shift)
                if (b >= 0) return result
                shift += 7
            }
        }

        fun utf8(len: Int): String {
            if (len < 0 || pos + len > limit) throw IllegalArgumentException("Malformed string length in binary lexicon")
            val s = String(bytes, pos, len, Charsets.UTF_8)
            pos += len
            return s
        }
    }

    companion object {
        private const val MAX_ENTRIES = 2_000_000

        private fun hashCapacity(count: Int): Int = ((count.toLong() * 4L) / 3L + 2L).toInt().coerceAtLeast(16)

        private fun readIntLe(bytes: ByteArray, offset: Int): Int =
            (bytes[offset].toInt() and 0xFF) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    /** Most frequent words whose skeleton key starts with [key] (excluding exact-key words), best first. */
    override fun completions(key: String, n: Int): List<String> {
        val ks = sortedKeys
        var lo = 0; var hi = ks.size
        while (lo < hi) { val mid = (lo + hi) ushr 1; if (ks[mid] < key) lo = mid + 1 else hi = mid }
        // Keep just the best n in scan order. Equal frequencies retain the original stable tie break.
        val out = ArrayList<String>(n)
        var scanned = 0
        while (lo < ks.size && ks[lo].startsWith(key) && scanned < 700) {
            val k = ks[lo++]
            scanned++
            if (k == key) continue
            val words = full.getValue(k)
            for (i in 0 until minOf(2, words.size)) {
                val w = words[i]
                val f = freq.getValue(w)
                var pos = out.size
                while (pos > 0 && freq.getValue(out[pos - 1]) < f) pos--
                if (pos >= n) continue
                if (out.size == n) out.removeAt(n - 1)
                out.add(pos, w)
            }
        }
        return out
    }
}


data class Params(
    val lam: Double = 0.5, val mu: Double = 2.0, val direct: Double = 8.0, val directSent: Double = direct, val directStep: Double = 3.0, val snapRatio: Double = 0.1,
    val comp2Pen: Double = 2.5, val compPen: Double = 3.0, val nnPen: Double = 1.0, val nFull: Int = 16, val nNn: Int = 6, val nStem: Int = 4,
    val k: Int = 5, val snapMin: Int = 30, val beamThr: Double = -1.5,
    val ctxBeta: Double = 1.0, val ctxMargin: Double = 8.0, val ctxUnk: Double = 2.0,
    val ctxTemp: Double = 1.0, val ctxMinLp: Double = Double.NaN, val joinHon: Boolean = true,
    val oov: Double = 0.0, val oovConf: Double = 0.0, val confLp: Double = -0.3, val fmin: Int = 0,
    val gateK: Double = 0.0, val gateD: Double = 1.0, val gateHm: Double = 1.0, val genMax: Int = 0, val genPen: Double = 0.0,
    val shTau: Double = Double.NaN, val shAtt: Double = 0.0, val shBeam: Double = Double.NaN, val shLock: Double = 15.0,
    val altPen: Double = 1.5, val dfloor: Double = -1.5,
    val ftLam: Double = 0.6, val ftUnk: Double = -1.5, val ftCmp: Double = -1.5, val ftCmin: Int = 500, val ftLex: Double = 0.0, val ftOff: Double = 0.0, val ftGate: Double = 0.0, val ftGap: Double = 1.5,
)

/** Build [Params] from config.json -> "hybrid" (same keys and defaults as docs/tlm.js `Transliterator.P`). */
fun paramsFromConfig(h: org.json.JSONObject): Params {
    val d = Params()
    return Params(
        lam = h.optDouble("lam", d.lam), mu = h.optDouble("mu", d.mu), direct = h.optDouble("direct", d.direct), directSent = h.optDouble("direct_sent", h.optDouble("direct", d.direct)), directStep = h.optDouble("direct_step", d.directStep),
        snapRatio = h.optDouble("snap_ratio", d.snapRatio), comp2Pen = h.optDouble("comp2_pen", d.comp2Pen), compPen = h.optDouble("comp_pen", d.compPen),
        nnPen = h.optDouble("nn_pen", d.nnPen), nFull = h.optInt("n_full", d.nFull), nNn = h.optInt("n_nn", d.nNn), nStem = h.optInt("n_stem", d.nStem),
        k = h.optInt("K", d.k), snapMin = h.optInt("snap_min", d.snapMin), beamThr = h.optDouble("beam_thr", d.beamThr),
        ctxBeta = h.optDouble("ctx_beta", d.ctxBeta), ctxMargin = h.optDouble("ctx_margin", d.ctxMargin), ctxUnk = h.optDouble("ctx_unk", d.ctxUnk),
        ctxTemp = h.optDouble("ctx_temp", d.ctxTemp),
        ctxMinLp = if (h.has("ctx_min_lp") && !h.isNull("ctx_min_lp")) h.getDouble("ctx_min_lp") else d.ctxMinLp,
        joinHon = h.optBoolean("join_hon", d.joinHon),
        oov = h.optDouble("oov", d.oov), oovConf = h.optDouble("oov_conf", d.oovConf), confLp = h.optDouble("conf_lp", d.confLp), fmin = h.optInt("fmin", d.fmin),
        gateK = h.optDouble("gate_k", d.gateK), gateD = h.optDouble("gate_d", d.gateD), gateHm = h.optDouble("gate_hm", d.gateHm),
        genMax = h.optInt("gen_max", d.genMax), genPen = h.optDouble("gen_pen", d.genPen),
        shTau = h.optDouble("sh_tau", d.shTau), shAtt = h.optDouble("sh_att", d.shAtt), shBeam = h.optDouble("sh_beam", d.shBeam), shLock = h.optDouble("sh_lock", d.shLock),
        altPen = h.optDouble("alt_pen", d.altPen), dfloor = h.optDouble("dfloor", d.dfloor),
        ftLam = h.optDouble("ft_lam", d.ftLam), ftUnk = h.optDouble("ft_unk", d.ftUnk), ftCmp = h.optDouble("ft_cmp", d.ftCmp), ftCmin = h.optInt("ft_cmin", d.ftCmin), ftLex = h.optDouble("ft_lex", d.ftLex),
        ftOff = h.optDouble("ft_off", d.ftOff), ftGate = h.optDouble("ft_gate", d.ftGate), ftGap = h.optDouble("ft_gap", d.ftGap),
    )
}

data class Seg(var src: String, var out: String, val word: Boolean, var alts: List<String> = emptyList(), var low: Boolean = false)

typealias TlmRanked = List<Triple<String, Double, String>>

private val NASAL_RE = Regex("an[sjd]")
private val NASAL_CLUSTER_RE = Regex("m[kgcjtdnpbsh]")
private val LONG_VOWEL_HINTS = listOf("ii", "ee", "oo", "uu", "ng")
private val HRU_RE = Regex("हरु(लाई|मा|को|का|की|ले|बाट|सँग|सित|देखि|सम्म|प्रति)?$")
private val UNCHH_RE = Regex("उन्छ(ु|ौ|न्|िन्|स्|ौं|ौँ)?$")
private val HRU_ENDS = listOf("hru", "hrule", "hrulai", "hruko", "hruma", "hrubata")
private val MYE_RE = Regex("^(.*(?:[ािीुू]|[गभआ]))ये(र|को|का|की|कै|न|पछि|मा|छ|थियो|)$")
private val IRAHE_RE = Regex("^(.*िरहे)(छ|छु|छौ|छौं|छौँ)$")
private val IRAHE_ROMAN = Regex("irahe(chh|x)")
private val SAK_RE = Regex("^सक(ेको|ेका|्यो|ियो|ेँ|्यौं|ेछ|्छ|्छु|ेन)")
private val PAR_TAIL_RE = Regex("(्न|ान|उन)$")
private val PARA_RE = Regex("^paraa?$")
private val NORM_RUN_RE = Regex("([a-zA-Z])\\1{2,}")
private val NORM_NON_TRAIL_RUN_RE = Regex("([a-zA-Z])\\1{2,}(?!\\1)[a-zA-Z]")
private val TRAIL_VV_RE = Regex("([aeiou])\\1$")
private val ALT_YE_RE = Regex("^ye(?=[a-z]{2})")
private val ALT_TE_RE = Regex("^te(?=[sht])")
private val ALT_VH_RE = Regex("vh?")
private val ALT_IRAKHE_RE = Regex("irakhe")
private val ALT_AYERA_RE = Regex("([bcdfghjklmnpqrstvwxz])ayera$")
private val ALT_IYENA_RE = Regex("([bcdfghjklmnpqrstvwxz])iyena(n?)$")
private val ALT_NUBHAKO_RE = Regex("nubhak([oai])$")
private val ALT_EY_RE = Regex("([bcdfghjklmnpqrstvwxz])ey(?=$|[bcdfghjklmnpqrstvwxz])")
private val ALT_AY_AE_RE = Regex("([bcdfghjklmnpqrstvwxz])(?:ay|ae)$")
private val ALT_CONS_W_RE = Regex("([bcdfghjklmnpqrstvxz])w$")
private val ALT_SIX_RE = Regex("6(?=[aeiou])")
private val ALT_SIX_N_RE = Regex("6(?=[nN])")
private val ALT_SIX_TRAIL_RE = Regex("([A-Za-z]{2,})6$")
private val NEPALI_6_RE = Regex("^(?:[A-Za-z]*6[aeiouAEIOUnN][A-Za-z'\u2019]*|[A-Za-z]{2,}6)$")
private val NEPALI_6_EXCL = setOf("6am", "ipv6")
private val NEPALI_NUM_SUF_RE = Regex("^([1-9][0-9]*)(tai|ta|ota|otai|wata|watai|wota|wotai|jana|janai|arba|arab|kharba|kharab|karod|crore|lakh|laakh|hajar|hajaar|khoka|rupiya|paisa|din|baje|ghanta|hapta|mahina|barsa|barsha|sal|saal|gate|gatey|ma|mai|ko|ka|ki|le|lai|bata|dekhi|samma|sanga|tira)$", RegexOption.IGNORE_CASE)
private val NEPALI_NUM_WORD_RE = Regex("^([1-9])(tai|ta|ota|otai|wata|watai|wota|wotai|jana|janai)$", RegexOption.IGNORE_CASE)
private val NEPALI_NUM_SPLIT_RE = Regex("^([1-9][0-9]*)(arba|arab|kharba|kharab|karod|crore|lakh|laakh|hajar|hajaar|khoka|rupiya|paisa|din|baje|ghanta|hapta|mahina|barsa|barsha|sal|saal|gate|gatey|ma|mai|ko|ka|ki|le|lai|bata|dekhi|samma|sanga|tira)$|^([1-9][0-9]+)(tai|ta|ota|otai|wata|watai|wota|wotai|jana|janai)$", RegexOption.IGNORE_CASE)
private val NEPALI_NUM_WORDS = mapOf('1' to "ek", '2' to "dui", '3' to "tin", '4' to "char", '5' to "panch", '6' to "chha", '7' to "sat", '8' to "aath", '9' to "nau")
private val NEPALI_NUM_SPLIT_MAP = mapOf(
    "ta" to "टा", "tai" to "टै",
    "ota" to "ओटा", "otai" to "ओटै",
    "wata" to "वटा", "watai" to "वटै",
    "wota" to "वटा", "wotai" to "वटै",
    "jana" to "जना", "janai" to "जनै",
    "din" to "दिन", "baje" to "बजे",
    "barsa" to "वर्ष", "barsha" to "वर्ष",
    "ma" to "मा", "mai" to "मै",
    "ko" to "को", "ka" to "का", "ki" to "की",
    "le" to "ले", "lai" to "लाई",
)

private fun isNepaliNumSuf(w: String): Boolean {
    val m = NEPALI_NUM_SUF_RE.matchEntire(w) ?: return false
    val rawSuf = m.groupValues[2]
    if (rawSuf.lowercase() == "ma" && rawSuf != "ma" && rawSuf != "MA") return false
    return true
}

private fun splitNepaliNumSuf(w: String): Pair<String, String>? {
    val m = NEPALI_NUM_SPLIT_RE.matchEntire(w) ?: return null
    val d1 = m.groupValues[1]
    val (digits, rawSuf) = if (d1.isNotEmpty()) d1 to m.groupValues[2] else m.groupValues[3] to m.groupValues[4]
    if (rawSuf.lowercase() == "ma" && rawSuf != "ma" && rawSuf != "MA") return null
    return digits to rawSuf.lowercase()
}
private val WORD_RE = Regex("^(?:[0-9]+(?=[A-Za-z])|[A-Za-z])[A-Za-z0-9_'\u2019]*$")
private val EN_CONTRACTION_RE = Regex("^(?:[a-z]+n't+|[a-z]+'(?:s+|m+|re+|ve+|ll+|d+)|y'a+ll+)$")
private val EN_CLAUSE_WORD_RE = Regex("^[A-Za-z][A-Za-z0-9_'\u2019-]*$")
internal val EN_CLAUSE_FUNC: Set<String> = hashSetOf(
    "a", "about", "after", "all", "also", "am", "an", "and", "another", "any", "are", "as", "at",
    "be", "because", "been", "before", "being", "between", "both", "but", "by",
    "can", "cannot", "could",
    "did", "do", "does",
    "each", "every",
    "for", "from",
    "go",
    "had", "has", "have", "he", "here", "him", "his", "how",
    "i", "if", "in", "into", "is", "it", "its",
    "just",
    "know",
    "let",
    "many", "may", "me", "might", "more", "most", "much", "must", "my",
    "no", "not", "now",
    "of", "off", "on", "only", "or", "other", "our", "out", "over",
    "please",
    "ready",
    "shall", "she", "should", "some", "such",
    "than", "thank", "thanks", "that", "the", "their", "them", "then", "there", "these", "they", "this", "those", "through", "to", "too",
    "under", "until", "up",
    "very",
    "was", "we", "well", "were", "what", "when", "where", "which", "while", "who", "why", "will", "with", "without", "would",
    "you", "your", "yours",
)
internal val EN_CLAUSE_VETO: Set<String> = hashSetOf(
    "ma", "ko", "ka", "ki", "le", "lai", "ta", "na", "ni", "ra", "xa", "chha", "ho", "hun",
    "thiyo", "pani", "haru", "timi", "hami", "mero", "tapai", "haina", "hola",
    "chhan", "chhaina", "xaina", "bhayo", "vayo", "hamro", "timro", "malai",
    "bata", "dekhi", "sanga", "kasto", "ramro", "garna", "garchha", "raicha",
)
private val NUM_RE = Regex("^\\d+(?:[.,]\\d+)*$")
private val TOKEN_RE = Regex(
    """[Hh][Tt][Tt][Pp][Ss]?://\S+|[Ww][Ww][Ww]\.\S+|[\p{L}\p{M}\p{N}_.+-]+@[\p{L}\p{M}\p{N}_-]+\.[\p{L}\p{M}\p{N}_.-]+|[#@][\p{L}\p{M}\p{N}_]+|(?:[0-9]+(?=[A-Za-z])|[A-Za-z])[A-Za-z0-9_]*(?:(?:['\u2019]+|-)[A-Za-z0-9_]+)*|\d+(?:[.,]\d+)*|\s+|[\s\S]""",
)
private val HYPHEN_WORD_RE = Regex("^(?:[0-9]+(?=[A-Za-z])|[A-Za-z])[A-Za-z0-9_]*(?:(?:['\u2019]+|-)[A-Za-z0-9_]+)*$")
private val LEFT_TOKEN_RE = Regex("\\s+|[।?!,;:]|[^\\s।?!,;:]+")

private fun isWs(s: String): Boolean {
    if (s.isEmpty()) return false
    for (c in s) if (!c.isWhitespace()) return false
    return true
}

private fun isDeva(c: Char) = c in '\u0900'..'\u097F'
private fun isDevl(c: Char) = c in '\u0900'..'\u0963' || c in '\u0971'..'\u097F'
private val NE_ABBREV = setOf("डा", "प्रा", "ई", "रू", "रु", "सं", "पं", "नं", "पृ", "स्व")
private val DOTTED_DEVL_RE = Regex("^[\\u0900-\\u0963\\u0971-\\u097F]+(?:\\.[\\u0900-\\u0963\\u0971-\\u097F]+)+$")

private fun isNepaliAbbrev(run: String): Boolean =
    run.isNotEmpty() && (run in NE_ABBREV || DOTTED_DEVL_RE.matches(run))

/** s14 informal typing: collapse 3+ repeated ASCII letter runs to one character (paraaaa -> para, merooo -> mero). */
fun normRoman(w: String): String = NORM_RUN_RE.replace(w, "$1")

private val EN_V_SUFFIXES = listOf(
    "ive", "ice", "ve", "ves", "ved", "ving", "ver", "vers", "very", "vel", "vey",
    "ment", "tion", "sion", "ble", "ous", "ity", "ize", "ise", "vent", "view",
)
private val EN_V_PREFIXES = listOf(
    "over", "ever", "very", "video", "visit", "value", "valid", "verify",
    "virtual", "visual", "virus", "voice", "vote",
)
private val EN_V_CLUSTERS = listOf("lv", "nv", "cv", "dv", "vl", "vr", "vt")
private val EN_COMP2_SUFFIXES = listOf(
    "tion", "sion", "ment", "ness", "able", "ible", "ical", "ious", "eous",
    "tial", "cial", "ual", "ist", "ism", "ity", "ive", "ize", "ise", "ing",
    "ous", "ful", "less", "ship", "ward",
)
private const val COMP2_MIN_FREQ = 50

private fun isEnglishVWord(w: String): Boolean {
    val al = w.lowercase()
    return EN_V_SUFFIXES.any { al.endsWith(it) } ||
        EN_V_PREFIXES.any { al.startsWith(it) } ||
        EN_V_CLUSTERS.any { it in al }
}

private fun isEnglishComp2(rl: String): Boolean = EN_COMP2_SUFFIXES.any { rl.endsWith(it) }

/** Cap 3+ repeated ASCII letter runs to two characters to preserve Nepali digraphs/geminates (aaako -> aako, pakkka -> pakka). */
fun normRoman2(w: String): String = NORM_RUN_RE.replace(w, "$1$1")

private fun hasNonTrailingRun3(w: String): Boolean = NORM_NON_TRAIL_RUN_RE.containsMatchIn(w)

/** s14 chat conventions (ye->ya, te->tya, v->bh, -ey->-e, eo->yo, 6->chh/chha, -Cw->-Ca, digit-suffix) so the model can score words typed the way people text. */
fun altRoman(w: String): String {
    val numMatch = NEPALI_NUM_WORD_RE.matchEntire(w)
    if (numMatch != null) {
        val rawSuf = numMatch.groupValues[2].lowercase()
        val suf = when (rawSuf) {
            "wota" -> "wata"
            "wotai" -> "watai"
            else -> rawSuf
        }
        return NEPALI_NUM_WORDS[numMatch.groupValues[1][0]]!! + suf
    }
    var a = w
    if (a.lowercase() in NEPALI_6_EXCL) return a
    if ('6' in a && a.any { it in 'a'..'z' || it in 'A'..'Z' }) {
        a = ALT_SIX_RE.replace(a, "chh")
        a = ALT_SIX_N_RE.replace(a, "chha")
        a = ALT_SIX_TRAIL_RE.replace(a, "$1chha")
    }
    if (a.length >= 3 && TRAIL_VV_RE.containsMatchIn(a)) {
        a = a.dropLast(1)
    }
    if (a.length >= 4) {
        a = ALT_TE_RE.replace(ALT_YE_RE.replace(a, "ya"), "tya")
        if (!isEnglishVWord(a)) a = ALT_VH_RE.replace(a, "bh")
        a = ALT_IRAKHE_RE.replace(a, "irahe").replace("eo", "yo")
        a = ALT_NUBHAKO_RE.replace(ALT_IYENA_RE.replace(ALT_AYERA_RE.replace(a, "$1aera"), "$1iena$2"), "nubhaek$1")
    }
    if (a.length >= 3) {
        a = ALT_EY_RE.replace(a, "$1e")
        a = ALT_AY_AE_RE.replace(a, "$1e")
        if (a.any { it in "aeiou" }) a = ALT_CONS_W_RE.replace(a, "$1a")
    }
    return a
}

private const val FSM_CONS = "कखगघङचछजझञटठडढणतथदधनपफबभमयरलवशषसहळ"
private const val FSM_IV = "अआइईउऊऋएऐओऔ"
private const val FSM_M = "ािीुूृेैोौॉ"
private val FSM_OK = mapOf('^' to "CV", 'C' to "CMHNXZV", 'V' to "CNXV", 'M' to "CNXV", 'H' to "CJ", 'J' to "C", 'N' to "CV", 'X' to "CV", 'Z' to "CMHN", 'O' to "CVO")

/** Devanagari orthotactic FSM - beam candidates must be well-formed. */
internal fun fsmOk(w: String): Boolean {
    var p = '^'
    var prevVf = 0
    for (c in w) {
        val k = when {
            FSM_CONS.indexOf(c) >= 0 -> 'C'
            FSM_IV.indexOf(c) >= 0 -> 'V'
            FSM_M.indexOf(c) >= 0 -> 'M'
            c == '्' -> 'H'
            c == '\u200d' -> 'J'
            c == 'ं' || c == 'ँ' -> 'N'
            c == 'ः' -> 'X'
            c == '़' -> 'Z'
            else -> 'O'
        }
        if (FSM_OK[p]!!.indexOf(k) < 0) return false
        val vf = when (c) {
            'अ' -> 1
            'इ', 'ई' -> 2
            'उ', 'ऊ' -> 3
            'ऋ' -> 4
            'ए', 'ऐ' -> 5
            'ओ', 'औ', 'ऑ' -> 6
            else -> 0
        }
        when {
            vf != 0 -> {
                if (vf == prevVf) return false
                prevVf = vf
            }
            c == 'आ' -> {
                if (prevVf == 7) return false
                prevVf = if (prevVf == 8) 7 else 8
            }
            k == 'N' -> {
                if (prevVf == 8) prevVf = 7
            }
            else -> prevVf = 0
        }
        p = k
    }
    return p != '^'
}

class HybridEngine(
    private val neural: Neural, private val lex: TlmLexiconLookup, private val direct: Map<String, List<String>>, keep: Set<String>,
    private val suffixes: List<Pair<String, String>>, private val join: Set<String>, private val p: Params = Params(),
    private val ctx: CtxScorer? = null,
    keepTiers: Map<String, Set<String>> = emptyMap(),
) {
    /** The word-frequency lexicon, shared read-only with [TextTools]. */
    val lexicon: TlmLexiconLookup get() = lex

    private val baseKeep: Set<String> = keep
    private val chatKeepWords: Set<String> = keepTiers["chat"].orEmpty()
    private val combinedKeep: Set<String> = if (chatKeepWords.isEmpty()) baseKeep else baseKeep + chatKeepWords

    @Volatile
    private var activeKeep: Set<String> = combinedKeep

    /** When enabled, Nepanglish chat slang tokens (keep_tiers.chat) stay in Latin by default on the next keystroke. */
    @Volatile
    var chatKeepEnabled: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            activeKeep = if (value) combinedKeep else baseKeep
            synchronized(this) { cache.clear() }
        }

    /** v11 spelling frequencies; null for older bundles, which then score with the lexicon alone. */
    @Volatile var freqTab: TlmFreqTab? = null

    /** Direct-table entries marked with '!' in direct_ne.tsv: Stage 2 never overrides them. */
    @Volatile var definitive: Set<String> = emptySet()

    /** Optional skeleton-bigram LM source for Phase 4 contextual reranking & next-word prediction. */
    @Volatile var bigramSource: BigramScoreSource? = null

    /** Optional zero-copy CTX1 table for Phase 4 contextual reranking & next-word prediction. */
    @Volatile var ctxTable: Ctx1Table? = null

    @Volatile private var nextWordPredictor: NextWordPredictor? = null
    @Volatile private var glideIndex: SpatialQwerty.GlideIndex? = null
    private val nwpLock = Any()
    private val glideLock = Any()
    private val suffixRomanSet: Set<String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        suffixes.mapTo(HashSet(suffixes.size * 2)) { it.first }
    }

    internal var modelFingerprint = 0L
    internal var prefixes: TlmPrefixTable? = null

    private val cache = object : LinkedHashMap<String, TlmRanked>(256, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, TlmRanked>) = size > 4000
    }
    private val whoNext = setOf("हो", "हुन्", "हुनुहुन्छ", "होइन", "छ", "छन्", "हुन्छ")
    private val pronoun = setOf("तपाईं", "तिमी", "ऊ", "यो", "त्यो", "उनी", "को")
    private val subj1p = setOf("हामी", "हामीले")
    private val subj1s = setOf("म", "मैले")
    private val subj2 = setOf("तिमी", "तिमीले")
    private val reset = setOf("ऊ", "उनी", "उसले", "उनले", "यसले", "त्यसले", "तिनीहरू", "उनीहरू", "यो", "त्यो", "तपाईं", "तपाईंले")
    private val verbish = listOf("छु", "छ", "छौं", "छौँ", "छौ", "छन्", "यो", "एँ", "ए", "ये", "यौ", "यौं", "यौँ", "एको", "थियो", "हुन्छ", "ेर", "दै", "ने", "ला", "ली", "इन्", "इयो", "ेँ", "होस्", "नुस्", "नुभयो", "नुहुन्छ", "काले", "एपछि", "सकेपछि")
    private val particles = setOf("र", "तर", "कि", "अनि", "भने", "जब", "अब", "त", "नि", "पनि", "के", "कसरी", "किन", "भोलि", "आज", "हिजो", "अहिले", "फेरि", "चाहिँ", "बिना", "लागि", "त्यसैले", "किनभने", "किनकि", "जसले", "तैपनि", "अर्थात्", "पछि", "अगाडि", "अघि", "गर्दा", "हुँदा", "भनेर")
    private val maNext = setOf("लाई", "ले", "को", "का", "बाट", "भन्दा", "सँग", "सित", "देखि", "सम्म", "प्रति")
    private val maJoinExempt = setOf("हरू", "हरु", "सम्म")
    private val maCaseSuffix = listOf("लाई", "बाट", "देखि")
    private val khanNext = setOf("man", "jana", "jane", "gaye", "gayo", "gayau", "gaya", "janxu", "jaanxu", "janchu", "janchhu", "jaanchhu", "jaanchu", "janxa", "janchha", "jaanchha", "gayeko")
    private val sangaiNot = listOf("मा", "देखि", "बाट", "सम्म", "लाई", "भन्दा", "एर")
    private val pratiNot = setOf("एक", "दुई", "तीन", "चार", "पाँच", "छ", "सात", "आठ", "नौ", "दस", "अन्तिम", "डिजिटल", "नयाँ", "अर्को", "पहिलो", "सक्कल", "छाया")
    private val bhandaNot = setOf("राम्ररी", "भनेर", "गरेर")
    private val maJoinNot = listOf("ले", "लाई", "बाट", "देखि", "सम्म", "होस्", "नुस्", "पछि")
    private val maPunct = setOf("।", "?", "!", ",", ";", "\"", "'", "“", "‘", "(", ":", "-", "—")
    private val poss = setOf("मेरो", "तिम्रो", "हाम्रो", "उसको", "यसको", "उनको", "तपाईंको", "तिनको", "उहाँको")
    private val notSubjNext = setOf("लाई", "को", "का", "की", "सँग", "बाट", "देखि", "भन्दा", "सित", "प्रति")
    private val clauseBreakPunct = setOf("।", "?", "!", ",", ";", "\"", "'", "“", "”", "‘", "’", "(", ")", ":", "-", "—")
    private val kiFemNext = setOf(
        "आमा", "दिदी", "बहिनी", "छोरी", "श्रीमती", "पत्नी", "बुहारी", "भाउजू", "भाउजु", "काकी", "माइजू", "माइजु",
        "फुपू", "फुपु", "सानीमा", "ठूलीआमा", "ठुलीआमा", "हजुरआमा", "बजै", "नातिनी", "भतिजी", "भान्जी", "साली",
        "सासू", "सासु", "नन्द", "आमाजू", "आमाजु", "प्रेमिका", "केटी", "महिला", "नारी", "स्त्री", "युवती", "बालिका",
        "रानी", "राजकुमारी", "देवी", "अभिनेत्री", "गायिका", "लेखिका", "शिक्षिका", "नेत्री", "नायिका", "छात्रा",
        "राम्री", "नराम्री", "सुन्दरी", "प्यारी", "सानी", "ठूली", "ठुली", "काली", "गोरी", "अग्ली", "होची", "मोटी",
        "पातली", "बुढी", "बूढी", "दुलही", "बेहुली", "कुमारी", "गर्भवती", "जेठी", "माइली", "माहिली", "साइली", "साहिली",
        "काइली", "काहिली", "कान्छी", "एक्ली", "बाठी", "लाटी",
        "थिइन्", "थिई", "थिईन्", "छिन्", "हुन्", "रहिछन्", "रहिछिन्", "भइन्", "भई", "भईन्", "भएकी", "गएकी", "आएकी",
        "बसेकी", "पढेकी", "लेखेकी", "देखेकी", "सुनेकी", "गरेकी", "लिएकी", "दिएकी", "बनेकी", "जन्मेकी", "जन्मिएकी",
        "हुर्केकी", "हुर्किएकी", "परेकी", "सकेकी", "पाएकी", "रहेकी",
    )
    private val kiVerb = listOf("यो", "छ", "छन्", "हो", "भो", "थियो", "छु", "छौ", "छौं", "छौँ", "एँ", "ला", "हुन्छ", "यौ", "यौं", "यौँ", "छिन्", "ेँ", "ने", "छस्", "नस्", "एस्", "इस्", "नुस्", "ओस्", "ोस्")
    private val par = setOf("पर्छ", "पर्दैन", "पर्‍यो", "पर्यो", "पर्ने", "पर्नेछ")
    private val hon = setOf("हुन्छ", "भयो", "भएको", "हुनुभयो", "हुनुहोस्", "हुनुहुन्छ", "भएन", "हुनेछ", "हुँदैन", "हुनुहुन्न", "पर्छ", "पर्दैन", "पर्‍यो", "पर्ने", "पर्नेछ")
    private val punct = setOf("।", "?", "!", ",", ";")
    private val lockWords = setOf("ma", "k", "baba", "paani", "sir")
    private val ctxPunct = setOf(",", ";", ":", "।", "?", "!")

    // ---- layer 1
    internal fun keepStemSplit(roman: String): Pair<String, String>? {
        val rl = roman.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }
        if (rl.length < 5 || rl in direct) return null
        val topLex = lex.fullWords(Keys.rkey(rl), 1).firstOrNull()
        if (topLex != null && (lex.frequency(topLex) ?: 0) >= 500) return null
        val keepSet = activeKeep
        var bestSr = ""
        var bestStem = ""
        var bestSd = ""
        for ((sr, sd) in suffixes) {
            if (rl.endsWith(sr) && rl.length - sr.length >= 3) {
                val stemR = rl.dropLast(sr.length)
                if (stemR in keepSet && (chatKeepEnabled || stemR !in direct) && sr.length > bestSr.length) {
                    bestSr = sr
                    bestStem = stemR
                    bestSd = sd
                }
            }
        }
        return if (bestSr.isNotEmpty()) bestStem to bestSd else null
    }

    internal fun lexCands(roman: String): LinkedHashMap<String, Pair<String, Int>> {
        val out = LinkedHashMap<String, Pair<String, Int>>(); val k = Keys.rkey(roman)
        val rl = roman.lowercase().filter { it in 'a'..'z' }
        val keys = ArrayList<String>(4)
        keys.add(k)
        if ("gy" in rl && 'J' in k) keys.add(k.replace("J", "gy"))
        if (rl.endsWith("oo") && !rl.endsWith("ooo") && k.endsWith("u")) {
            for (x in keys.toList()) if (x.endsWith("u")) keys.add(x.dropLast(1) + "o")
        }
        if (rl.length >= 4 && rl.endsWith("am")) {
            val ka = Keys.rkey(rl.dropLast(2) + "aun")
            if (ka.isNotEmpty() && ka !in keys) keys.add(ka)
            if (ka.endsWith("n") && ka.length > 1) {
                val kn = ka.dropLast(1)
                if (kn !in keys) keys.add(kn)
            }
        }
        if (rl.length >= 4 && rl.endsWith("em")) {
            for (altK in listOf(Keys.rkey(rl.dropLast(2) + "yaun"), Keys.rkey(rl.dropLast(2) + "en"))) {
                if (altK.isNotEmpty() && altK !in keys) keys.add(altK)
            }
        }
        for (kk in keys) {
            for (w in lex.fullWords(kk, p.nFull)) if (w !in out) out[w] = "lex" to (lex.frequency(w) ?: 0)
            for (w in lex.nnWords(Keys.nokey(kk), p.nNn)) if (w !in out) out[w] = "lex_nn" to (lex.frequency(w) ?: 0)
        }
        val topLex = lex.fullWords(k, 1).firstOrNull()
        val topLexFreq = if (topLex != null) (lex.frequency(topLex) ?: 0) else 0
        if (rl.length >= 5 && rl.endsWith("nus")) {
            val nk = Keys.rkey(rl.dropLast(3) + "nuhos")
            if (nk.isNotEmpty()) {
                val nhHits = lex.fullWords(nk, p.nFull).toMutableList()
                for (w in lex.nnWords(Keys.nokey(nk), p.nNn)) if (w !in nhHits) nhHits.add(w)
                for (w in nhHits) {
                    if (w.endsWith("नुहोस्")) {
                        val cw = w.dropLast("नुहोस्".length) + "नुस्"
                        if (cw !in out) {
                            val sf = lex.frequency(w) ?: 0
                            out[cw] = "lex" to max(lex.frequency(cw) ?: 0, sf)
                        }
                    }
                }
            }
        }
        for ((sr, sd) in suffixes) {
            if (rl.endsWith(sr) && rl.length - sr.length >= 2) {
                val stemR = rl.dropLast(sr.length)
                val sk = Keys.rkey(stemR); if (sk.isEmpty()) continue
                val dirStems = direct[stemR] ?: emptyList()
                val stems = ArrayList<String>()
                for (w in dirStems) if (w !in stems) stems.add(w)
                for (w in lex.fullWords(sk, p.nStem)) if (w !in stems) stems.add(w)
                for (w in lex.nnWords(Keys.nokey(sk), 2)) if (w !in stems) stems.add(w)
                val srk = Keys.rkey(sr)
                val promoteDirect = dirStems.isNotEmpty() && stemR.length >= 3 && rl !in direct && topLexFreq < 100
                for (st in stems) {
                    if (st in join) continue
                    if ((sd.startsWith("हरू") && (st.endsWith("हरू") || st.endsWith("हरु"))) ||
                        (st.endsWith(sd) && (srk.isEmpty() || !sk.endsWith(srk)))) continue
                    val w = st + sd
                    val dirIdx = if (promoteDirect) dirStems.indexOf(st) else -1
                    if (dirIdx >= 0) {
                        if (w !in out || out[w]!!.first != "direct") out[w] = "direct" to dirIdx
                    } else if (w !in out) {
                        val sf = lex.frequency(st) ?: 500
                        val wf = lex.frequency(w)
                        out[w] = "comp" to (if (wf != null) max(wf, sf) else sf)
                    }
                }
            }
        }
        val ks = keepStemSplit(roman)
        if (ks != null) out[ks.first + ks.second] = "keep_comp" to 0
        return out
    }

    internal fun comp2Cands(roman: String): LinkedHashMap<String, Pair<String, Int>> {
        val rl = roman.lowercase().filter { it in 'a'..'z' }; val out = LinkedHashMap<String, Pair<String, Int>>()
        if (rl.length < 9 || isEnglishComp2(rl)) return out
        for (i in 3 until rl.length - 2) for (x in lex.fullWords(Keys.rkey(rl.substring(0, i)), 2)) for (y in lex.fullWords(Keys.rkey(rl.substring(i)), 2)) {
            val mf = min(lex.frequency(x) ?: 0, lex.frequency(y) ?: 0)
            if (mf >= COMP2_MIN_FREQ && x.length >= 2 && y.length >= 2 && (x + y) !in out && fsmOk(x + y)) out[x + y] = "comp2" to mf
        }
        return out
    }

    internal fun canon(n0: String, kind: String, w: String = "", lp: Double = -99.0): String {
        if (kind == "keep_comp" || kind == "direct") return n0 // s21: Pragya chandrabindu forms are canonical
        if (n0 == "गरो") return "गाह्रो"
        val mr = IRAHE_RE.find(n0)
        if (mr != null && IRAHE_ROMAN.containsMatchIn(w)) return mr.groupValues[1] + "को " + mr.groupValues[2] // s14: lagirahechha -> लागिरहेको छ
        val wl = w.lowercase()
        if (wl == "sorry" && n0 == "सोरी") return "सरी"
        var n = if (n0.contains("उन्छ")) UNCHH_RE.replace(n0, "उँछ\$1") else n0
        if (n.startsWith("तपाईँ")) return "तपाईं" + n.substring(5)
        if (n.startsWith("तपाई") && !n.startsWith("तपाईं") && !n.startsWith("तपाईँ")) return "तपाईं" + n.substring(4)
        val mye = MYE_RE.find(n)
        if (mye != null) { // s12: खायेर -> खाएर (ties go to the standard form)
            val alt = mye.groupValues[1] + "ए" + mye.groupValues[2]
            if ((lex.frequency(alt) ?: 0) >= (lex.frequency(n) ?: 0)) n = alt
        }
        if (n.endsWith("द्") && (lex.frequency(n.dropLast(1)) ?: 0) >= 2 * (lex.frequency(n) ?: 0) && (lex.frequency(n.dropLast(1)) ?: 0) >= 200) n = n.dropLast(1)
        if (HRU_ENDS.any { wl.endsWith(it) } && n.length >= 5 && n.contains("हरु")) n = HRU_RE.replace(n, "हरू\$1")
        if ((LONG_VOWEL_HINTS.any { wl.contains(it) } || NASAL_CLUSTER_RE.containsMatchIn(wl)) && lp > -1.8) return n
        if (wl.contains("sh") && (n.contains("श") || n.contains("ष")) && lp > -1.2) return n
        val alt = lex.snapWord(Keys.hdkey(n))
        val altFreq = if (alt != null) lex.frequency(alt) else null
        return if (alt != null && alt != n && altFreq != null && altFreq >= p.snapMin && (lex.frequency(n) ?: 0) < p.snapRatio * altFreq) alt else n
    }

    private fun b(f: Int) = if (f >= p.fmin) p.lam * ln1p(f.toDouble()) + p.mu - (if (f <= p.genMax) p.genPen else 0.0) else p.oov

    /** neural-agreement gate: lexicon/morphology candidates far below the model's best log-prob get no free frequency boost */
    private fun gate(n: String, kind: String, lp: Double, mx: Double, bk: String?, rkW: String?, hasStrongLex: Boolean): Double {
        var g = 0.0
        if (p.gateK != 0.0 && (kind == "lex" || kind == "lex_nn" || kind == "comp" || kind == "comp2")) {
            g = p.gateK * maxOf(0.0, (mx - lp) - p.gateD)
            if (bk != null && Keys.hdkey(n) == bk) g *= p.gateHm
        }
        if (kind == "beam" && rkW != null && lex.frequency(n) != null && !(hasStrongLex && Keys.dkey(n) != rkW) && Keys.dkey(n) != rkW) {
            g += 1.2 * maxOf(0.0, (mx - lp) - 2.4)
        }
        return g
    }

    /** s35 multi-word split-only shield: never fires on single-word inputs or direct full-word lexicon hits */
    private fun shield(n: String, kind: String, f: Int, pr: Double, lp: Double, mx: Double, sent: Boolean): Double {
        if (!sent || p.shTau.isNaN() || kind == "direct" || pr <= 0.0 || (mx - lp) <= p.shTau) return pr
        val lexFreq = lex.frequency(n)
        val inLex = lexFreq != null
        val lock = if (p.shLock.isNaN()) 15.0 else p.shLock
        return if ((!inLex && (kind == "comp" || kind == "comp2")) || (f < 15 && (mx - lp) > maxOf(p.shTau, 2.2) && !(inLex && lexFreq.toDouble() >= lock))) pr * p.shAtt else pr
    }

    private fun prior(w: String, kind: String, f: Int, lp: Double, rkW: String?, hasStrongLex: Boolean): Double = when (kind) {
        "beam" -> {
            val wf = lex.frequency(w)
            if (wf != null && !(hasStrongLex && rkW != null && Keys.dkey(w) != rkW)) b(wf) else p.oov + (if (lp >= p.confLp) p.oovConf else 0.0)
        }
        "direct" -> p.direct - p.directStep * f + (if (lp < p.dfloor) p.dfloor - lp else 0.0) // s14: a curated entry cannot be sunk by an overconfident model
        "comp2" -> b(f) - p.comp2Pen
        "lex" -> b(f)
        "lex_nn" -> b(f) - p.nnPen
        "comp" -> {
            val wf = lex.frequency(w)
            if (wf != null) b(wf) else b(f) - p.compPen
        }
        "keep_comp" -> p.direct
        else -> 0.0
    }

    private class E(var kind: String, var f: Int, var lp: Double?)

    private fun cacheKey(lang: String, sent: Boolean, w: String) = "$lang|${if (sent) 1 else 0}|$w"

    /**
     * Ranked candidates (word, score, kind), best first, for ONE roman word.
     */
    @Synchronized
    fun rankWord(roman: String, topn: Int = 5, lang: String = "ne", sent: Boolean = false): TlmRanked {
        val rl = roman.lowercase()
        val w1 = normRoman(rl)
        val w2 = normRoman2(rl)
        var w = w1
        var elongAlt: String? = null
        if (w2 != w1 && lang == "ne") {
            if ((direct.containsKey(w2) && !direct.containsKey(w1)) || (!direct.containsKey(w1) && hasNonTrailingRun3(rl))) {
                w = w2
                elongAlt = w1
            } else {
                w = w1
                elongAlt = w2
            }
        }
        if (lang == "ne") {
            val sp = splitNepaliNumSuf(w)
            if (sp != null) {
                val (digits, suf) = sp
                val prefix = digits.map { "०१२३४५६७८९"[it - '0'] }.joinToString("")
                val mapped = NEPALI_NUM_SPLIT_MAP[suf]
                if (mapped != null) return listOf(Triple(prefix + mapped, 0.0, "direct"))
                return rankWord(suf, topn, lang, sent).map { Triple(prefix + it.first, it.second, it.third) }
            }
            if (NEPALI_NUM_WORD_RE.matches(w) && !direct.containsKey(w)) {
                return rankWord(altRoman(w), topn, lang, sent)
            }
            if (NEPALI_6_RE.matches(w) && w !in NEPALI_6_EXCL && !direct.containsKey(w)) {
                val a = altRoman(w)
                if (a != w) return rankWord(a, topn, lang, sent)
            }
        }
        val ck = if (elongAlt != null) "${cacheKey(lang, sent, w)}|$elongAlt" else cacheKey(lang, sent, w)
        val hit = cache[ck]
        if (hit != null) return hit.take(topn)
        val precomputed = if (lang == "ne" && elongAlt == null && keepStemSplit(w) == null) prefixes?.lookup(w, sent) else null
        val res = precomputed ?: rank(w, lang, sent, elongAlt)
        cache[ck] = res
        return res.take(topn)
    }

    private fun rank(w: String, lang: String, sent: Boolean, elongAlt: String? = null): TlmRanked {
        val e = neural.encode(w, lang)
        val activeAlts = ArrayList<Pair<String, Any>>()
        val pool = LinkedHashMap<String, E>()
        var mx = -1e9
        var forceBeam = false
        var needsBeam = false
        try {
            if (lang == "ne") {
                for ((n, kf) in lexCands(w)) pool[n] = E(kf.first, kf.second, if (kf.first == "keep_comp") 0.0 else null)
                (direct[w] ?: emptyList()).forEachIndexed { pos, n -> val x = pool[n]; if (x != null) { x.kind = "direct"; x.f = pos } else pool[n] = E("direct", pos, null) }
                val names = pool.keys.filter { pool[it]!!.lp == null }
                if (names.isNotEmpty()) neural.score(e, names).forEachIndexed { i, s -> pool[names[i]]!!.lp = s.toDouble() }
            }
            // s14 informal-typing & elongation views: candidates from all views, lp = max(lp(w), lp(alt) - alt_pen)
            val altViews = ArrayList<String>()
            if (lang == "ne") {
                if (elongAlt != null && elongAlt != w) altViews.add(elongAlt)
                val a = altRoman(w)
                val isDirectTrailVv = direct.containsKey(w) && w.length >= 3 && TRAIL_VV_RE.containsMatchIn(w) && a == w.dropLast(1)
                if (a != w && !isDirectTrailVv && a !in altViews) altViews.add(a)
            }
            if (altViews.isNotEmpty()) {
                for (av in altViews) {
                    for ((n, kf) in lexCands(av)) if (n !in pool) pool[n] = E(kf.first, kf.second, if (kf.first == "keep_comp") 0.0 else null)
                    (direct[av] ?: emptyList()).forEachIndexed { pos, n ->
                        if (n !in pool) pool[n] = E("direct", pos, null)
                    }
                }
                val nul = pool.keys.filter { pool[it]!!.lp == null }
                if (nul.isNotEmpty()) neural.score(e, nul).forEachIndexed { i, s -> pool[nul[i]]!!.lp = s.toDouble() }
                var mxAlt = -1e9
                for (v in pool.values) mxAlt = max(mxAlt, v.lp ?: -1e9)
                for (av in altViews) {
                    if (pool.isEmpty() || mxAlt < -p.altPen || direct.containsKey(av)) {
                        val ea = neural.encode(av, lang)
                        activeAlts.add(av to ea)
                        val all = pool.keys.filter { pool[it]!!.kind != "keep_comp" }
                        if (all.isNotEmpty()) neural.score(ea, all).forEachIndexed { i, s -> val v = pool[all[i]]!!; v.lp = max(v.lp ?: -1e9, s.toDouble() - p.altPen) }
                    }
                }
            }
            for (v in pool.values) mx = max(mx, v.lp ?: -1e9)
            val thr = if (sent && !p.shBeam.isNaN()) max(p.beamThr, p.shBeam) else p.beamThr
            forceBeam = lang != "ne" || pool.isEmpty()
            val needMinPool = !sent && pool.size < 3
            needsBeam = forceBeam || needMinPool || mx < thr
            if (needsBeam) {
                if (lang == "ne") {
                    val c2 = comp2Cands(w).filter { it.key !in pool }
                    for ((n, kf) in c2) pool[n] = E(kf.first, kf.second, null)
                    if (c2.isNotEmpty()) { val names = c2.keys.toList(); neural.score(e, names).forEachIndexed { i, s -> pool[names[i]]!!.lp = s.toDouble() } }
                }
                val addW = ArrayList<String>()
                for ((n, lp) in neural.beam(e, p.k)) {
                    val x = pool[n]
                    if (x != null) {
                        x.lp = if (activeAlts.isNotEmpty()) max(x.lp ?: -1e9, lp.toDouble()) else lp.toDouble()
                    } else if (fsmOk(n)) {
                        pool[n] = E("beam", 0, lp.toDouble()); addW.add(n)
                    }
                }
                for ((_, ea) in activeAlts) {
                    val addA = ArrayList<String>()
                    for ((n, lp) in neural.beam(ea, p.k)) {
                        val x = pool[n]
                        if (x != null) {
                            x.lp = max(x.lp ?: -1e9, lp.toDouble() - p.altPen)
                        } else if (fsmOk(n)) {
                            pool[n] = E("beam", 0, lp.toDouble() - p.altPen); addA.add(n)
                        }
                    }
                    if (addA.isNotEmpty()) neural.score(e, addA).forEachIndexed { i, s -> val v = pool[addA[i]]!!; v.lp = max(v.lp ?: -1e9, s.toDouble()) }
                    if (addW.isNotEmpty()) neural.score(ea, addW).forEachIndexed { i, s -> val v = pool[addW[i]]!!; v.lp = max(v.lp ?: -1e9, s.toDouble() - p.altPen) }
                }
            }
        } finally {
            for ((_, ea) in activeAlts) neural.releaseEnc(ea)
            neural.releaseEnc(e)
        }
        // Both sentence modes can reuse this exact pool only when they agree on whether to run beam search.
        // Apply the shield separately.
        if (lang == "ne") {
            val otherThr = if (!sent && !p.shBeam.isNaN()) max(p.beamThr, p.shBeam) else p.beamThr
            val otherNeedMinPool = sent && pool.size < 3
            if (needsBeam == (forceBeam || otherNeedMinPool || mx < otherThr)) {
                cache[cacheKey(lang, !sent, w)] = rankPool(w, lang, !sent, pool)
            }
        }
        return rankPool(w, lang, sent, pool)
    }

    private fun rankPool(w: String, lang: String, sent: Boolean, pool: Map<String, E>): TlmRanked {
        val best = LinkedHashMap<String, Pair<Double, String>>()
        var gmx = -1e9; var gbn: String? = null; var hasStrongLex = false; var hasShortNasal = false; var isChhu = false
        for ((n, x) in pool) {
            val l = x.lp ?: -1e9; if (l > gmx) { gmx = l; gbn = n }
            if (lang == "ne" && x.kind == "lex" && x.f >= 500 && l >= -1.8) hasStrongLex = true
            if (lang == "ne" && x.kind == "lex" && x.f >= 50 && !n.contains("ाँ") && (n.contains("ं") || n.contains("ण्ड") || n.contains("न्द"))) hasShortNasal = true
            if (lang == "ne" && (n.endsWith("छु") || n.endsWith("उन्छु"))) isChhu = true
        }
        val ft = if (lang == "ne") freqTab else null
        hasShortNasal = hasShortNasal && !w.contains("aa") && NASAL_RE.containsMatchIn(w)
        isChhu = isChhu && (w.endsWith("chhu") || w.endsWith("xu"))
        val gbk = gbn?.let { Keys.hdkey(it) }; val rkW = if (lang == "ne") Keys.rkey(w) else null; gmx = maxOf(gmx, -25.0)
        for ((n, x) in pool) {
            val l = x.lp ?: -1e9
            val m = if (lang == "ne") canon(n, x.kind, w, l) else n
            val fEff = if (lang == "ne" && w == "pani" && n == "पानी" && x.kind == "direct" && x.f == 0) 1 else x.f
            var sc = if (ft != null && x.kind != "direct" && x.kind != "keep_comp") {
                val lf = ft.logf(n)
                l + p.ftOff + (if (!lf.isNaN()) p.ftLam * lf else if (x.kind == "comp" && x.f >= p.ftCmin) p.ftCmp else p.ftUnk) + (if (lex.frequency(n) != null) p.ftLex else 0.0) - p.ftGate * maxOf(0.0, gmx - l - p.ftGap)
            } else {
                // inside a sentence a curated entry leaves room for the context scorer
                val pr = prior(n, x.kind, fEff, l, rkW, hasStrongLex) + (if (sent && x.kind == "direct") p.directSent - p.direct else 0.0)
                l + (if (lang == "ne") shield(n, x.kind, fEff, pr, l, gmx, sent) else pr) - (if (lang == "ne") gate(n, x.kind, l, gmx, gbk, rkW, hasStrongLex) else 0.0)
            }
            if (lang == "ne") {
                if (hasShortNasal && n.contains("ाँ")) sc -= 1.2
                if (isChhu) { if (m.endsWith("छु")) sc += 3.0 else if (m.endsWith("ला")) sc -= 8.0 }
                if (x.kind != "direct" && gbn != null && n != gbn && w.contains("b") && !w.contains("v") && !w.contains("w") && gbn.drop(1).contains("ब") && !gbn.drop(1).contains("व") && n.drop(1).contains("व") && !n.drop(1).contains("ब") && gmx > -0.65 && (gmx - l) > 1.2 && x.f < 100) sc -= 2.0 * (gmx - l)
            }
            val cur = best[m]; if (cur == null || sc > cur.first) best[m] = sc to x.kind
            if (m != n) {
                val curN = best[n]
                if (curN == null || sc - 0.15 > curN.first) best[n] = (sc - 0.15) to x.kind
            }
        }
        if (lang == "ne" && !sent && best.isNotEmpty()) {
            var tw: String? = null
            var ts = -1e9
            for ((k, v) in best) if (v.first > ts) { ts = v.first; tw = k }
            if (tw != null && tw.contains('\u0901')) {
                val altNas = tw.replace('\u0901', '\u0902')
                if (altNas !in best) best[altNas] = (ts - 0.85) to "alt"
            }
        }
        return best.map { Triple(it.key, it.value.first, it.value.second) }.sortedByDescending { it.second }.take(12)
    }

    /** IME chips */
    fun candidates(word: String, n: Int = 5, lang: String = "ne") = rankWord(word, n, lang).map { it.first }

    private fun isWord(t: String): Boolean {
        if (!WORD_RE.matches(t)) return false
        val norm = t.replace('\u2019', '\'')
        if (keepsLatin(t)) return false
        if (norm.any { it.isDigit() } && !((NEPALI_6_RE.matches(norm) && norm.lowercase() !in NEPALI_6_EXCL) || isNepaliNumSuf(norm) || keepStemSplit(norm) != null)) return false
        return true
    }

    private fun expandTokens(toks: List<String>): List<String> {
        val out = ArrayList<String>(toks.size)
        for (t in toks) {
            if ('-' in t && HYPHEN_WORD_RE.matches(t) && !keepsLatin(t)) {
                val parts = t.split('-')
                for ((j, part) in parts.withIndex()) {
                    if (j > 0) out.add("-")
                    out.add(part)
                }
            } else {
                out.add(t)
            }
        }
        return out
    }

    internal fun englishClauseIndices(toks: List<String>, keepSet: Set<String> = activeKeep): Set<Int> {
        class SpanItem(val idx: Int, val key: String, val isC: Boolean, val isF: Boolean, val isSig: Boolean)
        val preserved = HashSet<Int>()
        val span = ArrayList<SpanItem>()

        fun flush() {
            val n = span.size
            if (n < 2) {
                span.clear()
                return
            }
            var condA = false
            var funcCnt = 0
            var sigCnt = 0
            val distinctSig = HashSet<String>()
            for (j in 0 until n) {
                val item = span[j]
                if (item.isC && ((j > 0 && span[j - 1].isSig) || (j + 1 < n && span[j + 1].isSig))) {
                    condA = true
                }
                if (item.isF) funcCnt++
                if (item.isSig) {
                    sigCnt++
                    distinctSig.add(item.key)
                }
            }
            val condB = funcCnt >= 1 && distinctSig.size >= 2 && sigCnt * 5 >= n * 2
            if (condA || condB) {
                for (item in span) preserved.add(item.idx)
            }
            span.clear()
        }

        for ((i, t) in toks.withIndex()) {
            val isBoundary = t == "." || t == "?" || t == "!" || t == "।" || t == "॥" ||
                '\n' in t || '\r' in t || t.any { isDeva(it) }
            if (isBoundary) {
                flush()
                continue
            }
            if (!EN_CLAUSE_WORD_RE.matches(t)) continue
            val key = t.replace('\u2019', '\'').lowercase().trimEnd('\'')
            if (key.isEmpty()) continue
            if (key in EN_CLAUSE_VETO) {
                flush()
                continue
            }
            val isC = '\'' in key && EN_CONTRACTION_RE.matches(key)
            val isF = key in EN_CLAUSE_FUNC
            var isK = key in keepSet
            if (!isK && '-' in key) {
                val stripped = key.replace("-", "")
                if (stripped.isNotEmpty() && stripped in keepSet) isK = true
            }
            span.add(SpanItem(i, key, isC, isF, isF || isK || isC))
        }
        flush()
        return preserved
    }

    internal fun englishClauseTokens(text: String, keepSet: Set<String> = activeKeep): List<String> {
        val toks = expandTokens(TOKEN_RE.findAll(text).map { it.value }.toList())
        val enIdx = englishClauseIndices(toks, keepSet)
        return toks.withIndex().filter { it.index in enIdx }.map { it.value }
    }

    // ---- layer 3
    @Synchronized
    fun analyze(text: String, byakaran: Boolean = true, lang: String = "ne"): List<Seg> {
        val toks = expandTokens(TOKEN_RE.findAll(text).map { it.value }.toList()); val segs = ArrayList<Seg>(); val ranked = HashMap<Int, TlmRanked>()
        val enIdx = englishClauseIndices(toks)
        // v11: numbers and Latin words around a word are context too, and a word on its own has no context to rescore it with
        val sent = toks.withIndex().count { (i, t) -> (i !in enIdx && isWord(t)) || (freqTab != null && (t[0] in '0'..'9' || t[0] in 'a'..'z' || t[0] in 'A'..'Z')) } >= 2
        for ((i, t) in toks.withIndex()) {
            when {
                i !in enIdx && isWord(t) -> {
                    val r = rankWord(t, 5, lang, sent); ranked[segs.size] = r
                    val o = r.firstOrNull()?.first ?: t
                    segs.add(Seg(t, o, true, listOf(o) + r.map { it.first }.filter { it != o }, lex.frequency(o) == null))
                }
                NUM_RE.matches(t) && lang == "ne" -> segs.add(Seg(t, t.map { if (it.isDigit()) "०१२३४५६७८९"[it - '0'] else it }.joinToString(""), false))
                t == "." -> {
                    val nxt = toks.getOrElse(i + 1) { "" }; val prev = prevOf(segs, segs.size)
                    val isDanda = (nxt.isEmpty() || isWs(nxt)) && prev.isNotEmpty() && isDevl(prev.last()) && !isNepaliAbbrev(prevNonWsRun(segs))
                    segs.add(Seg(t, if (isDanda) "।" else t, false))
                }
                else -> segs.add(Seg(t, t, false))
            }
        }
        if (!byakaran || lang != "ne") return segs
        if (ctx != null && ranked.isNotEmpty() && (sent || freqTab == null)) ctxPass(segs, ranked)
        agree(segs)
        return joinSegs(segs).res
    }

    private class Joined(val res: ArrayList<Seg>, val where: HashMap<Int, Int>, val head: HashMap<Int, Int>)

    /** Padayog / Padabiyog joining (mirrors Transliterator._join): where[i] = joined piece of segment i, head[k] = first segment of piece k */
    private fun joinSegs(segs: List<Seg>): Joined {
        val res = ArrayList<Seg>(); val where = HashMap<Int, Int>(); val head = HashMap<Int, Int>()
        for ((i, g) in segs.withIndex()) {
            val n = res.size
            if (p.joinHon && g.word && g.out in hon && n >= 2 && res[n - 1].out == " " && res[n - 2].out !in join &&
                (res[n - 2].out.endsWith("नु") || (g.out in par && PAR_TAIL_RE.containsMatchIn(res[n - 2].out)))
            ) {
                res.removeAt(n - 1); val pv = res.last()
                if (!pv.out.endsWith("नु")) pv.out += "ु"
                pv.out += g.out; pv.src += " " + g.src; pv.alts = listOf(pv.out); where[i] = res.size - 1
            } else if (g.word && SAK_RE.containsMatchIn(g.out) && n >= 2 && res[n - 1].out == " " && res[n - 2].out.let { it.endsWith("ि") || it.endsWith("ी") } &&
                res[n - 2].out.length >= 4 && res[n - 2].out !in particles
            ) { // s14: थाकि सकेको -> थाकिसकेको
                res.removeAt(n - 1); val pv = res.last()
                pv.out = (if (pv.out.endsWith("ी")) pv.out.dropLast(1) + "ि" else pv.out) + g.out; pv.src += " " + g.src; pv.alts = listOf(pv.out); where[i] = res.size - 1
            } else if (g.word && g.out in join && n >= 2 && res[n - 1].out == " " && isDevl(res[n - 2].out.last()) && res[n - 2].out !in join) {
                var nxt = ""
                for (j in i + 1 until segs.size) if (!isWs(segs[j].out)) { nxt = segs[j].out; break }
                val prevOut = res[n - 2].out
                if ((g.out == "को" && prevOut in pronoun && nxt in whoNext) || (g.out == "सँग" && (prevOut == "राम्रो" || prevOut == "नराम्रो")) ||
                    (g.out == "सँगै" && (sangaiNot.any { prevOut.endsWith(it) } || prevOut in particles)) || (g.out == "तिर" && prevOut in poss) ||
                    (g.out == "प्रति" && (prevOut in pratiNot || prevOut.endsWith("एको") || prevOut.endsWith("एका") || prevOut.endsWith("एकी") || prevOut in particles)) ||
                    (g.out == "भन्दा" && (prevOut in particles || prevOut in bhandaNot || prevOut.endsWith("एर"))) ||
                    (g.out == "मा" && (prevOut in particles || maJoinNot.any { prevOut.endsWith(it) }))
                ) { res.add(g.copy()); where[i] = res.size - 1; head[res.size - 1] = i }
                else {
                    res.removeAt(n - 1); val pv = res.last(); val s = g.out
                    pv.out += s; pv.src += " " + g.src; pv.alts = listOf(pv.out) + pv.alts.drop(1).map { a -> a + s }; where[i] = res.size - 1
                }
            } else { res.add(g.copy()); where[i] = res.size - 1; head[res.size - 1] = i }
        }
        return Joined(res, where, head)
    }

    private fun ctxSeq(res: List<Seg>, V: Map<String, Int>): Triple<List<Int>, List<Int>, Map<Int, Int>> {
        val ids = ArrayList<Int>(); val sid = ArrayList<Int>(); val pos = HashMap<Int, Int>(); var s = 0; var fresh = true
        for ((k, g) in res.withIndex()) {
            val p = g.out
            if (isWs(p)) { if (p.contains('\n') && !fresh) { s++; fresh = true }; continue }
            val t: Int = when {
                p in ctxPunct -> V[p]!!
                p[0] in "0123456789०१२३४५६७८९" -> V["<num>"]!!
                p[0] in 'A'..'Z' || p[0] in 'a'..'z' -> V["<lat>"]!!
                isDevl(p[0]) -> V[p] ?: 1
                else -> continue
            }
            if (fresh) { ids.add(V["<bos>"]!!); sid.add(s); fresh = false }
            pos[k] = ids.size; ids.add(t); sid.add(s)
            if (p == "।" || p == "?" || p == "!") { s++; fresh = true }
        }
        return Triple(ids, sid, pos)
    }

    /** Stage 2: sequential left-to-right contextual rescoring of ambiguous words (mirrors Hybrid._ctx) */
    private fun ctxPass(segs: ArrayList<Seg>, ranked: Map<Int, TlmRanked>) {
        val cx = ctx ?: return; val V = cx.vocab
        var cClone: ArrayList<Seg>? = null; var cJn: Joined? = null; var cSeq: Triple<List<Int>, List<Int>, Map<Int, Int>>? = null
        for (i in ranked.keys.sorted()) {
            val cands = ranked[i]!!
            val tlo = segs[i].src.lowercase()
            if (cands.size < 2 || tlo in lockWords) continue
            val dlo = direct[tlo]
            if (dlo != null && tlo in definitive && cands[0].first == dlo[0]) continue
            val top = cands[0].second
            val cs = if (cands[0].first in join) {
                val all = cands.filter { top - it.second <= p.ctxMargin }.take(5)
                if (all.none { it.first !in join }) continue
                all
            } else {
                cands.filter { top - it.second <= p.ctxMargin && it.first !in join }.take(5)
            }
            if (cs.size < 2) continue
            if (cClone == null) {
                val cl = ArrayList(segs.map { it.copy() }); agree(cl)
                val j = joinSegs(cl)
                cClone = cl; cJn = j; cSeq = ctxSeq(j.res, V)
            }
            var jn = cJn!!; var seq = cSeq!!; var own = cClone[i].out
            if (own in join) {
                val tmp = ArrayList(cClone.map { it.copy() })
                val nonJoin = cs.firstOrNull { it.first !in join }
                if (nonJoin != null) tmp[i].out = nonJoin.first
                jn = joinSegs(tmp); seq = ctxSeq(jn.res, V); own = tmp[i].out
            }
            val k = jn.where[i] ?: continue
            if (jn.head[k] != i) continue
            val ro = jn.res[k].out
            val suffix = if (ro.startsWith(own)) ro.substring(own.length) else ""
            val (ids, sid, pos) = seq; val pp = pos[k] ?: continue
            val win = IntArray(11) { idx -> val o = idx - 5; if (o == 0) 2 else { val q = pp + o; if (q in ids.indices && sid[q] == sid[pp]) ids[q] else 0 } }
            val cid = IntArray(cs.size) { V[cs[it].first + suffix] ?: 1 }
            val known = cid.indices.filter { cid[it] != 1 }; if (known.isEmpty()) continue
            val lg = cx.score(win, cid)
            val temp = if (p.ctxTemp > 0.0) p.ctxTemp else 1.0
            val slg = DoubleArray(cs.size) { lg[it].toDouble() / temp }
            val mx = known.maxOf { slg[it] }
            val z = mx + ln(known.sumOf { exp(slg[it] - mx) })
            val lp = DoubleArray(cs.size) {
                if (cid[it] != 1) {
                    val v = slg[it] - z
                    if (!p.ctxMinLp.isNaN()) max(v, p.ctxMinLp) else v
                } else {
                    Double.NaN
                }
            }
            val floor = lp.filter { !it.isNaN() }.min() - p.ctxUnk
            val sc = DoubleArray(cs.size) { cs[it].second + p.ctxBeta * (if (lp[it].isNaN()) floor else lp[it]) }
            var bi = 0; for (j in 1 until cs.size) if (sc[j] > sc[bi]) bi = j
            val g = segs[i]
            if (cs[bi].first != g.out) {
                g.out = cs[bi].first; g.alts = listOf(g.out) + cands.map { it.first }.filter { it != g.out }; g.low = lex.frequency(g.out) == null
                cClone = null; cJn = null; cSeq = null
            }
        }
    }

    /** previous non-space piece; a newline counts as a sentence start */
    private fun prevOf(segs: List<Seg>, i: Int): String {
        for (j in i - 1 downTo 0) { val o = segs[j].out; if (o.contains('\n')) return ""; if (!isWs(o)) return o }
        return ""
    }

    private fun prevNonWsRun(segs: List<Seg>): String {
        var start = segs.size
        while (start > 0 && segs[start - 1].out.isNotEmpty() && !isWs(segs[start - 1].out)) start--
        if (start == segs.size) return ""
        val sb = StringBuilder()
        for (j in start until segs.size) sb.append(segs[j].out)
        return sb.toString()
    }

    private fun nextOut(segs: List<Seg>, i: Int): String {
        for (j in i + 1 until segs.size) if (!isWs(segs[j].out)) return segs[j].out
        return ""
    }

    private fun nextSrc(segs: List<Seg>, i: Int): String {
        for (j in i + 1 until segs.size) { if (isWs(segs[j].out)) continue; return if (segs[j].word) segs[j].src.lowercase() else "" }
        return ""
    }

    private fun nextMa(segs: List<Seg>, i: Int): Boolean {
        for (j in i + 1 until segs.size) { if (isWs(segs[j].out)) continue; return segs[j].word && segs[j].src.lowercase() == "ma" }
        return false
    }

    /** subject-verb agreement (हामी ..छौं / तिमी ..छौ / म ..एँ), म/मा, कि vs की and the other s14 spelling rules (mirrors Transliterator._agree) */
    private fun agree(segs: List<Seg>) {
        fun freqOf(w: String): Int = lex.frequency(w) ?: 0
        var subj: String? = null; var teach = false; var lastSubj = -9
        for ((i, g) in segs.withIndex()) {
            var t = g.out
            fun put(v: String) {
                g.out = v
                if (v != t) g.alts = listOf(v) + g.alts.filter { it != v }
                t = v
            }
            val srcL = if (g.word) g.src.lowercase() else ""
            if (g.word && srcL == "ma" && (t == "म" || t == "मा")) {
                val prev = prevOf(segs, i); val nx = nextOut(segs, i)
                put(if (!(prev.endsWith("एको") && (nx == "धन्यवाद" || nx == "आभारी")) &&
                    (nx in maNext || nx == "र" || prev == "" || prev in maPunct || prev in particles || (prev in join && prev !in maJoinExempt) || maCaseSuffix.any { prev.endsWith(it) } || verbish.any { prev.endsWith(it) })) "म" else "मा")
            }
            if (g.word && PARA_RE.matches(normRoman(srcL)) && (t == "पर" || t == "परा" || t == "पार" || t == "पारा")) { // s14: "para ma" (manner, पारा) vs "alik para" (far, पर)
                var ns: Seg? = null
                for (j in i + 1 until segs.size) if (!isWs(segs[j].out)) { ns = segs[j]; break }
                if (ns != null && ns.word && ns.src.lowercase() == "ma") put("पारा")
            }
            if (g.word && srcL == "khana" && (t == "खाना" || t == "खान") && nextSrc(segs, i) in khanNext) put("खान") // s14: चिया खान गयौं
            if (g.word && srcL == "baba" && t == "बाबा" && prevOf(segs, i) == "र") put("बुबा")
            if (g.word && srcL == "pani" && (t == "पनि" || t == "पानी")) {
                val prev = prevOf(segs, i); val nxt = nextOut(segs, i)
                if ((prev in PANI_PREV && nxt in PANI_NEXT) || (prev in PANI_PREV2 && nxt in PANI_NEXT2)) put("पानी")
            }
            if (!g.word) { if (t in punct || t.contains('\n')) { subj = null; teach = false }; continue }
            if (t.startsWith("शिक्षक") || t.startsWith("गुरु") || t.startsWith("मास्टर")) teach = true
            if (teach && t.startsWith("पठाउ")) put("पढाउ" + t.substring(4))
            if (t == "र" && subj == "1s" && lastSubj == i - 2) { subj = "1p"; continue } // s14: "ma ra mera sathi ..." = we
            if (t in subj1p) { subj = "1p"; lastSubj = i; continue }
            if (t in subj1s) { subj = "1s"; lastSubj = i; continue }
            if (t in subj2) { subj = "2"; lastSubj = i; continue }
            if (t in reset) { if (nextOut(segs, i) !in notSubjNext) subj = null; continue }
            if (subj == "1p" && (t.endsWith("छौ") || t.endsWith("यौ") || t.endsWith("ेनौ"))) g.out = t + "ँ"
            else if (subj == "2" && (t.endsWith("छौं") || t.endsWith("यौं") || t.endsWith("ेनौं") || t.endsWith("छौँ") || t.endsWith("यौँ") || t.endsWith("ेनौँ"))) g.out = t.dropLast(1)
            else if (subj == "1s" && t.endsWith("ए") && freqOf(t) >= 3 && freqOf(t + "ँ") >= 1) g.out = t + "ँ"
            else if ((subj == "1s" || nextMa(segs, i)) && t.length >= 3 && t.endsWith("े") && t != "ले" && freqOf(t + "ँ") >= 1 &&
                (!t.endsWith("ने") || (t[t.length - 3] != '्' && freqOf(t) < 50))
            ) g.out = t + "ँ" // s14: देखे -> देखेँ, भागे म -> भागेँ म
            else if (subj == "1s" && t.length >= 3 && t.endsWith("थे")) g.out = t + "ँ" // s14: बस्थे -> बस्थेँ
            else if (subj == "1s" && t.endsWith("ये") && freqOf(t.dropLast(2) + "एँ") >= 20) g.out = t.dropLast(2) + "एँ"
            if (t == "की" || t == "कि") {
                val prev = prevOf(segs, i); val nx = nextOut(segs, i)
                val validPrev = prev.isNotEmpty() && prev !in clauseBreakPunct && prev !in particles && prev !in join && kiVerb.none { prev.endsWith(it) }
                g.out = if (validPrev && (nx in kiFemNext || srcL == "kii" || srcL == "kee")) "की" else "कि"
            }
            if (g.out != t) g.alts = listOf(g.out) + g.alts.filter { it != g.out }
        }
    }

    private val PANI_PREV = setOf("यहाँ", "त्यहाँ", "कहाँ", "धारामा", "तातो", "चिसो", "सफा", "फोहोर")
    private val PANI_NEXT = setOf("छ", "छैन", "थियो", "थिएन", "पर्यो", "पर्‍यो", "पर्छ")
    private val PANI_PREV2 = setOf("आज", "भोलि", "हिजो", "अहिले", "त", "धेरै", "बिहानै")
    private val PANI_NEXT2 = setOf("परेन", "पर्दैन", "परिरहेको", "पर्दै")

    // ---- keyboard (IME) API --------------------------------------------------------------------------

    /** Ranked chips for the word being typed; [joins][i] is true when chip i should be glued to the previous word (Padayog). */
    class Suggestion(val words: List<String>, val joins: BooleanArray)

    private fun leftSegs(left: String): ArrayList<Seg> {
        val segs = ArrayList<Seg>()
        val toks = LEFT_TOKEN_RE.findAll(left.takeLast(160)).map { it.value }.toList().takeLast(14)
        for (t in toks) {
            when {
                t.isBlank() -> segs.add(Seg(t, if (t.contains('\n')) "\n" else t, false))
                t in punct || t == ":" -> segs.add(Seg(t, t, false))
                else -> segs.add(Seg(t, t, true))
            }
        }
        return segs
    }

    /** Context-aware suggestions for [roman] given the text [left] of the caret (mirrors analyze() on the last word). */
    @Synchronized
    fun suggest(
        left: String,
        roman: String,
        n: Int = 6,
        byakaran: Boolean = true,
        stale: (() -> Boolean)? = null,
        cancelFlagPtr: Long = 0L,
        expectedGen: Long = 0L,
    ): Suggestion {
        neural.stale = stale
        neural.cancelFlagPtr = cancelFlagPtr
        neural.expectedGeneration = expectedGen
        ctx?.let {
            it.stale = stale
            it.cancelFlagPtr = cancelFlagPtr
            it.expectedGeneration = expectedGen
        }
        try {
            return suggestInner(left, roman, n, byakaran)
        } finally {
            neural.stale = null
            neural.cancelFlagPtr = 0L
            neural.expectedGeneration = 0L
            ctx?.let {
                it.stale = null
                it.cancelFlagPtr = 0L
                it.expectedGeneration = 0L
            }
        }
    }

    private fun suggestInner(left: String, roman: String, n: Int, byakaran: Boolean): Suggestion {
        val segs = leftSegs(left); val i = segs.size
        val sent = segs.any { it.word || (freqTab != null && it.out.any { c -> c.isDigit() || c in 'a'..'z' || c in 'A'..'Z' }) }
        val first = rankWord(roman, 12, "ne", sent)
        if (first.isEmpty()) return Suggestion(emptyList(), BooleanArray(0))
        segs.add(Seg(roman, first[0].first, true, first.map { it.first }, lex.frequency(first[0].first) == null))
        val rk = HashMap<Int, TlmRanked>(); rk[i] = first
        if (byakaran) {
            if ((sent || freqTab == null) && ctx != null && (rk[i]?.size ?: 0) >= 2) ctxPass(segs, rk)
            val leftWords = ContextualReranker.extractLeftWords(left, maxWords = 4)
            if (leftWords.isNotEmpty() && first.size >= 2) {
                val basePairs = first.map { it.first to it.second }
                val reranked = ContextualReranker.rerankCandidates(
                    cands = basePairs,
                    leftContext = leftWords,
                    rightContext = null,
                    roman = roman,
                    lm = bigramSource,
                    ctxTable = ctxTable,
                )
                if (reranked.isNotEmpty() && reranked[0].first != first[0].first) {
                    val topW = reranked[0].first
                    segs[i].out = topW
                    segs[i].alts = reranked.map { it.first }
                    segs[i].low = lex.frequency(topW) == null
                }
            }
            agree(segs)
        }
        val ranked = rk[i] ?: first
        val ordered = LinkedHashSet<String>()
        ordered.add(segs[i].out); ordered.addAll(segs[i].alts); ranked.forEach { ordered.add(it.first) }
        if (ordered.size < n && roman.length >= 3) for (w in lex.completions(Keys.rkey(roman), 3)) ordered.add(w)
        val words = ordered.take(n)
        val joins = BooleanArray(words.size)
        if (byakaran && segs.size >= 3 && segs[i - 1].out == " ") for ((j, w) in words.withIndex()) {
            if (w !in join && w !in hon && !SAK_RE.containsMatchIn(w)) continue
            val clone = ArrayList(segs.map { it.copy() }); clone[i].out = w
            val jn = joinSegs(clone); val k = jn.where[i] ?: continue
            joins[j] = jn.head[k] != i
        }
        return Suggestion(words, joins)
    }

    private fun inKeepNorm(k: String): Boolean {
        if (k.isEmpty()) return false
        if (k in activeKeep) return true
        val n1 = normRoman(k)
        if (n1 != k) {
            if (n1 in activeKeep) return true
            val n2 = normRoman2(k)
            if (n2 != n1 && n2 in activeKeep) return true
        }
        return false
    }

    /** English/technical tokens (email, app, NEB ...) and English contractions/possessives stay Latin: the literal chip leads for these. */
    fun keepsLatin(t: String): Boolean {
        val k = t.replace('\u2019', '\'').lowercase().trimEnd('\'')
        if (inKeepNorm(k)) return true
        if ('-' in k) {
            if (inKeepNorm(k.replace("-", ""))) return true
        }
        if ('\'' in k && EN_CONTRACTION_RE.matches(k)) return true
        if (t.length >= 2 && t == t.uppercase() && t.any { it in 'A'..'Z' }) {
            if (k in direct) return false
            return k.length <= 4 || k.none { it == 'a' || it == 'e' || it == 'i' || it == 'o' || it == 'u' }
        }
        return false
    }

    fun transliterate(text: String, byakaran: Boolean = true): String = analyze(text, byakaran).joinToString("") { it.out }

    // ---- Phase 4: Contextual Reranker, Next-Word Prediction, Spatial Touch & Glide Typing -----------

    private fun getNextWordPredictor(): NextWordPredictor {
        nextWordPredictor?.let { return it }
        synchronized(nwpLock) {
            nextWordPredictor?.let { return it }
            val created = NextWordPredictor(lex)
            nextWordPredictor = created
            return created
        }
    }

    private fun getGlideIndex(): SpatialQwerty.GlideIndex {
        glideIndex?.let { return it }
        synchronized(glideLock) {
            glideIndex?.let { return it }
            val created = SpatialQwerty.GlideIndex.build(
                lex = lex,
                direct = direct,
                layout = SpatialQwerty.QwertyLayout.standard(),
                maxLexWords = SpatialQwerty.GLIDE_MAX_LEX_WORDS,
            )
            glideIndex = created
            return created
        }
    }

    /**
     * Top-[topK] spacebar next-word predictions given committed left Devanagari words.
     * Mirrors `transliteration#134` (`NextWordPredictor.predict_next`).
     */
    fun predictNext(leftWords: List<String>, topK: Int = 3): List<String> =
        getNextWordPredictor().predictNext(leftWords, topK, bigramSource, ctxTable)

    /**
     * 1-word retrospective disambiguation for an auto-committed previous word when [nextWord]
     * is committed. Returns the replacement word if strongly disambiguated, or `null` otherwise.
     *
     * Callers MUST NOT invoke this when the previous word was explicitly chosen by the user.
     */
    fun rerankPreviousWord(
        prevCommitted: String,
        prevRoman: String,
        prevLeftWords: List<String>,
        nextWord: String,
    ): String? {
        if (prevCommitted.isEmpty() || prevRoman.isBlank() || nextWord.isBlank()) return null
        if (keepsLatin(prevRoman)) return null
        val base = rankWord(prevRoman, 8, "ne", prevLeftWords.isNotEmpty())
        if (base.size < 2) return null
        return ContextualReranker.rerankPreviousWord(
            prevCommitted = prevCommitted,
            prevBaseCandidates = base.map { it.first to it.second },
            prevLeftContext = prevLeftWords,
            prevRoman = prevRoman,
            nextWord = nextWord,
            lm = bigramSource,
            ctxTable = ctxTable,
        )
    }

    private fun lexHitPrior(roman: String): Pair<Boolean, Double> {
        val rl = roman.lowercase()
        if (rl in direct) return true to 2.5
        if (keepsLatin(rl)) return true to 1.5
        val rk = Keys.rkey(rl)
        if (rk.isEmpty()) return false to 0.0
        val f0 = lex.fullWords(rk, 1).firstOrNull()
        if (f0 != null) {
            val f = (lex.frequency(f0) ?: 1).toDouble()
            return true to (0.20 * ln1p(f))
        }
        val nk = Keys.nokey(rk)
        val n0 = lex.nnWords(nk, 1).firstOrNull()
        if (n0 != null) {
            val f = (lex.frequency(n0) ?: 1).toDouble()
            return true to (0.15 * ln1p(f))
        }
        val n = rl.length
        if (n >= 4) {
            val start = max(2, n - 12)
            for (k in start until n - 1) {
                val suf = rl.substring(k)
                if (suf in suffixRomanSet) {
                    val stemRk = Keys.rkey(rl.substring(0, k))
                    if (stemRk.isNotEmpty()) {
                        val s0 = lex.fullWords(stemRk, 1).firstOrNull()
                        if (s0 != null) {
                            val f = (lex.frequency(s0) ?: 1).toDouble()
                            return true to (0.12 * ln1p(f))
                        }
                    }
                }
            }
        }
        return false to 0.0
    }

    /**
     * 2D QWERTY spatial touch Gaussian decoder mirroring `transliteration#135`.
     *
     * Clean-tap zero-regression guarantee: when all taps are within `eps <= 1e-4` of key centers,
     * spatial expansion is bypassed completely and standard `rankWord` + contextual reranking runs.
     */
    fun spatialDecode(
        taps: List<Pair<Double, Double>>,
        leftWords: List<String> = emptyList(),
        rightContext: String? = null,
        limit: Int = 6,
        normalized: Boolean = true,
        layout: SpatialQwerty.QwertyLayout = SpatialQwerty.QwertyLayout.standard(),
        sigmaX: Double = 0.55,
        sigmaY: Double = 0.65,
    ): List<Pair<String, Double>> {
        if (taps.isEmpty()) return emptyList()
        val kLim = max(1, limit)
        val (isClean, s0) = layout.isCleanTapSequence(taps, normalized, 1e-4)
        if (s0.isEmpty()) return emptyList()

        val leftClean = leftWords.map { it.trim() }.filter { it.isNotEmpty() }
        val rightClean = rightContext?.trim()?.takeIf { it.isNotEmpty() }
        val hasCtx = leftClean.isNotEmpty() || rightClean != null

        if (isClean) {
            if (!isWord(s0)) return listOf(s0 to 0.0)
            val base = rankWord(s0, max(kLim, 8), "ne", hasCtx).map { it.first to it.second }
            if (hasCtx && base.size >= 2) {
                return ContextualReranker.rerankCandidates(
                    cands = base,
                    leftContext = leftClean,
                    rightContext = rightClean,
                    roman = s0,
                    lm = bigramSource,
                    ctxTable = ctxTable,
                ).take(kLim)
            }
            return base.take(kLim)
        }

        val (_, maxD) = layout.nearestString(taps, normalized, sigmaX, sigmaY)
        if (!isWord(s0) && maxD <= 0.42) return listOf(s0 to 0.0)

        val hyps = SpatialQwerty.spatialKeyHypotheses(
            taps = taps,
            layout = layout,
            normalized = normalized,
            sigmaX = sigmaX,
            sigmaY = sigmaY,
            maxKeysPerTap = 3,
            maxDist = 1.65,
            beamWidth = 32,
            maxHypotheses = 28,
            minRelLp = -6.5,
        )
        if (hyps.isEmpty()) return emptyList()

        val selected = ArrayList<Pair<String, Double>>(7)
        selected.add(s0 to 0.0)
        data class LexAlt(val score: Double, val str: String, val lp: Double)
        val lexAlts = ArrayList<LexAlt>()
        for ((hStr, hLp) in hyps) {
            if (hStr == s0) continue
            val (hit, prior) = lexHitPrior(hStr)
            if (hit) lexAlts.add(LexAlt(hLp + prior, hStr, hLp))
        }
        lexAlts.sortWith(Comparator { a, b ->
            val c = b.score.compareTo(a.score)
            if (c != 0) c else a.str.compareTo(b.str)
        })
        for (i in 0 until minOf(6, lexAlts.size)) {
            selected.add(lexAlts[i].str to lexAlts[i].lp)
        }

        val spatialWeight = 1.8
        val bestByWord = HashMap<String, Pair<Double, String>>()
        for ((hStr, hLp) in selected) {
            if (!isWord(hStr)) {
                val sc = 6.0 + spatialWeight * hLp
                val old = bestByWord[hStr]
                if (old == null || sc > old.first) bestByWord[hStr] = sc to hStr
                continue
            }
            val ranked = rankWord(hStr, max(kLim, 6), "ne", hasCtx)
            for (r in ranked) {
                val sc = r.second + spatialWeight * hLp
                val old = bestByWord[r.first]
                if (old == null || sc > old.first) bestByWord[r.first] = sc to hStr
            }
        }

        val merged = bestByWord.entries.map { it.key to it.value.first }
            .sortedWith(Comparator { a, b ->
                val c = b.second.compareTo(a.second)
                if (c != 0) c else a.first.compareTo(b.first)
            })
        if (merged.isEmpty()) return listOf(s0 to 0.0)

        if (hasCtx && merged.size >= 2) {
            val topRoman = bestByWord[merged[0].first]?.second
            return ContextualReranker.rerankCandidates(
                cands = merged.take(max(kLim, 8)),
                leftContext = leftClean,
                rightContext = rightClean,
                roman = topRoman,
                lm = bigramSource,
                ctxTable = ctxTable,
            ).take(kLim)
        }
        return merged.take(kLim)
    }

    /** Return up to [limit] Devanagari candidates for a 2D QWERTY tap sequence. */
    fun spatialSuggest(
        taps: List<Pair<Double, Double>>,
        leftWords: List<String> = emptyList(),
        rightContext: String? = null,
        limit: Int = 6,
        normalized: Boolean = true,
        layout: SpatialQwerty.QwertyLayout = SpatialQwerty.QwertyLayout.standard(),
    ): List<String> = spatialDecode(taps, leftWords, rightContext, limit, normalized, layout).map { it.first }

    /**
     * Decode a 2D QWERTY glide/swipe polyline into ranked `(word, score)` Devanagari candidates.
     * Mirrors `transliteration#135` (`Engine.glide_decode`).
     */
    fun glideDecode(
        path: List<Pair<Double, Double>>,
        leftWords: List<String> = emptyList(),
        rightContext: String? = null,
        limit: Int = 6,
        normalized: Boolean = true,
    ): List<Pair<String, Double>> {
        if (path.isEmpty()) return emptyList()
        val kLim = max(1, limit)
        if (path.size == 1) {
            return spatialDecode(path, leftWords, rightContext, kLim, normalized)
        }
        val idx = getGlideIndex()
        val raw = idx.decodePath(path, normalized, max(kLim, 8))
        if (raw.isEmpty()) return emptyList()

        val leftClean = leftWords.map { it.trim() }.filter { it.isNotEmpty() }
        val rightClean = rightContext?.trim()?.takeIf { it.isNotEmpty() }
        val hasCtx = leftClean.isNotEmpty() || rightClean != null
        if (!hasCtx) {
            return raw.take(kLim).map { it.word to it.score }
        }

        // Expand homographs sharing the top-2 winning Roman rkeys for contextual disambiguation.
        val byWord = HashMap<String, Double>(raw.size * 2)
        for (hit in raw) byWord[hit.word] = hit.score
        val topRoman = raw[0].roman
        for (i in 0 until minOf(2, raw.size)) {
            val hit = raw[i]
            val rk = Keys.rkey(hit.roman)
            if (rk.isEmpty()) continue
            val topF = max(lex.frequency(hit.word) ?: 1, 1)
            for (sib in lex.fullWords(rk, 4)) {
                if (sib in byWord) continue
                val sf = lex.frequency(sib) ?: 0
                if (sf >= max(topF / 40, 20)) {
                    val sibSc = hit.score - 0.35 + 0.15 * (ln1p(sf.toDouble()) - ln1p(topF.toDouble()))
                    byWord[sib] = sibSc
                }
            }
        }

        val cands = byWord.entries.map { it.key to it.value }
            .sortedWith(Comparator { a, b ->
                val c = b.second.compareTo(a.second)
                if (c != 0) c else a.first.compareTo(b.first)
            })
            .take(max(kLim, 10))
        return ContextualReranker.rerankCandidates(
            cands = cands,
            leftContext = leftClean,
            rightContext = rightClean,
            roman = topRoman,
            lm = bigramSource,
            ctxTable = ctxTable,
        ).take(kLim)
    }

    /** Return up to [limit] Devanagari candidates for a 2D QWERTY glide/swipe polyline. */
    fun glideSuggest(
        path: List<Pair<Double, Double>>,
        leftWords: List<String> = emptyList(),
        rightContext: String? = null,
        limit: Int = 6,
        normalized: Boolean = true,
    ): List<String> = glideDecode(path, leftWords, rightContext, limit, normalized).map { it.first }
}
