package np.com.nepalikeyboard.asr

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import np.com.nepalikeyboard.ime.VoiceStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

class AsrEnglishKeepPostprocessorTest {

    private val processor = AsrEnglishKeepPostprocessor.DEFAULT
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class BeamCandidateJson(
        val text: String,
        @SerialName("ctc_score") val ctcScore: Float,
    )

    @Serializable
    private data class EvalUtteranceJson(
        val id: String,
        val category: String,
        @SerialName("asr_devanagari") val asrDevanagari: String,
        val reference: String,
        @SerialName("beam_hypotheses") val beamHypotheses: List<BeamCandidateJson> = emptyList(),
    )

    @Serializable
    private data class EvalDatasetJson(
        @SerialName("schema_version") val schemaVersion: String,
        val description: String,
        val utterances: List<EvalUtteranceJson>,
    )

    @Test
    fun corePromptExamples_andPhoneticVariants_restoreToCanonicalLatin() {
        // Direct examples from task specification
        assertEquals("WiFi", processor.apply("वाइफाइ").text)
        assertEquals("QR", processor.apply("क्युआर").text)
        assertEquals("eSewa", processor.apply("इसेवा").text)
        assertEquals("assignment", processor.apply("असाइनमेन्ट").text)
        assertEquals("meeting", processor.apply("मीटिङ").text)

        // Phonetic / vowel-length / retroflex ASR spelling variants handled via TlmEngine Keys.dkey/hdkey
        assertEquals("WiFi", processor.apply("वाईफाई").text)
        assertEquals("WiFi", processor.apply("वाइफाई").text)
        assertEquals("QR", processor.apply("क्यूआर").text)
        assertEquals("eSewa", processor.apply("ईसेवा").text)
        assertEquals("assignment", processor.apply("असाईनमेन्ट").text)
        assertEquals("assignment", processor.apply("असाइनमेंट").text)
        assertEquals("meeting", processor.apply("मिटिङ").text)
        assertEquals("meeting", processor.apply("मीटिंग").text)
        assertEquals("meeting", processor.apply("मिटिङ्ग").text)
    }

    @Test
    fun multiWordPhrases_attachedPostpositions_andPunctuation_arePreserved() {
        assertEquals("QR स्क्यान गर", processor.apply("क्यु आर स्क्यान गर").text)
        assertEquals("WiFi चल्यो?", processor.apply("वाइ फाइ चल्यो?").text)
        assertEquals("eSewaमा पैसा पठाऊ।", processor.apply("इसेवामा पैसा पठाऊ।").text)
        assertEquals("WiFiको password के हो?", processor.apply("वाइफाइको पासवर्ड के हो?").text)
        assertEquals("assignmentहरू पठाऊ,", processor.apply("असाइनमेन्टहरू पठाऊ,").text)
        assertEquals("ChatGPT र Google Meet", processor.apply("च्याट जिपिटी र गुगल मिट").text)
    }

    @Test
    fun nativeNepaliControlSentences_haveZeroFalsePositives() {
        val pureNepali = listOf(
            "नमस्ते, तपाईं कस्तो हुनुहुन्छ?",
            "हामीले नियमको पालन गर्नुपर्छ।",
            "मेरो खल्तीमा पैसा कम छ तर काम राम्रो भयो।",
            "म आज काठमाडौँबाट पोखरा जाँदै छु।",
            "नेपाल सुन्दर देश हो र नेपाली हाम्रो भाषा हो।",
        )
        for (sentence in pureNepali) {
            val result = processor.apply(sentence)
            assertFalse("Unexpected replacement in '$sentence': ${result.replacements}", result.hasReplacements)
            assertEquals(sentence, result.text)
        }
    }

    @Test
    fun rescoreHypotheses_promotesEnglishKeepHypothesisWhenEnabled_andPreservesDevanagariWhenDisabled() {
        val hyps = listOf(
            CtcHypothesis(tokenIds = listOf(1), rawText = "बाइ भाइ चलिरहेको छैन", text = "बाइ भाइ चलिरहेको छैन", ctcScore = -1.10f),
            CtcHypothesis(tokenIds = listOf(2), rawText = "वाइफाइ चलिरहेको छैन", text = "वाइफाइ चलिरहेको छैन", ctcScore = -1.35f),
        )

        // Disabled (englishKeep = null): pure CTC top-1 stays untouched.
        val disabled = rescoreHypotheses(hyps, aedScores = null, englishKeep = null)
        assertEquals("बाइ भाइ चलिरहेको छैन", disabled?.text)

        // Enabled: bounded English-keep boost promotes the valid WiFi hypothesis and restores it.
        val enabled = rescoreHypotheses(hyps, aedScores = null, englishKeep = processor)
        assertNotNull(enabled)
        assertEquals("WiFi चलिरहेको छैन", enabled!!.text)
        assertEquals("वाइफाइ चलिरहेको छैन", enabled.rawText)
    }

    @Test
    fun dynamicExtraKeepWords_restoreUserKeptLatinVocabulary() {
        val custom = AsrEnglishKeepPostprocessor(extraKeepWords = listOf("Postgres", "Docker"))
        assertEquals("Postgres डाटाबेस", custom.apply("पोस्टग्रेस डाटाबेस").text)
        // Native Nepali words remain protected even with extra keep words.
        assertEquals("पालन", custom.apply("पालन").text)
    }

    @Test
    fun voiceTypingManager_respectsKeepEnglishToggleAndEmitsOriginalDevanagari() = runBlocking {
        val keepEnabled = AtomicBoolean(true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val delivered = CopyOnWriteArrayList<Triple<String, String, Int>>()
        var commitLatch = CountDownLatch(1)
        var listeningLatch = CountDownLatch(1)

        val fakeEngine = object : VoiceStreamingEngine {
            override fun openStreamingSession(enableWhisperAgc: Boolean): VoiceStreamingSession = object : VoiceStreamingSession {
                override fun feedPcm(pcm: FloatArray, length: Int, offset: Int): StreamChunkResult =
                    StreamChunkResult("वाइफाइ र इसेवा", true, 1.0, 320L)

                override fun finish(): StreamChunkResult =
                    StreamChunkResult("वाइफाइ र इसेवा", false, 1.0, 640L)

                override fun close() = Unit
            }
        }

        val fakeCapture = object : VoiceAudioCapture {
            @Volatile override var isRecording = false
            @Volatile var listener: VoiceAudioCapture.Listener? = null
            override fun start(listener: VoiceAudioCapture.Listener): Boolean {
                this.listener = listener
                isRecording = true
                return true
            }
            override fun stop() { isRecording = false }
        }

        val manager = VoiceTypingManager(
            scope = scope,
            loadEngine = { null },
            onStateChanged = { s ->
                if (s.status == VoiceStatus.LISTENING) listeningLatch.countDown()
            },
            onFinalTranscript = {},
            recorderFactory = { fakeCapture },
            loadStreamingEngine = { fakeEngine },
            isEnglishKeepEnabled = { keepEnabled.get() },
            onFinalTranscriptWithOriginal = { text, deva, count ->
                delivered.add(Triple(text, deva, count))
                commitLatch.countDown()
            },
        )

        try {
            // 1. Enabled -> restores WiFi & eSewa and preserves original Devanagari for revert chip.
            manager.start(systemFallbackAvailable = false)
            assertTrue(listeningLatch.await(5, TimeUnit.SECONDS))
            assertTrue(manager.state.keepEnglishEnabled)
            fakeCapture.listener?.onAudioChunk(FloatArray(512) { 0.2f }, 512, 0.5f, -15.0)
            manager.stopAndCommit()
            assertTrue(commitLatch.await(5, TimeUnit.SECONDS))
            assertEquals(1, delivered.size)
            assertEquals("WiFi र eSewa", delivered[0].first)
            assertEquals("वाइफाइ र इसेवा", delivered[0].second)
            assertEquals(2, delivered[0].third)

            // 2. Disabled -> keeps Devanagari untouched.
            keepEnabled.set(false)
            listeningLatch = CountDownLatch(1)
            commitLatch = CountDownLatch(1)
            manager.start(systemFallbackAvailable = false)
            assertTrue(listeningLatch.await(5, TimeUnit.SECONDS))
            assertFalse(manager.state.keepEnglishEnabled)
            fakeCapture.listener?.onAudioChunk(FloatArray(512) { 0.2f }, 512, 0.5f, -15.0)
            manager.stopAndCommit()
            assertTrue(commitLatch.await(5, TimeUnit.SECONDS))
            assertEquals(2, delivered.size)
            assertEquals("वाइफाइ र इसेवा", delivered[1].first)
            assertEquals("वाइफाइ र इसेवा", delivered[1].second)
            assertEquals(0, delivered[1].third)
        } finally {
            manager.destroy()
            scope.cancel()
        }
    }

    @Test
    fun nepanglishCodeSwitchEvalSet_measuresMixedLanguageWerImprovement() {
        val datasetFile = resolveEvalDatasetFile()
        val dataset = json.decodeFromString(EvalDatasetJson.serializer(), datasetFile.readText())
        assertTrue("Expected at least 35 evaluation utterances", dataset.utterances.size >= 35)

        var baselineEdits = 0
        var postEdits = 0
        var totalRefWords = 0

        var controlEdits = 0
        var controlRefWords = 0

        for (item in dataset.utterances) {
            val refTokens = tokenizeForWer(item.reference)
            totalRefWords += refTokens.size

            val baselineTokens = tokenizeForWer(item.asrDevanagari)
            baselineEdits += wordEditDistance(refTokens, baselineTokens)

            val postHypothesis = if (item.beamHypotheses.isNotEmpty()) {
                val hyps = item.beamHypotheses.mapIndexed { idx, b ->
                    CtcHypothesis(tokenIds = listOf(idx + 1), rawText = b.text, text = b.text, ctcScore = b.ctcScore)
                }
                rescoreHypotheses(hyps, aedScores = null, englishKeep = processor)?.text ?: item.asrDevanagari
            } else {
                processor.apply(item.asrDevanagari).text
            }
            val postTokens = tokenizeForWer(postHypothesis)
            val edits = wordEditDistance(refTokens, postTokens)
            postEdits += edits

            if (item.category == "control_nepali") {
                controlEdits += edits
                controlRefWords += refTokens.size
            }
        }

        val baselineWer = baselineEdits.toDouble() / totalRefWords.toDouble()
        val postWer = postEdits.toDouble() / totalRefWords.toDouble()
        val controlWer = controlEdits.toDouble() / controlRefWords.toDouble()

        println(
            String.format(
                "Nepanglish Code-Switch Eval (%d utterances, %d ref words): baseline WER=%.2f%% -> post-ASR English-keep WER=%.2f%% (control Nepali WER=%.2f%%)",
                dataset.utterances.size,
                totalRefWords,
                baselineWer * 100.0,
                postWer * 100.0,
                controlWer * 100.0,
            ),
        )

        // Baseline Devanagari-only ASR has high mixed-language WER (> 30%).
        assertTrue("Expected baseline mixed-language WER > 30%, was ${baselineWer * 100}%", baselineWer > 0.30)
        // Post-ASR English-keep rescoring slashes mixed-language WER to < 3%.
        assertTrue("Expected post-ASR English-keep WER < 3%, was ${postWer * 100}%", postWer < 0.03)
        // Zero false positives on pure Nepali control sentences.
        assertEquals("Expected 0.0% WER on pure Nepali control sentences", 0.0, controlWer, 1e-9)
    }

    private fun resolveEvalDatasetFile(): File {
        val candidates = listOf(
            File("src/test/resources/asr/nepanglish_codeswitch_eval.json"),
            File("app/src/test/resources/asr/nepanglish_codeswitch_eval.json"),
        )
        return candidates.first { it.isFile }
    }

    companion object {
        private val WS_REGEX = Regex("\\s+")

        internal fun tokenizeForWer(text: String): List<String> =
            text.trim().takeIf { it.isNotEmpty() }?.split(WS_REGEX) ?: emptyList()

        internal fun wordEditDistance(ref: List<String>, hyp: List<String>): Int {
            val m = ref.size
            val n = hyp.size
            val dp = IntArray(n + 1) { it }
            for (i in 1..m) {
                var prev = dp[0]
                dp[0] = i
                for (j in 1..n) {
                    val temp = dp[j]
                    val cost = if (ref[i - 1] == hyp[j - 1]) 0 else 1
                    dp[j] = min(min(dp[j] + 1, dp[j - 1] + 1), prev + cost)
                    prev = temp
                }
            }
            return dp[n]
        }
    }
}
