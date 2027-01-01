package np.com.nepalikeyboard.ime

import android.os.Bundle
import android.os.Handler
import android.view.KeyEvent
import android.view.inputmethod.CompletionInfo
import android.view.inputmethod.CorrectionInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import np.com.nepalikeyboard.data.LearningRepository
import np.com.nepalikeyboard.data.PersonalWord
import np.com.nepalikeyboard.engine.Candidate
import np.com.nepalikeyboard.engine.CandidateEngine
import np.com.nepalikeyboard.engine.CandidateKind
import np.com.nepalikeyboard.engine.EnglishLexicon
import np.com.nepalikeyboard.keyboard.primaryCandidateIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnglishAutocorrectPillAndUndoTest {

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
    fun buildEnglishCandidates_marksActiveAutocorrectAtSlot1MatchingCommitPayload() {
        val lexicon = loadBundledEnglishLexicon()
        val learning = LearningRepository(context = null)

        val result = CandidateEngine.buildEnglishCandidateResult(
            buffer = "teh",
            previousWord = null,
            lexicon = lexicon,
            learning = learning,
            personalWords = emptyList(),
            autoCorrectEnabled = true,
        )
        val candidates = result.candidates

        assertTrue(candidates.size >= 2)
        assertEquals("teh", candidates[0].text)
        assertEquals(CandidateKind.LITERAL, candidates[0].kind)
        assertFalse(candidates[0].autoCorrect)

        val expectedCommit = KeyboardController.resolveEnglishCommitPayload(
            buffer = "teh",
            correctedWord = null,
            allowAutoCorrect = true,
            lexicon = lexicon,
            precomputedAutoCorrection = result.autoCorrection,
        )
        assertEquals(expectedCommit, candidates[1].text)
        assertEquals("the", candidates[1].text)
        assertEquals(CandidateKind.LEXICAL, candidates[1].kind)
        assertTrue(candidates[1].autoCorrect)
        assertEquals(1, primaryCandidateIndex(candidates))

        // Preserves capitalization on promoted autocorrect candidate.
        val titleCase = CandidateEngine.buildEnglishCandidates(
            buffer = "Teh",
            previousWord = null,
            lexicon = lexicon,
            learning = learning,
            personalWords = emptyList(),
            autoCorrectEnabled = true,
        )
        assertEquals("The", titleCase[1].text)
        assertTrue(titleCase[1].autoCorrect)
        assertEquals(1, primaryCandidateIndex(titleCase))
    }

    @Test
    fun buildEnglishCandidates_keepsSlot0PrimaryForKnownPersonalShortOrDisabledAutocorrect() {
        val lexicon = loadBundledEnglishLexicon()
        val learning = LearningRepository(context = null)

        // Autocorrect disabled keeps literal primary at slot 0.
        val disabled = CandidateEngine.buildEnglishCandidates(
            buffer = "teh",
            previousWord = null,
            lexicon = lexicon,
            learning = learning,
            personalWords = emptyList(),
            autoCorrectEnabled = false,
        )
        assertFalse(disabled.any { it.autoCorrect })
        assertEquals(0, primaryCandidateIndex(disabled))

        // Known word keeps literal primary at slot 0.
        val known = CandidateEngine.buildEnglishCandidates(
            buffer = "hello",
            previousWord = null,
            lexicon = lexicon,
            learning = learning,
            personalWords = emptyList(),
            autoCorrectEnabled = true,
        )
        assertFalse(known.any { it.autoCorrect })
        assertEquals(0, primaryCandidateIndex(known))

        // Personal dictionary word is never promoted for autocorrect.
        val personal = CandidateEngine.buildEnglishCandidates(
            buffer = "Nikit",
            previousWord = null,
            lexicon = lexicon,
            learning = learning,
            personalWords = listOf(PersonalWord(word = "Nikit", roman = "", hits = 2)),
            autoCorrectEnabled = true,
        )
        assertFalse(personal.any { it.autoCorrect })
        assertEquals(0, primaryCandidateIndex(personal))

        // Single-character buffer is ineligible for autocorrect.
        val singleChar = CandidateEngine.buildEnglishCandidates(
            buffer = "t",
            previousWord = null,
            lexicon = lexicon,
            learning = learning,
            personalWords = emptyList(),
            autoCorrectEnabled = true,
        )
        assertFalse(singleChar.any { it.autoCorrect })
        assertEquals(0, primaryCandidateIndex(singleChar))
    }

    @Test
    fun primaryCandidateIndex_preservesTransliterationAndUtilityBehavior() {
        val romanTranslit = listOf(
            Candidate(text = "namaste", kind = CandidateKind.LITERAL),
            Candidate(text = "नमस्ते", kind = CandidateKind.TRANSLITERATION),
            Candidate(text = "नमस्कार", kind = CandidateKind.LEXICAL),
        )
        assertEquals(1, primaryCandidateIndex(romanTranslit))

        val utilityOnly = listOf(
            Candidate(text = "२०८३-०१-०१", kind = CandidateKind.UTILITY),
        )
        assertEquals(-1, primaryCandidateIndex(utilityOnly))
        assertEquals(-1, primaryCandidateIndex(emptyList()))

        // Utility merge keeps active English autocorrect candidate at index 1.
        val englishBase = listOf(
            Candidate(text = "teh", kind = CandidateKind.LITERAL),
            Candidate(text = "the", kind = CandidateKind.LEXICAL, autoCorrect = true),
            Candidate(text = "ten", kind = CandidateKind.LEXICAL),
        )
        val merged = CandidateEngine.mergeUtilityCandidates(englishBase, utilityOnly)
        assertEquals("teh", merged[0].text)
        assertEquals("the", merged[1].text)
        assertTrue(merged[1].autoCorrect)
        assertEquals(CandidateKind.UTILITY, merged[2].kind)
        assertEquals(1, primaryCandidateIndex(merged))
    }

    @Test
    fun mergeEmojiCandidates_protectsSlot1ActiveAutocorrectPill() {
        val englishBase = listOf(
            Candidate(text = "hapy", kind = CandidateKind.LITERAL, score = Int.MAX_VALUE),
            Candidate(text = "happy", kind = CandidateKind.LEXICAL, score = Int.MAX_VALUE - 1, autoCorrect = true),
            Candidate(text = "happiness", kind = CandidateKind.LEXICAL, score = 8_000),
        )
        val emojis = CandidateEngine.buildEmojiCandidates(listOf("happy"))
        assertTrue("Expected emoji suggestions for 'happy'", emojis.isNotEmpty())

        val merged = CandidateEngine.mergeEmojiCandidates(englishBase, emojis)
        assertEquals("hapy", merged[0].text)
        assertEquals(CandidateKind.LITERAL, merged[0].kind)
        assertEquals("happy", merged[1].text)
        assertTrue("Slot 1 active autocorrect pill must not be displaced by emojis", merged[1].autoCorrect)
        assertEquals(1, primaryCandidateIndex(merged))
        assertEquals(CandidateKind.EMOJI, merged[2].kind)

        // When slot 1 is NOT autoCorrect (known English word), emojis still insert at index 1.
        val knownBase = listOf(
            Candidate(text = "happy", kind = CandidateKind.LITERAL, score = Int.MAX_VALUE),
            Candidate(text = "happiness", kind = CandidateKind.LEXICAL, score = 8_000, autoCorrect = false),
        )
        val mergedKnown = CandidateEngine.mergeEmojiCandidates(knownBase, emojis)
        assertEquals("happy", mergedKnown[0].text)
        assertEquals(CandidateKind.EMOJI, mergedKnown[1].kind)
    }

    @Test
    fun autocorrectUndoSnapshot_createsAndRevertsSpaceAndPunctuationCommits() {
        val spaceSnapshot = KeyboardController.buildEnglishAutocorrectUndo(
            originalBuffer = "teh",
            committedPayload = "the",
            correctedWord = null,
            transliterate = true,
            sensitive = false,
            addSpaceAfter = true,
        )
        assertNotNull(spaceSnapshot)
        assertEquals(UndoKind.AUTOCORRECT, spaceSnapshot!!.kind)
        assertEquals("teh", spaceSnapshot.originalText)
        assertEquals("the", spaceSnapshot.replacementText)
        assertTrue(spaceSnapshot.trailingSpace)

        val ic = FakeInputConnection(initialText = "I will send ", caret = "I will send ".length)
        val composer = CompositionController(FakeImeHost(ic))
        composer.typeRoman(ic, "teh")
        composer.commitComposition(ic, "the", addSpaceAfter = true)
        assertEquals("I will send the ", ic.text)

        assertTrue(KeyboardController.applyAutocorrectUndo(composer, ic, spaceSnapshot))
        assertEquals("I will send teh ", ic.text)

        // Punctuation commit preserves trailing punctuation on undo.
        val punctBase = KeyboardController.buildEnglishAutocorrectUndo(
            originalBuffer = "recieve",
            committedPayload = "receive",
            correctedWord = null,
            transliterate = true,
            sensitive = false,
            addSpaceAfter = false,
        )
        val punctSnapshot = KeyboardController.appendTrailingToAutocorrectUndo(punctBase, ".")
        assertNotNull(punctSnapshot)
        assertEquals("recieve.", punctSnapshot!!.originalText)
        assertEquals("receive.", punctSnapshot.replacementText)
        assertFalse(punctSnapshot.trailingSpace)

        val punctIc = FakeInputConnection(initialText = "Did you ", caret = "Did you ".length)
        val punctComposer = CompositionController(FakeImeHost(punctIc))
        punctComposer.typeRoman(punctIc, "recieve")
        punctComposer.commitComposition(punctIc, "receive", addSpaceAfter = false)
        punctComposer.commitText(punctIc, ".", addSpaceAfter = false)
        assertEquals("Did you receive.", punctIc.text)

        assertTrue(KeyboardController.applyAutocorrectUndo(punctComposer, punctIc, punctSnapshot))
        assertEquals("Did you recieve.", punctIc.text)
    }

    @Test
    fun autocorrectUndoSnapshot_suppressedForManualTapSensitiveOrUnchangedAndAbortsOnMismatch() {
        // Manual chip selection produces no undo snapshot.
        assertNull(
            KeyboardController.buildEnglishAutocorrectUndo(
                originalBuffer = "teh",
                committedPayload = "the",
                correctedWord = "the",
                transliterate = true,
                sensitive = false,
                addSpaceAfter = true,
            ),
        )
        // Sensitive field never stores an undo snapshot.
        assertNull(
            KeyboardController.buildEnglishAutocorrectUndo(
                originalBuffer = "teh",
                committedPayload = "the",
                correctedWord = null,
                transliterate = true,
                sensitive = true,
                addSpaceAfter = true,
            ),
        )
        // Non-autocorrected commit produces no undo snapshot.
        assertNull(
            KeyboardController.buildEnglishAutocorrectUndo(
                originalBuffer = "hello",
                committedPayload = "hello",
                correctedWord = null,
                transliterate = true,
                sensitive = false,
                addSpaceAfter = true,
            ),
        )
        // Aborts safely when editor text before caret no longer matches replacement.
        val snapshot = UndoSnapshot(
            kind = UndoKind.AUTOCORRECT,
            originalText = "teh",
            replacementText = "the",
            trailingSpace = true,
        )
        val ic = FakeInputConnection(initialText = "I will send cat ", caret = "I will send cat ".length)
        val composer = CompositionController(FakeImeHost(ic))
        assertFalse(KeyboardController.applyAutocorrectUndo(composer, ic, snapshot))
        assertEquals("I will send cat ", ic.text)
    }

    @Test
    fun englishBackspaceAfterSpace_popsRecentCommitAndReopensOriginalBuffer() {
        val ic = FakeInputConnection(initialText = "I will send ", caret = "I will send ".length)
        val composer = CompositionController(FakeImeHost(ic))

        composer.typeRoman(ic, "teh")
        composer.commitComposition(ic, "the", addSpaceAfter = true)
        assertEquals("I will send the ", ic.text)

        // Backspace deletes trailing space.
        assertEquals(" ", composer.deleteClusterAndReturn(ic))
        assertEquals("I will send the", ic.text)

        // English recent-commit reopen restores original typed buffer ("teh") in composing region.
        val reopened = KeyboardController.reopenRecentCommitAfterSpace(KeyboardMode.ENGLISH, composer, ic)
        assertNotNull(reopened)
        assertEquals("teh", reopened!!.first)
        assertEquals("teh", reopened.second)
        assertEquals("the", reopened.third)
        assertTrue(composer.hasRomanInput)
        assertEquals("teh", composer.romanText())
        assertEquals("teh", ic.composingText)
        assertEquals("I will send teh", ic.text)

        // Entry was popped so it cannot be popped twice.
        assertNull(composer.popRecentCommitIfMatches("the"))
    }

    @Test
    fun englishBackspaceAfterSpace_handlesContractionsAndPreservesRomanModeReopen() {
        // English contraction ("dont" -> "don't")
        val icEn = FakeInputConnection(initialText = "I ", caret = 2)
        val composerEn = CompositionController(FakeImeHost(icEn))
        composerEn.typeRoman(icEn, "dont")
        composerEn.commitComposition(icEn, "don't", addSpaceAfter = true)
        assertEquals("I don't ", icEn.text)
        assertEquals(" ", composerEn.deleteClusterAndReturn(icEn))

        val reopenedEn = KeyboardController.reopenRecentCommitAfterSpace(KeyboardMode.ENGLISH, composerEn, icEn)
        assertNotNull(reopenedEn)
        assertEquals("dont", reopenedEn!!.first)
        assertEquals("dont", icEn.composingText)
        assertEquals("I dont", icEn.text)

        // Roman mode still reopens Devanagari composing text with original roman buffer.
        val icRo = FakeInputConnection(initialText = "", caret = 0)
        val composerRo = CompositionController(FakeImeHost(icRo))
        composerRo.typeRoman(icRo, "nepal")
        composerRo.commitComposition(icRo, "नेपाल", addSpaceAfter = true)
        assertEquals("नेपाल ", icRo.text)
        assertEquals(" ", composerRo.deleteClusterAndReturn(icRo))

        val reopenedRo = KeyboardController.reopenRecentCommitAfterSpace(KeyboardMode.ROMAN, composerRo, icRo)
        assertNotNull(reopenedRo)
        assertEquals("nepal", reopenedRo!!.first)
        assertEquals("नेपाल", reopenedRo.second)
        assertEquals("नेपाल", icRo.composingText)
        assertEquals("नेपाल", icRo.text)
    }

    private class FakeImeHost(
        override val inputConnection: InputConnection,
    ) : ImeHost {
        override val editorDescriptor: EditorDescriptor = EditorDescriptor.Text
        override fun performEditorAction() = Unit
        override fun hideInputView() = Unit
        override fun openSettings() = Unit
        override fun applyKeyboardHeightScale(scale: Float) = Unit
        override fun switchToNextInputMethod() = Unit
    }

    private class FakeInputConnection(
        initialText: String,
        caret: Int = initialText.length,
    ) : InputConnection {
        private val buffer = StringBuilder(initialText)
        var selectionStart: Int = caret
        var selectionEnd: Int = caret
        private var composingStart: Int = -1
        private var composingEnd: Int = -1

        val text: String get() = buffer.toString()
        val composingText: String
            get() = if (composingStart in 0..composingEnd && composingEnd <= buffer.length) {
                buffer.substring(composingStart, composingEnd)
            } else {
                ""
            }

        private fun replaceRange(start: Int, end: Int, replacement: CharSequence) {
            val s = start.coerceIn(0, buffer.length)
            val e = end.coerceIn(s, buffer.length)
            buffer.replace(s, e, replacement.toString())
            val nextCaret = s + replacement.length
            selectionStart = nextCaret
            selectionEnd = nextCaret
        }

        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence {
            val start = (minOf(selectionStart, selectionEnd) - n).coerceAtLeast(0)
            val end = minOf(selectionStart, selectionEnd).coerceIn(0, buffer.length)
            return buffer.substring(start, end)
        }

        override fun getTextAfterCursor(n: Int, flags: Int): CharSequence {
            val start = maxOf(selectionStart, selectionEnd).coerceIn(0, buffer.length)
            val end = (start + n).coerceAtMost(buffer.length)
            return buffer.substring(start, end)
        }

        override fun getSelectedText(flags: Int): CharSequence? = null

        override fun getCursorCapsMode(reqModes: Int): Int = 0

        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText =
            ExtractedText().apply {
                text = buffer.toString()
                startOffset = 0
                selectionStart = this@FakeInputConnection.selectionStart
                selectionEnd = this@FakeInputConnection.selectionEnd
            }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            val caret = minOf(selectionStart, selectionEnd).coerceIn(0, buffer.length)
            val delStart = (caret - beforeLength).coerceAtLeast(0)
            val delEnd = (caret + afterLength).coerceAtMost(buffer.length)
            buffer.delete(delStart, delEnd)
            selectionStart = delStart
            selectionEnd = delStart
            composingStart = -1
            composingEnd = -1
            return true
        }

        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean = false

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            val replacement = text?.toString().orEmpty()
            val start = if (composingStart >= 0) composingStart else minOf(selectionStart, selectionEnd)
            val end = if (composingEnd >= 0) composingEnd else maxOf(selectionStart, selectionEnd)
            replaceRange(start, end, replacement)
            if (replacement.isEmpty()) {
                composingStart = -1
                composingEnd = -1
            } else {
                composingStart = start
                composingEnd = start + replacement.length
            }
            return true
        }

        override fun setComposingRegion(start: Int, end: Int): Boolean {
            composingStart = start
            composingEnd = end
            return true
        }

        override fun finishComposingText(): Boolean {
            composingStart = -1
            composingEnd = -1
            return true
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            val replacement = text?.toString().orEmpty()
            val start = if (composingStart >= 0) composingStart else minOf(selectionStart, selectionEnd)
            val end = if (composingEnd >= 0) composingEnd else maxOf(selectionStart, selectionEnd)
            replaceRange(start, end, replacement)
            composingStart = -1
            composingEnd = -1
            return true
        }

        override fun commitCompletion(text: CompletionInfo?): Boolean = false
        override fun commitCorrection(correctionInfo: CorrectionInfo?): Boolean = false
        override fun setSelection(start: Int, end: Int): Boolean {
            selectionStart = start.coerceIn(0, buffer.length)
            selectionEnd = end.coerceIn(0, buffer.length)
            return true
        }

        override fun performEditorAction(editorAction: Int): Boolean = false
        override fun performContextMenuAction(id: Int): Boolean = false
        override fun beginBatchEdit(): Boolean = true
        override fun endBatchEdit(): Boolean = true
        override fun sendKeyEvent(event: KeyEvent?): Boolean = true
        override fun clearMetaKeyStates(states: Int): Boolean = false
        override fun reportFullscreenMode(enabled: Boolean): Boolean = false
        override fun performPrivateCommand(action: String?, data: Bundle?): Boolean = false
        override fun requestCursorUpdates(cursorUpdateMode: Int): Boolean = false
        override fun getHandler(): Handler? = null
        override fun closeConnection() = Unit
        override fun commitContent(inputContentInfo: InputContentInfo, flags: Int, opts: Bundle?): Boolean = false
    }
}
