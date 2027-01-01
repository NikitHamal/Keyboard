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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompositionControllerTest {

    @Test
    fun selectAll_selectsFullDocumentBoundsInSingleCall() {
        val ic = FakeInputConnection(initialText = "नमस्ते नेपाल", caret = 4)
        val controller = CompositionController(FakeImeHost(ic))

        val result = controller.selectAll(ic)

        assertTrue(result)
        assertEquals(listOf(0 to "नमस्ते नेपाल".length), ic.selectionCalls)
        assertEquals(0, ic.selectionStart)
        assertEquals("नमस्ते नेपाल".length, ic.selectionEnd)
    }

    @Test
    fun selectAll_respectsNonZeroExtractedStartOffset() {
        val ic = FakeInputConnection(initialText = "hello world", caret = 5, baseStartOffset = 20)
        val controller = CompositionController(FakeImeHost(ic))

        val result = controller.selectAll(ic)

        assertTrue(result)
        assertEquals(listOf(20 to 31), ic.selectionCalls)
    }

    @Test
    fun deleteWords_returnsExactDeletedLatinAndDevanagariText() {
        val ic = FakeInputConnection(initialText = "राम श्याम नेपाल", caret = "राम श्याम नेपाल".length)
        val controller = CompositionController(FakeImeHost(ic))

        val first = controller.deleteWords(ic, 1)
        assertEquals(1, first.count)
        assertEquals("नेपाल", first.deletedText)
        assertEquals("राम श्याम ", ic.text)

        val second = controller.deleteWords(ic, 1)
        assertEquals(1, second.count)
        assertEquals("श्याम ", second.deletedText)
        assertEquals("राम ", ic.text)

        // Prepending consecutive swipe-deletes within one gesture restores the full gesture.
        val combined = second.deletedText + first.deletedText
        assertEquals("श्याम नेपाल", combined)

        controller.commitText(ic, combined)
        assertEquals("राम श्याम नेपाल", ic.text)
    }

    @Test
    fun deleteWords_restoresLatinWordsExactly() {
        val ic = FakeInputConnection(initialText = "one two three", caret = "one two three".length)
        val controller = CompositionController(FakeImeHost(ic))

        val first = controller.deleteWords(ic, 1)
        val second = controller.deleteWords(ic, 1)
        assertEquals("one ", ic.text)

        val snapshot = UndoSnapshot(
            kind = UndoKind.SWIPE_DELETE,
            originalText = second.deletedText + first.deletedText,
        )
        assertEquals("two three", snapshot.originalText)

        controller.commitText(ic, snapshot.originalText)
        assertEquals("one two three", ic.text)
    }

    @Test
    fun writeToolReplaceAndUndo_restoresWholeFieldInSingleBatchEdit() {
        val original = "म घर गयो।"
        val rewritten = "म घर गएँ।"
        val ic = FakeInputConnection(initialText = original, caret = original.length)
        var now = 1_000L
        val controller = CompositionController(FakeImeHost(ic), uptimeMillis = { now })

        val target = controller.readToolTarget(ic)
        assertNotNull(target)
        assertEquals(original, target!!.text)
        assertFalse(target.selection)

        assertTrue(controller.replaceToolTarget(ic, target, rewritten))
        assertEquals(rewritten, ic.text)
        // Immediate selection update from our own replaceToolTarget is not external.
        assertFalse(controller.isExternalSelectionUpdate())

        val snapshot = UndoSnapshot(
            kind = UndoKind.WRITE_REPLACE,
            originalText = target.text,
            startOffset = target.start,
            replacementText = rewritten,
            replacementLength = rewritten.length,
            selection = target.selection,
        )

        ic.batchBeginCount = 0
        ic.batchEndCount = 0
        val undone = controller.undoWriteReplacement(
            ic = ic,
            startOffset = snapshot.startOffset,
            replacementLength = snapshot.replacementLength,
            expectedReplacement = snapshot.replacementText,
            originalText = snapshot.originalText,
        )

        assertTrue(undone)
        assertEquals(original, ic.text)
        assertEquals(1, ic.batchBeginCount)
        assertEquals(1, ic.batchEndCount)

        // After the self-edit window elapses, a selection update is treated as external.
        now += 1_000L
        assertTrue(controller.isExternalSelectionUpdate())
    }

    @Test
    fun writeToolReplaceAndUndo_restoresSelectionWithNonZeroOffset() {
        val prefix = "नमस्ते, "
        val selected = "तिमी कस्तो छौ"
        val suffix = " आज?"
        val full = prefix + selected + suffix
        val formal = "तपाईं कस्तो हुनुहुन्छ"

        val ic = FakeInputConnection(
            initialText = full,
            selectionStart = prefix.length,
            selectionEnd = prefix.length + selected.length,
            baseStartOffset = 10,
        )
        val controller = CompositionController(FakeImeHost(ic))

        val target = controller.readToolTarget(ic)
        assertNotNull(target)
        assertTrue(target!!.selection)
        assertEquals(selected, target.text)
        assertEquals(10 + prefix.length, target.start)

        assertTrue(controller.replaceToolTarget(ic, target, formal))
        assertEquals(prefix + formal + suffix, ic.text)

        ic.batchBeginCount = 0
        ic.batchEndCount = 0
        val undone = controller.undoWriteReplacement(
            ic = ic,
            startOffset = target.start,
            replacementLength = formal.length,
            expectedReplacement = formal,
            originalText = target.text,
        )

        assertTrue(undone)
        assertEquals(full, ic.text)
        assertEquals(1, ic.batchBeginCount)
        assertEquals(1, ic.batchEndCount)
    }

    @Test
    fun undoWriteReplacement_abortsWhenHostAppModifiedField() {
        val original = "म घर गयो।"
        val rewritten = "म घर गएँ।"
        val ic = FakeInputConnection(initialText = original, caret = original.length)
        val controller = CompositionController(FakeImeHost(ic))

        val target = controller.readToolTarget(ic)!!
        assertTrue(controller.replaceToolTarget(ic, target, rewritten))
        assertEquals(rewritten, ic.text)

        // Simulate host app mutating the field behind the keyboard's back.
        ic.overwriteFromHostApp("अरू नै पाठ")
        ic.selectionCalls.clear()
        ic.batchBeginCount = 0

        val undone = controller.undoWriteReplacement(
            ic = ic,
            startOffset = target.start,
            replacementLength = rewritten.length,
            expectedReplacement = rewritten,
            originalText = target.text,
        )

        assertFalse(undone)
        assertEquals("अरू नै पाठ", ic.text)
        assertEquals(0, ic.batchBeginCount)
        assertTrue(ic.selectionCalls.isEmpty())
    }

    @Test
    fun deleteSelectedText_deletesSelectAllStartingAtIndexZero() {
        val ic = FakeInputConnection(initialText = "नमस्ते नेपाल", selectionStart = 0, selectionEnd = "नमस्ते नेपाल".length)
        val controller = CompositionController(FakeImeHost(ic))

        assertTrue(controller.hasSelection(ic))
        val deleted = controller.deleteSelectedText(ic)

        assertEquals("नमस्ते नेपाल", deleted)
        assertEquals("", ic.text)
        assertEquals(0, ic.selectionStart)
        assertEquals(0, ic.selectionEnd)
        assertFalse(controller.hasSelection(ic))
    }

    @Test
    fun deleteSelectedText_deletesMiddleSelectionWithoutTouchingSurroundingText() {
        val ic = FakeInputConnection(initialText = "hello world again", selectionStart = 6, selectionEnd = 11)
        val controller = CompositionController(FakeImeHost(ic))

        val deleted = controller.deleteSelectedText(ic)

        assertEquals("world", deleted)
        assertEquals("hello  again", ic.text)
        assertEquals(6, ic.selectionStart)
        assertEquals(6, ic.selectionEnd)
    }

    @Test
    fun deleteSelectedText_handlesReversedSelectionBounds() {
        val ic = FakeInputConnection(initialText = "abcdef", selectionStart = 5, selectionEnd = 1)
        val controller = CompositionController(FakeImeHost(ic))

        val deleted = controller.deleteSelectedText(ic)

        assertEquals("bcde", deleted)
        assertEquals("af", ic.text)
        assertEquals(1, ic.selectionStart)
        assertEquals(1, ic.selectionEnd)
    }

    @Test
    fun deleteSelectedText_fallsBackToTrackedSelectionWhenGetSelectedTextReturnsNull() {
        val ic = FakeInputConnection(
            initialText = "selected text",
            selectionStart = 0,
            selectionEnd = 8,
            hideSelectedText = true,
        )
        val controller = CompositionController(FakeImeHost(ic))
        controller.noteSelectionUpdate(selectionStart = 0, selectionEnd = 8)

        assertTrue(controller.hasSelection(ic))
        val deleted = controller.deleteSelectedText(ic)

        assertEquals("", deleted)
        assertEquals(" text", ic.text)
        assertFalse(controller.hasSelection(ic))
    }

    @Test
    fun deleteSelectedText_clearsActiveComposingBuffer() {
        val ic = FakeInputConnection(initialText = "namaste", caret = 7)
        val controller = CompositionController(FakeImeHost(ic))
        controller.typeRoman(ic, "na")
        assertTrue(controller.hasRomanInput)

        ic.setSelection(0, ic.text.length)
        val deleted = controller.deleteSelectedText(ic)

        assertNotNull(deleted)
        assertFalse(controller.hasRomanInput)
        assertFalse(controller.hasComposition)
        assertEquals("", ic.text)
    }

    @Test
    fun deleteSelectedText_returnsNullWhenNothingIsSelected() {
        val ic = FakeInputConnection(initialText = "hello", caret = 5)
        val controller = CompositionController(FakeImeHost(ic))

        assertFalse(controller.hasSelection(ic))
        assertEquals(null, controller.deleteSelectedText(ic))
        assertEquals("hello", ic.text)
    }

    @Test
    fun deleteClusterForward_deletesActiveSelectionEvenAtEndOfText() {
        val ic = FakeInputConnection(initialText = "hello world", selectionStart = 6, selectionEnd = 11)
        val controller = CompositionController(FakeImeHost(ic))

        assertTrue(controller.deleteClusterForward(ic))
        assertEquals("hello ", ic.text)
        assertEquals(6, ic.selectionStart)
        assertEquals(6, ic.selectionEnd)
    }

    @Test
    fun deleteWords_deletesActiveSelectionAndReturnsItForUndo() {
        val ic = FakeInputConnection(initialText = "one two three", selectionStart = 0, selectionEnd = 7)
        val controller = CompositionController(FakeImeHost(ic))

        val result = controller.deleteWords(ic, 1)

        assertEquals(1, result.count)
        assertEquals("one two", result.deletedText)
        assertEquals(" three", ic.text)
    }

    @Test
    fun deleteClusterAndReturn_fallsBackToKeycodeDelWhenGetTextBeforeCursorReturnsNull() {
        val ic = FakeInputConnection(
            initialText = "नमस्ते ",
            caret = "नमस्ते ".length,
            hideTextBeforeCursor = true,
            acceptSendKeyEvent = true,
        )
        val controller = CompositionController(FakeImeHost(ic))

        val deleted = controller.deleteClusterAndReturn(ic)

        assertEquals("", deleted)
        assertEquals(2, ic.sentKeyEventCount)
        assertEquals("नमस्ते", ic.text)
    }

    @Test
    fun deleteClusterAndReturn_fallsBackToKeycodeDelWhenDeleteSurroundingTextReturnsFalse() {
        val ic = FakeInputConnection(
            initialText = "hello ",
            caret = "hello ".length,
            rejectDeleteSurroundingText = true,
            acceptSendKeyEvent = true,
        )
        val controller = CompositionController(FakeImeHost(ic))

        val deleted = controller.deleteClusterAndReturn(ic)

        assertEquals("", deleted)
        assertEquals(2, ic.sentKeyEventCount)
        assertEquals("hello", ic.text)
    }

    @Test
    fun deleteClusterAndReturn_afterSpaceFollowingMatraDeletesOnlySpace() {
        val ic = FakeInputConnection(initialText = "नमस्ते ", caret = "नमस्ते ".length)
        val controller = CompositionController(FakeImeHost(ic))

        assertEquals(" ", controller.deleteClusterAndReturn(ic))
        assertEquals("नमस्ते", ic.text)
        assertEquals("ते", controller.deleteClusterAndReturn(ic))
        assertEquals("नमस्", ic.text)
    }

    @Test
    fun deleteSelectedText_doesNotSwallowBackspaceWhenSelectionAlreadyCollapsed() {
        val ic = FakeInputConnection(
            initialText = "नमस्ते ",
            caret = "नमस्ते ".length,
            hideSelectedText = true,
        )
        val controller = CompositionController(FakeImeHost(ic))
        // Stale selection flag left behind by an editor that skipped a collapse callback.
        controller.noteSelectionUpdate(selectionStart = 0, selectionEnd = 4)

        // Editor's ExtractedText reports a collapsed caret, so deleteSelectedText must return null
        // and let normal backspace proceed.
        assertEquals(null, controller.deleteSelectedText(ic))
        assertFalse(controller.hasSelection(ic))
        assertEquals(" ", controller.deleteClusterAndReturn(ic))
        assertEquals("नमस्ते", ic.text)
    }

    @Test
    fun reopenComposition_returnsFalseWithoutDuplicatingWhenDeleteSurroundingTextFails() {
        val ic = FakeInputConnection(
            initialText = "नमस्ते",
            caret = "नमस्ते".length,
            rejectDeleteSurroundingText = true,
        )
        val controller = CompositionController(FakeImeHost(ic))

        assertFalse(controller.reopenComposition(ic, "नमस्ते", "namaste"))
        assertFalse(controller.hasComposition)
        assertFalse(controller.hasRomanInput)
        assertEquals("नमस्ते", ic.text)
    }

    @Test
    fun reconcileSelection_ignoresStaleComposingGoneWithinReopenGraceWindow() {
        val ic = FakeInputConnection(initialText = "नमस्ते", caret = "नमस्ते".length)
        var now = 1_000L
        val controller = CompositionController(FakeImeHost(ic), uptimeMillis = { now })

        assertTrue(controller.reopenComposition(ic, "नमस्ते", "namaste"))
        assertTrue(controller.hasComposition)

        // Stale async (-1, -1) callback arriving 50ms after reopenComposition should be ignored.
        now += 50L
        assertFalse(controller.reconcileSelection(composingStart = -1, composingEnd = -1, selectionStart = 6, selectionEnd = 6))
        assertTrue(controller.hasComposition)
        assertEquals("namaste", controller.romanText())

        // After the grace window elapses, a genuine composing-gone callback drops the buffer.
        now += CompositionController.REOPEN_GRACE_MS + 10L
        assertTrue(controller.reconcileSelection(composingStart = -1, composingEnd = -1, selectionStart = 6, selectionEnd = 6))
        assertFalse(controller.hasComposition)
        assertFalse(controller.hasRomanInput)
    }

    @Test
    fun moveCursorDirection_dispatchesDpadEventsWithOptionalShiftMeta() {
        val ic = FakeInputConnection(initialText = "नमस्ते\nनेपाल", caret = 3)
        val dispatched = mutableListOf<CompositionController.KeyEventSpec>()
        val controller = CompositionController(
            host = FakeImeHost(ic),
            uptimeMillis = { 1234L },
            keyEventDispatcher = { _, spec ->
                dispatched += spec
                true
            },
        )

        assertTrue(controller.moveCursorDirection(ic, CursorDirection.UP, extendSelection = false))
        assertTrue(controller.moveCursorDirection(ic, CursorDirection.RIGHT, extendSelection = true))
        assertTrue(controller.moveCursorDirection(ic, CursorDirection.DOWN, extendSelection = false))
        assertTrue(controller.moveCursorDirection(ic, CursorDirection.LEFT, extendSelection = true))

        assertEquals(
            listOf(
                CompositionController.KeyEventSpec(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP, 0, 1234L),
                CompositionController.KeyEventSpec(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_UP, 0, 1234L),
                CompositionController.KeyEventSpec(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.META_SHIFT_ON, 1234L),
                CompositionController.KeyEventSpec(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.META_SHIFT_ON, 1234L),
                CompositionController.KeyEventSpec(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, 0, 1234L),
                CompositionController.KeyEventSpec(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_DOWN, 0, 1234L),
                CompositionController.KeyEventSpec(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.META_SHIFT_ON, 1234L),
                CompositionController.KeyEventSpec(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.META_SHIFT_ON, 1234L),
            ),
            dispatched,
        )
    }

    @Test
    fun moveCursorToLineBoundary_dispatchesHomeAndEndWithOptionalShiftMeta() {
        val ic = FakeInputConnection(initialText = "नमस्ते नेपाल", caret = 5)
        val dispatched = mutableListOf<CompositionController.KeyEventSpec>()
        val controller = CompositionController(
            host = FakeImeHost(ic),
            uptimeMillis = { 5678L },
            keyEventDispatcher = { _, spec ->
                dispatched += spec
                true
            },
        )

        assertTrue(controller.moveCursorToLineBoundary(ic, toStart = true, extendSelection = false))
        assertTrue(controller.moveCursorToLineBoundary(ic, toStart = false, extendSelection = true))

        assertEquals(
            listOf(
                CompositionController.KeyEventSpec(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MOVE_HOME, 0, 5678L),
                CompositionController.KeyEventSpec(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MOVE_HOME, 0, 5678L),
                CompositionController.KeyEventSpec(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MOVE_END, KeyEvent.META_SHIFT_ON, 5678L),
                CompositionController.KeyEventSpec(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MOVE_END, KeyEvent.META_SHIFT_ON, 5678L),
            ),
            dispatched,
        )
    }

    @Test
    fun contextMenuHelpers_dispatchSelectAllCutCopyPasteAndFallbackWhenRejected() {
        val ic = FakeInputConnection(
            initialText = "नमस्ते नेपाल",
            selectionStart = 0,
            selectionEnd = 6,
            acceptContextMenuActions = true,
        )
        val controller = CompositionController(FakeImeHost(ic))

        assertTrue(controller.performSelectAll(ic))
        assertTrue(controller.performCopy(ic))
        assertTrue(controller.performCut(ic))
        assertTrue(controller.performPaste(ic))

        assertEquals(
            listOf(
                android.R.id.selectAll,
                android.R.id.copy,
                android.R.id.cut,
                android.R.id.paste,
            ),
            ic.contextMenuCalls,
        )

        // When performContextMenuAction returns false for selectAll, fallback selects full document.
        val fallbackIc = FakeInputConnection(
            initialText = "hello world",
            caret = 3,
            acceptContextMenuActions = false,
        )
        assertTrue(controller.performSelectAll(fallbackIc))
        assertEquals(listOf(0 to "hello world".length), fallbackIc.selectionCalls)
    }

    @Test
    fun autoCorrectUndo_spaceAutocorrectRevertsOnBackspaceAndSpaceAfterRevertStaysLiteral() {
        val ic = FakeInputConnection(initialText = "hello ")
        val controller = CompositionController(FakeImeHost(ic))

        controller.typeRoman(ic, "teh")
        controller.commitComposition(ic, "the", addSpaceAfter = true)
        assertEquals("hello the ", ic.text)

        val snapshot = KeyboardController.buildAutoCorrectUndoSnapshot(
            originalText = "teh",
            committedText = "the",
            addSpaceAfter = true,
            sensitive = false,
        )
        assertNotNull(snapshot)
        assertTrue(
            KeyboardController.shouldRevertAutoCorrectOnBackspace(
                activeUndo = snapshot,
                hasRomanInput = controller.hasRomanInput,
                hasSelection = controller.hasSelection(ic),
                sensitive = false,
            ),
        )

        ic.batchBeginCount = 0
        ic.batchEndCount = 0
        assertTrue(KeyboardController.revertAutoCorrectSnapshot(controller, ic, snapshot!!))
        assertEquals("hello teh", ic.text)
        assertFalse(controller.hasRomanInput)
        assertFalse(controller.hasComposition)
        assertEquals(1, ic.batchBeginCount)
        assertEquals(1, ic.batchEndCount)

        // Pressing Space again after revert commits a literal space without re-opening or re-correcting.
        controller.commitText(ic, " ", addSpaceAfter = false, devanagariDigits = false)
        assertEquals("hello teh ", ic.text)
    }

    @Test
    fun autoCorrectUndo_punctuationAutocorrectRevertsOnBackspaceAndUndoChip() {
        val ic = FakeInputConnection(initialText = "")
        val controller = CompositionController(FakeImeHost(ic))

        controller.typeRoman(ic, "recieve")
        controller.commitComposition(ic, "receive", addSpaceAfter = false)
        controller.commitText(ic, ".", addSpaceAfter = false, devanagariDigits = false)
        assertEquals("receive.", ic.text)

        val base = KeyboardController.buildAutoCorrectUndoSnapshot(
            originalText = "recieve",
            committedText = "receive",
            addSpaceAfter = false,
            sensitive = false,
        )
        val snapshot = KeyboardController.appendAutoCorrectUndoSeparator(base, ".")
        assertNotNull(snapshot)

        assertTrue(KeyboardController.revertAutoCorrectSnapshot(controller, ic, snapshot!!))
        assertEquals("recieve", ic.text)
        assertFalse(controller.hasRomanInput)

        // Undo chip uses the same revert path for Nepali Roman bestCommitForm autocorrections.
        val nepaliIc = FakeInputConnection(initialText = "")
        val nepaliController = CompositionController(FakeImeHost(nepaliIc))
        nepaliController.typeRoman(nepaliIc, "nepal")
        nepaliController.commitComposition(nepaliIc, "नेपाल", addSpaceAfter = false)
        nepaliController.commitText(nepaliIc, "\u0964", addSpaceAfter = false, devanagariDigits = false)
        assertEquals("नेपाल\u0964", nepaliIc.text)

        val nepaliSnapshot = KeyboardController.appendAutoCorrectUndoSeparator(
            KeyboardController.buildAutoCorrectUndoSnapshot(
                originalText = "नेपल",
                committedText = "नेपाल",
                addSpaceAfter = false,
                sensitive = false,
            ),
            "\u0964",
        )
        assertNotNull(nepaliSnapshot)
        assertTrue(KeyboardController.revertAutoCorrectSnapshot(nepaliController, nepaliIc, nepaliSnapshot!!))
        assertEquals("नेपल", nepaliIc.text)
    }

    @Test
    fun autoCorrectUndo_abortsOnExternalCursorMoveOrHostEditAndSkipsSensitiveFields() {
        val ic = FakeInputConnection(initialText = "hello ")
        var now = 1_000L
        val controller = CompositionController(FakeImeHost(ic), uptimeMillis = { now })

        controller.typeRoman(ic, "teh")
        controller.commitComposition(ic, "the", addSpaceAfter = true)
        val snapshot = KeyboardController.buildAutoCorrectUndoSnapshot(
            originalText = "teh",
            committedText = "the",
            addSpaceAfter = true,
            sensitive = false,
        )!!
        assertFalse(controller.isExternalSelectionUpdate())

        // After the self-edit window elapses, an external caret move is detected and clears undo.
        now += 1_000L
        assertTrue(controller.isExternalSelectionUpdate())

        // If the host app rewrites the field behind the keyboard's back, leftContextText verification aborts.
        ic.overwriteFromHostApp("completely different ")
        controller.invalidateMirror()
        ic.batchBeginCount = 0
        assertFalse(KeyboardController.revertAutoCorrectSnapshot(controller, ic, snapshot))
        assertEquals("completely different ", ic.text)
        assertEquals(0, ic.batchBeginCount)

        // Sensitive editors never capture an autocorrect snapshot and never allow Backspace revert.
        assertEquals(
            null,
            KeyboardController.buildAutoCorrectUndoSnapshot(
                originalText = "teh",
                committedText = "the",
                addSpaceAfter = true,
                sensitive = true,
            ),
        )
        assertFalse(
            KeyboardController.shouldRevertAutoCorrectOnBackspace(
                activeUndo = snapshot,
                hasRomanInput = false,
                hasSelection = false,
                sensitive = true,
            ),
        )
    }

    @Test
    fun cycleSelectedTextCase_cyclesLowercaseTitleCaseUppercaseAndPreservesSelectionBounds() {
        val ic = FakeInputConnection(
            initialText = "say hello world!",
            selectionStart = 4,
            selectionEnd = 15,
            baseStartOffset = 10,
        )
        val controller = CompositionController(FakeImeHost(ic), uptimeMillis = { 1_000L })

        var appliedCase: CompositionController.SelectionCase? = null
        assertTrue(controller.cycleSelectedTextCase(ic) { appliedCase = it })
        assertEquals("say Hello World!", ic.text)
        assertEquals(CompositionController.SelectionCase.TITLE_CASE, appliedCase)
        assertEquals(4, ic.selectionStart)
        assertEquals(15, ic.selectionEnd)
        assertEquals(listOf(14 to 25), ic.selectionCalls)
        assertEquals(1, ic.batchBeginCount)
        assertEquals(1, ic.batchEndCount)
        assertFalse(controller.isExternalSelectionUpdate())

        assertTrue(controller.cycleSelectedTextCase(ic) { appliedCase = it })
        assertEquals("say HELLO WORLD!", ic.text)
        assertEquals(CompositionController.SelectionCase.UPPERCASE, appliedCase)
        assertEquals(4, ic.selectionStart)
        assertEquals(15, ic.selectionEnd)
        assertEquals(2, ic.batchBeginCount)
        assertEquals(2, ic.batchEndCount)

        assertTrue(controller.cycleSelectedTextCase(ic) { appliedCase = it })
        assertEquals("say hello world!", ic.text)
        assertEquals(CompositionController.SelectionCase.LOWERCASE, appliedCase)
        assertEquals(4, ic.selectionStart)
        assertEquals(15, ic.selectionEnd)
        assertEquals(3, ic.batchBeginCount)
        assertEquals(3, ic.batchEndCount)
    }

    @Test
    fun cycleSelectedTextCase_handlesContractionsAndReversedSelection() {
        val ic = FakeInputConnection(
            initialText = "don't stop",
            selectionStart = 10,
            selectionEnd = 0,
        )
        val controller = CompositionController(FakeImeHost(ic), uptimeMillis = { 1_000L })

        assertTrue(controller.cycleSelectedTextCase(ic))
        assertEquals("Don't Stop", ic.text)
        assertEquals(0, ic.selectionStart)
        assertEquals(10, ic.selectionEnd)

        assertTrue(controller.cycleSelectedTextCase(ic))
        assertEquals("DON'T STOP", ic.text)
        assertEquals(0, ic.selectionStart)
        assertEquals(10, ic.selectionEnd)
    }

    @Test
    fun cycleSelectedTextCase_returnsFalseForDevanagariDigitsPunctuationAndSensitiveFields() {
        val devanagariIc = FakeInputConnection(initialText = "नमस्ते नेपाल", selectionStart = 0, selectionEnd = 6)
        val devanagariController = CompositionController(FakeImeHost(devanagariIc))
        assertFalse(devanagariController.cycleSelectedTextCase(devanagariIc))
        assertEquals("नमस्ते नेपाल", devanagariIc.text)
        assertEquals(0, devanagariIc.batchBeginCount)

        val digitsIc = FakeInputConnection(initialText = "12345!@#", selectionStart = 0, selectionEnd = 8)
        val digitsController = CompositionController(FakeImeHost(digitsIc))
        assertFalse(digitsController.cycleSelectedTextCase(digitsIc))
        assertEquals("12345!@#", digitsIc.text)

        val sensitiveIc = FakeInputConnection(initialText = "secret", selectionStart = 0, selectionEnd = 6)
        val sensitiveController = CompositionController(
            FakeImeHost(sensitiveIc, editorDescriptor = EditorDescriptor.Text.copy(sensitive = true)),
        )
        assertFalse(sensitiveController.cycleSelectedTextCase(sensitiveIc))
        assertEquals("secret", sensitiveIc.text)
    }

    @Test
    fun cycleSelectedTextCase_fallsBackToTrackedSelectionOrSkipsInvalidSetSelection() {
        // When ExtractedText omits bounds, tracked selection offsets from noteSelectionUpdate are used.
        val trackedIc = FakeInputConnection(
            initialText = "hello world",
            selectionStart = 6,
            selectionEnd = 11,
            omitExtractedTextBounds = true,
        )
        val trackedController = CompositionController(FakeImeHost(trackedIc))
        trackedController.noteSelectionUpdate(selectionStart = 6, selectionEnd = 11)

        assertTrue(trackedController.cycleSelectedTextCase(trackedIc))
        assertEquals("hello World", trackedIc.text)
        assertEquals(listOf(6 to 11), trackedIc.selectionCalls)
        assertEquals(6, trackedIc.selectionStart)
        assertEquals(11, trackedIc.selectionEnd)

        // When ExtractedText omits bounds and tracked offsets are negative (e.g. after reset),
        // commit the transformed text without calling setSelection on invalid indices.
        val unknownBoundsIc = FakeInputConnection(
            initialText = "hello world",
            selectionStart = 6,
            selectionEnd = 11,
            omitExtractedTextBounds = true,
        )
        val unknownBoundsController = CompositionController(FakeImeHost(unknownBoundsIc))
        unknownBoundsController.noteSelectionUpdate(selectionStart = 6, selectionEnd = 11)
        unknownBoundsController.reset(unknownBoundsIc)

        assertTrue(unknownBoundsController.cycleSelectedTextCase(unknownBoundsIc))
        assertEquals("hello World", unknownBoundsIc.text)
        assertTrue(unknownBoundsIc.selectionCalls.isEmpty())
    }

    private class FakeImeHost(
        override val inputConnection: InputConnection?,
        override val editorDescriptor: EditorDescriptor = EditorDescriptor.Text,
    ) : ImeHost {
        override fun performEditorAction() = Unit
        override fun hideInputView() = Unit
        override fun openSettings() = Unit
        override fun applyKeyboardHeightScale(scale: Float) = Unit
        override fun switchToNextInputMethod() = Unit
    }

    private class FakeInputConnection(
        initialText: String,
        caret: Int = initialText.length,
        selectionStart: Int = caret,
        selectionEnd: Int = caret,
        private val baseStartOffset: Int = 0,
        private val hideSelectedText: Boolean = false,
        private val hideTextBeforeCursor: Boolean = false,
        private val rejectDeleteSurroundingText: Boolean = false,
        private val acceptSendKeyEvent: Boolean = false,
        private val acceptContextMenuActions: Boolean = false,
        private val omitExtractedTextBounds: Boolean = false,
    ) : InputConnection {

        private val buffer = StringBuilder(initialText)
        var selectionStart: Int = selectionStart
            private set
        var selectionEnd: Int = selectionEnd
            private set

        val selectionCalls = mutableListOf<Pair<Int, Int>>()
        val contextMenuCalls = mutableListOf<Int>()
        var sentKeyEventCount = 0
        var batchBeginCount = 0
        var batchEndCount = 0

        val text: String get() = buffer.toString()

        fun overwriteFromHostApp(newText: String) {
            buffer.setLength(0)
            buffer.append(newText)
            selectionStart = newText.length
            selectionEnd = newText.length
        }

        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence? {
            if (hideTextBeforeCursor) return null
            val end = minOf(selectionStart, selectionEnd).coerceIn(0, buffer.length)
            val start = (end - n).coerceAtLeast(0)
            return buffer.substring(start, end)
        }

        override fun getTextAfterCursor(n: Int, flags: Int): CharSequence {
            val start = maxOf(selectionStart, selectionEnd).coerceIn(0, buffer.length)
            val end = (start + n).coerceAtMost(buffer.length)
            return buffer.substring(start, end)
        }

        override fun getSelectedText(flags: Int): CharSequence? {
            if (hideSelectedText || selectionStart == selectionEnd) return null
            val a = minOf(selectionStart, selectionEnd).coerceIn(0, buffer.length)
            val b = maxOf(selectionStart, selectionEnd).coerceIn(0, buffer.length)
            return buffer.substring(a, b)
        }

        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText {
            return ExtractedText().apply {
                text = buffer.toString()
                startOffset = baseStartOffset
                selectionStart = if (omitExtractedTextBounds) -1 else this@FakeInputConnection.selectionStart
                selectionEnd = if (omitExtractedTextBounds) -1 else this@FakeInputConnection.selectionEnd
            }
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            if (rejectDeleteSurroundingText) return false
            // Per Android InputConnection contract, deleteSurroundingText deletes
            // beforeLength chars before selectionStart and afterLength chars after
            // selectionEnd, EXCLUDING the selected text itself.
            val a = minOf(selectionStart, selectionEnd).coerceIn(0, buffer.length)
            val b = maxOf(selectionStart, selectionEnd).coerceIn(0, buffer.length)
            val afterEnd = (b + afterLength).coerceAtMost(buffer.length)
            if (afterEnd > b) {
                buffer.delete(b, afterEnd)
            }
            val beforeStart = (a - beforeLength).coerceAtLeast(0)
            val deletedBefore = a - beforeStart
            if (deletedBefore > 0) {
                buffer.delete(beforeStart, a)
            }
            selectionStart = (selectionStart - deletedBefore).coerceAtLeast(0)
            selectionEnd = (selectionEnd - deletedBefore).coerceAtLeast(0)
            return true
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            val insert = text?.toString().orEmpty()
            val a = minOf(selectionStart, selectionEnd).coerceIn(0, buffer.length)
            val b = maxOf(selectionStart, selectionEnd).coerceIn(0, buffer.length)
            buffer.replace(a, b, insert)
            val caret = if (newCursorPosition > 0) a + insert.length else a
            selectionStart = caret
            selectionEnd = caret
            return true
        }

        override fun setSelection(start: Int, end: Int): Boolean {
            selectionCalls += start to end
            val relStart = (start - baseStartOffset).coerceIn(0, buffer.length)
            val relEnd = (end - baseStartOffset).coerceIn(0, buffer.length)
            selectionStart = relStart
            selectionEnd = relEnd
            return true
        }

        override fun beginBatchEdit(): Boolean {
            batchBeginCount++
            return true
        }

        override fun endBatchEdit(): Boolean {
            batchEndCount++
            return true
        }

        override fun getCursorCapsMode(reqModes: Int): Int = 0
        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean = false
        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean = true
        override fun setComposingRegion(start: Int, end: Int): Boolean = true
        override fun finishComposingText(): Boolean = true
        override fun commitCompletion(text: CompletionInfo?): Boolean = false
        override fun commitCorrection(correctionInfo: CorrectionInfo?): Boolean = false
        override fun performEditorAction(editorAction: Int): Boolean = false
        override fun performContextMenuAction(id: Int): Boolean {
            contextMenuCalls += id
            return acceptContextMenuActions
        }
        override fun sendKeyEvent(event: KeyEvent?): Boolean {
            if (!acceptSendKeyEvent || event == null) return false
            sentKeyEventCount++
            // Android's JVM unit-test stub returns 0 for KeyEvent.action/keyCode; treat the first
            // event of each DOWN/UP pair as the deleting ACTION_DOWN.
            if (sentKeyEventCount % 2 == 1) {
                val a = minOf(selectionStart, selectionEnd).coerceIn(0, buffer.length)
                if (a > 0) {
                    buffer.deleteCharAt(a - 1)
                    selectionStart = a - 1
                    selectionEnd = a - 1
                }
            }
            return true
        }
        override fun clearMetaKeyStates(states: Int): Boolean = false
        override fun reportFullscreenMode(enabled: Boolean): Boolean = false
        override fun performPrivateCommand(action: String?, data: Bundle?): Boolean = false
        override fun requestCursorUpdates(cursorUpdateMode: Int): Boolean = false
        override fun getHandler(): Handler? = null
        override fun closeConnection() = Unit
        override fun commitContent(inputContentInfo: InputContentInfo, flags: Int, opts: Bundle?): Boolean = false
    }
}
