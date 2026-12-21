package np.com.nepalikeyboard.tlm

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.util.zip.CRC32

/** Precomputed word rankings only. Sentence context, agreement and joining still run at the caret. */
internal class TlmPrefixTable(private val bytes: ByteArray, fingerprint: Long) {
    // Bump when rankWord's scoring rules change, then regenerate with GeneratePrefixes.kt.
    class Fingerprint {
        private val crc = CRC32().apply { update(2) }
        val value get() = crc.value
        fun add(data: ByteArray) = crc.update(data)
    }

    // Index once on the loader thread. Decode only the few rows the user actually types.
    private val offsets: Map<String, Int>
    init {
        val input = DataInputStream(ByteArrayInputStream(bytes))
        require(input.readLong() == fingerprint) { "Prefix rankings are for a different model" }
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
        val crc = CRC32().apply { update(bytes, 0, bytes.size - 4) }
        require(input.readInt() == crc.value.toInt()) { "Invalid prefix table checksum" }
        offsets = index
    }

    fun lookup(key: String, sent: Boolean): TlmRanked? {
        val pos = offsets[key] ?: return null
        val input = DataInputStream(ByteArrayInputStream(bytes, pos, bytes.size - pos))
        fun readRank(): TlmRanked = List(input.readUnsignedByte()) {
            Triple(input.readUTF(), input.readDouble(), input.readUTF())
        }
        val separate = input.readBoolean()
        val single = readRank()
        return if (sent && separate) readRank() else single
    }
}
