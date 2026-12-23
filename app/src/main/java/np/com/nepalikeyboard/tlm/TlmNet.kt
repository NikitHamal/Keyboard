package np.com.nepalikeyboard.tlm

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Dependency-free inference core for the TinyLM transformers.
 *
 * It replaces ONNX Runtime (~15 MB of native code per ABI) with ~300 lines of Kotlin that read the packed
 * `*.tlmw` weight files produced by `tools/pack_tlm.py`. Weights are stored int8 on disk and expanded to
 * float once at load (the models are ~2.5 M parameters), activations are float. The stage-1 decoder uses a
 * KV cache so a keystroke costs a handful of single-token steps instead of re-running the whole prefix.
 */
internal object TlmNative {
    val available: Boolean = try {
        System.loadLibrary("tlm_neon")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    const val STATUS_OK = 0
    const val STATUS_CANCELLED = -1
    const val ENC_CANCELLED = -1L
    const val BEAM_MAX_LEN = 36

    @JvmStatic external fun allocFloats(data: FloatArray): Long
    @JvmStatic external fun mv(wPtr: Long, bPtr: Long, x: FloatArray, xo: Int, y: FloatArray, yo: Int, nOut: Int, nIn: Int)
    @JvmStatic external fun lnorm(gPtr: Long, bPtr: Long, x: FloatArray, xo: Int, y: FloatArray, yo: Int, n: Int)
    @JvmStatic external fun attend(
        q: FloatArray, qo: Int, k: FloatArray, v: FloatArray, n: Int,
        out: FloatArray, oo: Int, heads: Int, d: Int, sc: FloatArray, skip: BooleanArray?,
    )

    @JvmStatic external fun loadModel(bytes: ByteArray, d: Int, heads: Int, nEnc: Int, nDec: Int, nTgt: Int, maxHelpers: Int): Long
    @JvmStatic external fun freeModel(modelPtr: Long)
    @JvmStatic external fun nativeEncode(modelPtr: Long, srcIds: IntArray, cancelFlagPtr: Long, expectedGen: Long): Long
    @JvmStatic external fun freeEnc(encPtr: Long)
    @JvmStatic external fun nativeScore(
        modelPtr: Long, encPtr: Long,
        flatTokens: IntArray, offsets: IntArray, outScores: FloatArray,
        cancelFlagPtr: Long, expectedGen: Long,
    ): Int
    @JvmStatic external fun nativeBeam(
        modelPtr: Long, encPtr: Long, k: Int,
        outTokens: IntArray, outScores: FloatArray,
        cancelFlagPtr: Long, expectedGen: Long,
    ): Int

    @JvmStatic external fun allocCancelFlag(): Long
    @JvmStatic external fun setCancelFlag(flagPtr: Long, generation: Long)
    @JvmStatic external fun getCancelFlag(flagPtr: Long): Long
    @JvmStatic external fun freeCancelFlag(flagPtr: Long)

    @JvmStatic external fun loadCtx(bytes: ByteArray, heads: Int): Long
    @JvmStatic external fun freeCtx(ctxPtr: Long)
    @JvmStatic external fun nativeCtxScore(
        ctxPtr: Long,
        win: IntArray,
        cand: IntArray,
        outLogits: FloatArray,
        cancelFlagPtr: Long,
        expectedGen: Long,
    ): Int

    // Custom C++17/NEON GGUF v3 engine (tlm_gguf_jni.cpp inside libtlm_neon.so)
    @JvmStatic external fun loadGgufModel(bytes: ByteArray): Long
    @JvmStatic external fun freeGgufModel(modelPtr: Long)
    @JvmStatic external fun nativeGgufEncode(modelPtr: Long, srcIds: IntArray, cancelFlagPtr: Long, expectedGen: Long): Long
    @JvmStatic external fun freeGgufEnc(encPtr: Long)
    @JvmStatic external fun nativeGgufScore(
        modelPtr: Long, encPtr: Long,
        flatTokens: IntArray, offsets: IntArray, outScores: FloatArray,
        cancelFlagPtr: Long, expectedGen: Long,
    ): Int
    @JvmStatic external fun nativeGgufBeam(
        modelPtr: Long, encPtr: Long, k: Int,
        outTokens: IntArray, outScores: FloatArray,
        cancelFlagPtr: Long, expectedGen: Long,
    ): Int

    @JvmStatic external fun loadGgufCtx(bytes: ByteArray): Long
    @JvmStatic external fun freeGgufCtx(ctxPtr: Long)
    @JvmStatic external fun nativeGgufCtxScore(
        ctxPtr: Long,
        win: IntArray,
        cand: IntArray,
        outLogits: FloatArray,
        cancelFlagPtr: Long,
        expectedGen: Long,
    ): Int

    fun isGgufBytes(bytes: ByteArray): Boolean =
        bytes.size >= 4 &&
            bytes[0] == 'G'.code.toByte() &&
            bytes[1] == 'G'.code.toByte() &&
            bytes[2] == 'U'.code.toByte() &&
            bytes[3] == 'F'.code.toByte()
}

/** Shared native atomic generation flag polled lock-free by C++ encode/score/beam loops. */
class TlmCancelFlag : AutoCloseable {
    @Volatile
    var ptr: Long = if (TlmNative.available) TlmNative.allocCancelFlag() else 0L
        private set

    private val fallback = java.util.concurrent.atomic.AtomicLong(0L)

    fun set(generation: Long) {
        fallback.set(generation)
        val p = ptr
        if (p != 0L) TlmNative.setCancelFlag(p, generation)
    }

    fun get(): Long {
        val p = ptr
        return if (p != 0L) TlmNative.getCancelFlag(p) else fallback.get()
    }

    @Synchronized
    override fun close() {
        val p = ptr
        if (p != 0L) {
            ptr = 0L
            TlmNative.freeCancelFlag(p)
        }
    }
}

internal class Tensor(val dims: IntArray, val f: FloatArray?, val q: ByteArray?, val rowScale: FloatArray?)

internal class TlmWeights(bytes: ByteArray) {
    private val t = HashMap<String, Tensor>()

    init {
        if (TlmNative.isGgufBytes(bytes)) {
            parseGguf(bytes)
        } else {
            parseTlmw(bytes)
        }
    }

    private fun parseTlmw(bytes: ByteArray) {
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(b.get() == 'T'.code.toByte() && b.get() == 'L'.code.toByte() && b.get() == 'W'.code.toByte() && b.get() == '1'.code.toByte()) { "bad tlmw magic" }
        val n = b.int
        repeat(n) {
            val nameBytes = ByteArray(b.short.toInt() and 0xFFFF)
            b.get(nameBytes)
            val name = String(nameBytes, Charsets.UTF_8)
            val kind = b.get().toInt()
            val nd = b.get().toInt()
            val dims = IntArray(nd) { b.int }
            val cnt = dims.fold(1) { a, c -> a * c }
            when (kind) {
                0 -> {
                    val f = FloatArray(cnt)
                    b.asFloatBuffer().get(f)
                    b.position(b.position() + 4 * cnt)
                    t[name] = Tensor(dims, f, null, null)
                }
                1 -> {
                    val s = b.float
                    val q = ByteArray(cnt)
                    b.get(q)
                    t[name] = Tensor(dims, FloatArray(cnt) { q[it] * s }, null, null)
                }
                else -> {
                    val sc = FloatArray(dims[0])
                    b.asFloatBuffer().get(sc)
                    b.position(b.position() + 4 * dims[0])
                    val q = ByteArray(cnt)
                    b.get(q)
                    t[name] = Tensor(dims, null, q, sc)
                }
            }
        }
    }

    private fun parseGguf(bytes: ByteArray) {
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        b.position(4) // skip "GGUF"
        val version = b.int
        require(version == 2 || version == 3) { "unsupported GGUF version $version" }
        val tensorCount = b.long.toInt()
        val kvCount = b.long.toInt()
        var alignment = 32

        fun readStr(): String {
            val len = b.long.toInt()
            val arr = ByteArray(len)
            b.get(arr)
            return String(arr, Charsets.UTF_8)
        }

        fun skipValue(vtype: Int) {
            when (vtype) {
                0, 1, 7 -> b.position(b.position() + 1)
                2, 3 -> b.position(b.position() + 2)
                4, 5, 6 -> b.position(b.position() + 4)
                8 -> {
                    val len = b.long.toInt()
                    b.position(b.position() + len)
                }
                9 -> {
                    val elemType = b.int
                    val count = b.long.toInt()
                    repeat(count) { skipValue(elemType) }
                }
                10, 11, 12 -> b.position(b.position() + 8)
                else -> error("unsupported GGUF kv type $vtype")
            }
        }

        repeat(kvCount) {
            val key = readStr()
            val vtype = b.int
            if (key == "general.alignment" && (vtype == 4 || vtype == 5)) {
                alignment = b.int.coerceAtLeast(1)
            } else {
                skipValue(vtype)
            }
        }

        class Entry(val name: String, val dims: IntArray, val ggmlType: Int, val offset: Int)
        val entries = ArrayList<Entry>(tensorCount)
        repeat(tensorCount) {
            val name = readStr()
            val nd = b.int
            val ne = IntArray(nd) { b.long.toInt() }
            // GGUF stores dims innermost-first [ne0, ne1, ...]; reverse to row-major [rows, cols].
            val dims = if (nd == 2) intArrayOf(ne[1], ne[0]) else ne
            val ggmlType = b.int
            val off = b.long.toInt()
            entries.add(Entry(name, dims, ggmlType, off))
        }

        val dataStart = ((b.position() + alignment - 1) / alignment) * alignment
        val scales = HashMap<String, FloatArray>()
        val rawI8 = ArrayList<Pair<Entry, ByteArray>>()

        for (e in entries) {
            val cnt = e.dims.fold(1) { acc, v -> acc * v }
            val pos = dataStart + e.offset
            when (e.ggmlType) {
                0 -> { // F32
                    b.position(pos)
                    val f = FloatArray(cnt)
                    b.asFloatBuffer().get(f)
                    if (e.name.endsWith(".scale")) {
                        scales[e.name.removeSuffix(".scale")] = f
                    } else {
                        t[e.name] = Tensor(e.dims, f, null, null)
                    }
                }
                24 -> { // I8
                    val q = ByteArray(cnt)
                    System.arraycopy(bytes, pos, q, 0, cnt)
                    rawI8.add(e to q)
                }
                else -> error("unsupported GGUF tensor type ${e.ggmlType} for ${e.name}")
            }
        }

        for ((e, q) in rawI8) {
            val baseName = e.name.removeSuffix(".weight")
            val sc = scales[baseName] ?: error("missing scale tensor for ${e.name}")
            if (sc.size == 1) {
                val s = sc[0]
                t[e.name] = Tensor(e.dims, FloatArray(q.size) { q[it] * s }, null, null)
            } else {
                // Per-row quantized embedding (e.g. ctx emb.weight + emb.scale).
                val tensor = Tensor(e.dims, null, q, sc)
                t[e.name] = tensor
                if (e.name == "emb.weight") t["emb"] = tensor
            }
        }

        // Alias GGUF tensor names expected by KotlinCtx.
        t["pos.weight"]?.let { if (!t.containsKey("pos")) t["pos"] = it }
    }

    operator fun get(name: String): Tensor = t[name] ?: error("missing tensor $name")
    fun has(name: String) = t.containsKey(name)
    fun f(name: String): FloatArray = get(name).f!!
    fun lin(prefix: String): Lin {
        val w = get("$prefix.weight")
        val b = f("$prefix.bias")
        return if (TlmNative.available) {
            val wp = TlmNative.allocFloats(w.f!!)
            val bp = TlmNative.allocFloats(b)
            t.remove("$prefix.weight")
            t.remove("$prefix.bias")
            Lin(null, null, w.dims[0], w.dims[1], wp, bp)
        } else {
            Lin(w.f!!, b, w.dims[0], w.dims[1], 0L, 0L)
        }
    }
    fun norm(prefix: String): LNorm {
        val g = f("$prefix.weight")
        val b = f("$prefix.bias")
        return if (TlmNative.available) {
            val gp = TlmNative.allocFloats(g)
            val bp = TlmNative.allocFloats(b)
            t.remove("$prefix.weight")
            t.remove("$prefix.bias")
            LNorm(null, null, g.size, gp, bp)
        } else {
            LNorm(g, b, g.size, 0L, 0L)
        }
    }
}

internal class Lin(
    private val w: FloatArray?,
    private val b: FloatArray?,
    val nOut: Int,
    val nIn: Int,
    private val wPtr: Long,
    private val bPtr: Long,
) {
    /**
     * y = W x + b. Uses ARM NEON C++ kernel on Android (`TlmNative.mv`); falls back to 4-accumulator Kotlin on host JVM.
     */
    fun mv(x: FloatArray, xo: Int, y: FloatArray, yo: Int) {
        if (wPtr != 0L) {
            TlmNative.mv(wPtr, bPtr, x, xo, y, yo, nOut, nIn)
            return
        }
        val wf = w!!
        val bf = b!!
        var base = 0
        val n8 = nIn and 7.inv()
        for (o in 0 until nOut) {
            var s0 = bf[o]
            var s1 = 0f
            var s2 = 0f
            var s3 = 0f
            var i = 0
            while (i < n8) {
                val wi = base + i
                val xi = xo + i
                s0 += wf[wi] * x[xi] + wf[wi + 4] * x[xi + 4]
                s1 += wf[wi + 1] * x[xi + 1] + wf[wi + 5] * x[xi + 5]
                s2 += wf[wi + 2] * x[xi + 2] + wf[wi + 6] * x[xi + 6]
                s3 += wf[wi + 3] * x[xi + 3] + wf[wi + 7] * x[xi + 7]
                i += 8
            }
            while (i < nIn) { s0 += wf[base + i] * x[xo + i]; i++ }
            y[yo + o] = (s0 + s1) + (s2 + s3)
            base += nIn
        }
    }
}

internal class LNorm(
    private val g: FloatArray?,
    private val b: FloatArray?,
    private val n: Int,
    private val gPtr: Long,
    private val bPtr: Long,
) {
    fun apply(x: FloatArray, xo: Int, y: FloatArray, yo: Int) {
        if (gPtr != 0L) {
            TlmNative.lnorm(gPtr, bPtr, x, xo, y, yo, n)
            return
        }
        val gf = g!!
        val bf = b!!
        var mu = 0f
        for (i in 0 until n) mu += x[xo + i]
        mu /= n
        var v = 0f
        for (i in 0 until n) { val d = x[xo + i] - mu; v += d * d }
        val inv = 1f / sqrt(v / n + 1e-5f)
        for (i in 0 until n) y[yo + i] = (x[xo + i] - mu) * inv * gf[i] + bf[i]
    }
}

internal object Nn {
    /** erf, Abramowitz & Stegun 7.1.26 refined (|err| < 1.5e-7) - used only to build the GELU table. */
    private fun erf(x: Float): Float {
        val s = if (x < 0) -1f else 1f
        val a = if (x < 0) -x else x
        val t = 1f / (1f + 0.3275911f * a)
        val y = 1f - (((((1.061405429f * t - 1.453152027f) * t) + 1.421413741f) * t - 0.284496736f) * t + 0.254829592f) * t * exp(-a * a)
        return s * y
    }

    private fun geluExact(x: Float): Float = 0.5f * x * (1f + erf(x * 0.70710678f))

    private const val G_RANGE = 8f
    private const val G_RES = 64f
    private val geluTable = FloatArray((2 * G_RANGE * G_RES).toInt() + 2) { geluExact(it / G_RES - G_RANGE) }

    /** GELU by table lookup + linear interpolation (step 1/64, error < 4e-5): no exp() per activation. */
    fun gelu(x: Float): Float {
        if (x >= G_RANGE) return x
        if (x <= -G_RANGE) return 0f
        val p = (x + G_RANGE) * G_RES
        val i = p.toInt()
        val f = p - i
        val t0 = geluTable[i]
        return t0 + (geluTable[i + 1] - t0) * f
    }

    fun geluInPlace(a: FloatArray, n: Int) {
        for (i in 0 until n) a[i] = gelu(a[i])
    }

    fun dot(a: FloatArray, ao: Int, b: FloatArray, bo: Int, n: Int): Float {
        var s0 = 0f; var s1 = 0f; var s2 = 0f; var s3 = 0f
        var i = 0
        val n4 = n and 3.inv()
        while (i < n4) {
            s0 += a[ao + i] * b[bo + i]
            s1 += a[ao + i + 1] * b[bo + i + 1]
            s2 += a[ao + i + 2] * b[bo + i + 2]
            s3 += a[ao + i + 3] * b[bo + i + 3]
            i += 4
        }
        while (i < n) { s0 += a[ao + i] * b[bo + i]; i++ }
        return (s0 + s1) + (s2 + s3)
    }

    /** Single-query multi-head attention over [n] keys; [skip] (optional) marks masked key positions. */
    fun attend(
        q: FloatArray, qo: Int, k: FloatArray, v: FloatArray, n: Int, out: FloatArray, oo: Int, heads: Int, d: Int,
        sc: FloatArray, skip: BooleanArray? = null,
    ) {
        if (TlmNative.available) {
            TlmNative.attend(q, qo, k, v, n, out, oo, heads, d, sc, skip)
            return
        }
        val dk = d / heads
        val scale = 1f / sqrt(dk.toFloat())
        for (h in 0 until heads) {
            val ho = h * dk
            var mx = -3.4e38f
            for (j in 0 until n) {
                if (skip != null && skip[j]) { sc[j] = -3.4e38f; continue }
                val s = dot(q, qo + ho, k, j * d + ho, dk) * scale
                sc[j] = s
                if (s > mx) mx = s
            }
            var z = 0f
            for (j in 0 until n) {
                if (skip != null && skip[j]) { sc[j] = 0f; continue }
                val e = exp(sc[j] - mx); sc[j] = e; z += e
            }
            val inv = 1f / z
            for (i in 0 until dk) out[oo + ho + i] = 0f
            for (j in 0 until n) {
                val p = sc[j]
                if (p == 0f) continue
                val vo = j * d + ho
                for (i in 0 until dk) out[oo + ho + i] += p * v[vo + i]
            }
            for (i in 0 until dk) out[oo + ho + i] *= inv
        }
    }
}

/** Knobs shared with the Android layer (kept out of the pure-Kotlin core so the JVM harness still compiles). */
object TlmTuning {
    /** Called once at the start of every inference helper thread (the app lifts it to display priority). */
    @Volatile var threadInit: Runnable? = null

    /** Upper bound for extra scoring threads besides the caller. 0 disables parallel scoring. */
    @Volatile var maxHelperThreads: Int = 3

    /** SystemClock-independent nanoTime of the latest keystroke request; background warm-up yields while the user types. */
    @Volatile var lastKeystrokeNanos: Long = 0L

    private val sharedCancelFlag: TlmCancelFlag by lazy { TlmCancelFlag() }

    /** Native pointer to the shared generation cancel flag (0L when native library is unavailable). */
    val cancelFlagPtr: Long
        get() = if (TlmNative.available) sharedCancelFlag.ptr else 0L

    /** Updates the shared native cancellation generation counter when a newer keystroke supersedes prior work. */
    fun setGeneration(generation: Long) {
        if (TlmNative.available) sharedCancelFlag.set(generation)
    }

    fun userIsTyping(withinMs: Long = 1200L): Boolean =
        lastKeystrokeNanos != 0L && System.nanoTime() - lastKeystrokeNanos < withinMs * 1_000_000L
}

/** Thrown from inside a long computation when the request was superseded by a newer keystroke. */
class TlmStale : RuntimeException(null, null, false, false)

/** Stage 1: character-level encoder/decoder transformer with cached cross- and self-attention. */
internal class TlmSeq2Seq(private val w: TlmWeights, val d: Int, private val heads: Int, private val nEnc: Int, private val nDec: Int, val nTgt: Int) {
    private class EncL(val n1: LNorm, val q: Lin, val k: Lin, val v: Lin, val o: Lin, val n2: LNorm, val fa: Lin, val fb: Lin)
    private class DecL(
        val n1: LNorm, val sq: Lin, val sk: Lin, val sv: Lin, val so: Lin,
        val n2: LNorm, val cq: Lin, val ck: Lin, val cv: Lin, val co: Lin,
        val n3: LNorm, val fa: Lin, val fb: Lin,
    )

    private val se = w.f("se.weight"); private val sp = w.f("sp.weight")
    private val te = w.f("te.weight"); private val tp = w.f("tp.weight")
    private val ne = w.norm("ne"); private val nd = w.norm("nd"); private val outL = w.lin("out")
    private val enc = List(nEnc) { l -> val p = "enc.$l"; EncL(w.norm("$p.n1"), w.lin("$p.att.q"), w.lin("$p.att.k"), w.lin("$p.att.v"), w.lin("$p.att.o"), w.norm("$p.n2"), w.lin("$p.ff.a"), w.lin("$p.ff.b")) }
    private val dec = List(nDec) { l ->
        val p = "dec.$l"
        DecL(
            w.norm("$p.n1"), w.lin("$p.sa.q"), w.lin("$p.sa.k"), w.lin("$p.sa.v"), w.lin("$p.sa.o"),
            w.norm("$p.n2"), w.lin("$p.ca.q"), w.lin("$p.ca.k"), w.lin("$p.ca.v"), w.lin("$p.ca.o"),
            w.norm("$p.n3"), w.lin("$p.ff.a"), w.lin("$p.ff.b"),
        )
    }
    val maxPos = tp.size / d
    private val ffDim = enc[0].fa.nOut
    private val sqrtD = sqrt(d.toFloat())

    class Enc(val ids: IntArray, val crossK: Array<FloatArray>, val crossV: Array<FloatArray>)

    /** Per-hypothesis decoder state: self-attention KV cache for every layer. */
    class Dec(layers: Int, positions: Int, d: Int) {
        val k = Array(layers) { FloatArray(positions * d) }
        val v = Array(layers) { FloatArray(positions * d) }
        fun copyFrom(o: Dec, upTo: Int, d: Int) {
            for (l in k.indices) {
                System.arraycopy(o.k[l], 0, k[l], 0, upTo * d)
                System.arraycopy(o.v[l], 0, v[l], 0, upTo * d)
            }
        }
    }

    fun newDec() = Dec(nDec, maxPos, d)

    /**
     * Everything one decoding thread needs, allocated once: step temporaries, a decoder KV cache, and the per-position
     * log-prob rows of the prefix being scored. Threads never share a [Scr].
     */
    inner class Scr {
        val x = FloatArray(d); val y = FloatArray(d); val q = FloatArray(d); val a = FloatArray(d); val tmp = FloatArray(d)
        val ff = FloatArray(ffDim)
        val sc = FloatArray(64)
        val dec = newDec()
        val lp = Array(maxPos) { FloatArray(nTgt) }
        val consumed = IntArray(maxPos)
        var consumedLen = 0
    }

    fun newScr() = Scr()

    private val encSc = FloatArray(64)
    private val encFf = FloatArray(ffDim)

    fun encode(src: IntArray, stale: (() -> Boolean)?): Enc {
        val s = src.size
        val x = FloatArray(s * d)
        for (i in 0 until s) for (j in 0 until d) x[i * d + j] = se[src[i] * d + j] * sqrtD + sp[i * d + j]
        val y = FloatArray(s * d); val q = FloatArray(s * d); val k = FloatArray(s * d); val v = FloatArray(s * d); val a = FloatArray(s * d); val tmp = FloatArray(d)
        for (l in enc) {
            if (stale?.invoke() == true) throw TlmStale()
            for (i in 0 until s) { l.n1.apply(x, i * d, y, i * d); l.q.mv(y, i * d, q, i * d); l.k.mv(y, i * d, k, i * d); l.v.mv(y, i * d, v, i * d) }
            for (i in 0 until s) {
                Nn.attend(q, i * d, k, v, s, a, i * d, heads, d, encSc)
                l.o.mv(a, i * d, tmp, 0)
                for (j in 0 until d) x[i * d + j] += tmp[j]
            }
            for (i in 0 until s) {
                l.n2.apply(x, i * d, y, i * d); l.fa.mv(y, i * d, encFf, 0)
                Nn.geluInPlace(encFf, ffDim)
                l.fb.mv(encFf, 0, tmp, 0)
                for (j in 0 until d) x[i * d + j] += tmp[j]
            }
        }
        val mem = FloatArray(s * d)
        for (i in 0 until s) ne.apply(x, i * d, mem, i * d)
        val ck = Array(nDec) { FloatArray(s * d) }; val cv = Array(nDec) { FloatArray(s * d) }
        for (l in 0 until nDec) for (i in 0 until s) { dec[l].ck.mv(mem, i * d, ck[l], i * d); dec[l].cv.mv(mem, i * d, cv[l], i * d) }
        return Enc(src, ck, cv)
    }

    /**
     * One decoder step: consume [token] at position [pos] using [st]'s KV cache; writes log-probs over the target vocab
     * into [out].
     */
    fun step(e: Enc, st: Dec, token: Int, pos: Int, r: Scr, out: FloatArray) {
        val x = r.x; val y = r.y; val q = r.q; val a = r.a; val tmp = r.tmp; val ff = r.ff
        for (j in 0 until d) x[j] = te[token * d + j] * sqrtD + tp[pos * d + j]
        val s = e.ids.size
        for (li in 0 until nDec) {
            val l = dec[li]
            l.n1.apply(x, 0, y, 0)
            l.sq.mv(y, 0, q, 0)
            l.sk.mv(y, 0, st.k[li], pos * d)
            l.sv.mv(y, 0, st.v[li], pos * d)
            Nn.attend(q, 0, st.k[li], st.v[li], pos + 1, a, 0, heads, d, r.sc)
            l.so.mv(a, 0, tmp, 0)
            for (j in 0 until d) x[j] += tmp[j]
            l.n2.apply(x, 0, y, 0)
            l.cq.mv(y, 0, q, 0)
            Nn.attend(q, 0, e.crossK[li], e.crossV[li], s, a, 0, heads, d, r.sc)
            l.co.mv(a, 0, tmp, 0)
            for (j in 0 until d) x[j] += tmp[j]
            l.n3.apply(x, 0, y, 0)
            l.fa.mv(y, 0, ff, 0)
            Nn.geluInPlace(ff, ffDim)
            l.fb.mv(ff, 0, tmp, 0)
            for (j in 0 until d) x[j] += tmp[j]
        }
        nd.apply(x, 0, y, 0)
        outL.mv(y, 0, out, 0)
        var mx = out[0]
        for (i in 1 until nTgt) if (out[i] > mx) mx = out[i]
        var z = 0f
        for (i in 0 until nTgt) z += exp(out[i] - mx)
        val lz = mx + ln(z)
        for (i in 0 until nTgt) out[i] -= lz
    }
}

/**
 * [Neural] backend backed by the native C++ `TlmEngine` on Android (1 JNI call per encode/score/beam stage,
 * zero activation/KV copies) with automatic fallback to the pure-Kotlin `TlmSeq2Seq` core on host JVMs.
 */
class KtNeural(
    bytes: ByteArray,
    vocabSrc: List<String>,
    private val tgt: List<String>,
    private val maxSrc: Int,
    d: Int,
    heads: Int,
    nEnc: Int,
    nDec: Int,
    val lower: Boolean = false,
    forceKotlin: Boolean = false,
) : Neural, AutoCloseable {
    private val isGguf: Boolean = TlmNative.isGgufBytes(bytes)

    @Volatile
    private var modelPtr: Long = if (!forceKotlin && TlmNative.available) {
        if (isGguf) {
            TlmNative.loadGgufModel(bytes)
        } else {
            TlmNative.loadModel(bytes, d, heads, nEnc, nDec, tgt.size, TlmTuning.maxHelperThreads)
        }
    } else {
        0L
    }

    val usesNativeEngine: Boolean get() = modelPtr != 0L

    private val net: TlmSeq2Seq? = if (modelPtr != 0L) null else TlmSeq2Seq(TlmWeights(bytes), d, heads, nEnc, nDec, tgt.size)
    private val s2i = vocabSrc.withIndex().associate { it.value to it.index }
    private val t2i = tgt.withIndex().associate { it.value to it.index }
    private val t2iChar = HashMap<Char, Int>().also { m -> tgt.forEachIndexed { i, t -> if (t.length == 1) m[t[0]] = i } }

    override var stale: (() -> Boolean)? = null
    override var cancelFlagPtr: Long = 0L
    override var expectedGeneration: Long = 0L

    internal class NativeEnc(@Volatile var ptr: Long, val isGguf: Boolean = false) : AutoCloseable {
        @Synchronized
        override fun close() {
            val p = ptr
            if (p != 0L) {
                ptr = 0L
                if (isGguf) TlmNative.freeGgufEnc(p) else TlmNative.freeEnc(p)
            }
        }
    }

    private val helpers: Int = if (net == null) 0 else run {
        val cores = Runtime.getRuntime().availableProcessors()
        minOf(TlmTuning.maxHelperThreads, cores - 1).coerceAtLeast(0)
    }
    private val pool: java.util.concurrent.ExecutorService? =
        if (net == null || helpers <= 0) null else java.util.concurrent.Executors.newFixedThreadPool(helpers) { r ->
            Thread {
                try { TlmTuning.threadInit?.run() } catch (_: Throwable) {}
                r.run()
            }.also { it.isDaemon = true; it.name = "tlm-score" }
        }
    private val scrs: Array<TlmSeq2Seq.Scr>? = net?.let { n -> Array(helpers + 1) { n.newScr() } }

    // Reusable native staging buffers (encode/score/beam are @Synchronized)
    private var nativeBeamTokens: IntArray? = null
    private var nativeBeamScores: FloatArray? = null

    override fun releaseEnc(enc: Any?) {
        if (enc is NativeEnc) enc.close()
    }

    @Synchronized
    override fun close() {
        val p = modelPtr
        if (p != 0L) {
            modelPtr = 0L
            if (isGguf) TlmNative.freeGgufModel(p) else TlmNative.freeModel(p)
        }
        pool?.shutdownNow()
    }

    @Synchronized
    override fun encode(word: String, lang: String): Any {
        val ids = ArrayList<Int>()
        ids.add(s2i["<$lang>"]!!)
        val w = if (lower) word.lowercase() else word
        for (c in w) s2i[c.toString()]?.let { ids.add(it) }
        val src = ids.take(maxSrc).toIntArray()
        val mp = modelPtr
        if (mp != 0L) {
            if (stale?.invoke() == true) throw TlmStale()
            val encPtr = if (isGguf) {
                TlmNative.nativeGgufEncode(mp, src, cancelFlagPtr, expectedGeneration)
            } else {
                TlmNative.nativeEncode(mp, src, cancelFlagPtr, expectedGeneration)
            }
            if (encPtr == TlmNative.ENC_CANCELLED) throw TlmStale()
            if (encPtr == 0L) error("nativeEncode failed")
            return NativeEnc(encPtr, isGguf)
        }
        return net!!.encode(src, stale)
    }

    private fun scoreChunk(e: TlmSeq2Seq.Enc, order: IntArray, from: Int, to: Int, seqs: Array<IntArray?>, out: FloatArray, r: TlmSeq2Seq.Scr) {
        val seq = net!!
        r.consumedLen = 0
        for (oi in from until to) {
            if (stale?.invoke() == true) throw TlmStale()
            val ci = order[oi]
            val t = seqs[ci]!!
            var common = 0
            val cl = r.consumedLen
            while (common < cl && common < t.size - 1 && r.consumed[common] == t[common]) common++
            for (j in common until t.size - 1) {
                if (stale?.invoke() == true) throw TlmStale()
                seq.step(e, r.dec, t[j], j, r, r.lp[j])
                r.consumed[j] = t[j]
            }
            r.consumedLen = t.size - 1
            var s = 0f
            for (j in 0 until t.size - 1) s += r.lp[j][t[j + 1]]
            out[ci] = s
        }
    }

    @Synchronized
    override fun score(enc: Any, cands: List<String>): FloatArray {
        val mp = modelPtr
        if (mp != 0L) {
            if (stale?.invoke() == true) throw TlmStale()
            val e = enc as NativeEnc
            val encPtr = e.ptr
            check(encPtr != 0L) { "NativeEnc already freed" }
            val n = cands.size
            val out = FloatArray(n) { -1e9f }
            if (n == 0) return out
            var totalTokens = 0
            for (ci in 0 until n) {
                val c = cands[ci]
                if (c.length <= 32) totalTokens += c.length + 2
            }
            val offsets = IntArray(n + 1)
            val flat = IntArray(totalTokens)
            var pos = 0
            var ok = 0
            for (ci in 0 until n) {
                offsets[ci] = pos
                val c = cands[ci]
                if (c.length <= 32) {
                    val start = pos
                    flat[pos++] = 1
                    var good = true
                    for (j in c.indices) {
                        val id = t2iChar[c[j]]
                        if (id == null) { good = false; break }
                        flat[pos++] = id
                    }
                    if (good) {
                        flat[pos++] = 2
                        ok++
                    } else {
                        pos = start
                    }
                }
            }
            offsets[n] = pos
            if (ok == 0) return out
            val st = if (isGguf) {
                TlmNative.nativeGgufScore(mp, encPtr, flat, offsets, out, cancelFlagPtr, expectedGeneration)
            } else {
                TlmNative.nativeScore(mp, encPtr, flat, offsets, out, cancelFlagPtr, expectedGeneration)
            }
            if (st == TlmNative.STATUS_CANCELLED) throw TlmStale()
            if (st != TlmNative.STATUS_OK) error("nativeScore failed: $st")
            return out
        }

        val e = enc as TlmSeq2Seq.Enc
        val n = cands.size
        val out = FloatArray(n) { -1e9f }
        // token sequences [BOS, c1..cn, EOS]
        val seqs = arrayOfNulls<IntArray>(n)
        var ok = 0
        for (ci in 0 until n) {
            val c = cands[ci]
            if (c.length > 32) continue
            val a = IntArray(c.length + 2)
            a[0] = 1
            var good = true
            for (j in c.indices) { val id = t2iChar[c[j]]; if (id == null) { good = false; break }; a[j + 1] = id }
            if (!good) continue
            a[a.size - 1] = 2
            seqs[ci] = a
            ok++
        }
        if (ok == 0) return out
        // sorted so neighbours share prefixes (the decoder KV cache and log-prob rows are reused)
        val order = IntArray(ok)
        run { var k = 0; for (ci in 0 until n) if (seqs[ci] != null) order[k++] = ci }
        val boxed = order.toTypedArray()
        java.util.Arrays.sort(boxed) { a, b ->
            val x = seqs[a]!!; val y = seqs[b]!!
            var i = 0
            while (i < x.size && i < y.size && x[i] == y[i]) i++
            if (i < x.size && i < y.size) x[i] - y[i] else x.size - y.size
        }
        for (i in 0 until ok) order[i] = boxed[i]

        val scrArr = scrs!!
        val chunks = if (pool == null || ok < PARALLEL_MIN) 1 else minOf(helpers + 1, ok / MIN_PER_CHUNK).coerceAtLeast(1)
        if (chunks == 1) {
            scoreChunk(e, order, 0, ok, seqs, out, scrArr[0])
            return out
        }
        val bounds = IntArray(chunks + 1) { ok * it / chunks }
        val futures = ArrayList<java.util.concurrent.Future<*>>(chunks - 1)
        for (c in 1 until chunks) {
            val r = scrArr[c]; val from = bounds[c]; val to = bounds[c + 1]
            futures.add(pool!!.submit { scoreChunk(e, order, from, to, seqs, out, r) })
        }
        var failure: Throwable? = null
        try { scoreChunk(e, order, bounds[0], bounds[1], seqs, out, scrArr[0]) } catch (t: Throwable) { failure = t }
        for (f in futures) {
            try { f.get() } catch (t: Throwable) { if (failure == null) failure = t.cause ?: t }
        }
        if (failure != null) throw failure
        return out
    }

    // beam scratch (beam runs under the same lock as score)
    private var beamStatesA: Array<TlmSeq2Seq.Dec>? = null
    private var beamStatesB: Array<TlmSeq2Seq.Dec>? = null

    @Synchronized
    override fun beam(enc: Any, k: Int): List<Pair<String, Float>> {
        val mp = modelPtr
        if (mp != 0L) {
            if (stale?.invoke() == true) throw TlmStale()
            val e = enc as NativeEnc
            val encPtr = e.ptr
            check(encPtr != 0L) { "NativeEnc already freed" }
            val tokNeeded = k * TlmNative.BEAM_MAX_LEN
            val outTokens = nativeBeamTokens?.takeIf { it.size >= tokNeeded } ?: IntArray(tokNeeded).also { nativeBeamTokens = it }
            val outScores = nativeBeamScores?.takeIf { it.size >= k } ?: FloatArray(k).also { nativeBeamScores = it }
            val len = if (isGguf) {
                TlmNative.nativeGgufBeam(mp, encPtr, k, outTokens, outScores, cancelFlagPtr, expectedGeneration)
            } else {
                TlmNative.nativeBeam(mp, encPtr, k, outTokens, outScores, cancelFlagPtr, expectedGeneration)
            }
            if (len == TlmNative.STATUS_CANCELLED) throw TlmStale()
            if (len <= 0) error("nativeBeam failed: $len")
            val out = LinkedHashMap<String, Float>()
            for (b in 0 until k) {
                val sb = StringBuilder()
                val base = b * TlmNative.BEAM_MAX_LEN
                for (i in 1 until len) {
                    val t = outTokens[base + i]
                    if (t == 0 || t == 2) break
                    sb.append(tgt[t])
                }
                val w = sb.toString()
                if (w.isNotEmpty() && w !in out && outScores[b] > -1e8f) out[w] = outScores[b]
            }
            return out.map { it.key to it.value }
        }

        val seq = net!!
        val e = enc as TlmSeq2Seq.Enc
        val V = tgt.size
        val r = scrs!![0]
        var states = beamStatesA?.takeIf { it.size == k } ?: Array(k) { seq.newDec() }.also { beamStatesA = it }
        var next = beamStatesB?.takeIf { it.size == k } ?: Array(k) { seq.newDec() }.also { beamStatesB = it }
        val maxLen = 36
        var ys = Array(k) { IntArray(maxLen).also { a -> a[0] = 1 } }
        var ysNext = Array(k) { IntArray(maxLen) }
        var sc = FloatArray(k) { if (it == 0) 0f else -1e9f }
        var fin = BooleanArray(k)
        val capacity = k * V
        val cScore = FloatArray(capacity); val cB = IntArray(capacity); val cV = IntArray(capacity)
        val picked = BooleanArray(capacity)
        val lp = FloatArray(V)
        val topB = IntArray(k); val topV = IntArray(k); val topS = FloatArray(k)
        var len = 1
        for (step in 0 until 34) {
            if (stale?.invoke() == true) throw TlmStale()
            val l = len
            var m = 0
            for (b in 0 until k) {
                if (fin[b]) { cScore[m] = sc[b]; cB[m] = b; cV[m] = 0; m++; continue }
                if (sc[b] < -5e8f) continue
                if (stale?.invoke() == true) throw TlmStale()
                seq.step(e, states[b], ys[b][l - 1], l - 1, r, lp)
                val base = sc[b]
                for (v in 2 until V) { cScore[m] = base + lp[v]; cB[m] = b; cV[m] = v; m++ }
            }
            if (m == 0) break
            java.util.Arrays.fill(picked, 0, m, false)
            val n = minOf(k, m)
            for (t in 0 until n) {
                var best = -1
                for (i in 0 until m) {
                    if (picked[i]) continue
                    if (best < 0 || cScore[i] > cScore[best] ||
                        (cScore[i] == cScore[best] && cB[i] * V + cV[i] < cB[best] * V + cV[best])
                    ) best = i
                }
                picked[best] = true
                topB[t] = cB[best]; topV[t] = cV[best]; topS[t] = cScore[best]
            }
            val oldFin = fin
            val newFin = BooleanArray(k)
            val newSc = FloatArray(k)
            for (i in 0 until k) {
                if (i < n) {
                    next[i].copyFrom(states[topB[i]], l, seq.d)
                    System.arraycopy(ys[topB[i]], 0, ysNext[i], 0, l)
                    ysNext[i][l] = topV[i]
                    newFin[i] = oldFin[topB[i]] || topV[i] == 2
                    newSc[i] = topS[i]
                } else {
                    System.arraycopy(ys[0], 0, ysNext[i], 0, l)
                    ysNext[i][l] = 0
                    newFin[i] = true
                    newSc[i] = -1e9f
                }
            }
            val ts = states; states = next; next = ts
            val ty = ys; ys = ysNext; ysNext = ty
            fin = newFin; sc = newSc
            len = l + 1
            var all = true
            for (i in 0 until k) if (!fin[i]) { all = false; break }
            if (all) break
        }
        val out = LinkedHashMap<String, Float>()
        for (b in 0 until k) {
            val sb = StringBuilder()
            for (i in 1 until len) { val t = ys[b][i]; if (t == 0 || t == 2) break; sb.append(tgt[t]) }
            val w = sb.toString()
            if (w.isNotEmpty() && w !in out && sc[b] > -1e8f) out[w] = sc[b]
        }
        return out.map { it.key to it.value }
    }

    private companion object {
        const val PARALLEL_MIN = 10
        const val MIN_PER_CHUNK = 5
    }
}

/**
 * Stage 2: 3-layer bidirectional context scorer over an 11-word window (centre = <mask>).
 * Backed by native C++ `TlmCtx` on Android (1 JNI call per score, row-quantized embeddings, lock-free cancellation)
 * with automatic fallback to pure Kotlin on host JVMs or when [forceKotlin] is true.
 */
class KtCtx(
    bytes: ByteArray,
    words: List<String>,
    private val heads: Int = 4,
    forceKotlin: Boolean = false,
) : CtxScorer, AutoCloseable {
    override val vocab: Map<String, Int> = words.withIndex().associate { it.value to it.index }

    private val isGguf: Boolean = TlmNative.isGgufBytes(bytes)

    @Volatile
    private var ctxPtr: Long = if (!forceKotlin && TlmNative.available) {
        if (isGguf) TlmNative.loadGgufCtx(bytes) else TlmNative.loadCtx(bytes, heads)
    } else {
        0L
    }

    val usesNativeEngine: Boolean get() = ctxPtr != 0L

    override var stale: (() -> Boolean)? = null
    override var cancelFlagPtr: Long = 0L
    override var expectedGeneration: Long = 0L

    /** Pure-Kotlin fallback state; never allocated when [ctxPtr] != 0L. */
    private class KotlinCtx(bytes: ByteArray, private val heads: Int) {
        private val w = TlmWeights(bytes)
        private val emb = w["emb"]
        private val d = emb.dims[1]
        private val pos = w.f("pos")
        private val cbias = w.f("cbias")
        private val nL = (0 until 16).count { w.has("blocks.$it.qkv.weight") }
        private class Blk(val ln1: LNorm, val qkv: Lin, val o: Lin, val ln2: LNorm, val f1: Lin, val f2: Lin)
        private val blocks = List(nL) {
            Blk(
                w.norm("blocks.$it.ln1"), w.lin("blocks.$it.qkv"), w.lin("blocks.$it.o"),
                w.norm("blocks.$it.ln2"), w.lin("blocks.$it.f1"), w.lin("blocks.$it.f2"),
            )
        }
        private val lnF = w.norm("ln")
        private val proj = w.lin("proj")
        private val W = pos.size / d
        private val centre = W / 2

        private val x = FloatArray(W * d)
        private val y = FloatArray(W * d)
        private val qkv = FloatArray(W * 3 * d)
        private val k = FloatArray(W * d)
        private val v = FloatArray(W * d)
        private val a = FloatArray(d)
        private val tmp = FloatArray(d)
        private val sc = FloatArray(W + 1)
        private val ff = FloatArray(blocks[0].f1.nOut)
        private val skip = BooleanArray(W)
        private val hn = FloatArray(d)
        private val h = FloatArray(d)
        private val e = FloatArray(d)

        private fun row(id: Int, out: FloatArray, off: Int) {
            val s = emb.rowScale!![id]; val base = id * d; val q = emb.q!!
            for (j in 0 until d) out[off + j] = q[base + j] * s
        }

        /** Window ids wrapped for use as a map key. */
        private class WinKey(val ids: IntArray) {
            private val hash = ids.contentHashCode()
            override fun hashCode() = hash
            override fun equals(other: Any?) = other is WinKey && other.hash == hash && other.ids.contentEquals(ids)
        }

        private val hCache = object : LinkedHashMap<WinKey, FloatArray>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<WinKey, FloatArray>) = size > 96
        }

        fun score(win: IntArray, cand: IntArray, stale: (() -> Boolean)?): FloatArray {
            if (stale?.invoke() == true) throw TlmStale()
            val key = WinKey(win.copyOf())
            var hv = hCache[key]
            if (hv == null) {
                encodeWindow(win, stale)
                hv = h.copyOf()
                hCache[key] = hv
            }
            return FloatArray(cand.size) { ci ->
                row(cand[ci], e, 0)
                cbias[cand[ci]] + Nn.dot(hv, 0, e, 0, d)
            }
        }

        /** Runs the window through the transformer; the projected centre vector is left in [h]. */
        private fun encodeWindow(win: IntArray, stale: (() -> Boolean)?) {
            if (stale?.invoke() == true) throw TlmStale()
            val n = W
            for (i in 0 until n) skip[i] = win[i] == 0
            for (i in 0 until n) {
                if (skip[i]) continue
                row(win[i], x, i * d)
                for (j in 0 until d) x[i * d + j] += pos[i * d + j]
            }
            for ((bi, b) in blocks.withIndex()) {
                if (stale?.invoke() == true) throw TlmStale()
                val last = bi == nL - 1
                for (i in 0 until n) {
                    if (skip[i]) continue
                    if (stale?.invoke() == true) throw TlmStale()
                    b.ln1.apply(x, i * d, y, i * d)
                    b.qkv.mv(y, i * d, qkv, i * 3 * d)
                    System.arraycopy(qkv, i * 3 * d + d, k, i * d, d)
                    System.arraycopy(qkv, i * 3 * d + 2 * d, v, i * d, d)
                }
                for (i in 0 until n) {
                    if (last && i != centre) continue
                    if (skip[i]) continue
                    if (stale?.invoke() == true) throw TlmStale()
                    Nn.attend(qkv, i * 3 * d, k, v, n, a, 0, heads, d, sc, skip)
                    b.o.mv(a, 0, tmp, 0)
                    for (j in 0 until d) x[i * d + j] += tmp[j]
                    b.ln2.apply(x, i * d, y, i * d)
                    b.f1.mv(y, i * d, ff, 0)
                    Nn.geluInPlace(ff, ff.size)
                    b.f2.mv(ff, 0, tmp, 0)
                    for (j in 0 until d) x[i * d + j] += tmp[j]
                }
            }
            if (stale?.invoke() == true) throw TlmStale()
            lnF.apply(x, centre * d, hn, 0)
            proj.mv(hn, 0, h, 0)
        }
    }

    private val kt: KotlinCtx? = if (ctxPtr != 0L) null else KotlinCtx(bytes, heads)

    @Synchronized
    override fun close() {
        val p = ctxPtr
        if (p != 0L) {
            ctxPtr = 0L
            if (isGguf) TlmNative.freeGgufCtx(p) else TlmNative.freeCtx(p)
        }
    }

    @Synchronized
    override fun score(win: IntArray, cand: IntArray): FloatArray {
        val p = ctxPtr
        if (p != 0L) {
            if (stale?.invoke() == true) throw TlmStale()
            val out = FloatArray(cand.size)
            val st = if (isGguf) {
                TlmNative.nativeGgufCtxScore(p, win, cand, out, cancelFlagPtr, expectedGeneration)
            } else {
                TlmNative.nativeCtxScore(p, win, cand, out, cancelFlagPtr, expectedGeneration)
            }
            if (st == TlmNative.STATUS_CANCELLED) throw TlmStale()
            if (st != TlmNative.STATUS_OK) error("nativeCtxScore failed: $st")
            return out
        }
        val fallback = kt ?: error("KtCtx already closed")
        return fallback.score(win, cand, stale)
    }
}
