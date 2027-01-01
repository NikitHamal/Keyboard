package np.com.nepalikeyboard.byakaran

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Quantization formats and direct quantized math kernels for Byakaran v0.1 `.byk4` tensors.
 *
 * Supported formats (row-major flat, padded to block multiple if needed):
 * - `q4_b128`: block=128, 66 bytes/block (`f16` LE scale + 64 packed nibble bytes)
 * - `q8_0`:    block=32,  34 bytes/block (`f16` LE scale + 32 signed `i8` values)
 * - `fp16`:    block=1,   2 bytes/elem (`f16` LE)
 */
enum class Byk4DType(val wireName: String, val blockSize: Int, val blockBytes: Int) {
    Q4_B128("q4_b128", 128, 66),
    Q8_0("q8_0", 32, 34),
    FP16("fp16", 1, 2);

    fun expectedNbytes(nElems: Int): Int {
        val nBlocks = (nElems + blockSize - 1) / blockSize
        return nBlocks * blockBytes
    }

    companion object {
        fun fromWireName(name: String): Byk4DType = when (name) {
            "q4_b128" -> Q4_B128
            "q8_0" -> Q8_0
            "fp16" -> FP16
            else -> throw Byk4Exception("Unsupported dtype '$name'")
        }
    }
}

object Byk4Quant {
    const val Q4_B128_BLOCK_SIZE = 128
    const val Q4_B128_BLOCK_BYTES = 66
    const val Q8_0_BLOCK_SIZE = 32
    const val Q8_0_BLOCK_BYTES = 34

    /** Convert IEEE-754 binary16 (unsigned 16-bit in lower 16 bits of Int) to Float. */
    fun f16ToF32(bitsRaw: Int): Float {
        val bits = bitsRaw and 0xFFFF
        val sign = (bits and 0x8000) shl 16
        val exp = (bits ushr 10) and 0x1F
        val frac = bits and 0x03FF

        val f32Bits = if (exp == 0) {
            if (frac == 0) {
                sign
            } else {
                var m = frac
                var e = -14
                while ((m and 0x0400) == 0) {
                    m = m shl 1
                    e -= 1
                }
                m = m and 0x03FF
                val exp32 = (e + 127) shl 23
                sign or exp32 or (m shl 13)
            }
        } else if (exp == 0x1F) {
            sign or 0x7F800000 or (frac shl 13)
        } else {
            val exp32 = (exp + 112) shl 23
            sign or exp32 or (frac shl 13)
        }
        return Float.fromBits(f32Bits)
    }

    /** Convert Float to IEEE-754 binary16 (unsigned 16-bit in lower 16 bits of Int), round-to-nearest-even. */
    fun f32ToF16(value: Float): Int {
        val bits = value.toRawBits()
        val sign = (bits ushr 16) and 0x8000
        val exp = (bits ushr 23) and 0xFF
        val frac = bits and 0x007FFFFF

        if (exp == 0xFF) {
            if (frac == 0) return sign or 0x7C00
            val nanFrac = maxOf(frac ushr 13, 1)
            return sign or 0x7C00 or nanFrac
        }

        val unbiased = exp - 127
        if (unbiased > 15) return sign or 0x7C00
        if (unbiased < -24) return sign
        if (unbiased < -14) {
            val mant = frac or 0x00800000
            val shift = (-14 - unbiased) + 13
            val rounded = (mant + (1 shl (shift - 1))) ushr shift
            return sign or rounded
        }

        val exp16 = (unbiased + 15) shl 10
        val roundBit = 1 shl 12
        val lsb = (frac ushr 13) and 1
        val rem = frac and 0x1FFF
        var frac16 = frac ushr 13
        if (rem > roundBit || (rem == roundBit && lsb == 1)) {
            frac16 += 1
            if (frac16 == 0x0400) {
                return sign or (exp16 + 0x0400)
            }
        }
        return sign or exp16 or frac16
    }

    private fun readF16Le(data: ByteArray, off: Int): Float {
        val lo = data[off].toInt() and 0xFF
        val hi = data[off + 1].toInt() and 0xFF
        return f16ToF32(lo or (hi shl 8))
    }

    fun dequantFp16(data: ByteArray, baseOffset: Int, nElems: Int): FloatArray {
        val out = FloatArray(nElems)
        var off = baseOffset
        for (i in 0 until nElems) {
            out[i] = readF16Le(data, off)
            off += 2
        }
        return out
    }

    fun dequantQ8_0(data: ByteArray, baseOffset: Int, nElems: Int): FloatArray {
        val out = FloatArray(nElems)
        var off = baseOffset
        var pos = 0
        while (pos < nElems) {
            val scale = readF16Le(data, off)
            val take = min(nElems - pos, Q8_0_BLOCK_SIZE)
            val qBase = off + 2
            for (j in 0 until take) {
                out[pos + j] = data[qBase + j].toInt().toFloat() * scale
            }
            off += Q8_0_BLOCK_BYTES
            pos += take
        }
        return out
    }

    fun dequantQ4B128(data: ByteArray, baseOffset: Int, nElems: Int): FloatArray {
        val out = FloatArray(nElems)
        var off = baseOffset
        var pos = 0
        while (pos < nElems) {
            val scale = readF16Le(data, off)
            val take = min(nElems - pos, Q4_B128_BLOCK_SIZE)
            val pBase = off + 2
            var produced = 0
            for (j in 0 until 64) {
                if (produced >= take) break
                val byte = data[pBase + j].toInt() and 0xFF
                out[pos + produced] = ((byte and 0x0F) - 8).toFloat() * scale
                produced++
                if (produced >= take) break
                out[pos + produced] = (((byte ushr 4) and 0x0F) - 8).toFloat() * scale
                produced++
            }
            off += Q4_B128_BLOCK_BYTES
            pos += take
        }
        return out
    }

    fun dequantTensor(data: ByteArray, baseOffset: Int, dtype: Byk4DType, nElems: Int): FloatArray =
        when (dtype) {
            Byk4DType.FP16 -> dequantFp16(data, baseOffset, nElems)
            Byk4DType.Q8_0 -> dequantQ8_0(data, baseOffset, nElems)
            Byk4DType.Q4_B128 -> dequantQ4B128(data, baseOffset, nElems)
        }

    private fun dotQ4B128Aligned(data: ByteArray, rowOff: Int, x: FloatArray, xOff: Int, cols: Int): Float {
        val nBlocks = cols / Q4_B128_BLOCK_SIZE
        var sum = 0.0f
        var blkOff = rowOff
        var xb = xOff
        for (b in 0 until nBlocks) {
            val scale = readF16Le(data, blkOff)
            val pBase = blkOff + 2
            var acc = 0.0f
            for (j in 0 until 64) {
                val byte = data[pBase + j].toInt() and 0xFF
                val lo = ((byte and 0x0F) - 8).toFloat()
                val hi = (((byte ushr 4) and 0x0F) - 8).toFloat()
                acc += lo * x[xb + 2 * j] + hi * x[xb + 2 * j + 1]
            }
            sum += acc * scale
            blkOff += Q4_B128_BLOCK_BYTES
            xb += Q4_B128_BLOCK_SIZE
        }
        return sum
    }

    private fun dotQ8_0Aligned(data: ByteArray, rowOff: Int, x: FloatArray, xOff: Int, cols: Int): Float {
        val nBlocks = cols / Q8_0_BLOCK_SIZE
        var sum = 0.0f
        var blkOff = rowOff
        var xb = xOff
        for (b in 0 until nBlocks) {
            val scale = readF16Le(data, blkOff)
            val qBase = blkOff + 2
            var acc = 0.0f
            for (j in 0 until 32) {
                acc += data[qBase + j].toInt().toFloat() * x[xb + j]
            }
            sum += acc * scale
            blkOff += Q8_0_BLOCK_BYTES
            xb += Q8_0_BLOCK_SIZE
        }
        return sum
    }

    /**
     * Direct quantized matrix-vector product `out[outOff + r] = dot(W[r, :], x[xOff .. xOff+cols))`.
     */
    fun matvec(
        data: ByteArray,
        wBaseOffset: Int,
        dtype: Byk4DType,
        rows: Int,
        cols: Int,
        x: FloatArray,
        xOff: Int = 0,
        out: FloatArray,
        outOff: Int = 0,
    ) {
        when (dtype) {
            Byk4DType.Q4_B128 -> {
                if (cols % Q4_B128_BLOCK_SIZE == 0) {
                    val rowBytes = (cols / Q4_B128_BLOCK_SIZE) * Q4_B128_BLOCK_BYTES
                    var rOff = wBaseOffset
                    for (r in 0 until rows) {
                        out[outOff + r] = dotQ4B128Aligned(data, rOff, x, xOff, cols)
                        rOff += rowBytes
                    }
                } else {
                    for (r in 0 until rows) {
                        val base = r * cols
                        var sum = 0.0f
                        for (c in 0 until cols) {
                            val idx = base + c
                            val blk = idx / Q4_B128_BLOCK_SIZE
                            val lane = idx % Q4_B128_BLOCK_SIZE
                            val blkOff = wBaseOffset + blk * Q4_B128_BLOCK_BYTES
                            val scale = readF16Le(data, blkOff)
                            val byte = data[blkOff + 2 + (lane ushr 1)].toInt() and 0xFF
                            val nib = if ((lane and 1) == 0) byte and 0x0F else (byte ushr 4) and 0x0F
                            sum += ((nib - 8).toFloat() * scale) * x[xOff + c]
                        }
                        out[outOff + r] = sum
                    }
                }
            }
            Byk4DType.Q8_0 -> {
                if (cols % Q8_0_BLOCK_SIZE == 0) {
                    val rowBytes = (cols / Q8_0_BLOCK_SIZE) * Q8_0_BLOCK_BYTES
                    var rOff = wBaseOffset
                    for (r in 0 until rows) {
                        out[outOff + r] = dotQ8_0Aligned(data, rOff, x, xOff, cols)
                        rOff += rowBytes
                    }
                } else {
                    for (r in 0 until rows) {
                        val base = r * cols
                        var sum = 0.0f
                        for (c in 0 until cols) {
                            val idx = base + c
                            val blk = idx / Q8_0_BLOCK_SIZE
                            val lane = idx % Q8_0_BLOCK_SIZE
                            val blkOff = wBaseOffset + blk * Q8_0_BLOCK_BYTES
                            val scale = readF16Le(data, blkOff)
                            val q = data[blkOff + 2 + lane].toInt().toFloat()
                            sum += (q * scale) * x[xOff + c]
                        }
                        out[outOff + r] = sum
                    }
                }
            }
            Byk4DType.FP16 -> {
                val rowBytes = cols * 2
                var rOff = wBaseOffset
                for (r in 0 until rows) {
                    var sum = 0.0f
                    var cOff = rOff
                    for (c in 0 until cols) {
                        sum += readF16Le(data, cOff) * x[xOff + c]
                        cOff += 2
                    }
                    out[outOff + r] = sum
                    rOff += rowBytes
                }
            }
        }
    }

    /** Extract a single embedding row into `out[outOff .. outOff+cols)` without full table dequantization. */
    fun embedRow(
        data: ByteArray,
        wBaseOffset: Int,
        dtype: Byk4DType,
        rowIdx: Int,
        cols: Int,
        out: FloatArray,
        outOff: Int = 0,
    ) {
        when (dtype) {
            Byk4DType.Q8_0 -> {
                if (cols % Q8_0_BLOCK_SIZE == 0) {
                    val nBlocks = cols / Q8_0_BLOCK_SIZE
                    val rowBytes = nBlocks * Q8_0_BLOCK_BYTES
                    var blkOff = wBaseOffset + rowIdx * rowBytes
                    var dst = outOff
                    for (b in 0 until nBlocks) {
                        val scale = readF16Le(data, blkOff)
                        val qBase = blkOff + 2
                        for (j in 0 until 32) {
                            out[dst + j] = data[qBase + j].toInt().toFloat() * scale
                        }
                        blkOff += Q8_0_BLOCK_BYTES
                        dst += Q8_0_BLOCK_SIZE
                    }
                } else {
                    val base = rowIdx * cols
                    for (c in 0 until cols) {
                        val idx = base + c
                        val blk = idx / Q8_0_BLOCK_SIZE
                        val lane = idx % Q8_0_BLOCK_SIZE
                        val blkOff = wBaseOffset + blk * Q8_0_BLOCK_BYTES
                        val scale = readF16Le(data, blkOff)
                        out[outOff + c] = data[blkOff + 2 + lane].toInt().toFloat() * scale
                    }
                }
            }
            Byk4DType.Q4_B128 -> {
                if (cols % Q4_B128_BLOCK_SIZE == 0) {
                    val nBlocks = cols / Q4_B128_BLOCK_SIZE
                    val rowBytes = nBlocks * Q4_B128_BLOCK_BYTES
                    var blkOff = wBaseOffset + rowIdx * rowBytes
                    var dst = outOff
                    for (b in 0 until nBlocks) {
                        val scale = readF16Le(data, blkOff)
                        val pBase = blkOff + 2
                        for (j in 0 until 64) {
                            val byte = data[pBase + j].toInt() and 0xFF
                            out[dst + 2 * j] = ((byte and 0x0F) - 8).toFloat() * scale
                            out[dst + 2 * j + 1] = (((byte ushr 4) and 0x0F) - 8).toFloat() * scale
                        }
                        blkOff += Q4_B128_BLOCK_BYTES
                        dst += Q4_B128_BLOCK_SIZE
                    }
                } else {
                    val base = rowIdx * cols
                    for (c in 0 until cols) {
                        val idx = base + c
                        val blk = idx / Q4_B128_BLOCK_SIZE
                        val lane = idx % Q4_B128_BLOCK_SIZE
                        val blkOff = wBaseOffset + blk * Q4_B128_BLOCK_BYTES
                        val scale = readF16Le(data, blkOff)
                        val byte = data[blkOff + 2 + (lane ushr 1)].toInt() and 0xFF
                        val nib = if ((lane and 1) == 0) byte and 0x0F else (byte ushr 4) and 0x0F
                        out[outOff + c] = (nib - 8).toFloat() * scale
                    }
                }
            }
            Byk4DType.FP16 -> {
                var off = wBaseOffset + rowIdx * cols * 2
                for (c in 0 until cols) {
                    out[outOff + c] = readF16Le(data, off)
                    off += 2
                }
            }
        }
    }

    fun quantizeFp16(values: FloatArray): ByteArray {
        val out = ByteArray(values.size * 2)
        for (i in values.indices) {
            val h = f32ToF16(values[i])
            out[2 * i] = (h and 0xFF).toByte()
            out[2 * i + 1] = ((h ushr 8) and 0xFF).toByte()
        }
        return out
    }

    fun quantizeQ8_0(values: FloatArray): ByteArray {
        val nBlocks = (values.size + Q8_0_BLOCK_SIZE - 1) / Q8_0_BLOCK_SIZE
        val out = ByteArray(nBlocks * Q8_0_BLOCK_BYTES)
        var off = 0
        for (b in 0 until nBlocks) {
            val start = b * Q8_0_BLOCK_SIZE
            val end = min(start + Q8_0_BLOCK_SIZE, values.size)
            var maxAbs = 0.0f
            for (i in start until end) {
                val a = abs(values[i])
                if (a > maxAbs) maxAbs = a
            }
            val scale = if (maxAbs > 0.0f) maxAbs / 127.0f else 0.0f
            val scaleF16 = f32ToF16(scale)
            val effScale = f16ToF32(scaleF16)
            out[off] = (scaleF16 and 0xFF).toByte()
            out[off + 1] = ((scaleF16 ushr 8) and 0xFF).toByte()
            for (j in 0 until Q8_0_BLOCK_SIZE) {
                val v = if (start + j < values.size) values[start + j] else 0.0f
                val q = if (effScale > 0.0f) {
                    (v / effScale).roundToInt().coerceIn(-127, 127)
                } else {
                    0
                }
                out[off + 2 + j] = q.toByte()
            }
            off += Q8_0_BLOCK_BYTES
        }
        return out
    }

    fun quantizeQ4B128(values: FloatArray): ByteArray {
        val nBlocks = (values.size + Q4_B128_BLOCK_SIZE - 1) / Q4_B128_BLOCK_SIZE
        val out = ByteArray(nBlocks * Q4_B128_BLOCK_BYTES)
        var off = 0
        for (b in 0 until nBlocks) {
            val start = b * Q4_B128_BLOCK_SIZE
            val end = min(start + Q4_B128_BLOCK_SIZE, values.size)
            var maxAbs = 0.0f
            for (i in start until end) {
                val a = abs(values[i])
                if (a > maxAbs) maxAbs = a
            }
            val scale = if (maxAbs > 0.0f) maxAbs / 7.0f else 0.0f
            val scaleF16 = f32ToF16(scale)
            val effScale = f16ToF32(scaleF16)
            out[off] = (scaleF16 and 0xFF).toByte()
            out[off + 1] = ((scaleF16 ushr 8) and 0xFF).toByte()
            for (j in 0 until 64) {
                val v0 = if (start + 2 * j < values.size) values[start + 2 * j] else 0.0f
                val v1 = if (start + 2 * j + 1 < values.size) values[start + 2 * j + 1] else 0.0f
                val q0 = if (effScale > 0.0f) (v0 / effScale).roundToInt().coerceIn(-8, 7) + 8 else 8
                val q1 = if (effScale > 0.0f) (v1 / effScale).roundToInt().coerceIn(-8, 7) + 8 else 8
                out[off + 2 + j] = ((q0 and 0x0F) or ((q1 and 0x0F) shl 4)).toByte()
            }
            off += Q4_B128_BLOCK_BYTES
        }
        return out
    }
}
