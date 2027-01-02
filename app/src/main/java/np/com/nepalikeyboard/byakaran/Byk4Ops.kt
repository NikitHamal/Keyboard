package np.com.nepalikeyboard.byakaran

import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Core pure-Kotlin float32 neural network primitives for Byakaran v0.1. */
object Byk4Ops {
    private const val RMS_EPS = 1e-6f
    private const val ROPE_BASE = 10000.0

    /** RMSNorm: `out[outOff + i] = x[xOff + i] * rsqrt(mean(x^2) + 1e-6) * weight[i]`. */
    fun rmsnorm(
        x: FloatArray,
        xOff: Int,
        weight: FloatArray,
        out: FloatArray,
        outOff: Int,
        len: Int = weight.size,
    ) {
        var ss = 0.0f
        for (i in 0 until len) {
            val v = x[xOff + i]
            ss += v * v
        }
        val invRms = 1.0f / sqrt(ss / len.toFloat() + RMS_EPS)
        for (i in 0 until len) {
            out[outOff + i] = x[xOff + i] * invRms * weight[i]
        }
    }

    /** Precompute RoPE inverse frequencies `1.0 / (10000.0 ** (2*k / headDim))` for `k in 0..headDim/2`. */
    fun ropeInvFreq(headDim: Int): FloatArray {
        val half = headDim / 2
        return FloatArray(half) { k ->
            (1.0 / ROPE_BASE.pow((2 * k).toDouble() / headDim.toDouble())).toFloat()
        }
    }

    /** Apply interleaved even/odd RoPE in-place to `vec[off .. off + headDim)`. */
    fun applyRopeInterleaved(vec: FloatArray, off: Int, pos: Int, invFreq: FloatArray) {
        val p = pos.toDouble()
        for (k in invFreq.indices) {
            val theta = p * invFreq[k].toDouble()
            val sinT = sin(theta).toFloat()
            val cosT = cos(theta).toFloat()
            val idx0 = off + 2 * k
            val x0 = vec[idx0]
            val x1 = vec[idx0 + 1]
            vec[idx0] = x0 * cosT - x1 * sinT
            vec[idx0 + 1] = x0 * sinT + x1 * cosT
        }
    }

    /** Numerically stable in-place softmax over `logits[0 until len]`. */
    fun softmaxInplace(logits: FloatArray, len: Int = logits.size) {
        if (len <= 0) return
        var maxVal = Float.NEGATIVE_INFINITY
        for (i in 0 until len) {
            val v = logits[i]
            if (v > maxVal) maxVal = v
        }
        if (!maxVal.isFinite()) {
            val uniform = 1.0f / len.toFloat()
            for (i in 0 until len) logits[i] = uniform
            return
        }
        var sum = 0.0f
        for (i in 0 until len) {
            val e = exp((logits[i] - maxVal).toDouble()).toFloat()
            logits[i] = e
            sum += e
        }
        if (sum > 0.0f) {
            val inv = 1.0f / sum
            for (i in 0 until len) logits[i] *= inv
        }
    }

    /** Numerically stable log-softmax over `logits[0 until len]`, written into `out[0 until len]`. */
    fun logSoftmax(logits: FloatArray, out: FloatArray, len: Int = logits.size) {
        if (len <= 0) return
        var maxVal = Float.NEGATIVE_INFINITY
        for (i in 0 until len) {
            val v = logits[i]
            if (v > maxVal) maxVal = v
        }
        if (!maxVal.isFinite()) {
            val uniform = (-kotlin.math.ln(len.toDouble())).toFloat()
            for (i in 0 until len) out[i] = uniform
            return
        }
        var sumExp = 0.0
        for (i in 0 until len) {
            sumExp += exp((logits[i] - maxVal).toDouble())
        }
        val logZ = maxVal.toDouble() + kotlin.math.ln(sumExp)
        for (i in 0 until len) {
            out[i] = (logits[i].toDouble() - logZ).toFloat()
        }
    }

    fun sigmoid(x: Float): Float =
        if (x >= 0.0f) {
            (1.0 / (1.0 + exp((-x).toDouble()))).toFloat()
        } else {
            val ex = exp(x.toDouble())
            (ex / (1.0 + ex)).toFloat()
        }

    fun silu(x: Float): Float = x * sigmoid(x)

    fun dotF32(a: FloatArray, aOff: Int, b: FloatArray, bOff: Int, len: Int): Float {
        var sum = 0.0f
        for (i in 0 until len) {
            sum += a[aOff + i] * b[bOff + i]
        }
        return sum
    }
}
