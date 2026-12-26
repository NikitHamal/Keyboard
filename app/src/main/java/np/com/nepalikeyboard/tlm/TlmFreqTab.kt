package np.com.nepalikeyboard.tlm

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * How common an exact Nepali spelling is in running text, for about a million spellings in about 2 bytes each.
 * Mirrors model/freqtab.py in the engine repo: a binary fuse filter whose 16-bit slots xor to
 * (12-bit fingerprint, 4-bit log-spaced count level). Lookups allocate nothing.
 */
class TlmFreqTab(bytes: ByteArray) {
    private val seed: Int
    private val segLen: Int
    private val segs: Long
    private val base: Double
    private val step: Double
    private val slots: ShortArray

    init {
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(bytes.size > 28 && b.int == 0x31464c54) { "not a frequency table" }
        seed = b.int
        b.int // word count, informational
        segLen = b.int
        segs = b.int.toLong()
        base = b.float.toDouble()
        step = b.float.toDouble()
        slots = ShortArray((bytes.size - 28) / 2)
        b.asShortBuffer().get(slots)
        require(slots.size.toLong() == (segs + 2) * segLen) { "damaged frequency table" }
    }

    private fun mix(x: Int): Int {
        var h = x xor (x ushr 16)
        h *= 0x85EBCA6B.toInt()
        h = h xor (h ushr 13)
        h *= 0xC2B2AE35.toInt()
        return h xor (h ushr 16)
    }

    /** ln(count), or NaN when the spelling was never seen */
    fun logf(w: String): Double {
        var a = 0x811C9DC5.toInt() xor seed
        var b = 0x9E3779B9.toInt() xor seed
        for (ch in w) {
            val c = ch.code
            a = (a xor c) * 16777619
            b = (b xor c) * 0x85EBCA6B.toInt()
            b = b xor (b ushr 13)
        }
        a = mix(a)
        b = mix(b)
        val m = segLen - 1
        val s = (((a.toLong() and 0xFFFFFFFFL) * segs) ushr 32).toInt() * segLen
        val x = (slots[s + (b and m)].toInt() xor slots[s + segLen + (((b ushr 11) xor a) and m)].toInt() xor
            slots[s + 2 * segLen + (mix(a xor b) and m)].toInt()) and 0xFFFF
        val level = x and 15
        return if (level != 0 && (x ushr 4) == (mix(a + b) ushr 20)) base + step * (level - 1) else Double.NaN
    }
}
