package np.com.nepalikeyboard.asr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Global cepstral mean/variance normalization statistics for the 80-bin log-mel frontend.
 */
data class CmvnStats(
    val mean: FloatArray,
    val invStd: FloatArray,
) {
    init {
        require(mean.size == LogMelExtractor.N_MELS) { "CMVN mean must have ${LogMelExtractor.N_MELS} bins" }
        require(invStd.size == LogMelExtractor.N_MELS) { "CMVN invStd must have ${LogMelExtractor.N_MELS} bins" }
    }

    companion object {
        fun fromMeanAndStd(mean: FloatArray, std: FloatArray): CmvnStats {
            require(mean.size == LogMelExtractor.N_MELS && std.size == LogMelExtractor.N_MELS) {
                "CMVN mean/std must have ${LogMelExtractor.N_MELS} bins"
            }
            val invStd = FloatArray(LogMelExtractor.N_MELS) { i ->
                1.0f / max(std[i], 1e-5f)
            }
            return CmvnStats(mean.copyOf(), invStd)
        }
    }
}

/**
 * Exact 16 kHz, 80-bin causal log-mel frontend matching Shrota Swara's `js/features.js`:
 * n_fft = 400, hop = 160, fmin = 20 Hz, fmax = 7600 Hz, Slaney-area-normalised triangles,
 * periodic Hann window, exact 400-point mixed-radix real-to-complex FFT
 * (200-pt 8x5x5 Cooley-Tukey + Hermitian unpack), and global CMVN.
 */
object LogMelExtractor {
    const val SAMPLE_RATE = 16_000
    const val N_FFT = 400
    const val HOP_LENGTH = 160
    const val HISTORY_SAMPLES = N_FFT - HOP_LENGTH // 240
    const val N_MELS = 80
    internal const val N_FREQ = N_FFT / 2 + 1 // 201
    internal const val HALF_FFT = N_FFT / 2 // 200
    private const val FMIN = 20.0
    private const val FMAX = 7600.0

    internal val SQRT1_2 = sqrt(0.5)
    internal val C5_1 = cos((2.0 * PI) / 5.0)
    internal val S5_1 = sin((2.0 * PI) / 5.0)
    internal val C5_2 = cos((4.0 * PI) / 5.0)
    internal val S5_2 = sin((4.0 * PI) / 5.0)

    internal class Tables {
        val win = DoubleArray(N_FFT) { n ->
            0.5 - 0.5 * cos((2.0 * PI * n) / N_FFT)
        }
        val tw200Re = DoubleArray(HALF_FFT)
        val tw200Im = DoubleArray(HALF_FFT)
        val tw25Re = DoubleArray(25)
        val tw25Im = DoubleArray(25)
        val tw400Re = DoubleArray(100)
        val tw400Im = DoubleArray(100)
        val fbIdx = Array(N_MELS) { IntArray(0) }
        val fbWeight = Array(N_MELS) { FloatArray(0) }

        init {
            for (n1 in 0 until 25) {
                for (k2 in 0 until 8) {
                    val a = (2.0 * PI * n1 * k2) / HALF_FFT
                    tw200Re[n1 * 8 + k2] = cos(a)
                    tw200Im[n1 * 8 + k2] = -sin(a)
                }
            }
            for (p1 in 0 until 5) {
                for (q2 in 0 until 5) {
                    val a = (2.0 * PI * p1 * q2) / 25.0
                    tw25Re[p1 * 5 + q2] = cos(a)
                    tw25Im[p1 * 5 + q2] = -sin(a)
                }
            }
            for (k in 0 until 100) {
                val a = (2.0 * PI * k) / N_FFT
                tw400Re[k] = cos(a)
                tw400Im[k] = -sin(a)
            }

            val fftFreqs = DoubleArray(N_FREQ) { i ->
                (i.toDouble() * SAMPLE_RATE) / 2.0 / (N_FREQ - 1)
            }
            val mmin = hz2mel(FMIN)
            val mmax = hz2mel(FMAX)
            val melHz = DoubleArray(N_MELS + 2) { i ->
                mel2hz(mmin + ((mmax - mmin) * i) / (N_MELS + 1))
            }
            val tmpIdx = IntArray(N_FREQ)
            val tmpW = FloatArray(N_FREQ)
            for (m in 0 until N_MELS) {
                val l = melHz[m]
                val c = melHz[m + 1]
                val r = melHz[m + 2]
                val en = 2.0 / max(r - l, 1e-8)
                var count = 0
                for (k in 0 until N_FREQ) {
                    val up = (fftFreqs[k] - l) / max(c - l, 1e-8)
                    val down = (r - fftFreqs[k]) / max(r - c, 1e-8)
                    val v = max(0.0, min(up, down)) * en
                    if (v > 0.0) {
                        tmpIdx[count] = k
                        tmpW[count] = v.toFloat()
                        count++
                    }
                }
                fbIdx[m] = tmpIdx.copyOf(count)
                fbWeight[m] = tmpW.copyOf(count)
            }
        }

        private fun hz2mel(f: Double): Double = 2595.0 * log10(1.0 + f / 700.0)
        private fun mel2hz(m: Double): Double = 700.0 * 10.0.pow(m / 2595.0) - 700.0
    }

    internal val sharedTables: Tables by lazy { Tables() }

    /**
     * One-shot causal log-mel extraction for a complete 16 kHz mono waveform in [-1, 1].
     * Returns pair of (flattened [frames * 80] float features, frameCount).
     */
    fun logMel(wave: FloatArray, cmvn: CmvnStats): Pair<FloatArray, Int> {
        val extractor = StreamingLogMel(cmvn)
        val result = extractor.process(wave, wave.size)
        return result.data.copyOf(result.frames * N_MELS) to result.frames
    }
}

/**
 * Stateful causal log-mel extractor with a 240-sample waveform history buffer and
 * reusable scratch arrays so steady-state streaming chunks allocate zero heap memory.
 */
class StreamingLogMel(private val cmvn: CmvnStats) {
    data class MelChunk(val data: FloatArray, val frames: Int)

    private val t = LogMelExtractor.sharedTables
    private val mean = cmvn.mean
    private val invStd = cmvn.invStd

    // Reusable per-instance FFT scratch buffers (single-threaded per streaming session).
    private val stageRe = DoubleArray(LogMelExtractor.HALF_FFT)
    private val stageIm = DoubleArray(LogMelExtractor.HALF_FFT)
    private val zRe = DoubleArray(LogMelExtractor.HALF_FFT)
    private val zIm = DoubleArray(LogMelExtractor.HALF_FFT)
    private val t25Re = DoubleArray(25)
    private val t25Im = DoubleArray(25)
    private val power = DoubleArray(LogMelExtractor.N_FREQ)

    // Waveform tail buffer (starts with 240 zero samples for causal framing).
    private var tail = FloatArray(LogMelExtractor.HISTORY_SAMPLES)
    private var tailLen = LogMelExtractor.HISTORY_SAMPLES
    private var workBuf = FloatArray(LogMelExtractor.HISTORY_SAMPLES + 5120)
    private var outBuf = FloatArray(32 * LogMelExtractor.N_MELS)

    fun reset() {
        if (tail.size < LogMelExtractor.HISTORY_SAMPLES) {
            tail = FloatArray(LogMelExtractor.HISTORY_SAMPLES)
        } else {
            tail.fill(0f, 0, LogMelExtractor.HISTORY_SAMPLES)
        }
        tailLen = LogMelExtractor.HISTORY_SAMPLES
    }

    /**
     * Processes [length] samples from [pcmChunk] starting at [offset].
     * Note: the returned [MelChunk.data] array is backed by an internal reusable buffer
     * whose valid slice is `0 until (frames * N_MELS)`.
     */
    fun process(pcmChunk: FloatArray, length: Int = pcmChunk.size, offset: Int = 0): MelChunk {
        if (length <= 0) return MelChunk(outBuf, 0)
        val totalLen = tailLen + length
        if (workBuf.size < totalLen) {
            workBuf = FloatArray(totalLen)
        }
        tail.copyInto(workBuf, destinationOffset = 0, startIndex = 0, endIndex = tailLen)
        pcmChunk.copyInto(workBuf, destinationOffset = tailLen, startIndex = offset, endIndex = offset + length)

        val frames = if (totalLen >= LogMelExtractor.N_FFT) {
            floor(((totalLen - LogMelExtractor.N_FFT).toDouble()) / LogMelExtractor.HOP_LENGTH).toInt() + 1
        } else {
            0
        }
        val consumed = frames * LogMelExtractor.HOP_LENGTH
        val nextTailLen = totalLen - consumed
        if (tail.size < nextTailLen) {
            tail = FloatArray(nextTailLen)
        }
        workBuf.copyInto(tail, destinationOffset = 0, startIndex = consumed, endIndex = totalLen)
        tailLen = nextTailLen

        if (frames == 0) return MelChunk(outBuf, 0)

        val neededFloats = frames * LogMelExtractor.N_MELS
        if (outBuf.size < neededFloats) {
            outBuf = FloatArray(neededFloats)
        }

        val fbIdx = t.fbIdx
        val fbWeight = t.fbWeight
        for (f in 0 until frames) {
            fft400Power(workBuf, f * LogMelExtractor.HOP_LENGTH)
            val rowOff = f * LogMelExtractor.N_MELS
            for (m in 0 until LogMelExtractor.N_MELS) {
                val idx = fbIdx[m]
                val w = fbWeight[m]
                var acc = 0.0
                for (j in idx.indices) {
                    acc += power[idx[j]] * w[j]
                }
                val logVal = ln(max(acc, 1e-10)).toFloat()
                outBuf[rowOff + m] = (logVal - mean[m]) * invStd[m]
            }
        }
        return MelChunk(outBuf, frames)
    }

    private fun fft400Power(x: FloatArray, off: Int) {
        val win = t.win
        val tw200Re = t.tw200Re
        val tw200Im = t.tw200Im
        val tw25Re = t.tw25Re
        val tw25Im = t.tw25Im
        val tw400Re = t.tw400Re
        val tw400Im = t.tw400Im
        val sqrt12 = LogMelExtractor.SQRT1_2
        val c51 = LogMelExtractor.C5_1
        val s51 = LogMelExtractor.S5_1
        val c52 = LogMelExtractor.C5_2
        val s52 = LogMelExtractor.S5_2

        // Stage 1: Pack windowed 400-sample real frame into 200 complex values,
        // run 25 radix-8 butterflies (stride 25), and apply W_200 twiddles.
        for (n1 in 0 until 25) {
            val b = n1 shl 1
            val xo = off + b
            val r0 = x[xo] * win[b]
            val i0 = x[xo + 1] * win[b + 1]
            val r1 = x[xo + 50] * win[b + 50]
            val i1 = x[xo + 51] * win[b + 51]
            val r2 = x[xo + 100] * win[b + 100]
            val i2 = x[xo + 101] * win[b + 101]
            val r3 = x[xo + 150] * win[b + 150]
            val i3 = x[xo + 151] * win[b + 151]
            val r4 = x[xo + 200] * win[b + 200]
            val i4 = x[xo + 201] * win[b + 201]
            val r5 = x[xo + 250] * win[b + 250]
            val i5 = x[xo + 251] * win[b + 251]
            val r6 = x[xo + 300] * win[b + 300]
            val i6 = x[xo + 301] * win[b + 301]
            val r7 = x[xo + 350] * win[b + 350]
            val i7 = x[xo + 351] * win[b + 351]

            // Even 4-point FFT (0, 2, 4, 6)
            val e0r = r0 + r4
            val e0i = i0 + i4
            val e1r = r0 - r4
            val e1i = i0 - i4
            val e2r = r2 + r6
            val e2i = i2 + i6
            val e3r = r2 - r6
            val e3i = i2 - i6
            val E0r = e0r + e2r
            val E0i = e0i + e2i
            val E2r = e0r - e2r
            val E2i = e0i - e2i
            val E1r = e1r + e3i
            val E1i = e1i - e3r
            val E3r = e1r - e3i
            val E3i = e1i + e3r

            // Odd 4-point FFT (1, 3, 5, 7)
            val o0r = r1 + r5
            val o0i = i1 + i5
            val o1r = r1 - r5
            val o1i = i1 - i5
            val o2r = r3 + r7
            val o2i = i3 + i7
            val o3r = r3 - r7
            val o3i = i3 - i7
            val O0r = o0r + o2r
            val O0i = o0i + o2i
            val O2r = o0r - o2r
            val O2i = o0i - o2i
            val O1r = o1r + o3i
            val O1i = o1i - o3r
            val O3r = o1r - o3i
            val O3i = o1i + o3r

            // Combine with W_8^k
            val t1r = sqrt12 * (O1r + O1i)
            val t1i = sqrt12 * (O1i - O1r)
            val t2r = O2i
            val t2i = -O2r
            val t3r = sqrt12 * (O3i - O3r)
            val t3i = -sqrt12 * (O3r + O3i)

            val y0r = E0r + O0r
            val y0i = E0i + O0i
            val y4r = E0r - O0r
            val y4i = E0i - O0i
            val y1r = E1r + t1r
            val y1i = E1i + t1i
            val y5r = E1r - t1r
            val y5i = E1i - t1i
            val y2r = E2r + t2r
            val y2i = E2i + t2i
            val y6r = E2r - t2r
            val y6i = E2i - t2i
            val y3r = E3r + t3r
            val y3i = E3i + t3i
            val y7r = E3r - t3r
            val y7i = E3i - t3i

            val tb = n1 * 8
            stageRe[n1] = y0r
            stageIm[n1] = y0i

            var c = tw200Re[tb + 1]
            var s = tw200Im[tb + 1]
            stageRe[25 + n1] = y1r * c - y1i * s
            stageIm[25 + n1] = y1r * s + y1i * c

            c = tw200Re[tb + 2]
            s = tw200Im[tb + 2]
            stageRe[50 + n1] = y2r * c - y2i * s
            stageIm[50 + n1] = y2r * s + y2i * c

            c = tw200Re[tb + 3]
            s = tw200Im[tb + 3]
            stageRe[75 + n1] = y3r * c - y3i * s
            stageIm[75 + n1] = y3r * s + y3i * c

            c = tw200Re[tb + 4]
            s = tw200Im[tb + 4]
            stageRe[100 + n1] = y4r * c - y4i * s
            stageIm[100 + n1] = y4r * s + y4i * c

            c = tw200Re[tb + 5]
            s = tw200Im[tb + 5]
            stageRe[125 + n1] = y5r * c - y5i * s
            stageIm[125 + n1] = y5r * s + y5i * c

            c = tw200Re[tb + 6]
            s = tw200Im[tb + 6]
            stageRe[150 + n1] = y6r * c - y6i * s
            stageIm[150 + n1] = y6r * s + y6i * c

            c = tw200Re[tb + 7]
            s = tw200Im[tb + 7]
            stageRe[175 + n1] = y7r * c - y7i * s
            stageIm[175 + n1] = y7r * s + y7i * c
        }

        // Stage 2: 8 radix-25 FFTs, each factored as 5 x 5 radix-5 butterflies with W_25 twiddles.
        for (k2 in 0 until 8) {
            val sb = k2 * 25
            for (p1 in 0 until 5) {
                val i0 = sb + p1
                val a0r = stageRe[i0]
                val a0i = stageIm[i0]
                val a1r = stageRe[i0 + 5]
                val a1i = stageIm[i0 + 5]
                val a2r = stageRe[i0 + 10]
                val a2i = stageIm[i0 + 10]
                val a3r = stageRe[i0 + 15]
                val a3i = stageIm[i0 + 15]
                val a4r = stageRe[i0 + 20]
                val a4i = stageIm[i0 + 20]

                val t1r = a1r + a4r
                val t1i = a1i + a4i
                val t2r = a2r + a3r
                val t2i = a2i + a3i
                val t3r = a1r - a4r
                val t3i = a1i - a4i
                val t4r = a2r - a3r
                val t4i = a2i - a3i
                val m1r = a0r + c51 * t1r + c52 * t2r
                val m1i = a0i + c51 * t1i + c52 * t2i
                val n1r = s51 * t3r + s52 * t4r
                val n1i = s51 * t3i + s52 * t4i
                val m2r = a0r + c52 * t1r + c51 * t2r
                val m2i = a0i + c52 * t1i + c51 * t2i
                val n2r = s52 * t3r - s51 * t4r
                val n2i = s52 * t3i - s51 * t4i

                val y1r = m1r + n1i
                val y1i = m1i - n1r
                val y4r = m1r - n1i
                val y4i = m1i + n1r
                val y2r = m2r + n2i
                val y2i = m2i - n2r
                val y3r = m2r - n2i
                val y3i = m2i + n2r

                val tb = p1 * 5
                t25Re[p1] = a0r + t1r + t2r
                t25Im[p1] = a0i + t1i + t2i

                var c = tw25Re[tb + 1]
                var s = tw25Im[tb + 1]
                t25Re[5 + p1] = y1r * c - y1i * s
                t25Im[5 + p1] = y1r * s + y1i * c

                c = tw25Re[tb + 2]
                s = tw25Im[tb + 2]
                t25Re[10 + p1] = y2r * c - y2i * s
                t25Im[10 + p1] = y2r * s + y2i * c

                c = tw25Re[tb + 3]
                s = tw25Im[tb + 3]
                t25Re[15 + p1] = y3r * c - y3i * s
                t25Im[15 + p1] = y3r * s + y3i * c

                c = tw25Re[tb + 4]
                s = tw25Im[tb + 4]
                t25Re[20 + p1] = y4r * c - y4i * s
                t25Im[20 + p1] = y4r * s + y4i * c
            }

            for (q2 in 0 until 5) {
                val i0 = q2 * 5
                val a0r = t25Re[i0]
                val a0i = t25Im[i0]
                val a1r = t25Re[i0 + 1]
                val a1i = t25Im[i0 + 1]
                val a2r = t25Re[i0 + 2]
                val a2i = t25Im[i0 + 2]
                val a3r = t25Re[i0 + 3]
                val a3i = t25Im[i0 + 3]
                val a4r = t25Re[i0 + 4]
                val a4i = t25Im[i0 + 4]

                val t1r = a1r + a4r
                val t1i = a1i + a4i
                val t2r = a2r + a3r
                val t2i = a2i + a3i
                val t3r = a1r - a4r
                val t3i = a1i - a4i
                val t4r = a2r - a3r
                val t4i = a2i - a3i
                val m1r = a0r + c51 * t1r + c52 * t2r
                val m1i = a0i + c51 * t1i + c52 * t2i
                val n1r = s51 * t3r + s52 * t4r
                val n1i = s51 * t3i + s52 * t4i
                val m2r = a0r + c52 * t1r + c51 * t2r
                val m2i = a0i + c52 * t1i + c51 * t2i
                val n2r = s52 * t3r - s51 * t4r
                val n2i = s52 * t3i - s51 * t4i

                val zb = k2 + 8 * q2
                zRe[zb] = a0r + t1r + t2r
                zIm[zb] = a0i + t1i + t2i
                zRe[zb + 40] = m1r + n1i
                zIm[zb + 40] = m1i - n1r
                zRe[zb + 80] = m2r + n2i
                zIm[zb + 80] = m2i - n2r
                zRe[zb + 120] = m2r - n2i
                zIm[zb + 120] = m2i + n2r
                zRe[zb + 160] = m1r - n1i
                zIm[zb + 160] = m1i + n1r
            }
        }

        // Stage 3: Unpack Hermitian-symmetric 400-point real DFT bins k = 0..200 into squared magnitudes.
        val dc = zRe[0] + zIm[0]
        val nyq = zRe[0] - zIm[0]
        power[0] = dc * dc
        power[LogMelExtractor.HALF_FFT] = nyq * nyq
        power[100] = zRe[100] * zRe[100] + zIm[100] * zIm[100]

        for (k in 1 until 100) {
            val mk = LogMelExtractor.HALF_FFT - k
            val ar = zRe[k]
            val ai = zIm[k]
            val br = zRe[mk]
            val bi = zIm[mk]
            val er = 0.5 * (ar + br)
            val ei = 0.5 * (ai - bi)
            val or_ = 0.5 * (ai + bi)
            val oi = 0.5 * (br - ar)
            val c = tw400Re[k]
            val s = tw400Im[k]
            val tr = or_ * c - oi * s
            val ti = or_ * s + oi * c
            val xr = er + tr
            val xi = ei + ti
            val yr = er - tr
            val yi = ei - ti
            power[k] = xr * xr + xi * xi
            power[mk] = yr * yr + yi * yi
        }
    }
}
