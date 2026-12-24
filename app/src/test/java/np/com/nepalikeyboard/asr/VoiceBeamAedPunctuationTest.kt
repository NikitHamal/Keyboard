package np.com.nepalikeyboard.asr

import kotlinx.serialization.json.Json
import np.com.nepalikeyboard.ime.KeyboardController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ln

class VoiceBeamAedPunctuationTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun asrModelMeta_parsesAedFieldsFromAssetMetaJson() {
        val assetDir = resolveAsrAssetDir()
        val metaText = File(assetDir, ShrotaAsrEngine.META_FILE).readText()
        val meta = json.decodeFromString(AsrModelMeta.serializer(), metaText)

        assertEquals("swara-1.1-gguf", meta.version)
        assertEquals("aed.q8_0.gguf", meta.aedGguf)
        assertEquals(4.8, meta.aedSizeMb, 1e-4)
        assertEquals(0.35f, meta.aedLambda, 1e-5f)
        assertEquals(8, meta.aedNbest)
        assertEquals(512, meta.aedMaxLen)
    }

    @Test
    fun asrModelStore_downloadsVerifiesSha256AndCachesAedRescorer() {
        val payload = "fake-aed-rescorer-gguf-bytes-for-sha256-check".toByteArray()
        val expectedSha256 = MessageDigest.getInstance("SHA-256")
            .digest(payload)
            .joinToString("") { "%02x".format(it) }

        val requestCount = AtomicInteger(0)
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            while (!server.isClosed) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                client.use { sock ->
                    requestCount.incrementAndGet()
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val out = sock.getOutputStream()
                    val header = "HTTP/1.1 200 OK\r\n" +
                        "Content-Length: ${payload.size}\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(header.toByteArray(Charsets.US_ASCII))
                    out.write(payload)
                    out.flush()
                }
            }
        }.apply { isDaemon = true }
        serverThread.start()

        val tempDir = Files.createTempDirectory("asr-aed-store-test").toFile()
        try {
            val url = "http://127.0.0.1:${server.localPort}/aed.q8_0.gguf"
            val target = File(tempDir, AsrModelStore.AED_FILE)
            val marker = File(tempDir, ".aed.ready")

            // 1. Wrong SHA-256 must fail and clean up temp file without creating target/marker.
            try {
                AsrModelStore.downloadFileToDir(
                    dir = tempDir,
                    target = target,
                    marker = marker,
                    version = AsrModelStore.MODEL_VERSION,
                    url = url,
                    expectedSha256 = "0".repeat(64),
                    expectedSizeBytes = payload.size.toLong(),
                )
                fail("Expected IOException on SHA-256 mismatch")
            } catch (_: IOException) {
                // Expected.
            }
            assertFalse(target.exists())
            assertFalse(marker.exists())

            // 2. Valid SHA-256 downloads, verifies, and caches file + marker.
            val downloaded = AsrModelStore.downloadFileToDir(
                dir = tempDir,
                target = target,
                marker = marker,
                version = AsrModelStore.MODEL_VERSION,
                url = url,
                expectedSha256 = expectedSha256,
                expectedSizeBytes = payload.size.toLong(),
            )
            assertTrue(downloaded.isFile)
            assertTrue(marker.isFile)
            assertEquals(payload.size.toLong(), downloaded.length())
            assertEquals(2, requestCount.get())

            // 3. Subsequent call hits local cache with zero network requests.
            val cached = AsrModelStore.downloadFileToDir(
                dir = tempDir,
                target = target,
                marker = marker,
                version = AsrModelStore.MODEL_VERSION,
                url = url,
                expectedSha256 = expectedSha256,
                expectedSizeBytes = payload.size.toLong(),
            )
            assertEquals(downloaded.absolutePath, cached.absolutePath)
            assertEquals(2, requestCount.get())
        } finally {
            runCatching { server.close() }
            serverThread.join(1000)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun streamingCtcDecoder_keepsGreedyPartialsAndProducesTop8PrefixBeamHypotheses() {
        val pieces = listOf("<blank>", "\u2581a", "\u2581b", "\u2581c", "\u2581d")
        val decoder = StreamingCtcDecoder(pieces = pieces, blankId = 0)
        val v = pieces.size

        // 3 frames with competing probabilities so beam search produces >= 8 distinct hypotheses.
        val probs = arrayOf(
            floatArrayOf(0.40f, 0.35f, 0.15f, 0.06f, 0.04f),
            floatArrayOf(0.30f, 0.35f, 0.20f, 0.10f, 0.05f),
            floatArrayOf(0.45f, 0.20f, 0.18f, 0.10f, 0.07f),
        )
        val logp = FloatArray(probs.size * v)
        for (t in probs.indices) {
            for (i in 0 until v) {
                logp[t * v + i] = ln(probs[t][i].toDouble()).toFloat()
            }
        }

        assertTrue(decoder.decodeLogProbs(logp, probs.size))
        // Greedy argmax per frame: [blank, a, blank] -> "a"
        assertEquals("a", decoder.currentText())

        val nbest = decoder.beamSearch(nbest = 8)
        assertEquals(8, nbest.size)
        for (i in 1 until nbest.size) {
            assertTrue(
                "Expected hypotheses sorted descending by ctcScore",
                nbest[i - 1].ctcScore >= nbest[i].ctcScore,
            )
        }
        assertTrue(nbest.any { it.text == "a" })
        assertTrue(nbest.any { it.text == "b" })
    }

    @Test
    fun streamingCtcDecoder_prefixTrieMatchesReferenceBeamSearchWithRepeatsAndTies() {
        val pieces = listOf("<blank>", "\u2581a", "\u2581b", "\u2581c", "\u2581d", "\u2581e", "\u2581f")
        val v = pieces.size

        // Case 1: Repeat-token collapses (a, a) and post-blank repeat extensions (a, blank, a)
        // plus competing branches that merge onto existing trie nodes.
        val repeatProbs = arrayOf(
            floatArrayOf(0.15f, 0.55f, 0.20f, 0.05f, 0.03f, 0.01f, 0.01f),
            floatArrayOf(0.10f, 0.60f, 0.18f, 0.06f, 0.03f, 0.02f, 0.01f),
            floatArrayOf(0.65f, 0.15f, 0.10f, 0.04f, 0.03f, 0.02f, 0.01f),
            floatArrayOf(0.12f, 0.58f, 0.15f, 0.07f, 0.04f, 0.02f, 0.02f),
            floatArrayOf(0.15f, 0.50f, 0.20f, 0.07f, 0.04f, 0.02f, 0.02f),
            floatArrayOf(0.20f, 0.15f, 0.45f, 0.10f, 0.05f, 0.03f, 0.02f),
            floatArrayOf(0.60f, 0.10f, 0.15f, 0.07f, 0.04f, 0.02f, 0.02f),
            floatArrayOf(0.10f, 0.12f, 0.55f, 0.12f, 0.06f, 0.03f, 0.02f),
        )
        assertMatchesReferenceBeamSearch(pieces, repeatProbs, nbest = 8, beamWidth = 16)

        // Case 2: Exact score ties (symmetric probabilities across competing tokens).
        val tieProbs = arrayOf(
            floatArrayOf(0.30f, 0.25f, 0.25f, 0.10f, 0.10f, 0.0f + 1e-6f, 0.0f + 1e-6f),
            floatArrayOf(0.40f, 0.20f, 0.20f, 0.10f, 0.10f, 0.0f + 1e-6f, 0.0f + 1e-6f),
            floatArrayOf(0.25f, 0.25f, 0.25f, 0.125f, 0.125f, 0.0f + 1e-6f, 0.0f + 1e-6f),
            floatArrayOf(0.35f, 0.20f, 0.20f, 0.125f, 0.125f, 0.0f + 1e-6f, 0.0f + 1e-6f),
        )
        assertMatchesReferenceBeamSearch(pieces, tieProbs, nbest = 8, beamWidth = 16)

        // Case 3: Longer multi-frame sequence (60 frames, 32-token vocab) exercising pruning,
        // repeated beamSearch() calls, and reset() reuse.
        val largePieces = List(32) { idx -> if (idx == 0) "<blank>" else "\u2581w$idx" }
        val rng = java.util.Random(12345L)
        val longProbs = Array(60) { t ->
            FloatArray(largePieces.size) { tok ->
                if (tok == 0) {
                    if (t % 3 == 0) 0.55f else 0.20f
                } else {
                    val base = 1 + (t / 4) % 16
                    val dist = kotlin.math.abs(tok - base)
                    when {
                        dist == 0 -> 0.35f + rng.nextFloat() * 0.05f
                        dist == 1 -> 0.18f + rng.nextFloat() * 0.04f
                        dist <= 4 -> 0.05f + rng.nextFloat() * 0.02f
                        else -> 0.002f + rng.nextFloat() * 0.001f
                    }
                }
            }
        }
        val actual = assertMatchesReferenceBeamSearch(largePieces, longProbs, nbest = 8, beamWidth = 16)

        // Verify repeated beamSearch() without reset() is deterministic and reset() clears state.
        val decoder = StreamingCtcDecoder(pieces = largePieces, blankId = 0)
        val logp = FloatArray(longProbs.size * largePieces.size)
        for (t in longProbs.indices) {
            for (tok in largePieces.indices) {
                logp[t * largePieces.size + tok] = ln(longProbs[t][tok].toDouble()).toFloat()
            }
        }
        decoder.decodeLogProbs(logp, longProbs.size)
        val firstRun = decoder.beamSearch(nbest = 8, beamWidth = 16)
        val secondRun = decoder.beamSearch(nbest = 8, beamWidth = 16)
        assertEquals(actual, firstRun)
        assertEquals(firstRun, secondRun)

        decoder.reset()
        assertTrue(decoder.beamSearch(nbest = 8).isEmpty())
        assertEquals("", decoder.currentText())

        // Reuse decoder after reset() on a fresh short utterance.
        val shortLogp = FloatArray(repeatProbs.size * v)
        for (t in repeatProbs.indices) {
            for (tok in 0 until v) {
                shortLogp[t * v + tok] = ln(repeatProbs[t][tok].toDouble()).toFloat()
            }
        }
        val reusedDecoder = StreamingCtcDecoder(pieces = pieces, blankId = 0)
        reusedDecoder.decodeLogProbs(shortLogp, repeatProbs.size)
        val expectedAfterReset = reusedDecoder.beamSearch(nbest = 8, beamWidth = 16)
        reusedDecoder.reset()
        reusedDecoder.decodeLogProbs(shortLogp, repeatProbs.size)
        assertEquals(expectedAfterReset, reusedDecoder.beamSearch(nbest = 8, beamWidth = 16))
    }

    @Test
    fun streamingCtcDecoder_beamSearchScalesLinearlyFrom500To2000Frames() {
        val vocabSize = 512
        val pieces = List(vocabSize) { idx -> if (idx == 0) "<blank>" else "\u2581t$idx" }

        fun buildLongDecoder(frames: Int): StreamingCtcDecoder {
            val decoder = StreamingCtcDecoder(pieces = pieces, blankId = 0)
            val rng = java.util.Random(42L)
            val logProbs = FloatArray(frames * vocabSize) { -12.0f }
            var activeBase = 1
            for (t in 0 until frames) {
                val row = t * vocabSize
                val isBurst = (t % 3 != 0)
                if (t % 4 == 0) {
                    activeBase = 1 + rng.nextInt(vocabSize - 20)
                }
                if (isBurst) {
                    logProbs[row] = -1.2f + (rng.nextFloat() - 0.5f) * 0.4f
                    for (k in 0 until 12) {
                        logProbs[row + activeBase + k] = -1.5f - k * 0.25f + (rng.nextFloat() - 0.5f) * 0.3f
                    }
                } else {
                    logProbs[row] = -0.25f
                    for (k in 0 until 12) {
                        logProbs[row + activeBase + k] = -2.5f - k * 0.3f + (rng.nextFloat() - 0.5f) * 0.2f
                    }
                }
            }
            decoder.decodeLogProbs(logProbs, frames)
            return decoder
        }

        val decoder500 = buildLongDecoder(500)
        val decoder2000 = buildLongDecoder(2000)

        // Warmup JIT
        repeat(2) {
            decoder500.beamSearch(nbest = 8)
            decoder2000.beamSearch(nbest = 8)
        }

        fun measureMedianNs(decoder: StreamingCtcDecoder): Pair<Long, List<CtcHypothesis>> {
            val times = LongArray(5)
            var result: List<CtcHypothesis> = emptyList()
            for (i in times.indices) {
                val t0 = System.nanoTime()
                result = decoder.beamSearch(nbest = 8)
                times[i] = System.nanoTime() - t0
            }
            times.sort()
            return times[times.size / 2] to result
        }

        val (median500Ns, hyps500) = measureMedianNs(decoder500)
        val (median2000Ns, hyps2000) = measureMedianNs(decoder2000)

        assertEquals(8, hyps500.size)
        assertEquals(8, hyps2000.size)
        for (i in 1 until hyps2000.size) {
            assertTrue(hyps2000[i - 1].ctcScore >= hyps2000[i].ctcScore)
        }
        assertTrue(hyps2000[0].tokenIds.size > hyps500[0].tokenIds.size)

        val median500Ms = median500Ns / 1_000_000.0
        val median2000Ms = median2000Ns / 1_000_000.0
        val ratio = median2000Ns.toDouble() / median500Ns.coerceAtLeast(1L).toDouble()

        // 4x frame count should scale linearly (~4x), far below quadratic (~16x), and stay fast.
        assertTrue(
            "Expected 2000-frame beamSearch to stay under 500ms, got %.2f ms".format(median2000Ms),
            median2000Ms < 500.0,
        )
        assertTrue(
            "Expected linear scaling from 500 (%.2f ms) to 2000 (%.2f ms) frames, ratio=%.2f".format(
                median500Ms,
                median2000Ms,
                ratio,
            ),
            ratio < 8.0,
        )
    }

    private fun assertMatchesReferenceBeamSearch(
        pieces: List<String>,
        probs: Array<FloatArray>,
        nbest: Int,
        beamWidth: Int,
    ): List<CtcHypothesis> {
        val v = pieces.size
        val logp = FloatArray(probs.size * v)
        for (t in probs.indices) {
            for (tok in 0 until v) {
                logp[t * v + tok] = ln(probs[t][tok].toDouble()).toFloat()
            }
        }
        val decoder = StreamingCtcDecoder(pieces = pieces, blankId = 0)
        decoder.decodeLogProbs(logp, probs.size)
        val actual = decoder.beamSearch(nbest = nbest, beamWidth = beamWidth)
        val expected = referenceBeamSearch(
            pieces = pieces,
            logProbs = logp,
            frames = probs.size,
            blankId = 0,
            nbest = nbest,
            beamWidth = beamWidth,
        )

        assertEquals(expected.size, actual.size)

        // Compare sorted by descending quantized score, then lexicographic tokenIds so exact score ties
        // match regardless of hash iteration order.
        val tieComparator = Comparator<CtcHypothesis> { a, b ->
            val scoreCmp = b.ctcScore.compareTo(a.ctcScore)
            if (scoreCmp != 0) return@Comparator scoreCmp
            val minLen = minOf(a.tokenIds.size, b.tokenIds.size)
            for (i in 0 until minLen) {
                val c = a.tokenIds[i].compareTo(b.tokenIds[i])
                if (c != 0) return@Comparator c
            }
            a.tokenIds.size.compareTo(b.tokenIds.size)
        }
        val sortedExpected = expected.sortedWith(tieComparator)
        val sortedActual = actual.sortedWith(tieComparator)

        for (i in sortedExpected.indices) {
            assertEquals("Hypothesis $i tokenIds mismatch", sortedExpected[i].tokenIds, sortedActual[i].tokenIds)
            assertEquals("Hypothesis $i rawText mismatch", sortedExpected[i].rawText, sortedActual[i].rawText)
            assertEquals("Hypothesis $i text mismatch", sortedExpected[i].text, sortedActual[i].text)
            assertEquals("Hypothesis $i ctcScore mismatch", sortedExpected[i].ctcScore, sortedActual[i].ctcScore, 1e-5f)
        }
        for (i in 1 until actual.size) {
            assertTrue(actual[i - 1].ctcScore >= actual[i].ctcScore)
        }
        return actual
    }

    private fun referenceBeamSearch(
        pieces: List<String>,
        logProbs: FloatArray,
        frames: Int,
        blankId: Int,
        nbest: Int,
        beamWidth: Int,
        frameTopK: Int = 12,
    ): List<CtcHypothesis> {
        data class RefScores(
            var pBlank: Double = Double.NEGATIVE_INFINITY,
            var pNonBlank: Double = Double.NEGATIVE_INFINITY,
        ) {
            fun total(): Double = StreamingCtcDecoder.logSumExp(pBlank, pNonBlank)
        }

        val vocabSize = pieces.size
        val effectiveBeamWidth = maxOf(beamWidth, nbest)
        var beam = HashMap<List<Int>, RefScores>()
        beam[emptyList()] = RefScores(pBlank = 0.0, pNonBlank = Double.NEGATIVE_INFINITY)

        val maxK = minOf(frameTopK, vocabSize)
        for (t in 0 until frames) {
            val rowOffset = t * vocabSize
            val blankLogP = logProbs[rowOffset + blankId].toDouble()
            val topTokens = (0 until vocabSize)
                .filter { it != blankId }
                .sortedByDescending { logProbs[rowOffset + it] }
                .take(maxK)

            val nextBeam = HashMap<List<Int>, RefScores>()
            for ((prefix, scores) in beam) {
                val totalP = scores.total()
                val sameBlank = nextBeam.getOrPut(prefix) { RefScores() }
                sameBlank.pBlank = StreamingCtcDecoder.logSumExp(sameBlank.pBlank, totalP + blankLogP)

                for (tok in topTokens) {
                    val tokLogP = logProbs[rowOffset + tok].toDouble()
                    if (prefix.isNotEmpty() && prefix.last() == tok) {
                        if (scores.pNonBlank > Double.NEGATIVE_INFINITY) {
                            val sameNb = nextBeam.getOrPut(prefix) { RefScores() }
                            sameNb.pNonBlank = StreamingCtcDecoder.logSumExp(sameNb.pNonBlank, scores.pNonBlank + tokLogP)
                        }
                        if (scores.pBlank > Double.NEGATIVE_INFINITY) {
                            val ext = prefix + tok
                            val extScores = nextBeam.getOrPut(ext) { RefScores() }
                            extScores.pNonBlank = StreamingCtcDecoder.logSumExp(extScores.pNonBlank, scores.pBlank + tokLogP)
                        }
                    } else {
                        val ext = prefix + tok
                        val extScores = nextBeam.getOrPut(ext) { RefScores() }
                        extScores.pNonBlank = StreamingCtcDecoder.logSumExp(extScores.pNonBlank, totalP + tokLogP)
                    }
                }
            }

            beam = if (nextBeam.size <= effectiveBeamWidth) {
                nextBeam
            } else {
                val pruned = HashMap<List<Int>, RefScores>()
                nextBeam.entries
                    .sortedByDescending { it.value.total() }
                    .take(effectiveBeamWidth)
                    .forEach { (k, v) -> pruned[k] = v }
                pruned
            }
        }

        return beam.entries
            .sortedByDescending { it.value.total() }
            .take(nbest)
            .map { (tokens, scores) ->
                val raw = StreamingCtcDecoder.piecesToText(tokens, pieces)
                val post = BoundaryPostprocessor.postprocess(raw, CompiledBoundaryRules.EMPTY)
                CtcHypothesis(
                    tokenIds = tokens,
                    rawText = raw,
                    text = post,
                    ctcScore = scores.total().toFloat(),
                )
            }
    }

    @Test
    fun spokenPunctuationMapper_mapsNepaliAndEnglishCommandsWithCleanSpacing() {
        assertEquals("नमस्ते।", SpokenPunctuationMapper.apply("नमस्ते पूर्णविराम"))
        assertEquals("नमस्ते।", SpokenPunctuationMapper.apply("नमस्ते पूर्ण विराम"))
        assertEquals("नमस्ते। कस्तो छ?", SpokenPunctuationMapper.apply("नमस्ते पूर्णविराम कस्तो छ प्रश्नचिन्ह"))
        assertEquals("राम, श्याम र हरि", SpokenPunctuationMapper.apply("राम अल्पविराम श्याम र हरि"))
        assertEquals("पहिलो लाइन\nदोस्रो लाइन", SpokenPunctuationMapper.apply("पहिलो लाइन नयाँ लाइन दोस्रो लाइन"))
        assertEquals("hello। how are you?", SpokenPunctuationMapper.apply("hello full stop how are you question mark"))
        assertEquals("one, two\nthree।", SpokenPunctuationMapper.apply("one Comma two New Line three PERIOD"))
        assertEquals("\n", SpokenPunctuationMapper.apply("नयाँ लाइन"))
        assertEquals("।", SpokenPunctuationMapper.apply("पूर्णविराम"))
    }

    @Test
    fun rescoreHypotheses_appliesAedLambdaAndFallsBackWhenAedAbsent() {
        val hyps = listOf(
            CtcHypothesis(tokenIds = listOf(1), rawText = "shravan", text = "shravan", ctcScore = -1.0f),
            CtcHypothesis(tokenIds = listOf(2), rawText = "shrawan", text = "shrawan", ctcScore = -1.2f),
            CtcHypothesis(tokenIds = listOf(3), rawText = "old link", text = "old link", ctcScore = -1.5f),
        )

        // Without AED scores, highest CTC score wins cleanly.
        val ctcOnly = rescoreHypotheses(hyps, aedScores = null, aedLambda = 0.35f)
        assertEquals("shravan", ctcOnly?.text)

        // With AED scores (lambda = 0.35), AED can promote the more coherent hypothesis.
        // hyp0: 0.65 * (-1.0) + 0.35 * (-4.0) = -2.05
        // hyp1: 0.65 * (-1.2) + 0.35 * (-0.5) = -0.955
        val rescored = rescoreHypotheses(
            hypotheses = hyps,
            aedScores = floatArrayOf(-4.0f, -0.5f, -3.0f),
            aedLambda = 0.35f,
        )
        assertEquals("shrawan", rescored?.text)
    }

    @Test
    fun localVocabularyBooster_rescuesUserProperNounsAndMixedTerms() {
        val personal = setOf("shrawan", "worldlink", "काठमाडौँ")
        val booster = LocalVocabularyBooster(
            isPersonalWord = { it in personal },
            isKeptLatinWord = { it == "worldlink" },
            learnedHitCount = { if (it == "नेपाल") 10 else 0 },
        )

        val hyps = listOf(
            CtcHypothesis(tokenIds = listOf(1), rawText = "old link", text = "old link", ctcScore = -1.0f),
            CtcHypothesis(tokenIds = listOf(2), rawText = "worldlink", text = "worldlink", ctcScore = -1.3f),
        )
        val winner = rescoreHypotheses(
            hypotheses = hyps,
            aedScores = null,
            aedLambda = 0.35f,
            userVocabularyBoost = booster::score,
        )
        assertEquals("worldlink", winner?.text)

        // Ensure boost is capped for long utterances.
        val longBoost = booster.score("shrawan worldlink काठमाडौँ shrawan worldlink काठमाडौँ")
        assertTrue(longBoost <= LocalVocabularyBooster.MAX_HYPOTHESIS_BOOST)
    }

    @Test
    fun voiceCommitPlan_handlesMultiSentenceSpacingAndQuickPunctuation() {
        // 1. First sentence on empty editor.
        val p1 = KeyboardController.computeVoiceCommitPlan(before = "", rawText = "म घर गएँ")
        assertNotNull(p1)
        assertEquals(0, p1!!.deleteBefore)
        assertEquals("म घर गएँ", p1.text)
        assertTrue(p1.addSpaceAfter)

        // 2. Tap '।' after trailing space -> trims 1 space, inserts '।' + trailing space.
        val p2 = KeyboardController.computeVoiceCommitPlan(before = "म घर गएँ ", rawText = "।")
        assertNotNull(p2)
        assertEquals(1, p2!!.deleteBefore)
        assertEquals("।", p2.text)
        assertTrue(p2.addSpaceAfter)

        // 3. Second sentence ending with '?' after '। ' -> no extra leading space.
        val p3 = KeyboardController.computeVoiceCommitPlan(before = "म घर गएँ। ", rawText = "तिमी कहाँ छौ?")
        assertNotNull(p3)
        assertEquals(0, p3!!.deleteBefore)
        assertEquals("तिमी कहाँ छौ?", p3.text)
        assertTrue(p3.addSpaceAfter)

        // 4. Tap newline '↵' after trailing space -> trims 1 space, inserts '\n' with NO trailing space.
        val p4 = KeyboardController.computeVoiceCommitPlan(before = "तिमी कहाँ छौ? ", rawText = "\n")
        assertNotNull(p4)
        assertEquals(1, p4!!.deleteBefore)
        assertEquals("\n", p4.text)
        assertFalse(p4.addSpaceAfter)

        // 5. Next sentence after newline -> no leading space.
        val p5 = KeyboardController.computeVoiceCommitPlan(before = "तिमी कहाँ छौ?\n", rawText = "धन्यवाद")
        assertNotNull(p5)
        assertEquals(0, p5!!.deleteBefore)
        assertEquals("धन्यवाद", p5.text)
        assertTrue(p5.addSpaceAfter)

        // 6. Blank/spaces-only transcript produces null.
        assertNull(KeyboardController.computeVoiceCommitPlan(before = "abc", rawText = "   "))
    }

    private fun resolveAsrAssetDir(): File {
        val candidates = listOf(
            File("src/main/assets/asr"),
            File("app/src/main/assets/asr"),
        )
        return candidates.first { File(it, ShrotaAsrEngine.META_FILE).isFile }
    }
}
