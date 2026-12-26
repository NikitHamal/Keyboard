package np.com.nepalikeyboard.engine

import android.text.InputType
import android.view.inputmethod.EditorInfo
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import np.com.nepalikeyboard.data.LearningRepository
import np.com.nepalikeyboard.data.PersonalWord
import np.com.nepalikeyboard.ime.EditorDescriptor
import np.com.nepalikeyboard.ime.KeyboardController
import np.com.nepalikeyboard.ime.KeyboardMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnglishAutocorrectAsyncDeferralTest {

    private fun loadBundledEnglishLexicon(): EnglishLexicon {
        val candidates = listOf(
            File("src/main/assets/${EnglishLexicon.ASSET_PATH}"),
            File("app/src/main/assets/${EnglishLexicon.ASSET_PATH}"),
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("Bundled English lexicon not found at ${candidates.map { it.absolutePath }}")
        return BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8)).use {
            EnglishLexicon.parseTsv(it)
        }
    }

    @Test
    fun buildEnglishCandidateResultMatchesBestAutoCorrectionAndNeverSubstitutesPrefixOrShortcut() {
        val lexicon = loadBundledEnglishLexicon()
        val learning = LearningRepository(context = null)

        val cases = listOf(
            "teh",
            "Teh",
            "TEH",
            "recieve",
            "Recieve",
            "RECIEVE",
            "freind",
            "becuase",
            "definately",
            "seperate",
            "tomorow",
            "the",
            "receive",
            "hello",
            "a",
            "z",
            "qwertyuiop",
        )
        for (word in cases) {
            val expected = lexicon.bestAutoCorrection(word)
            val result = CandidateEngine.buildEnglishCandidateResult(
                buffer = word,
                previousWord = null,
                lexicon = lexicon,
                learning = learning,
                personalWords = emptyList(),
            )
            assertEquals("Mismatch for '$word'", expected, result.autoCorrection)
        }

        // Personal exact word suppresses autocorrection
        val personalWordResult = CandidateEngine.buildEnglishCandidateResult(
            buffer = "Recieve",
            previousWord = null,
            lexicon = lexicon,
            learning = learning,
            personalWords = listOf(PersonalWord(word = "Recieve", roman = "", hits = 5)),
        )
        assertNull(personalWordResult.autoCorrection)

        // Personal shortcut is NEVER substituted as automatic correction
        val shortcutResult = CandidateEngine.buildEnglishCandidateResult(
            buffer = "myem",
            previousWord = null,
            lexicon = lexicon,
            learning = learning,
            personalWords = listOf(PersonalWord(word = "user@example.com", roman = "myem", hits = 10)),
        )
        assertEquals("user@example.com", shortcutResult.candidates[1].text)
        assertTrue(shortcutResult.autoCorrection != "user@example.com")
        assertEquals(lexicon.bestAutoCorrection("myem"), shortcutResult.autoCorrection)

        // Prefix completions are NEVER substituted as automatic correction for unknown prefix
        val miniLexicon = EnglishLexicon.build(listOf("internationalization" to 50_000))
        val prefixOnly = CandidateEngine.buildEnglishCandidateResult(
            buffer = "internat",
            previousWord = null,
            lexicon = miniLexicon,
            learning = learning,
            personalWords = emptyList(),
        )
        assertTrue(prefixOnly.candidates.any { it.text == "internationalization" })
        assertNull(prefixOnly.autoCorrection)
    }

    @Test
    fun shouldSubmitCandidatesSubmitsEnglishWhenStripHiddenAndAutoCorrectAllowed() {
        val textEditor = EditorDescriptor.Text
        val passwordEditor = EditorDescriptor.from(
            EditorInfo().apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            },
        )
        val emailEditor = EditorDescriptor.from(
            EditorInfo().apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            },
        )
        val uriEditor = EditorDescriptor.from(
            EditorInfo().apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            },
        )

        // Hidden strip + English composing + autoCorrect ON + allowed editor -> MUST submit
        assertTrue(
            KeyboardController.shouldSubmitCandidates(
                editorSensitive = textEditor.sensitive,
                showSuggestions = false,
                romanComposing = true,
                mode = KeyboardMode.ENGLISH,
                autoCorrect = true,
                editorAutoCorrectAllowed = textEditor.autoCorrectAllowed,
            ),
        )

        // Hidden strip + English composing + autoCorrect OFF -> do not submit
        assertFalse(
            KeyboardController.shouldSubmitCandidates(
                editorSensitive = textEditor.sensitive,
                showSuggestions = false,
                romanComposing = true,
                mode = KeyboardMode.ENGLISH,
                autoCorrect = false,
                editorAutoCorrectAllowed = textEditor.autoCorrectAllowed,
            ),
        )

        // Hidden strip + not composing -> do not submit
        assertFalse(
            KeyboardController.shouldSubmitCandidates(
                editorSensitive = textEditor.sensitive,
                showSuggestions = false,
                romanComposing = false,
                mode = KeyboardMode.ENGLISH,
                autoCorrect = true,
                editorAutoCorrectAllowed = textEditor.autoCorrectAllowed,
            ),
        )

        // Sensitive / email / URI editors with hidden strip -> do not submit
        assertFalse(
            KeyboardController.shouldSubmitCandidates(
                editorSensitive = passwordEditor.sensitive,
                showSuggestions = true,
                romanComposing = true,
                mode = KeyboardMode.ENGLISH,
                autoCorrect = true,
                editorAutoCorrectAllowed = passwordEditor.autoCorrectAllowed,
            ),
        )
        assertFalse(
            KeyboardController.shouldSubmitCandidates(
                editorSensitive = emailEditor.sensitive,
                showSuggestions = false,
                romanComposing = true,
                mode = KeyboardMode.ENGLISH,
                autoCorrect = true,
                editorAutoCorrectAllowed = emailEditor.autoCorrectAllowed,
            ),
        )
        assertFalse(
            KeyboardController.shouldSubmitCandidates(
                editorSensitive = uriEditor.sensitive,
                showSuggestions = false,
                romanComposing = true,
                mode = KeyboardMode.ENGLISH,
                autoCorrect = true,
                editorAutoCorrectAllowed = uriEditor.autoCorrectAllowed,
            ),
        )
    }

    @Test
    fun shouldDeferEnglishSpaceDefersOnlyPendingUnknownWordsOfAtLeastTwoChars() {
        val lexicon = loadBundledEnglishLexicon()
        val textEditor = EditorDescriptor.Text
        val passwordEditor = EditorDescriptor.from(
            EditorInfo().apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            },
        )
        val emailEditor = EditorDescriptor.from(
            EditorInfo().apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            },
        )

        // Pending unknown word (>= 2 chars) with autocorrect allowed -> defer
        assertTrue(
            KeyboardController.shouldDeferEnglishSpace(
                buffer = "recieve",
                autoCorrect = true,
                editor = textEditor,
                lexicon = lexicon,
                isFinal = false,
            ),
        )

        // Already final -> do not defer
        assertFalse(
            KeyboardController.shouldDeferEnglishSpace(
                buffer = "recieve",
                autoCorrect = true,
                editor = textEditor,
                lexicon = lexicon,
                isFinal = true,
            ),
        )

        // Known word -> do not defer
        assertFalse(
            KeyboardController.shouldDeferEnglishSpace(
                buffer = "receive",
                autoCorrect = true,
                editor = textEditor,
                lexicon = lexicon,
                isFinal = false,
            ),
        )

        // Personal word -> do not defer
        assertFalse(
            KeyboardController.shouldDeferEnglishSpace(
                buffer = "Nikit",
                autoCorrect = true,
                editor = textEditor,
                lexicon = lexicon,
                isPersonalWord = { it.equals("Nikit", ignoreCase = true) },
                isFinal = false,
            ),
        )

        // Single-char word -> do not defer
        assertFalse(
            KeyboardController.shouldDeferEnglishSpace(
                buffer = "x",
                autoCorrect = true,
                editor = textEditor,
                lexicon = lexicon,
                isFinal = false,
            ),
        )

        // Autocorrect disabled / sensitive / email / null lexicon -> do not defer
        assertFalse(
            KeyboardController.shouldDeferEnglishSpace(
                buffer = "recieve",
                autoCorrect = false,
                editor = textEditor,
                lexicon = lexicon,
                isFinal = false,
            ),
        )
        assertFalse(
            KeyboardController.shouldDeferEnglishSpace(
                buffer = "recieve",
                autoCorrect = true,
                editor = passwordEditor,
                lexicon = lexicon,
                isFinal = false,
            ),
        )
        assertFalse(
            KeyboardController.shouldDeferEnglishSpace(
                buffer = "recieve",
                autoCorrect = true,
                editor = emailEditor,
                lexicon = lexicon,
                isFinal = false,
            ),
        )
        assertFalse(
            KeyboardController.shouldDeferEnglishSpace(
                buffer = "recieve",
                autoCorrect = true,
                editor = textEditor,
                lexicon = null,
                isFinal = false,
            ),
        )
    }

    @Test
    fun spaceDeferralCommitsWorkerCorrectionWhenReadyAndFallsBackToLiteralOnTimeout() {
        val lexicon = loadBundledEnglishLexicon()
        val learning = LearningRepository(context = null)
        val workerGate = CountDownLatch(1)
        val workerStarted = CountDownLatch(1)
        val committedOnReady = CountDownLatch(1)
        val committedWord = AtomicReference<String?>(null)
        val pendingSpaceGen = AtomicReference(-1L)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            lateinit var engine: CandidateEngine
            engine = CandidateEngine(
                scope = scope,
                learning = learning,
                lexiconProvider = { null },
                englishLexiconProvider = {
                    workerStarted.countDown()
                    workerGate.await(5, TimeUnit.SECONDS)
                    lexicon
                },
                callback = object : CandidateEngine.Callback {
                    override fun onCandidatesReady(
                        generation: Long,
                        candidates: List<Candidate>,
                        predictionOnly: Boolean,
                        isFinal: Boolean,
                    ) {
                        if (isFinal && pendingSpaceGen.get() == generation) {
                            pendingSpaceGen.set(-1L)
                            val payload = KeyboardController.resolveEnglishCommitPayload(
                                buffer = "Recieve",
                                correctedWord = null,
                                allowAutoCorrect = true,
                                lexicon = lexicon,
                                precomputedAutoCorrection = engine.publishedEnglishAutoCorrection(generation),
                            )
                            committedWord.set(payload)
                            committedOnReady.countDown()
                        }
                    }
                },
                postToMain = { block -> block() },
            )

            // 1. Submit typo while worker is gated -> Space defers because isFinal is false
            val gen1 = 1L
            engine.submitEnglish(generation = gen1, buffer = "Recieve", previousWord = null)
            assertTrue("Worker should pick up request", workerStarted.await(5, TimeUnit.SECONDS))
            assertFalse(engine.isFinal(gen1))
            assertTrue(
                KeyboardController.shouldDeferEnglishSpace(
                    buffer = "Recieve",
                    autoCorrect = true,
                    editor = EditorDescriptor.Text,
                    lexicon = lexicon,
                    isFinal = engine.isFinal(gen1),
                ),
            )
            // Park Space
            pendingSpaceGen.set(gen1)

            // 2. Timeout / punctuation before worker finishes: publishedEnglishAutoCorrection is null -> commits literal immediately
            assertNull(engine.publishedEnglishAutoCorrection(gen1))
            val timeoutPayload = KeyboardController.resolveEnglishCommitPayload(
                buffer = "Recieve",
                correctedWord = null,
                allowAutoCorrect = true,
                lexicon = lexicon,
                precomputedAutoCorrection = engine.publishedEnglishAutoCorrection(gen1),
            )
            assertEquals("Recieve", timeoutPayload)

            // 3. Worker finishes -> onCandidatesReady flushes parked Space with worker-computed correction
            workerGate.countDown()
            assertTrue("Parked Space should flush when worker finishes", committedOnReady.await(5, TimeUnit.SECONDS))
            assertTrue(engine.isFinal(gen1))
            assertEquals("Receive", engine.publishedEnglishAutoCorrection(gen1))
            assertEquals("Receive", committedWord.get())

            // Stale generation never returns another generation's correction
            assertNull(engine.publishedEnglishAutoCorrection(gen1 + 1))
        } finally {
            workerGate.countDown()
            scope.cancel()
        }
    }

    @Test
    fun benchmarkMainThreadCommitOnTenCharUnknownEnglishWordsDropsBelowOneMillisecond() {
        val lexicon = loadBundledEnglishLexicon()
        val unknownWords = listOf(
            "qwertyuiop",
            "zxcvbnmasd",
            "asdfghjklz",
            "kathmanduu",
            "bhattaraii",
            "supercalif",
            "pokharacit",
            "nepalibabu",
        )
        for (word in unknownWords) {
            assertEquals(10, word.length)
            assertFalse("Expected '$word' to be unknown", lexicon.isKnownWord(word))
        }

        // Warmup JIT
        repeat(5) {
            for (word in unknownWords) {
                lexicon.bestAutoCorrection(word)
                KeyboardController.resolveEnglishCommitPayload(
                    buffer = word,
                    correctedWord = null,
                    allowAutoCorrect = true,
                    lexicon = lexicon,
                    precomputedAutoCorrection = null,
                )
            }
        }

        val iterations = 10
        val beforeStart = System.nanoTime()
        repeat(iterations) {
            for (word in unknownWords) {
                lexicon.bestAutoCorrection(word)
            }
        }
        val beforeTotalNs = System.nanoTime() - beforeStart
        val beforeAvgMs = beforeTotalNs.toDouble() / (iterations * unknownWords.size) / 1_000_000.0

        val precomputed = unknownWords.associateWith { lexicon.bestAutoCorrection(it) }
        val afterStart = System.nanoTime()
        repeat(iterations) {
            for (word in unknownWords) {
                KeyboardController.resolveEnglishCommitPayload(
                    buffer = word,
                    correctedWord = null,
                    allowAutoCorrect = true,
                    lexicon = lexicon,
                    precomputedAutoCorrection = precomputed[word],
                )
            }
        }
        val afterTotalNs = System.nanoTime() - afterStart
        val afterAvgMs = afterTotalNs.toDouble() / (iterations * unknownWords.size) / 1_000_000.0

        println(
            "10-char unknown English commit benchmark: " +
                "before(sync bestAutoCorrection)=${"%.3f".format(beforeAvgMs)} ms, " +
                "after(precomputed resolveEnglishCommitPayload)=${"%.5f".format(afterAvgMs)} ms",
        )

        assertTrue(
            "Expected precomputed main-thread commit ($afterAvgMs ms) to be under 1.0 ms",
            afterAvgMs < 1.0,
        )
        assertTrue(
            "Expected precomputed path ($afterAvgMs ms) to be significantly faster than sync trie DFS ($beforeAvgMs ms)",
            afterAvgMs * 10.0 < beforeAvgMs,
        )
    }
}
