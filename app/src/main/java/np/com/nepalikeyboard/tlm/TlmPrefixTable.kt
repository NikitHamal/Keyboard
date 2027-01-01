package np.com.nepalikeyboard.tlm

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.util.zip.CRC32

/** Precomputed word rankings only. Sentence context, agreement and joining still run at the caret. */
internal class TlmPrefixTable(
    private val bytes: ByteArray,
    expectedFingerprint: Long?,
    verifyChecksum: Boolean = true,
) {
    constructor(bytes: ByteArray, fingerprint: Long) : this(bytes, expectedFingerprint = fingerprint, verifyChecksum = true)

    // Bump when rankWord's scoring rules change, then regenerate with GeneratePrefixes.kt.
    class Fingerprint {
        private val crc = CRC32().apply { update(3) }
        val value get() = crc.value
        fun add(data: ByteArray) = crc.update(data)
    }

    val fingerprint: Long

    // Index once on the loader thread. Decode only the few rows the user actually types.
    private val offsets: Map<String, Int>
    init {
        val input = DataInputStream(ByteArrayInputStream(bytes))
        val fileFp = input.readLong()
        if (expectedFingerprint != null) {
            require(fileFp == expectedFingerprint) { "Prefix rankings are for a different model" }
        }
        fingerprint = fileFp
        val count = input.readInt()
        require(count in 1..100_000)
        val index = HashMap<String, Int>(count * 4 / 3 + 1)
        repeat(count) {
            val key = input.readUTF()
            val length = input.readUnsignedShort()
            index[key] = bytes.size - input.available()
            require(input.skipBytes(length) == length)
        }
        require(input.available() == 4)
        val storedCrc = input.readInt()
        if (verifyChecksum) {
            val crc = CRC32().apply { update(bytes, 0, bytes.size - 4) }
            require(storedCrc == crc.value.toInt()) { "Invalid prefix table checksum" }
        }
        offsets = index
    }

    fun lookup(key: String, sent: Boolean): TlmRanked? {
        var p = offsets[key] ?: return null
        val data = bytes

        fun readU16(): Int {
            val hi = data[p].toInt() and 0xFF
            val lo = data[p + 1].toInt() and 0xFF
            p += 2
            return (hi shl 8) or lo
        }

        fun readUtf(): String {
            val len = readU16()
            val start = p
            p += len
            return String(data, start, len, Charsets.UTF_8)
        }

        fun readDouble(): Double {
            var bits = 0L
            for (i in 0 until 8) {
                bits = (bits shl 8) or (data[p + i].toLong() and 0xFFL)
            }
            p += 8
            return Double.fromBits(bits)
        }

        fun skipRank() {
            val n = data[p++].toInt() and 0xFF
            repeat(n) {
                val wordLen = readU16()
                p += wordLen + 8
                val kindLen = readU16()
                p += kindLen
            }
        }

        fun readRank(): TlmRanked {
            val n = data[p++].toInt() and 0xFF
            return List(n) {
                Triple(readUtf(), readDouble(), readUtf())
            }
        }

        val separate = data[p++].toInt() != 0
        if (sent && separate) {
            skipRank()
            return readRank()
        }
        return readRank()
    }
}
