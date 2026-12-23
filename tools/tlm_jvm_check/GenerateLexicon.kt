import np.com.nepalikeyboard.tlm.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.CRC32

/**
 * Compiles `app/src/main/assets/tlm/lex_ne.tsv` into the versioned `TLX1` binary index
 * (`app/src/main/assets/tlm/lex_ne.tlx`) and verifies full round-trip parity before writing.
 */
fun main(args: Array<String>) {
    val dir = File("app/src/main/assets/tlm")
    val srcFile = args.getOrNull(0)?.let(::File) ?: File(dir, "lex_ne.tsv")
    val dstFile = args.getOrNull(1)?.let(::File) ?: File(dir, "lex_ne.tlx")

    val raw = srcFile.readBytes()
    val text = raw.decodeToString()
    val sourceCrc = CRC32().apply { update(raw) }.value.toInt()

    val rows = ArrayList<Pair<String, Int>>()
    for (l in text.lineSequence()) {
        val p = l.split('\t')
        if (p.size < 2) continue
        val c = p[1].toIntOrNull() ?: continue
        rows.add(p[0] to c)
    }
    rows.sortWith(compareBy<Pair<String, Int>>({ -it.second }, { it.first }))

    val full = HashMap<String, MutableList<Int>>()
    val nn = HashMap<String, MutableList<Int>>()
    val snap = HashMap<String, Int>()
    for ((wid, pair) in rows.withIndex()) {
        val w = pair.first
        val k = Keys.dkey(w)
        full.getOrPut(k) { ArrayList() }.add(wid)
        nn.getOrPut(Keys.nokey(k)) { ArrayList() }.add(wid)
        snap.putIfAbsent(Keys.hdkey(w), wid)
    }

    val out = ByteArrayOutputStream(raw.size * 2)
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

    // Header: magic "TLX2" + sourceSize + sourceCrc32
    out.write('T'.code)
    out.write('L'.code)
    out.write('X'.code)
    out.write('2'.code)
    writeIntLe(raw.size)
    writeIntLe(sourceCrc)

    // Word table (sorted by -freq, word)
    val wordOffsets = IntArray(rows.size)
    val wordFreqs = IntArray(rows.size)
    writeVarInt(rows.size)
    if (rows.isNotEmpty()) {
        var prevFreq = rows[0].second
        writeVarInt(prevFreq)
        for (i in rows.indices) {
            val (w, f) = rows[i]
            wordOffsets[i] = out.size()
            wordFreqs[i] = f
            writeUtf8(w)
            if (i > 0) {
                writeVarInt(prevFreq - f)
                prevFreq = f
            }
        }
    }

    // full + sortedKeys
    val sortedFullKeys = full.keys.toTypedArray().also { it.sort() }
    val sameAsFullKeys = HashSet<String>(sortedFullKeys.size)
    for (k in sortedFullKeys) {
        if ('n' !in k && nn[k] == full[k]) sameAsFullKeys.add(k)
    }
    val fullOffsets = IntArray(sortedFullKeys.size)
    writeVarInt(sortedFullKeys.size)
    writeVarInt(nn.size)
    for ((idx, k) in sortedFullKeys.withIndex()) {
        fullOffsets[idx] = out.size()
        writeUtf8(k)
        val ids = full.getValue(k)
        val same = k in sameAsFullKeys
        writeVarInt((ids.size shl 1) or (if (same) 1 else 0))
        var prev = 0
        for (wid in ids) {
            writeVarInt(wid - prev)
            prev = wid
        }
    }

    // Remaining nn entries not identical to full[k]
    val extraNnKeys = nn.keys.filter { it !in sameAsFullKeys }.sorted()
    val extraNnOffsets = IntArray(extraNnKeys.size)
    writeVarInt(extraNnKeys.size)
    for ((idx, k) in extraNnKeys.withIndex()) {
        extraNnOffsets[idx] = out.size()
        writeUtf8(k)
        val ids = nn.getValue(k)
        writeVarInt(ids.size)
        var prev = 0
        for (wid in ids) {
            writeVarInt(wid - prev)
            prev = wid
        }
    }

    // snap entries ordered by ascending wordId
    val snapEntries = snap.entries.sortedBy { it.value }
    val snapKeyRecords = ArrayList<Triple<ByteArray, Int, Int>>(snapEntries.size)
    writeVarInt(snapEntries.size)
    var prevWid = -1
    for ((k, wid) in snapEntries) {
        writeVarInt(wid - prevWid - 1)
        prevWid = wid
        val keyOffset = if (k == rows[wid].first) {
            writeVarInt(0)
            wordOffsets[wid]
        } else {
            val pos = out.size()
            writeUtf8(k)
            pos
        }
        snapKeyRecords.add(Triple(k.toByteArray(Charsets.UTF_8), wid, keyOffset))
    }

    val payloadEnd = out.size()

    // Fixed-stride sorted offset tables for zero-copy mmap binary search.
    val wordOffsetsPos = out.size()
    for (i in rows.indices) {
        writeIntLe(wordOffsets[i])
        writeIntLe(wordFreqs[i])
    }

    fun compareUtf8(a: ByteArray, b: ByteArray): Int {
        val minLen = minOf(a.size, b.size)
        for (i in 0 until minLen) {
            val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (diff != 0) return diff
        }
        return a.size - b.size
    }

    val wordUtf8 = Array(rows.size) { rows[it].first.toByteArray(Charsets.UTF_8) }
    val wordsByText = Array(rows.size) { it }.also { arr ->
        arr.sortWith { a, b -> compareUtf8(wordUtf8[a], wordUtf8[b]) }
    }
    val wordsByTextPos = out.size()
    for (wid in wordsByText) {
        writeIntLe(wid)
    }

    val fullOffsetsPos = out.size()
    for (offset in fullOffsets) {
        writeIntLe(offset)
    }

    val extraNnOffsetsPos = out.size()
    for (offset in extraNnOffsets) {
        writeIntLe(offset)
    }

    snapKeyRecords.sortWith { a, b -> compareUtf8(a.first, b.first) }
    val snapByKeyPos = out.size()
    for ((_, wid, keyOffset) in snapKeyRecords) {
        writeIntLe(wid)
        writeIntLe(keyOffset)
    }

    // 44-byte IDX2 directory immediately preceding the 4-byte CRC32 footer.
    writeIntLe(payloadEnd)
    writeIntLe(rows.size)
    writeIntLe(sortedFullKeys.size)
    writeIntLe(extraNnKeys.size)
    writeIntLe(snapEntries.size)
    writeIntLe(wordOffsetsPos)
    writeIntLe(wordsByTextPos)
    writeIntLe(fullOffsetsPos)
    writeIntLe(extraNnOffsetsPos)
    writeIntLe(snapByKeyPos)
    out.write('I'.code)
    out.write('D'.code)
    out.write('X'.code)
    out.write('2'.code)

    // Footer CRC32
    val body = out.toByteArray()
    val crc = CRC32().apply { update(body) }.value.toInt()
    writeIntLe(crc)
    val encoded = out.toByteArray()

    // Full round-trip verification against the reference TSV parser before saving.
    val reference = TlmLexicon(text)
    val decoded = TlmLexicon(encoded, raw.size, sourceCrc)
    check(decoded.freq == reference.freq) { "freq mismatch" }
    check(decoded.full == reference.full) { "full mismatch" }
    check(decoded.nn == reference.nn) { "nn mismatch" }
    check(decoded.snap == reference.snap) { "snap mismatch" }
    check(decoded.sortedKeys.contentEquals(reference.sortedKeys)) { "sortedKeys mismatch" }

    dstFile.writeBytes(encoded)
    println(
        "Generated ${dstFile.path}: ${rows.size} words, ${sortedFullKeys.size} full, " +
            "${nn.size} nn (${sameAsFullKeys.size} shared), ${snapEntries.size} snap, ${encoded.size} bytes",
    )
}
