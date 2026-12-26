package np.com.nepalikeyboard.engine

import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.lang.reflect.Proxy
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.runBlocking
import np.com.nepalikeyboard.data.LearningRepository
import np.com.nepalikeyboard.data.PersonalWord
import np.com.nepalikeyboard.ime.CompositionController
import np.com.nepalikeyboard.ime.EditorDescriptor
import np.com.nepalikeyboard.ime.EditorKind
import np.com.nepalikeyboard.ime.ImeHost
import np.com.nepalikeyboard.ime.KeyboardController
import np.com.nepalikeyboard.ime.KeyboardMode
import np.com.nepalikeyboard.ime.UndoKind
import np.com.nepalikeyboard.ime.UndoSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnglishLexiconAndAutocorrectTest {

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
    fun bundledEnglishLexiconLoadsAndStaysUnder500KbCompressed() {
        val candidates = listOf(
            File("src/main/assets/${EnglishLexicon.ASSET_PATH}"),
            File("app/src/main/assets/${EnglishLexicon.ASSET_PATH}"),
        )
        val file = candidates.first { it.exists() }
        val rawBytes = file.readBytes()
        val gzipOut = ByteArrayOutputStream()
        GZIPOutputStream(gzipOut).use { it.write(rawBytes) }
        val compressedBytes = gzipOut.size()
        assertTrue(
            "Compressed English lexicon ($compressedBytes bytes) must be under 500 KB",
            compressedBytes < 500 * 1024,
        )

        val lexicon = loadBundledEnglishLexicon()
        assertTrue("Expected rich offline English lexicon, got ${lexicon.size}", lexicon.size >= 4_000)
        assertTrue(lexicon.isKnownWord("the"))
        assertTrue(lexicon.isKnownWord("receive"))
        assertTrue(lexicon.isKnownWord("don't"))
        assertFalse(lexicon.isKnownWord("teh"))
        assertFalse(lexicon.isKnownWord("recieve"))
    }

    @Test
    fun prefixCompletionsAreFrequencyRankedInCompactTrie() {
        val lexicon = loadBundledEnglishLexicon()
        val completions = lexicon.prefixCompletions("th", limit = 6)
        assertTrue(completions.isNotEmpty())
        assertEquals("the", completions.first().word)
        for (i in 1 until completions.size) {
            assertTrue(
                "Expected descending frequency order at index $i",
                completions[i - 1].frequency >= completions[i].frequency,
            )
        }
    }

    @Test
    fun fuzzyCorrectionsHandleTranspositionsSingleAndTwoEditTypos() {
        val lexicon = loadBundledEnglishLexicon()

        // Adjacent transpositions (distance 1)
        assertEquals("the", lexicon.bestAutoCorrection("teh"))
        assertEquals("receive", lexicon.bestAutoCorrection("recieve"))
        assertEquals("friend", lexicon.bestAutoCorrection("freind"))
        assertEquals("because", lexicon.bestAutoCorrection("becuase"))

        // Single substitution / deletion / insertion (distance 1)
        assertEquals("definitely", lexicon.bestAutoCorrection("definately"))
        assertEquals("separate", lexicon.bestAutoCorrection("seperate"))
        assertEquals("tomorrow", lexicon.bestAutoCorrection("tomorow"))

        // 2-edit typo (distance 2)
        val twoEdit = lexicon.fuzzyCorrections("tommorow", maxDistance = 2, limit = 5)
        assertTrue(
            "Expected 'tomorrow' among 2-edit corrections for 'tommorow', got ${twoEdit.map { it.word }}",
            twoEdit.any { it.word == "tomorrow" },
        )

        // Known words must never be altered
        assertNull(lexicon.bestAutoCorrection("the"))
        assertNull(lexicon.bestAutoCorrection("receive"))
        assertNull(lexicon.bestAutoCorrection("hello"))
    }

    @Test
    fun casePreservationHandlesLowerTitleAndUpperCase() {
        val lexicon = loadBundledEnglishLexicon()

        assertEquals("the", lexicon.bestAutoCorrection("teh"))
        assertEquals("The", lexicon.bestAutoCorrection("Teh"))
        assertEquals("THE", lexicon.bestAutoCorrection("TEH"))

        assertEquals("receive", lexicon.bestAutoCorrection("recieve"))
        assertEquals("Receive", lexicon.bestAutoCorrection("Recieve"))
        assertEquals("RECEIVE", lexicon.bestAutoCorrection("RECIEVE"))

        // Single capital letter at sentence start expands to Title Case, not ALL CAPS
        assertEquals("Hello", EnglishLexicon.applyCase("H", "hello"))
        assertEquals("Hello", EnglishLexicon.applyCase("Hel", "hello"))
        assertEquals("HELLO", EnglishLexicon.applyCase("HEL", "hello"))
    }

    @Test
    fun englishCandidatePipelinePlacesLiteralFirstPersonalShortcutsAheadOfDictionaryAndBoostsLearnedWords() = runBlocking {
        val lexicon = loadBundledEnglishLexicon()
        val learning = LearningRepository(context = null)

        // Personal shortcut expansion
        val personal = listOf(
            PersonalWord(word = "user@example.com", roman = "myem", hits = 3),
        )
        val shortcutCandidates = CandidateEngine.buildEnglishCandidates(
            buffer = "myem",
            previousWord = null,
            lexicon = lexicon,
            learning = learning,
            personalWords = personal,
        )
        assertEquals("myem", shortcutCandidates[0].text)
        assertEquals(CandidateKind.LITERAL, shortcutCandidates[0].kind)
        assertEquals("user@example.com", shortcutCandidates[1].text)
        assertEquals(CandidateKind.PERSONAL, shortcutCandidates[1].kind)

        // Typo candidates: literal first, spelling correction right behind it
        val typoCandidates = CandidateEngine.buildEnglishCandidates(
            buffer = "Recieve",
            previousWord = null,
            lexicon = lexicon,
            learning = learning,
            personalWords = emptyList(),
        )
        assertEquals("Recieve", typoCandidates[0].text)
        assertEquals(CandidateKind.LITERAL, typoCandidates[0].kind)
        assertEquals("Receive", typoCandidates[1].text)
        assertEquals(CandidateKind.LEXICAL, typoCandidates[1].kind)

        // LearningRepository unigram + bigram boost promotes frequently accepted English words
        val miniLexicon = EnglishLexicon.build(
            listOf(
                "apple" to 10_000,
                "apricot" to 9_500,
            ),
        )
        val beforeLearning = CandidateEngine.buildEnglishCandidates(
            buffer = "ap",
            previousWord = "fresh",
            lexicon = miniLexicon,
            learning = learning,
            personalWords = emptyList(),
        )
        assertEquals("apple", beforeLearning[1].text)

        repeat(20) {
            learning.recordWord("apricot", "")
            learning.recordBigram("fresh", "apricot")
        }
        learning.flush()

        val afterLearning = CandidateEngine.buildEnglishCandidates(
            buffer = "ap",
            previousWord = "fresh",
            lexicon = miniLexicon,
            learning = learning,
            personalWords = emptyList(),
        )
        assertEquals("apricot", afterLearning[1].text)
    }

    @Test
    fun resolveEnglishCommitPayloadHonorsAutoCorrectKnownWordsAndPersonalWords() {
        val lexicon = loadBundledEnglishLexicon()
        val learning = LearningRepository(context = null)

        val tehCorrection = CandidateEngine.buildEnglishCandidateResult(
            buffer = "Teh",
            previousWord = null,
            lexicon = lexicon,
            learning = learning,
            personalWords = emptyList(),
        ).autoCorrection
        val recieveCorrection = CandidateEngine.buildEnglishCandidateResult(
            buffer = "RECIEVE",
            previousWord = null,
            lexicon = lexicon,
            learning = learning,
            personalWords = emptyList(),
        ).autoCorrection

        // Autocorrect ON fixes unknown typos with preserved case using precomputed worker target
        assertEquals(
            "The",
            KeyboardController.resolveEnglishCommitPayload(
                buffer = "Teh",
                correctedWord = null,
                allowAutoCorrect = true,
                lexicon = lexicon,
                precomputedAutoCorrection = tehCorrection,
            ),
        )
        assertEquals(
            "RECEIVE",
            KeyboardController.resolveEnglishCommitPayload(
                buffer = "RECIEVE",
                correctedWord = null,
                allowAutoCorrect = true,
                lexicon = lexicon,
                precomputedAutoCorrection = recieveCorrection,
            ),
        )

        // When worker has not published a correction yet, commits literal without invoking bestAutoCorrection
        assertEquals(
            "Teh",
            KeyboardController.resolveEnglishCommitPayload(
                buffer = "Teh",
                correctedWord = null,
                allowAutoCorrect = true,
                lexicon = lexicon,
                precomputedAutoCorrection = null,
            ),
        )

        // Autocorrect OFF commits literal even if a precomputed target exists
        assertEquals(
            "Teh",
            KeyboardController.resolveEnglishCommitPayload(
                buffer = "Teh",
                correctedWord = null,
                allowAutoCorrect = false,
                lexicon = lexicon,
                precomputedAutoCorrection = tehCorrection,
            ),
        )

        // Known word or personal word is never altered
        assertEquals(
            "hello",
            KeyboardController.resolveEnglishCommitPayload(
                buffer = "hello",
                correctedWord = null,
                allowAutoCorrect = true,
                lexicon = lexicon,
                precomputedAutoCorrection = "hallo",
            ),
        )
        assertEquals(
            "Nikit",
            KeyboardController.resolveEnglishCommitPayload(
                buffer = "Nikit",
                correctedWord = null,
                allowAutoCorrect = true,
                lexicon = lexicon,
                precomputedAutoCorrection = "Night",
                isPersonalWord = { it.equals("Nikit", ignoreCase = true) },
            ),
        )

        // Explicit chip selection always commits the chosen chip verbatim (e.g. literal chip)
        assertEquals(
            "teh",
            KeyboardController.resolveEnglishCommitPayload(
                buffer = "teh",
                correctedWord = "teh",
                allowAutoCorrect = true,
                lexicon = lexicon,
                precomputedAutoCorrection = "the",
            ),
        )
    }

    @Test
    fun wordPrefixScanReopensEnglishAsciiWordsAndContractions() {
        assertEquals("hello", KeyboardController.extractWordPrefix("say hello", KeyboardMode.ENGLISH))
        assertEquals("don't", KeyboardController.extractWordPrefix("I don't", KeyboardMode.ENGLISH))
        assertEquals("world", KeyboardController.extractWordPrefix("'world", KeyboardMode.ENGLISH))
        assertNull(KeyboardController.extractWordPrefix("hello ", KeyboardMode.ENGLISH))
        assertNull(KeyboardController.extractWordPrefix("नमस्ते", KeyboardMode.ENGLISH))
        assertEquals("word", KeyboardController.extractWordPrefix("foo_word", KeyboardMode.ENGLISH))
        assertNull(KeyboardController.extractWordPrefix("12345", KeyboardMode.ENGLISH))

        // Roman/Native mode continues to scan Devanagari.isWordChar
        assertEquals("नेपाल", KeyboardController.extractWordPrefix("मेरो नेपाल", KeyboardMode.ROMAN))
        assertNull(KeyboardController.extractWordPrefix("मेरो ", KeyboardMode.ROMAN))
    }

    @Test
    fun doubleSpacePunctuationWorksInEnglishAndRespectsEditorGuardrails() {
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
        val numberEditor = EditorDescriptor.from(
            EditorInfo().apply {
                inputType = InputType.TYPE_CLASS_NUMBER
            },
        )

        // Standard English text: letter or digit + space -> ". "
        assertEquals(". ", KeyboardController.doubleSpacePunctuation(KeyboardMode.ENGLISH, textEditor, "o "))
        assertEquals(". ", KeyboardController.doubleSpacePunctuation(KeyboardMode.ENGLISH, textEditor, "Z "))
        assertEquals(". ", KeyboardController.doubleSpacePunctuation(KeyboardMode.ENGLISH, textEditor, "5 "))

        // Never double-period after punctuation or another space
        assertNull(KeyboardController.doubleSpacePunctuation(KeyboardMode.ENGLISH, textEditor, ". "))
        assertNull(KeyboardController.doubleSpacePunctuation(KeyboardMode.ENGLISH, textEditor, "  "))

        // Disabled in sensitive, email, URI, and numeric fields
        assertNull(KeyboardController.doubleSpacePunctuation(KeyboardMode.ENGLISH, passwordEditor, "o "))
        assertNull(KeyboardController.doubleSpacePunctuation(KeyboardMode.ENGLISH, emailEditor, "o "))
        assertNull(KeyboardController.doubleSpacePunctuation(KeyboardMode.ENGLISH, uriEditor, "o "))
        assertNull(KeyboardController.doubleSpacePunctuation(KeyboardMode.ENGLISH, numberEditor, "5 "))

        // Nepali mode still converts Devanagari + space to danda + space
        assertEquals("\u0964 ", KeyboardController.doubleSpacePunctuation(KeyboardMode.ROMAN, textEditor, "छ "))

        // Editor guardrails: composition and autocorrect disabled for password, email, URI, numeric
        assertTrue(KeyboardController.usesCompositionFor(KeyboardMode.ENGLISH, textEditor))
        assertFalse(KeyboardController.usesCompositionFor(KeyboardMode.ENGLISH, passwordEditor))
        assertFalse(KeyboardController.usesCompositionFor(KeyboardMode.ENGLISH, emailEditor))
        assertFalse(KeyboardController.usesCompositionFor(KeyboardMode.ENGLISH, uriEditor))
        assertFalse(KeyboardController.usesCompositionFor(KeyboardMode.ENGLISH, numberEditor))

        assertEquals(EditorKind.EMAIL, emailEditor.kind)
        assertFalse(emailEditor.autoCorrectAllowed)
        assertEquals(EditorKind.URI, uriEditor.kind)
        assertFalse(uriEditor.autoCorrectAllowed)
        assertFalse(passwordEditor.autoCorrectAllowed)
        assertFalse(numberEditor.autoCorrectAllowed)
    }

    @Test
    fun doubleSpacePeriodTriggersSentenceStartForAutoShift() {
        val textBefore = "Hello world. "
        val ic = Proxy.newProxyInstance(
            InputConnection::class.java.classLoader,
            arrayOf(InputConnection::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getTextBeforeCursor" -> textBefore
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    else -> null
                }
            }
        } as InputConnection

        val host = object : ImeHost {
            override val inputConnection: InputConnection get() = ic
            override val editorDescriptor: EditorDescriptor = EditorDescriptor.Text
            override fun performEditorAction() = Unit
            override fun hideInputView() = Unit
            override fun openSettings() = Unit
            override fun applyKeyboardHeightScale(scale: Float) = Unit
            override fun switchToNextInputMethod() = Unit
        }

        val composer = CompositionController(host, uptimeMillis = { 1_000L })
        assertTrue(composer.isAtSentenceStart(ic))
        assertNotNull(composer.readTextBefore(ic, 2))
    }

    @Test
    fun autoCorrectUndoSnapshotCapturesSpaceAndPunctuationAndSkipsSensitiveOrUnchanged() {
        val lexicon = loadBundledEnglishLexicon()

        val learning = LearningRepository(context = null)
        val tehCorrection = CandidateEngine.buildEnglishCandidateResult(
            buffer = "teh",
            previousWord = null,
            lexicon = lexicon,
            learning = learning,
            personalWords = emptyList(),
        ).autoCorrection

        // Space autocorrect captures original typed text and committed word + trailing space.
        val corrected = KeyboardController.resolveEnglishCommitPayload(
            buffer = "teh",
            correctedWord = null,
            allowAutoCorrect = true,
            lexicon = lexicon,
            precomputedAutoCorrection = tehCorrection,
        )
        assertEquals("the", corrected)
        val spaceSnapshot = KeyboardController.buildAutoCorrectUndoSnapshot(
            originalText = "teh",
            committedText = corrected,
            addSpaceAfter = true,
            sensitive = false,
        )
        assertEquals(
            UndoSnapshot(
                kind = UndoKind.AUTOCORRECT,
                originalText = "teh",
                replacementText = "the ",
                replacementLength = 4,
            ),
            spaceSnapshot,
        )

        // Punctuation autocorrect appends trailing separator to replacementText and replacementLength.
        val wordOnlySnapshot = KeyboardController.buildAutoCorrectUndoSnapshot(
            originalText = "recieve",
            committedText = "receive",
            addSpaceAfter = false,
            sensitive = false,
        )
        val punctSnapshot = KeyboardController.appendAutoCorrectUndoSeparator(wordOnlySnapshot, ".")
        assertEquals(
            UndoSnapshot(
                kind = UndoKind.AUTOCORRECT,
                originalText = "recieve",
                replacementText = "receive.",
                replacementLength = 8,
            ),
            punctSnapshot,
        )

        // Nepali Roman bestCommitForm autocorrect tier captures phonetic transliteration and replacement.
        val nepaliSnapshot = KeyboardController.buildAutoCorrectUndoSnapshot(
            originalText = "नेपल",
            committedText = "नेपाल",
            addSpaceAfter = true,
            sensitive = false,
        )
        assertEquals(
            UndoSnapshot(
                kind = UndoKind.AUTOCORRECT,
                originalText = "नेपल",
                replacementText = "नेपाल ",
                replacementLength = "नेपाल ".length,
            ),
            nepaliSnapshot,
        )

        // Sensitive editors never capture an autocorrect undo snapshot.
        assertNull(
            KeyboardController.buildAutoCorrectUndoSnapshot(
                originalText = "teh",
                committedText = "the",
                addSpaceAfter = true,
                sensitive = true,
            ),
        )

        // Unchanged commits (known word or no correction) never capture an undo snapshot.
        assertNull(
            KeyboardController.buildAutoCorrectUndoSnapshot(
                originalText = "hello",
                committedText = "hello",
                addSpaceAfter = true,
                sensitive = false,
            ),
        )
    }

    @Test
    fun shouldRevertAutoCorrectOnBackspaceGuardsRomanSelectionSensitiveAndKind() {
        val autoCorrectUndo = UndoSnapshot(
            kind = UndoKind.AUTOCORRECT,
            originalText = "teh",
            replacementText = "the ",
        )
        val swipeDeleteUndo = UndoSnapshot(
            kind = UndoKind.SWIPE_DELETE,
            originalText = "deleted",
        )

        assertTrue(
            KeyboardController.shouldRevertAutoCorrectOnBackspace(
                activeUndo = autoCorrectUndo,
                hasRomanInput = false,
                hasSelection = false,
                sensitive = false,
            ),
        )
        assertFalse(
            KeyboardController.shouldRevertAutoCorrectOnBackspace(
                activeUndo = autoCorrectUndo,
                hasRomanInput = true,
                hasSelection = false,
                sensitive = false,
            ),
        )
        assertFalse(
            KeyboardController.shouldRevertAutoCorrectOnBackspace(
                activeUndo = autoCorrectUndo,
                hasRomanInput = false,
                hasSelection = true,
                sensitive = false,
            ),
        )
        assertFalse(
            KeyboardController.shouldRevertAutoCorrectOnBackspace(
                activeUndo = autoCorrectUndo,
                hasRomanInput = false,
                hasSelection = false,
                sensitive = true,
            ),
        )
        assertFalse(
            KeyboardController.shouldRevertAutoCorrectOnBackspace(
                activeUndo = swipeDeleteUndo,
                hasRomanInput = false,
                hasSelection = false,
                sensitive = false,
            ),
        )
        assertFalse(
            KeyboardController.shouldRevertAutoCorrectOnBackspace(
                activeUndo = null,
                hasRomanInput = false,
                hasSelection = false,
                sensitive = false,
            ),
        )
    }
}
