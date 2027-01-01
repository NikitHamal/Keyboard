package np.com.nepalikeyboard.tlm

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.zip.CRC32

/**
 * Common read-only lexicon lookup contract implemented by both the in-memory
 * [TlmLexicon] fallback and the zero-copy `mmap`-backed [MappedTlmLexicon].
 */
interface TlmLexiconLookup {
    val wordCount: Int
    fun frequency(word: String): Int?
    fun fullWords(key: String, limit: Int): List<String>
    fun nnWords(key: String, limit: Int): List<String>
    fun snapWord(key: String): String?
    fun completions(key: String, n: Int): List<String>

    /**
     * Visits entries with `freq >= minFreq` in descending `(-freq, word)` order.
     * Used by [TextTools] to build its compact spelling-fix table without
     * materializing all 147K words onto the heap.
     */
    fun forEachHighFreq(minFreq: Int, action: (word: String, freq: Int) -> Unit)
    fun forEachTopWords(limit: Int, action: (word: String, freq: Int) -> Unit) {
        var seen = 0
        forEachHighFreq(0) { w, f ->
            if (seen < limit) {
                seen++
                action(w, f)
            }
        }
    }
}

/**
 * Canonical `TLX2` v2 binary lexicon constants and encoder.
 *
 * Layout (little-endian, 8-byte aligned sections, 192-byte fixed header):
 *  - Header (`0x00..0xBF`): magic `"TLX2"`, version `2`, header_size `192`, flags,
 *    11 u32 counts, 13 u64 section offsets / file_size, IEEE CRC32 over `[0x00..0xA0)`.
 *  - `EntryRec[entry_count]` (12B: `u32 word_off`, `u16 word_len`, `u16 flags`, `u32 freq`)
 *  - `word_lex[entry_count]` (`u32`, sorted by unsigned UTF-8 byte order)
 *  - `rkey`, `nn` (nasal-delta), `hdkey`, `fixkey`: `BucketRec` (12B: `u32 key_off`, `u16 key_len`,
 *    `u16 count`, `u32 post_off`) + `u32` postings sorted by ascending `entry_id`
 *  - `cbsnap`: `SnapRec` (12B: `u32 key_off`, `u16 key_len`, `u16 reserved`, `u32 entry_id`)
 *  - `string_pool`: deduplicated UTF-8 bytes
 */
object Tlx2Format {
    const val MAGIC: Int = 0x32584C54 // "TLX2" little-endian
    const val VERSION: Int = 2
    const val HEADER_SIZE: Int = 192
    const val HEADER_CRC_OFF: Int = 160
    const val MAX_ENTRIES: Int = 2_000_000

    const val FLAG_RKEY: Int = 1 shl 0
    const val FLAG_NN: Int = 1 shl 1
    const val FLAG_HDKEY: Int = 1 shl 2
    const val FLAG_FIXKEY: Int = 1 shl 3
    const val FLAG_CBSNAP: Int = 1 shl 4
    const val ALL_FLAGS: Int = FLAG_RKEY or FLAG_NN or FLAG_HDKEY or FLAG_FIXKEY or FLAG_CBSNAP

    const val ENTRY_HAS_NASAL: Int = 1 shl 0
    const val ENTRY_NODIAC_DIFFERS: Int = 1 shl 1
    const val ENTRY_HAS_CHANDRABINDU: Int = 1 shl 2

    internal fun align8(n: Int): Int = (n + 7) and 7.inv()
    internal fun align8(n: Long): Long = (n + 7L) and 7L.inv()

    internal fun compareUnsignedUtf8(a: ByteArray, b: ByteArray): Int {
        val n = minOf(a.size, b.size)
        for (i in 0 until n) {
            val ca = a[i].toInt() and 0xFF
            val cb = b[i].toInt() and 0xFF
            if (ca != cb) return ca - cb
        }
        return a.size - b.size
    }

    internal fun isTlx2V2(bytes: ByteArray): Boolean {
        if (bytes.size < HEADER_SIZE) return false
        val magic = (bytes[0].toInt() and 0xFF) or
            ((bytes[1].toInt() and 0xFF) shl 8) or
            ((bytes[2].toInt() and 0xFF) shl 16) or
            ((bytes[3].toInt() and 0xFF) shl 24)
        val version = (bytes[4].toInt() and 0xFF) or ((bytes[5].toInt() and 0xFF) shl 8)
        val headerSize = (bytes[6].toInt() and 0xFF) or ((bytes[7].toInt() and 0xFF) shl 8)
        return magic == MAGIC && version == VERSION && headerSize == HEADER_SIZE
    }

    /**
     * Encodes a [TlmLexicon] into the canonical `TLX2` v2 binary format.
     */
    fun encode(lex: TlmLexicon): ByteArray {
        val rows = lex.freq.entries
            .map { it.key to it.value }
            .sortedWith(compareBy<Pair<String, Int>>({ -it.second }, { it.first }))
        return encodeSortedRows(rows)
    }

    /**
     * Encodes raw `word\tfreq` TSV text directly into the canonical `TLX2` v2 binary format.
     */
    fun encodeFromTsv(tsvText: String): ByteArray {
        val freqMap = HashMap<String, Int>(16384)
        for (line in tsvText.lineSequence()) {
            val tab = line.indexOf('\t')
            if (tab <= 0) continue
            val word = line.substring(0, tab)
            val end = line.indexOf('\t', tab + 1).let { if (it < 0) line.length else it }
            val freq = line.substring(tab + 1, end).trim().toIntOrNull() ?: continue
            if (freq >= 0) {
                freqMap[word] = freq
            }
        }
        val rows = freqMap.entries
            .map { it.key to it.value }
            .sortedWith(compareBy<Pair<String, Int>>({ -it.second }, { it.first }))
        return encodeSortedRows(rows)
    }

    private class StringPoolBuilder {
        private val map = HashMap<ByteKey, Long>(1 shl 18) // packed (off << 16) | len
        private val chunks = ByteArrayOutputStream(1 shl 22)

        private class ByteKey(val bytes: ByteArray) {
            private val hash = bytes.contentHashCode()
            override fun hashCode(): Int = hash
            override fun equals(other: Any?): Boolean = other is ByteKey && bytes.contentEquals(other.bytes)
        }

        fun intern(bytes: ByteArray): Long {
            require(bytes.size <= 0xFFFF) { "TLX2 string exceeds 65535 bytes: ${bytes.size}" }
            val key = ByteKey(bytes)
            map[key]?.let { return it }
            val off = chunks.size()
            chunks.write(bytes)
            val packed = (off.toLong() shl 16) or (bytes.size.toLong() and 0xFFFFL)
            map[key] = packed
            return packed
        }

        fun toByteArray(): ByteArray = chunks.toByteArray()
    }

    private class IntList(initialCap: Int = 2) {
        var data = IntArray(initialCap)
        var size = 0
        fun add(v: Int) {
            if (size == data.size) {
                data = data.copyOf(data.size * 2)
            }
            data[size++] = v
        }
    }

    private class PackedBuckets(
        val buckets: ByteArray,
        val postings: ByteArray,
        val bucketCount: Int,
        val postingCount: Int,
    )

    private fun packBuckets(
        bucketMap: HashMap<String, IntList>,
        pool: StringPoolBuilder,
    ): PackedBuckets {
        val items = ArrayList<Pair<ByteArray, IntList>>(bucketMap.size)
        var totalPostings = 0
        for ((k, ids) in bucketMap) {
            items.add(k.toByteArray(Charsets.UTF_8) to ids)
            totalPostings += ids.size
        }
        items.sortWith { a, b -> compareUnsignedUtf8(a.first, b.first) }

        val bBuf = ByteBuffer.allocate(items.size * 12).order(ByteOrder.LITTLE_ENDIAN)
        val pBuf = ByteBuffer.allocate(totalPostings * 4).order(ByteOrder.LITTLE_ENDIAN)
        var pIdx = 0
        for ((kb, ids) in items) {
            val cnt = ids.size
            require(cnt <= 0xFFFF) { "TLX2 bucket count exceeds 65535" }
            val packed = pool.intern(kb)
            val kOff = (packed ushr 16).toInt()
            val kLen = (packed and 0xFFFFL).toInt()
            bBuf.putInt(kOff)
            bBuf.putShort(kLen.toShort())
            bBuf.putShort(cnt.toShort())
            bBuf.putInt(pIdx)
            for (i in 0 until cnt) {
                pBuf.putInt(ids.data[i])
            }
            pIdx += cnt
        }
        return PackedBuckets(bBuf.array(), pBuf.array(), items.size, totalPostings)
    }

    private fun encodeSortedRows(rows: List<Pair<String, Int>>): ByteArray {
        val entryCount = rows.size
        val pool = StringPoolBuilder()

        val entriesBuf = ByteBuffer.allocate(entryCount * 12).order(ByteOrder.LITTLE_ENDIAN)
        val wordLexItems = ArrayList<Pair<ByteArray, Int>>(entryCount)

        val rkeyMap = HashMap<String, IntList>((entryCount * 4) / 5 + 16)
        val nnMap = HashMap<String, IntList>((entryCount * 2) / 5 + 16)
        val hdkeyMap = HashMap<String, IntList>(entryCount + 16)
        val fixkeyMap = HashMap<String, IntList>(entryCount + 16)
        val cbsnapMap = HashMap<String, Int>(entryCount / 8 + 16)

        for (eid in 0 until entryCount) {
            val (w, f) = rows[eid]
            val wb = w.toByteArray(Charsets.UTF_8)
            val packedWord = pool.intern(wb)
            val wOff = (packedWord ushr 16).toInt()
            val wLen = (packedWord and 0xFFFFL).toInt()

            val hasCb = w.indexOf('ँ') >= 0
            val hasAn = w.indexOf('ं') >= 0
            var eFlags = 0
            if (hasCb) {
                eFlags = eFlags or ENTRY_HAS_NASAL or ENTRY_HAS_CHANDRABINDU
                val cbk = w.replace("ँ", "")
                cbsnapMap.putIfAbsent(cbk, eid)
            } else if (hasAn) {
                eFlags = eFlags or ENTRY_HAS_NASAL
            }

            val rk = Keys.dkey(w)
            val nk = Keys.nokey(rk)
            if (nk != rk) {
                eFlags = eFlags or ENTRY_NODIAC_DIFFERS
                nnMap.getOrPut(nk) { IntList() }.add(eid)
            }

            entriesBuf.putInt(wOff)
            entriesBuf.putShort(wLen.toShort())
            entriesBuf.putShort(eFlags.toShort())
            entriesBuf.putInt(f)

            wordLexItems.add(wb to eid)
            rkeyMap.getOrPut(rk) { IntList() }.add(eid)

            val hk = Keys.hdkey(w)
            hdkeyMap.getOrPut(hk) { IntList() }.add(eid)

            val fk = hk.replace('ब', 'व')
            fixkeyMap.getOrPut(fk) { IntList() }.add(eid)
        }

        wordLexItems.sortWith { a, b -> compareUnsignedUtf8(a.first, b.first) }
        val wordLexBuf = ByteBuffer.allocate(entryCount * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until entryCount) {
            wordLexBuf.putInt(wordLexItems[i].second)
        }

        val rkey = packBuckets(rkeyMap, pool)
        val nn = packBuckets(nnMap, pool)
        val hdkey = packBuckets(hdkeyMap, pool)
        val fixkey = packBuckets(fixkeyMap, pool)

        val cbItems = ArrayList<Pair<ByteArray, Int>>(cbsnapMap.size)
        for ((k, eid) in cbsnapMap) {
            cbItems.add(k.toByteArray(Charsets.UTF_8) to eid)
        }
        cbItems.sortWith { a, b -> compareUnsignedUtf8(a.first, b.first) }
        val cbsnapBuf = ByteBuffer.allocate(cbItems.size * 12).order(ByteOrder.LITTLE_ENDIAN)
        for ((kb, eid) in cbItems) {
            val packed = pool.intern(kb)
            cbsnapBuf.putInt((packed ushr 16).toInt())
            cbsnapBuf.putShort((packed and 0xFFFFL).toShort())
            cbsnapBuf.putShort(0)
            cbsnapBuf.putInt(eid)
        }

        val poolBytes = pool.toByteArray()

        val sections = arrayOf(
            entriesBuf.array(),
            wordLexBuf.array(),
            rkey.buckets,
            rkey.postings,
            nn.buckets,
            nn.postings,
            hdkey.buckets,
            hdkey.postings,
            fixkey.buckets,
            fixkey.postings,
            cbsnapBuf.array(),
            poolBytes,
        )

        val offsets = LongArray(sections.size)
        var cur = HEADER_SIZE.toLong()
        for (i in sections.indices) {
            cur = align8(cur)
            offsets[i] = cur
            cur += sections[i].size.toLong()
        }
        val fileSize = align8(cur)
        require(fileSize <= Int.MAX_VALUE.toLong()) { "TLX2 file too large: $fileSize" }

        val out = ByteArray(fileSize.toInt())
        val hdr = ByteBuffer.wrap(out, 0, HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        hdr.putInt(MAGIC)
        hdr.putShort(VERSION.toShort())
        hdr.putShort(HEADER_SIZE.toShort())
        hdr.putInt(ALL_FLAGS)
        hdr.putInt(entryCount)
        hdr.putInt(rkey.bucketCount)
        hdr.putInt(rkey.postingCount)
        hdr.putInt(nn.bucketCount)
        hdr.putInt(nn.postingCount)
        hdr.putInt(hdkey.bucketCount)
        hdr.putInt(hdkey.postingCount)
        hdr.putInt(fixkey.bucketCount)
        hdr.putInt(fixkey.postingCount)
        hdr.putInt(cbItems.size)
        hdr.putInt(poolBytes.size)
        for (off in offsets) {
            hdr.putLong(off)
        }
        hdr.putLong(fileSize)

        val crc = CRC32().apply { update(out, 0, HEADER_CRC_OFF) }.value.toInt()
        hdr.putInt(crc)

        for (i in sections.indices) {
            val sec = sections[i]
            if (sec.isNotEmpty()) {
                System.arraycopy(sec, 0, out, offsets[i].toInt(), sec.size)
            }
        }
        return out
    }
}

/**
 * Zero-copy memory-mapped binary lexicon (`TLX2` v2) backed by a read-only
 * `MappedByteBuffer` (via `FileChannel.map`) or `ByteBuffer`.
 *
 * Cold open validates only the 192-byte fixed header + IEEE CRC32 over `[0x00..0xA0)`
 * and section bounds (< 0.2 ms, zero eager heap allocation, zero data-page faults).
 * All lookups are thread-safe because only absolute [ByteBuffer] reads are used.
 */
class MappedTlmLexicon(buffer: ByteBuffer) : TlmLexiconLookup {
    private val buf: ByteBuffer = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)

    override val wordCount: Int
    val flags: Int
    val rkeyBucketCount: Int
    val rkeyPostingCount: Int
    val nnBucketCount: Int
    val nnPostingCount: Int
    val hdkeyBucketCount: Int
    val hdkeyPostingCount: Int
    val fixkeyBucketCount: Int
    val fixkeyPostingCount: Int
    val cbsnapCount: Int
    val stringPoolBytes: Int
    val headerCrc32: Int

    private val entriesOff: Int
    private val wordLexOff: Int
    private val rkeyBucketsOff: Int
    private val rkeyPostingsOff: Int
    private val nnBucketsOff: Int
    private val nnPostingsOff: Int
    private val hdkeyBucketsOff: Int
    private val hdkeyPostingsOff: Int
    private val fixkeyBucketsOff: Int
    private val fixkeyPostingsOff: Int
    private val cbsnapOff: Int
    private val stringPoolOff: Int

    init {
        val totalSize = buf.capacity()
        require(totalSize >= Tlx2Format.HEADER_SIZE) {
            "Truncated TLX2 file ($totalSize bytes)"
        }
        val magic = buf.getInt(0)
        require(magic == Tlx2Format.MAGIC) {
            "Invalid TLX2 magic: 0x${Integer.toHexString(magic)}"
        }
        val version = buf.getShort(4).toInt() and 0xFFFF
        require(version == Tlx2Format.VERSION) {
            "Unsupported TLX2 version: $version"
        }
        val headerSize = buf.getShort(6).toInt() and 0xFFFF
        require(headerSize == Tlx2Format.HEADER_SIZE) {
            "Invalid TLX2 header size: $headerSize"
        }

        val headerBytes = ByteArray(Tlx2Format.HEADER_CRC_OFF)
        for (i in 0 until Tlx2Format.HEADER_CRC_OFF) {
            headerBytes[i] = buf.get(i)
        }
        val expectedCrc = CRC32().apply { update(headerBytes) }.value.toInt()
        val storedCrc = buf.getInt(Tlx2Format.HEADER_CRC_OFF)
        require(storedCrc == expectedCrc) {
            "TLX2 header CRC32 mismatch (expected 0x${Integer.toHexString(expectedCrc)}, got 0x${Integer.toHexString(storedCrc)})"
        }
        headerCrc32 = storedCrc

        flags = buf.getInt(0x08)
        wordCount = buf.getInt(0x0C)
        rkeyBucketCount = buf.getInt(0x10)
        rkeyPostingCount = buf.getInt(0x14)
        nnBucketCount = buf.getInt(0x18)
        nnPostingCount = buf.getInt(0x1C)
        hdkeyBucketCount = buf.getInt(0x20)
        hdkeyPostingCount = buf.getInt(0x24)
        fixkeyBucketCount = buf.getInt(0x28)
        fixkeyPostingCount = buf.getInt(0x2C)
        cbsnapCount = buf.getInt(0x30)
        stringPoolBytes = buf.getInt(0x34)

        val eOff = buf.getLong(0x38)
        val wlOff = buf.getLong(0x40)
        val rbOff = buf.getLong(0x48)
        val rpOff = buf.getLong(0x50)
        val nbOff = buf.getLong(0x58)
        val npOff = buf.getLong(0x60)
        val hbOff = buf.getLong(0x68)
        val hpOff = buf.getLong(0x70)
        val fbOff = buf.getLong(0x78)
        val fpOff = buf.getLong(0x80)
        val cbOff = buf.getLong(0x88)
        val spOff = buf.getLong(0x90)
        val fileSize = buf.getLong(0x98)

        require(fileSize == totalSize.toLong()) {
            "TLX2 file_size mismatch: header=$fileSize actual=$totalSize"
        }
        require(
            wordCount in 0..Tlx2Format.MAX_ENTRIES &&
                rkeyBucketCount in 0..Tlx2Format.MAX_ENTRIES &&
                rkeyPostingCount in 0..(Tlx2Format.MAX_ENTRIES * 4) &&
                nnBucketCount in 0..Tlx2Format.MAX_ENTRIES &&
                nnPostingCount in 0..(Tlx2Format.MAX_ENTRIES * 4) &&
                hdkeyBucketCount in 0..Tlx2Format.MAX_ENTRIES &&
                hdkeyPostingCount in 0..(Tlx2Format.MAX_ENTRIES * 4) &&
                fixkeyBucketCount in 0..Tlx2Format.MAX_ENTRIES &&
                fixkeyPostingCount in 0..(Tlx2Format.MAX_ENTRIES * 4) &&
                cbsnapCount in 0..Tlx2Format.MAX_ENTRIES &&
                stringPoolBytes >= 0,
        ) { "TLX2 section counts out of bounds" }

        fun checkSection(off: Long, count: Int, elemSize: Int): Int {
            require((off and 7L) == 0L && off >= Tlx2Format.HEADER_SIZE.toLong()) {
                "TLX2 section unaligned or overlaps header: $off"
            }
            val bytes = count.toLong() * elemSize.toLong()
            require(bytes >= 0L && off + bytes <= fileSize) {
                "TLX2 section out of bounds: off=$off bytes=$bytes fileSize=$fileSize"
            }
            return off.toInt()
        }

        entriesOff = checkSection(eOff, wordCount, 12)
        wordLexOff = checkSection(wlOff, wordCount, 4)
        rkeyBucketsOff = checkSection(rbOff, rkeyBucketCount, 12)
        rkeyPostingsOff = checkSection(rpOff, rkeyPostingCount, 4)
        nnBucketsOff = checkSection(nbOff, nnBucketCount, 12)
        nnPostingsOff = checkSection(npOff, nnPostingCount, 4)
        hdkeyBucketsOff = checkSection(hbOff, hdkeyBucketCount, 12)
        hdkeyPostingsOff = checkSection(hpOff, hdkeyPostingCount, 4)
        fixkeyBucketsOff = checkSection(fbOff, fixkeyBucketCount, 12)
        fixkeyPostingsOff = checkSection(fpOff, fixkeyPostingCount, 4)
        cbsnapOff = checkSection(cbOff, cbsnapCount, 12)
        stringPoolOff = checkSection(spOff, stringPoolBytes, 1)
    }

    companion object {
        /**
         * Opens a `TLX2` v2 file via zero-copy `FileChannel.map(READ_ONLY)`.
         * The underlying `FileInputStream` is closed immediately after mapping
         * (on Linux/Android the memory mapping remains valid until GC).
         */
        fun openMmap(file: File): MappedTlmLexicon {
            FileInputStream(file).use { fis ->
                val ch = fis.channel
                val size = ch.size()
                require(size >= Tlx2Format.HEADER_SIZE.toLong() && size <= Int.MAX_VALUE.toLong()) {
                    "Invalid TLX2 file size: $size"
                }
                val mapped = ch.map(FileChannel.MapMode.READ_ONLY, 0L, size)
                return MappedTlmLexicon(mapped)
            }
        }

        fun fromBytes(bytes: ByteArray): MappedTlmLexicon = MappedTlmLexicon(ByteBuffer.wrap(bytes))
    }

    // ---- Low-level zero-copy helpers ----

    private fun entryWordOff(eid: Int): Int = buf.getInt(entriesOff + eid * 12)
    private fun entryWordLen(eid: Int): Int = buf.getShort(entriesOff + eid * 12 + 4).toInt() and 0xFFFF
    private fun entryFlags(eid: Int): Int = buf.getShort(entriesOff + eid * 12 + 6).toInt() and 0xFFFF
    private fun entryFreq(eid: Int): Int = buf.getInt(entriesOff + eid * 12 + 8)

    private fun decodePoolString(off: Int, len: Int): String {
        if (len == 0) return ""
        val bytes = ByteArray(len)
        val base = stringPoolOff + off
        for (i in 0 until len) {
            bytes[i] = buf.get(base + i)
        }
        return String(bytes, Charsets.UTF_8)
    }

    private fun wordAt(eid: Int): String = decodePoolString(entryWordOff(eid), entryWordLen(eid))

    private fun comparePoolWithBytes(off: Int, len: Int, query: ByteArray): Int {
        val base = stringPoolOff + off
        val n = minOf(len, query.size)
        for (i in 0 until n) {
            val a = buf.get(base + i).toInt() and 0xFF
            val b = query[i].toInt() and 0xFF
            if (a != b) return a - b
        }
        return len - query.size
    }

    private fun poolStartsWith(off: Int, len: Int, prefix: ByteArray): Boolean {
        if (len < prefix.size) return false
        val base = stringPoolOff + off
        for (i in prefix.indices) {
            if (buf.get(base + i) != prefix[i]) return false
        }
        return true
    }

    private fun findBucketIndex(bucketsOff: Int, bucketCount: Int, query: ByteArray): Int {
        var lo = 0
        var hi = bucketCount
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val recPos = bucketsOff + mid * 12
            val kOff = buf.getInt(recPos)
            val kLen = buf.getShort(recPos + 4).toInt() and 0xFFFF
            val cmp = comparePoolWithBytes(kOff, kLen, query)
            when {
                cmp < 0 -> lo = mid + 1
                cmp > 0 -> hi = mid
                else -> return mid
            }
        }
        return -1
    }

    private fun lowerBoundBucket(bucketsOff: Int, bucketCount: Int, query: ByteArray): Int {
        var lo = 0
        var hi = bucketCount
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val recPos = bucketsOff + mid * 12
            val kOff = buf.getInt(recPos)
            val kLen = buf.getShort(recPos + 4).toInt() and 0xFFFF
            if (comparePoolWithBytes(kOff, kLen, query) < 0) {
                lo = mid + 1
            } else {
                hi = mid
            }
        }
        return lo
    }

    // ---- TlmLexiconLookup ----

    override fun frequency(word: String): Int? {
        if (wordCount == 0) return null
        val query = word.toByteArray(Charsets.UTF_8)
        var lo = 0
        var hi = wordCount
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val eid = buf.getInt(wordLexOff + mid * 4)
            val cmp = comparePoolWithBytes(entryWordOff(eid), entryWordLen(eid), query)
            when {
                cmp < 0 -> lo = mid + 1
                cmp > 0 -> hi = mid
                else -> return entryFreq(eid)
            }
        }
        return null
    }

    override fun fullWords(key: String, limit: Int): List<String> {
        if (rkeyBucketCount == 0 || limit <= 0) return emptyList()
        val query = key.toByteArray(Charsets.UTF_8)
        val idx = findBucketIndex(rkeyBucketsOff, rkeyBucketCount, query)
        if (idx < 0) return emptyList()
        val recPos = rkeyBucketsOff + idx * 12
        val count = buf.getShort(recPos + 6).toInt() and 0xFFFF
        val postOff = buf.getInt(recPos + 8)
        val n = minOf(count, limit)
        val out = ArrayList<String>(n)
        for (i in 0 until n) {
            val eid = buf.getInt(rkeyPostingsOff + (postOff + i) * 4)
            out.add(wordAt(eid))
        }
        return out
    }

    override fun nnWords(key: String, limit: Int): List<String> {
        if (limit <= 0) return emptyList()
        val query = key.toByteArray(Charsets.UTF_8)
        val aIdx = if (rkeyBucketCount > 0) findBucketIndex(rkeyBucketsOff, rkeyBucketCount, query) else -1
        val bIdx = if (nnBucketCount > 0) findBucketIndex(nnBucketsOff, nnBucketCount, query) else -1
        if (aIdx < 0 && bIdx < 0) return emptyList()

        val aCount = if (aIdx >= 0) buf.getShort(rkeyBucketsOff + aIdx * 12 + 6).toInt() and 0xFFFF else 0
        val aPost = if (aIdx >= 0) buf.getInt(rkeyBucketsOff + aIdx * 12 + 8) else 0
        val bCount = if (bIdx >= 0) buf.getShort(nnBucketsOff + bIdx * 12 + 6).toInt() and 0xFFFF else 0
        val bPost = if (bIdx >= 0) buf.getInt(nnBucketsOff + bIdx * 12 + 8) else 0

        val out = ArrayList<String>(minOf(limit, aCount + bCount))
        var i = 0
        var j = 0
        while (out.size < limit && i < aCount && j < bCount) {
            val ea = buf.getInt(rkeyPostingsOff + (aPost + i) * 4)
            if ((entryFlags(ea) and Tlx2Format.ENTRY_NODIAC_DIFFERS) != 0) {
                i++
                continue
            }
            val eb = buf.getInt(nnPostingsOff + (bPost + j) * 4)
            if (ea < eb) {
                out.add(wordAt(ea))
                i++
            } else {
                out.add(wordAt(eb))
                j++
            }
        }
        while (out.size < limit && i < aCount) {
            val ea = buf.getInt(rkeyPostingsOff + (aPost + i) * 4)
            i++
            if ((entryFlags(ea) and Tlx2Format.ENTRY_NODIAC_DIFFERS) != 0) continue
            out.add(wordAt(ea))
        }
        while (out.size < limit && j < bCount) {
            val eb = buf.getInt(nnPostingsOff + (bPost + j) * 4)
            j++
            out.add(wordAt(eb))
        }
        return out
    }

    override fun snapWord(key: String): String? {
        if (hdkeyBucketCount == 0) return null
        val query = key.toByteArray(Charsets.UTF_8)
        val idx = findBucketIndex(hdkeyBucketsOff, hdkeyBucketCount, query)
        if (idx < 0) return null
        val recPos = hdkeyBucketsOff + idx * 12
        val count = buf.getShort(recPos + 6).toInt() and 0xFFFF
        if (count <= 0) return null
        val postOff = buf.getInt(recPos + 8)
        val eid = buf.getInt(hdkeyPostingsOff + postOff * 4)
        return wordAt(eid)
    }

    override fun completions(key: String, n: Int): List<String> {
        if (rkeyBucketCount == 0 || n <= 0) return emptyList()
        val query = key.toByteArray(Charsets.UTF_8)
        var lo = lowerBoundBucket(rkeyBucketsOff, rkeyBucketCount, query)
        val topIds = IntArray(n)
        val topFreqs = IntArray(n)
        var topSize = 0
        var scanned = 0
        while (lo < rkeyBucketCount && scanned < 700) {
            val recPos = rkeyBucketsOff + lo * 12
            val kOff = buf.getInt(recPos)
            val kLen = buf.getShort(recPos + 4).toInt() and 0xFFFF
            if (!poolStartsWith(kOff, kLen, query)) break
            lo++
            scanned++
            if (kLen == query.size) continue
            val count = buf.getShort(recPos + 6).toInt() and 0xFFFF
            val postOff = buf.getInt(recPos + 8)
            val take = minOf(2, count)
            for (i in 0 until take) {
                val eid = buf.getInt(rkeyPostingsOff + (postOff + i) * 4)
                val f = entryFreq(eid)
                var pos = topSize
                while (pos > 0 && topFreqs[pos - 1] < f) pos--
                if (pos >= n) continue
                val newSize = if (topSize < n) topSize + 1 else n
                for (m in newSize - 1 downTo pos + 1) {
                    topIds[m] = topIds[m - 1]
                    topFreqs[m] = topFreqs[m - 1]
                }
                topIds[pos] = eid
                topFreqs[pos] = f
                topSize = newSize
            }
        }
        val out = ArrayList<String>(topSize)
        for (i in 0 until topSize) {
            out.add(wordAt(topIds[i]))
        }
        return out
    }

    override fun forEachHighFreq(minFreq: Int, action: (word: String, freq: Int) -> Unit) {
        for (eid in 0 until wordCount) {
            val f = entryFreq(eid)
            if (f < minFreq) break
            action(wordAt(eid), f)
        }
    }

    override fun forEachTopWords(limit: Int, action: (word: String, freq: Int) -> Unit) {
        val cap = minOf(limit.coerceAtLeast(0), wordCount)
        for (eid in 0 until cap) {
            action(wordAt(eid), entryFreq(eid))
        }
    }

    /** Optional direct `fixkey` lookup from the prebuilt `fixkey` bucket table. */
    fun fixkeyWords(fixkey: String, limit: Int): List<String> {
        if (fixkeyBucketCount == 0 || limit <= 0) return emptyList()
        val query = fixkey.toByteArray(Charsets.UTF_8)
        val idx = findBucketIndex(fixkeyBucketsOff, fixkeyBucketCount, query)
        if (idx < 0) return emptyList()
        val recPos = fixkeyBucketsOff + idx * 12
        val count = buf.getShort(recPos + 6).toInt() and 0xFFFF
        val postOff = buf.getInt(recPos + 8)
        val n = minOf(count, limit)
        val out = ArrayList<String>(n)
        for (i in 0 until n) {
            val eid = buf.getInt(fixkeyPostingsOff + (postOff + i) * 4)
            out.add(wordAt(eid))
        }
        return out
    }

    /** Optional chandrabindu-stripped snap lookup from the prebuilt `cbsnap` table. */
    fun cbSnapWord(stripped: String): String? {
        if (cbsnapCount == 0) return null
        val query = stripped.toByteArray(Charsets.UTF_8)
        var lo = 0
        var hi = cbsnapCount
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val recPos = cbsnapOff + mid * 12
            val kOff = buf.getInt(recPos)
            val kLen = buf.getShort(recPos + 4).toInt() and 0xFFFF
            val cmp = comparePoolWithBytes(kOff, kLen, query)
            when {
                cmp < 0 -> lo = mid + 1
                cmp > 0 -> hi = mid
                else -> return wordAt(buf.getInt(recPos + 8))
            }
        }
        return null
    }
}
