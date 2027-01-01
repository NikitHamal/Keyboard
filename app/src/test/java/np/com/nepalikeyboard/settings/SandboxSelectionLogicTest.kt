package np.com.nepalikeyboard.settings

import np.com.nepalikeyboard.data.LearningRepository
import np.com.nepalikeyboard.engine.CandidateEngine
import np.com.nepalikeyboard.engine.CandidateKind
import np.com.nepalikeyboard.engine.EnglishLexicon
import np.com.nepalikeyboard.engine.unicode.Graphemes
import np.com.nepalikeyboard.ime.CursorDirection
import np.com.nepalikeyboard.ime.ImeUiState
import np.com.nepalikeyboard.ime.KeyboardController
import np.com.nepalikeyboard.ime.KeyboardMode
import np.com.nepalikeyboard.ime.UndoKind
import np.com.nepalikeyboard.keyboard.primaryCandidateIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SandboxSelectionLogicTest {

    private class TextEditingHarness(
        initialText: String = "",
        initialCaret: Int = initialText.length,
        initialComposing: String = "",
    ) {
        val buffer = StringBuilder(initialText)
        var caret: Int = initialCaret
        var selectionStart: Int = initialCaret
        var selectionEnd: Int = initialCaret
        val composing = StringBuilder(initialComposing)
        var clipboardText: String = ""
        var flushCount = 0
        var stateChangeCount = 0
        val mutations = mutableListOf<String?>()

        val engine = SandboxTextEditingEngine(
            buffer = buffer,
            getCaret = { caret },
            getSelectionStart = { selectionStart },
            getSelectionEnd = { selectionEnd },
            setSelection = { nextCaret, nextStart, nextEnd ->
                caret = nextCaret
                selectionStart = nextStart
                selectionEnd = nextEnd
            },
            flushComposition = {
                flushCount++
                if (composing.isNotEmpty()) {
                    val pos = caret.coerceIn(0, buffer.length)
                    buffer.insert(pos, composing.toString())
                    val next = pos + composing.length
                    caret = next
                    selectionStart = next
                    selectionEnd = next
                    composing.setLength(0)
                }
            },
            readClipboard = { clipboardText },
            writeClipboard = { clipboardText = it },
            performBackspace = {
                val start = minOf(selectionStart, selectionEnd).coerceIn(0, buffer.length)
                val end = maxOf(selectionStart, selectionEnd).coerceIn(0, buffer.length)
                if (start < end) {
                    buffer.delete(start, end)
                    caret = start
                    selectionStart = start
                    selectionEnd = start
                } else if (caret > 0 && buffer.isNotEmpty()) {
                    val boundary = Graphemes.prevBoundary(buffer, caret)
                    val target = if (boundary >= caret) caret - 1 else boundary
                    if (target >= 0) {
                        buffer.delete(target, caret)
                        caret = target
                        selectionStart = target
                        selectionEnd = target
                    }
                }
            },
            onStateChanged = { stateChangeCount++ },
            onBufferMutated = { inserted -> mutations += inserted },
        )

        val selectedText: String
            get() {
                val start = minOf(selectionStart, selectionEnd).coerceIn(0, buffer.length)
                val end = maxOf(selectionStart, selectionEnd).coerceIn(0, buffer.length)
                return buffer.substring(start, end)
            }
    }

    @Test
    fun sandboxState_tracksCollapsedCaretAndSelectionRanges() {
        val collapsed = SandboxState(text = "नमस्ते नेपाल", caret = 12)
        assertFalse(collapsed.hasSelection)
        assertTrue(collapsed.caretAtEnd)
        assertEquals(12, collapsed.selectionStart)
        assertEquals(12, collapsed.selectionEnd)

        val selected = SandboxState(text = "नमस्ते नेपाल", caret = 12, selectionStart = 7, selectionEnd = 12)
        assertTrue(selected.hasSelection)
        assertFalse(selected.caretAtEnd)
    }

    @Test
    fun resolveSandboxWriteTarget_prefersNonBlankSelectionOverWholeField() {
        val text = "नमस्ते नेपाल"
        val selectedTarget = resolveSandboxWriteTarget(text, selectionStart = 7, selectionEnd = 12)
        assertEquals(
            SandboxWriteTarget(start = 7, end = 12, text = "नेपाल", selection = true),
            selectedTarget,
        )

        // Reversed selection handles (dragged right-to-left) normalize cleanly
        val reversedTarget = resolveSandboxWriteTarget(text, selectionStart = 12, selectionEnd = 7)
        assertEquals(selectedTarget, reversedTarget)

        // Whitespace-only selection falls back to whole field
        val spaceOnly = resolveSandboxWriteTarget(text, selectionStart = 6, selectionEnd = 7)
        assertEquals(
            SandboxWriteTarget(start = 0, end = text.length, text = text, selection = false),
            spaceOnly,
        )

        // Collapsed caret targets whole field
        val wholeField = resolveSandboxWriteTarget(text, selectionStart = 3, selectionEnd = 3)
        assertEquals(
            SandboxWriteTarget(start = 0, end = text.length, text = text, selection = false),
            wholeField,
        )

        // Blank field returns null
        assertNull(resolveSandboxWriteTarget("   ", selectionStart = 0, selectionEnd = 0))
    }

    @Test
    fun applySandboxWriteReplacement_replacesOnlyTargetedRangeAndRejectsStaleBuffer() {
        val text = "नमस्ते नेपाल"
        val target = resolveSandboxWriteTarget(text, selectionStart = 7, selectionEnd = 12)!!
        val applied = applySandboxWriteReplacement(text, target, "नेपाल।")
        assertEquals("नमस्ते नेपाल।" to 13, applied)

        // Stale buffer (text changed underneath) is rejected safely
        assertNull(applySandboxWriteReplacement("नमस्ते भारत", target, "नेपाल।"))
    }

    @Test
    fun textEditing_horizontalAndLineBoundaryNavigationRespectsDevanagariGraphemes() {
        // "नेपाल" = न + े (0..2), प + ा (2..4), ल (4..5)
        val h = TextEditingHarness(initialText = "नेपाल")
        h.engine.onPanelOpened()

        h.engine.move(CursorDirection.LEFT)
        assertEquals(4, h.caret)
        h.engine.move(CursorDirection.LEFT)
        assertEquals(2, h.caret)
        h.engine.move(CursorDirection.LEFT)
        assertEquals(0, h.caret)

        h.engine.move(CursorDirection.RIGHT)
        assertEquals(2, h.caret)
        h.engine.moveToLineBoundary(toStart = false)
        assertEquals(5, h.caret)
        h.engine.moveToLineBoundary(toStart = true)
        assertEquals(0, h.caret)
    }

    @Test
    fun textEditing_multilineVerticalNavigationAndHomeEnd() {
        val h = TextEditingHarness(initialText = "hello\nworld!\nhi", initialCaret = 10)
        // Caret at 10 is on line 2 ("world!"), column 4 ('d' -> index 6+4=10)
        h.engine.onPanelOpened()

        h.engine.moveToLineBoundary(toStart = true)
        assertEquals(6, h.caret)
        h.engine.moveToLineBoundary(toStart = false)
        assertEquals(12, h.caret)

        // Move up from end of "world!" (col 6) -> clamped to end of "hello" (col 5 -> index 5)
        h.engine.move(CursorDirection.UP)
        assertEquals(5, h.caret)

        // Move up on first line -> moves to 0
        h.engine.move(CursorDirection.UP)
        assertEquals(0, h.caret)

        // Move down to line 2 col 0, then right 3 chars -> index 9 ("wor|ld!")
        h.engine.move(CursorDirection.DOWN)
        assertEquals(6, h.caret)
        h.engine.move(CursorDirection.RIGHT)
        h.engine.move(CursorDirection.RIGHT)
        h.engine.move(CursorDirection.RIGHT)
        assertEquals(9, h.caret)

        // Move down to shorter line "hi" (len 2) -> clamped to end (index 15)
        h.engine.move(CursorDirection.DOWN)
        assertEquals(15, h.caret)

        // Move down on last line stays at end
        h.engine.move(CursorDirection.DOWN)
        assertEquals(15, h.caret)
    }

    @Test
    fun textEditing_stickySelectExtendsOnNavigationAndResetsOnPanelClose() {
        val h = TextEditingHarness(initialText = "hello\nworld", initialCaret = 5)
        h.engine.onPanelOpened()
        assertFalse(h.engine.selecting)

        // Toggle Select ON at end of "hello" (anchor = 5)
        h.engine.toggleSelect()
        assertTrue(h.engine.selecting)
        assertEquals(5, h.engine.anchor)

        // Extend left twice -> selects "lo"
        h.engine.move(CursorDirection.LEFT)
        h.engine.move(CursorDirection.LEFT)
        assertEquals(5, h.selectionStart)
        assertEquals(3, h.selectionEnd)
        assertEquals("lo", h.selectedText)

        // Home extends selection to start of line ("hello")
        h.engine.moveToLineBoundary(toStart = true)
        assertEquals("hello", h.selectedText)

        // Down extends across newline
        h.engine.move(CursorDirection.DOWN)
        assertEquals(5, h.selectionStart)
        assertEquals(6, h.selectionEnd)
        assertEquals("\n", h.selectedText)

        // End extends to end of second line ("\nworld")
        h.engine.moveToLineBoundary(toStart = false)
        assertEquals("\nworld", h.selectedText)

        // Closing/switching panel resets sticky select
        assertTrue(h.engine.resetSelectionMode())
        assertFalse(h.engine.selecting)
        assertFalse(h.engine.resetSelectionMode())

        // Non-selecting RIGHT collapses active selection to its end
        h.engine.move(CursorDirection.RIGHT)
        assertEquals(11, h.selectionStart)
        assertEquals(11, h.selectionEnd)
        assertEquals(11, h.caret)
    }

    @Test
    fun textEditing_selectAllCopyCutPasteAndBackspaceResetStickySelect() {
        val h = TextEditingHarness(initialText = "Hello Nepal")
        h.engine.onPanelOpened()

        // Select All selects entire buffer
        h.engine.selectAll()
        assertEquals(0, h.selectionStart)
        assertEquals(11, h.selectionEnd)
        assertEquals("Hello Nepal", h.selectedText)

        // Copy writes plain text to clipboard and resets sticky select
        h.engine.toggleSelect()
        assertTrue(h.engine.selecting)
        h.engine.copy()
        assertFalse(h.engine.selecting)
        assertEquals("Hello Nepal", h.clipboardText)
        assertEquals("Hello Nepal", h.buffer.toString())

        // Collapse to start, select "Hello", and Cut
        h.engine.move(CursorDirection.LEFT)
        assertEquals(0, h.caret)
        h.engine.toggleSelect()
        repeat(5) { h.engine.move(CursorDirection.RIGHT) }
        assertEquals("Hello", h.selectedText)
        h.engine.cut()
        assertFalse(h.engine.selecting)
        assertEquals("Hello", h.clipboardText)
        assertEquals(" Nepal", h.buffer.toString())
        assertEquals(0, h.caret)

        // Paste inserts clipboard at caret and resets sticky select
        h.engine.toggleSelect()
        assertTrue(h.engine.selecting)
        h.engine.paste()
        assertFalse(h.engine.selecting)
        assertEquals("Hello Nepal", h.buffer.toString())
        assertEquals(5, h.caret)

        // Backspace deletes grapheme before caret and resets sticky select
        h.engine.toggleSelect()
        assertTrue(h.engine.selecting)
        h.engine.backspace()
        assertFalse(h.engine.selecting)
        assertEquals("Hell Nepal", h.buffer.toString())
        assertEquals(4, h.caret)

        // Backspace deletes active selection
        h.engine.selectAll()
        h.engine.backspace()
        assertEquals("", h.buffer.toString())
        assertEquals(0, h.caret)
    }

    @Test
    fun textEditing_flushesActiveCompositionBeforeEditingActions() {
        val h = TextEditingHarness(initialText = "Hi ", initialCaret = 3, initialComposing = "there")
        h.engine.toggleSelect()
        assertEquals("Hi there", h.buffer.toString())
        assertEquals("", h.composing.toString())
        assertEquals(8, h.caret)
        assertEquals(1, h.flushCount)
    }

    @Test
    fun englishTyping_composingKeysAndAutocorrectMatchLiveIme() {
        assertTrue(isSandboxComposingKey(KeyboardMode.ENGLISH, "a", hasComposition = false))
        assertTrue(isSandboxComposingKey(KeyboardMode.ENGLISH, "'", hasComposition = true))
        assertFalse(isSandboxComposingKey(KeyboardMode.ENGLISH, "'", hasComposition = false))
        assertFalse(isSandboxComposingKey(KeyboardMode.ROMAN, "'", hasComposition = true))
        assertTrue(isSandboxComposingKey(KeyboardMode.ROMAN, "k", hasComposition = false))

        val miniLexicon = EnglishLexicon.build(
            listOf(
                "the" to 90_000,
                "hello" to 50_000,
                "keyboard" to 30_000,
            ),
        )

        val tehCorrection = miniLexicon.bestAutoCorrection("teh")

        // Autocorrect enabled fixes typo using precomputed worker target
        assertEquals(
            "the",
            KeyboardController.resolveEnglishCommitPayload(
                buffer = "teh",
                correctedWord = null,
                allowAutoCorrect = true,
                lexicon = miniLexicon,
                precomputedAutoCorrection = tehCorrection,
            ),
        )

        // Autocorrect disabled keeps raw buffer
        assertEquals(
            "teh",
            KeyboardController.resolveEnglishCommitPayload(
                buffer = "teh",
                correctedWord = null,
                allowAutoCorrect = false,
                lexicon = miniLexicon,
                precomputedAutoCorrection = tehCorrection,
            ),
        )

        // Known word and personal word are never overwritten
        assertEquals(
            "hello",
            KeyboardController.resolveEnglishCommitPayload(
                buffer = "hello",
                correctedWord = null,
                allowAutoCorrect = true,
                lexicon = miniLexicon,
                precomputedAutoCorrection = "hallo",
            ),
        )
        assertEquals(
            "teh",
            KeyboardController.resolveEnglishCommitPayload(
                buffer = "teh",
                correctedWord = null,
                allowAutoCorrect = true,
                lexicon = miniLexicon,
                precomputedAutoCorrection = tehCorrection,
                isPersonalWord = { it.equals("teh", ignoreCase = true) },
            ),
        )

        // Explicit candidate selection wins
        assertEquals(
            "keyboard",
            KeyboardController.resolveEnglishCommitPayload(
                buffer = "keyb",
                correctedWord = "keyboard",
                allowAutoCorrect = false,
                lexicon = miniLexicon,
                precomputedAutoCorrection = tehCorrection,
            ),
        )
    }

    @Test
    fun englishTyping_doubleSpacePunctuationRespectsModeAndSelection() {
        assertEquals(
            ". ",
            resolveSandboxDoubleSpace(
                buffer = "hello ",
                caret = 6,
                selectionStart = 6,
                selectionEnd = 6,
                mode = KeyboardMode.ENGLISH,
            ),
        )
        assertEquals(
            ". ",
            resolveSandboxDoubleSpace(
                buffer = "2026 ",
                caret = 5,
                selectionStart = 5,
                selectionEnd = 5,
                mode = KeyboardMode.ENGLISH,
            ),
        )
        assertEquals(
            "\u0964 ",
            resolveSandboxDoubleSpace(
                buffer = "नमस्ते ",
                caret = 7,
                selectionStart = 7,
                selectionEnd = 7,
                mode = KeyboardMode.ROMAN,
            ),
        )
        // Active selection suppresses double-space punctuation
        assertNull(
            resolveSandboxDoubleSpace(
                buffer = "hello ",
                caret = 6,
                selectionStart = 2,
                selectionEnd = 6,
                mode = KeyboardMode.ENGLISH,
            ),
        )
        // Double space after punctuation does not insert another period
        assertNull(
            resolveSandboxDoubleSpace(
                buffer = "hello. ",
                caret = 7,
                selectionStart = 7,
                selectionEnd = 7,
                mode = KeyboardMode.ENGLISH,
            ),
        )
    }

    @Test
    fun sandboxEnglishAutocorrect_emitsSlot1PillAndRevertsSpaceAndPunctuationViaUndoAndBackspace() {
        val miniLexicon = EnglishLexicon.build(
            listOf(
                "the" to 90_000,
                "receive" to 60_000,
                "hello" to 50_000,
            ),
        )
        val learning = LearningRepository(context = null)

        // 1. Sandbox passes autoCorrectEnabled = snapshot.autoCorrect && suppressedBuffer != currentRoman
        assertTrue(resolveSandboxEnglishAutoCorrectEnabled(autoCorrect = true, suppressedBuffer = null, currentRoman = "teh"))
        assertFalse(resolveSandboxEnglishAutoCorrectEnabled(autoCorrect = true, suppressedBuffer = "teh", currentRoman = "teh"))
        assertFalse(resolveSandboxEnglishAutoCorrectEnabled(autoCorrect = false, suppressedBuffer = null, currentRoman = "teh"))

        val candidateResult = CandidateEngine.buildEnglishCandidateResult(
            buffer = "teh",
            previousWord = null,
            lexicon = miniLexicon,
            learning = learning,
            personalWords = emptyList(),
            autoCorrectEnabled = resolveSandboxEnglishAutoCorrectEnabled(
                autoCorrect = true,
                suppressedBuffer = null,
                currentRoman = "teh",
            ),
        )
        assertTrue(candidateResult.candidates.size >= 2)
        assertEquals("teh", candidateResult.candidates[0].text)
        assertEquals(CandidateKind.LITERAL, candidateResult.candidates[0].kind)
        assertEquals("the", candidateResult.candidates[1].text)
        assertTrue(candidateResult.candidates[1].autoCorrect)
        assertEquals(1, primaryCandidateIndex(candidateResult.candidates))

        // 2. Space rewrite populates ImeUiState.undo and reverts on onUndoRequested (preserving trailing space)
        val spaceUndo = KeyboardController.buildEnglishAutocorrectUndo(
            originalBuffer = "teh",
            committedPayload = "the",
            correctedWord = null,
            transliterate = true,
            sensitive = false,
            addSpaceAfter = true,
        )
        assertNotNull(spaceUndo)
        val uiStateAfterSpace = ImeUiState(ready = true, mode = KeyboardMode.ENGLISH, undo = spaceUndo)
        assertEquals(UndoKind.AUTOCORRECT, uiStateAfterSpace.undo?.kind)

        val undoBuffer = StringBuilder("I saw the ")
        val undoCaret = applySandboxAutocorrectUndo(
            buffer = undoBuffer,
            caret = undoBuffer.length,
            snapshot = spaceUndo!!,
            preserveTrailingSpace = true,
        )
        assertEquals("I saw teh ", undoBuffer.toString())
        assertEquals(undoBuffer.length, undoCaret)

        // 3. Immediate Backspace after Space rewrite reverts to original word without trailing space
        val backspaceBuffer = StringBuilder("I saw the ")
        assertTrue(
            KeyboardController.shouldRevertAutoCorrectOnBackspace(
                activeUndo = spaceUndo,
                hasRomanInput = false,
                hasSelection = false,
                sensitive = false,
            ),
        )
        val backspaceCaret = applySandboxAutocorrectUndo(
            buffer = backspaceBuffer,
            caret = backspaceBuffer.length,
            snapshot = spaceUndo,
            preserveTrailingSpace = false,
        )
        assertEquals("I saw teh", backspaceBuffer.toString())
        assertEquals(backspaceBuffer.length, backspaceCaret)

        // 4. Punctuation rewrite appends trailing punctuation to UndoSnapshot and reverts on both Undo and Backspace
        val punctBase = KeyboardController.buildEnglishAutocorrectUndo(
            originalBuffer = "recieve",
            committedPayload = "receive",
            correctedWord = null,
            transliterate = true,
            sensitive = false,
            addSpaceAfter = false,
        )
        val punctUndo = KeyboardController.appendTrailingToAutocorrectUndo(punctBase, ".")
        assertNotNull(punctUndo)
        val uiStateAfterPunct = ImeUiState(ready = true, mode = KeyboardMode.ENGLISH, undo = punctUndo)
        assertEquals("recieve.", uiStateAfterPunct.undo?.originalText)
        assertEquals("receive.", uiStateAfterPunct.undo?.replacementText)

        val punctUndoBuffer = StringBuilder("Did you receive.")
        val punctUndoCaret = applySandboxAutocorrectUndo(
            buffer = punctUndoBuffer,
            caret = punctUndoBuffer.length,
            snapshot = punctUndo!!,
            preserveTrailingSpace = true,
        )
        assertEquals("Did you recieve.", punctUndoBuffer.toString())
        assertEquals(punctUndoBuffer.length, punctUndoCaret)

        val punctBackspaceBuffer = StringBuilder("Did you receive.")
        val punctBackspaceCaret = applySandboxAutocorrectUndo(
            buffer = punctBackspaceBuffer,
            caret = punctBackspaceBuffer.length,
            snapshot = punctUndo,
            preserveTrailingSpace = false,
        )
        assertEquals("Did you recieve.", punctBackspaceBuffer.toString())
        assertEquals(punctBackspaceBuffer.length, punctBackspaceCaret)

        // 5. Mismatched buffer text aborts safely without mutating the sandbox buffer
        val mismatchBuffer = StringBuilder("Did you accept.")
        assertNull(
            applySandboxAutocorrectUndo(
                buffer = mismatchBuffer,
                caret = mismatchBuffer.length,
                snapshot = punctUndo,
                preserveTrailingSpace = true,
            ),
        )
        assertEquals("Did you accept.", mismatchBuffer.toString())
    }
}
