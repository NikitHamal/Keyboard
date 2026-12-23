package np.com.nepalikeyboard

import np.com.nepalikeyboard.tlm.CtxScorer
import np.com.nepalikeyboard.tlm.HybridEngine
import np.com.nepalikeyboard.tlm.KtCtx
import np.com.nepalikeyboard.tlm.Neural
import np.com.nepalikeyboard.tlm.TlmCancelFlag
import np.com.nepalikeyboard.tlm.TlmLexicon
import np.com.nepalikeyboard.tlm.Params
import np.com.nepalikeyboard.tlm.TlmStale
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class KtCtxNativeTest {

    private fun tlmAssetDir(): File {
        val candidates = listOf(
            File("src/main/assets/tlm"),
            File("app/src/main/assets/tlm"),
        )
        return candidates.firstOrNull { File(it, "ctx.q8_0.gguf").isFile || File(it, "ctx.tlmw").isFile }
            ?: error("Could not locate assets/tlm directory from ${File(".").absolutePath}")
    }

    private fun loadCtxAssets(): Pair<ByteArray, List<String>> {
        val dir = tlmAssetDir()
        val ctxFile = File(dir, "ctx.q8_0.gguf").takeIf { it.isFile } ?: File(dir, "ctx.tlmw")
        val bytes = ctxFile.readBytes()
        val words = File(dir, "ctx_vocab.txt").readText(Charsets.UTF_8)
            .lines()
            .dropLastWhile { it.isEmpty() }
        return bytes to words
    }

    private fun tokenId(vocab: Map<String, Int>, word: String): Int = vocab[word] ?: 1

    private fun buildTypingWindows(vocab: Map<String, Int>): List<IntArray> {
        val sentences = listOf(
            listOf("म", "घर", "जान्छु", "तर", "आज"),
            listOf("नेपाल", "सुन्दर", "देश", "हो", "त्यसैले"),
            listOf("तिमी", "कता", "जाँदै", "छौ", "अहिले"),
            listOf("हामी", "स्कुल", "जान्छौं", "भोलि", "बिहान"),
            listOf("मेरो", "नाम", "सीता", "हो", "म"),
            listOf("आज", "धेरै", "पानी", "परेको", "छ"),
        )
        return sentences.map { left ->
            IntArray(11) { idx ->
                when {
                    idx < 5 -> tokenId(vocab, left[idx])
                    idx == 5 -> 2 // <mask>
                    else -> 0 // right half padding while typing
                }
            }
        }
    }

    private fun buildAnalyzeWindows(vocab: Map<String, Int>): List<IntArray> {
        val sentences = listOf(
            listOf("म", "घर", "जान्छु", "तर", "आज", "पनि", "काम", "धेरै", "छ", "भोलि"),
            listOf("नेपाल", "सुन्दर", "देश", "हो", "र", "यहाँ", "धेरै", "मानिस", "बस्छन्", "।"),
            listOf("तिमी", "कता", "जाँदै", "छौ", "अहिले", "म", "पनि", "सँग", "जान्छु", "।"),
            listOf("मेरो", "नाम", "सीता", "हो", "म", "काठमाडौँ", "शहरमा", "बस्छु", "अहिले", "।"),
            listOf("आज", "धेरै", "पानी", "परेको", "छ", "त्यसैले", "बाहिर", "जान", "सकिन", "।"),
            listOf("हामी", "स्कुल", "जान्छौं", "भोलि", "बिहान", "सबै", "साथी", "भेट्छौं", "त्यहाँ", "।"),
        )
        return sentences.map { ctxWords ->
            IntArray(11) { idx ->
                when {
                    idx < 5 -> tokenId(vocab, ctxWords[idx])
                    idx == 5 -> 2 // <mask>
                    else -> tokenId(vocab, ctxWords[idx - 1])
                }
            }
        }
    }

    private fun sampleCandidateIds(vocab: Map<String, Int>): IntArray {
        val cands = listOf("म", "मा", "पनि", "पानी", "छ", "छैन", "हो", "को", "ले", "र")
        return IntArray(cands.size) { tokenId(vocab, cands[it]) }
    }

    @Test
    fun parityOnTypingAndAnalyzeWindowsAndCacheBehavior() {
        val (bytes, words) = loadCtxAssets()
        KtCtx(bytes, words, heads = 4, forceKotlin = false).use { primary ->
            KtCtx(bytes, words, heads = 4, forceKotlin = true).use { reference ->
                assertFalse("Reference KtCtx must use Kotlin fallback", reference.usesNativeEngine)

                val cands = sampleCandidateIds(primary.vocab)
                val typingWindows = buildTypingWindows(primary.vocab)
                val analyzeWindows = buildAnalyzeWindows(primary.vocab)

                var maxDiff = 0.0f
                for (win in typingWindows + analyzeWindows) {
                    val pLogits = primary.score(win, cands)
                    val rLogits = reference.score(win, cands)
                    assertEquals(rLogits.size, pLogits.size)
                    for (i in pLogits.indices) {
                        val diff = abs(pLogits[i] - rLogits[i])
                        if (diff > maxDiff) maxDiff = diff
                        assertTrue(
                            "Logit mismatch at cand[$i]: primary=${pLogits[i]} ref=${rLogits[i]} diff=$diff",
                            diff < 1e-4f,
                        )
                    }
                    // Second call hits hCache and must return identical logits.
                    val pCached = primary.score(win, cands)
                    val rCached = reference.score(win, cands)
                    assertArrayEquals(pLogits, pCached, 0.0f)
                    assertArrayEquals(rLogits, rCached, 0.0f)
                }

                // Exercise LRU eviction beyond 96 unique windows and confirm parity afterwards.
                for (k in 0 until 110) {
                    val w = IntArray(11) { idx ->
                        when {
                            idx == 4 -> 10 + k
                            idx == 5 -> 2
                            else -> 0
                        }
                    }
                    val p = primary.score(w, cands)
                    val r = reference.score(w, cands)
                    for (i in p.indices) {
                        val diff = abs(p[i] - r[i])
                        assertTrue("LRU eviction parity mismatch at k=$k i=$i diff=$diff", diff < 1e-4f)
                    }
                }

                println(
                    "KtCtx parity OK (usesNativeEngine=${primary.usesNativeEngine}, " +
                        "maxDiff=$maxDiff)",
                )
            }
        }
    }

    @Test
    fun cancellationThrowsTlmStaleWithoutPoisoningCache() {
        val (bytes, words) = loadCtxAssets()
        val win = buildAnalyzeWindows(words.withIndex().associate { it.value to it.index }).first()

        // 1. Kotlin fallback stale cancellation (immediate and mid-window).
        KtCtx(bytes, words, heads = 4, forceKotlin = true).use { ktCtx ->
            val cands = sampleCandidateIds(ktCtx.vocab)
            ktCtx.stale = { true }
            try {
                ktCtx.score(win, cands)
                fail("Expected TlmStale on immediately cancelled Kotlin KtCtx.score")
            } catch (_: TlmStale) {
                // expected
            }

            val polls = AtomicInteger(0)
            ktCtx.stale = { polls.incrementAndGet() >= 5 }
            try {
                ktCtx.score(win, cands)
                fail("Expected TlmStale on mid-window cancelled Kotlin KtCtx.score")
            } catch (_: TlmStale) {
                // expected
            }
            assertTrue("Expected multiple stale polls inside Kotlin encodeWindow", polls.get() >= 5)

            // Recovery after clearing stale must succeed and produce valid finite logits.
            ktCtx.stale = null
            val recovered = ktCtx.score(win, cands)
            assertEquals(cands.size, recovered.size)
            assertTrue(recovered.all { it.isFinite() })
        }

        // 2. Native cancellation via TlmCancelFlag (when libtlm_neon is loaded) and stale lambda.
        KtCtx(bytes, words, heads = 4, forceKotlin = false).use { nativeCtx ->
            val cands = sampleCandidateIds(nativeCtx.vocab)
            TlmCancelFlag().use { flag ->
                if (nativeCtx.usesNativeEngine) {
                    flag.set(2L)
                    nativeCtx.cancelFlagPtr = flag.ptr
                    nativeCtx.expectedGeneration = 1L
                    try {
                        nativeCtx.score(win, cands)
                        fail("Expected TlmStale on native generation mismatch")
                    } catch (_: TlmStale) {
                        // expected
                    }

                    // Matching generation succeeds and cache was not poisoned.
                    flag.set(3L)
                    nativeCtx.expectedGeneration = 3L
                    val ok = nativeCtx.score(win, cands)
                    assertEquals(cands.size, ok.size)
                    assertTrue(ok.all { it.isFinite() })
                }

                // Stale lambda also cancels before native call.
                nativeCtx.cancelFlagPtr = 0L
                nativeCtx.expectedGeneration = 0L
                nativeCtx.stale = { true }
                try {
                    nativeCtx.score(win, cands)
                    fail("Expected TlmStale when stale returns true")
                } catch (_: TlmStale) {
                    // expected
                }
            }
        }
    }

    @Test
    fun hybridEngineSuggestForwardsAndClearsCancellationOnCtxScorer() {
        val lex = TlmLexicon("पनि\t50000\nपानी\t45000\nघर\t20000\n")
        val stubNeural = object : Neural {
            override fun encode(word: String, lang: String): Any = word
            override fun score(enc: Any, cands: List<String>): FloatArray = FloatArray(cands.size) { -0.5f }
            override fun beam(enc: Any, k: Int): List<Pair<String, Float>> = listOf("पनि" to -0.5f, "पानी" to -0.6f)
        }

        var observedStale: (() -> Boolean)? = null
        var observedPtr = -1L
        var observedGen = -1L
        var shouldThrowStale = false

        val spyCtx = object : CtxScorer {
            override val vocab: Map<String, Int> = mapOf(
                "<pad>" to 0, "<unk>" to 1, "<mask>" to 2, "<bos>" to 3,
                "घर" to 4, "पनि" to 5, "पानी" to 6,
            )
            override var stale: (() -> Boolean)? = null
            override var cancelFlagPtr: Long = 0L
            override var expectedGeneration: Long = 0L

            override fun score(win: IntArray, cand: IntArray): FloatArray {
                observedStale = stale
                observedPtr = cancelFlagPtr
                observedGen = expectedGeneration
                if (shouldThrowStale) throw TlmStale()
                return FloatArray(cand.size) { 0.0f }
            }
        }

        val engine = HybridEngine(
            neural = stubNeural,
            lex = lex,
            direct = emptyMap(),
            keep = emptySet(),
            suffixes = emptyList(),
            join = emptySet(),
            p = Params(),
            ctx = spyCtx,
        )

        val staleLambda: () -> Boolean = { false }
        engine.suggest(
            left = "घर ",
            roman = "pani",
            n = 6,
            byakaran = true,
            deep = false,
            stale = staleLambda,
            cancelFlagPtr = 0x1234L,
            expectedGen = 42L,
        )

        assertNotNull("CtxScorer.score should have been invoked", observedStale)
        assertEquals(staleLambda, observedStale)
        assertEquals(0x1234L, observedPtr)
        assertEquals(42L, observedGen)
        // Must be cleared in finally.
        assertNull(spyCtx.stale)
        assertEquals(0L, spyCtx.cancelFlagPtr)
        assertEquals(0L, spyCtx.expectedGeneration)

        // Verify cleanup even when CtxScorer throws TlmStale.
        shouldThrowStale = true
        try {
            engine.suggest(
                left = "घर ",
                roman = "pani",
                n = 6,
                byakaran = true,
                deep = false,
                stale = staleLambda,
                cancelFlagPtr = 0x5678L,
                expectedGen = 99L,
            )
            fail("Expected TlmStale to propagate out of HybridEngine.suggest")
        } catch (_: TlmStale) {
            // expected
        }
        assertNull(spyCtx.stale)
        assertEquals(0L, spyCtx.cancelFlagPtr)
        assertEquals(0L, spyCtx.expectedGeneration)
    }

    @Test
    fun edgeCasesDoubleCloseEmptyCandsAndBoundsValidation() {
        val (bytes, words) = loadCtxAssets()
        val ctx = KtCtx(bytes, words, heads = 4, forceKotlin = false)
        val win = buildTypingWindows(ctx.vocab).first()

        val empty = ctx.score(win, IntArray(0))
        assertEquals(0, empty.size)

        if (ctx.usesNativeEngine) {
            val badWin = win.copyOf().also { it[0] = words.size + 10 }
            try {
                ctx.score(badWin, intArrayOf(3))
                fail("Expected error on out-of-bounds win token id")
            } catch (_: IllegalStateException) {
                // expected
            }

            try {
                ctx.score(win, intArrayOf(-1))
                fail("Expected error on negative candidate id")
            } catch (_: IllegalStateException) {
                // expected
            }
        }

        // Double close must be safe and idempotent.
        ctx.close()
        ctx.close()
        assertFalse(ctx.usesNativeEngine)
    }

    @Test
    fun benchmarkCacheMissLatency() {
        val (bytes, words) = loadCtxAssets()
        val vocab = words.withIndex().associate { it.value to it.index }
        val cands = sampleCandidateIds(vocab)
        val nIters = 120

        // Unique 6-token typing windows and 11-token analyze windows (> 96 so every call misses hCache).
        val typingWindows = List(nIters) { k ->
            IntArray(11) { idx ->
                when {
                    idx < 5 -> 10 + (k * 7 + idx * 13) % (words.size - 20)
                    idx == 5 -> 2
                    else -> 0
                }
            }
        }
        val analyzeWindows = List(nIters) { k ->
            IntArray(11) { idx ->
                if (idx == 5) 2 else 10 + (k * 11 + idx * 17) % (words.size - 20)
            }
        }

        fun measureUs(ctx: KtCtx, windows: List<IntArray>): Pair<Long, Long> {
            // Warmup
            for (i in 0 until 10) ctx.score(windows[i], cands)
            val times = LongArray(windows.size - 10)
            for (i in 10 until windows.size) {
                val t0 = System.nanoTime()
                ctx.score(windows[i], cands)
                times[i - 10] = (System.nanoTime() - t0) / 1_000L
            }
            times.sort()
            val p50 = times[times.size / 2]
            val p95 = times[times.size * 95 / 100]
            return p50 to p95
        }

        KtCtx(bytes, words, heads = 4, forceKotlin = true).use { ktCtx ->
            KtCtx(bytes, words, heads = 4, forceKotlin = false).use { natCtx ->
                val (ktTyp50, ktTyp95) = measureUs(ktCtx, typingWindows)
                val (natTyp50, natTyp95) = measureUs(natCtx, typingWindows)
                val (ktAna50, ktAna95) = measureUs(ktCtx, analyzeWindows)
                val (natAna50, natAna95) = measureUs(natCtx, analyzeWindows)
                println(
                    "BENCH KtCtx cache-miss (nativeActive=${natCtx.usesNativeEngine}): " +
                        "6-tok kotlin p50=${ktTyp50}us p95=${ktTyp95}us | primary p50=${natTyp50}us p95=${natTyp95}us ; " +
                        "11-tok kotlin p50=${ktAna50}us p95=${ktAna95}us | primary p50=${natAna50}us p95=${natAna95}us",
                )
            }
        }
    }
}
