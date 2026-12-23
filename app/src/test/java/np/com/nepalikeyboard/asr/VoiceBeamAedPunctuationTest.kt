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
