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
import org.junit.Assert.assertTrue
import org.junit.Test

class TextEditingControllerTest {

    private class TestHarness(
        initialText: String = "नमस्ते नेपाल",
        sensitive: Boolean = false,
    ) {
        var sensitive: Boolean = sensitive
        val ic = RecordingInputConnection(initialText)
        val dispatchedKeys = mutableListOf<CompositionController.KeyEventSpec>()
        var flushCount = 0
        var clearUndoCount = 0
        var backspaceCount = 0
        var stateChangeCount = 0
        var editorMutatedCount = 0

        private val host = object : ImeHost {
            override val inputConnection: InputConnection get() = ic
            override val editorDescriptor: EditorDescriptor
                get() = EditorDescriptor.Text.copy(sensitive = this@TestHarness.sensitive)
            override fun performEditorAction() = Unit
            override fun hideInputView() = Unit
            override fun openSettings() = Unit
            override fun applyKeyboardHeightScale(scale: Float) = Unit
            override fun switchToNextInputMethod() = Unit
        }

        val composer = CompositionController(
            host = host,
            uptimeMillis = { 1_000L },
            keyEventDispatcher = { _, spec ->
                dispatchedKeys += spec
                true
            },
        )

        val session = TextEditingSession(
            composer = composer,
            inputConnection = { host.inputConnection },
            isSensitive = { host.editorDescriptor.sensitive },
            flushComposition = {
                flushCount++
                if (composer.hasRomanInput) {
                    composer.commitComposition(ic, text = null)
                }
            },
            clearUndo = { clearUndoCount++ },
            performBackspace = {
                backspaceCount++
                composer.deleteSelectedText(ic) ?: composer.deleteClusterAndReturn(ic)
            },
            onStateChanged = { stateChangeCount++ },
            onEditorMutated = { editorMutatedCount++ },
        )
    }

    @Test
    fun openingPanel_flushesActiveRomanCompositionAndResetsSelectMode() {
        val h = TestHarness(initialText = "")
        h.composer.typeRoman(h.ic, "namaste")
        assertTrue(h.composer.hasRomanInput)

        h.session.toggleSelect()
        assertTrue(h.session.selecting)

        h.composer.typeRoman(h.ic, "nepal")
        assertTrue(h.composer.hasRomanInput)

        h.session.onPanelOpened()

        assertFalse(h.composer.hasRomanInput)
        assertFalse(h.composer.hasComposition)
        assertFalse(h.session.selecting)
        assertTrue(h.flushCount >= 2)
    }

    @Test
    fun selectToggle_attachesShiftMetaToDirectionsAndLineJumpsAndResetsOnActions() {
        val h = TestHarness()

        // Without Select active -> metaState is 0
        h.session.move(CursorDirection.LEFT)
        assertEquals(0, h.dispatchedKeys.last().metaState)

        // Toggle Select on -> directional & Home/End attach META_SHIFT_ON
        h.session.toggleSelect()
        assertTrue(h.session.selecting)
        h.dispatchedKeys.clear()

        h.session.move(CursorDirection.RIGHT)
        h.session.moveToLineBoundary(toStart = false)
        assertTrue(h.dispatchedKeys.all { it.metaState == KeyEvent.META_SHIFT_ON })

        // Copy resets Select
        h.session.copy()
        assertFalse(h.session.selecting)
        assertEquals(listOf(android.R.id.copy), h.ic.contextMenuCalls)

        // Cut resets Select and notifies editor mutation
        h.session.toggleSelect()
        assertTrue(h.session.selecting)
        h.session.cut()
        assertFalse(h.session.selecting)
        assertEquals(1, h.editorMutatedCount)

        // Paste resets Select and notifies editor mutation
        h.session.toggleSelect()
        assertTrue(h.session.selecting)
        h.session.paste()
        assertFalse(h.session.selecting)
        assertEquals(2, h.editorMutatedCount)

        // Backspace resets Select and invokes performBackspace
        h.session.toggleSelect()
        assertTrue(h.session.selecting)
        h.session.backspace()
        assertFalse(h.session.selecting)
        assertEquals(1, h.backspaceCount)
    }

    @Test
    fun closingOrEditorChange_resetsSelectMode() {
        val h = TestHarness()
        h.session.toggleSelect()
        assertTrue(h.session.selecting)

        assertTrue(h.session.resetSelectionMode())
        assertFalse(h.session.selecting)
        assertFalse(h.session.resetSelectionMode())
    }

    @Test
    fun secureField_blocksCutCopyPasteWhileAllowingNavigationAndBackspace() {
        val h = TestHarness(initialText = "secret123", sensitive = true)
        h.session.toggleSelect()
        assertTrue(h.session.selecting)

        h.session.cut()
        h.session.copy()
        h.session.paste()

        assertTrue(h.ic.contextMenuCalls.isEmpty())
        assertEquals(0, h.editorMutatedCount)
        // Blocked actions leave selection state untouched; navigation and Backspace still work.
        assertTrue(h.session.selecting)

        h.session.move(CursorDirection.LEFT)
        h.session.moveToLineBoundary(toStart = true)
        h.session.selectAll()
        assertEquals(4, h.dispatchedKeys.size)
        assertEquals(listOf(android.R.id.selectAll), h.ic.contextMenuCalls)

        h.session.backspace()
        assertFalse(h.session.selecting)
        assertEquals(1, h.backspaceCount)
    }

    private class RecordingInputConnection(initialText: String) : InputConnection {
        private val buffer = StringBuilder(initialText)
        private var selStart = initialText.length
        private var selEnd = initialText.length
        val contextMenuCalls = mutableListOf<Int>()

        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence {
            val end = minOf(selStart, selEnd).coerceIn(0, buffer.length)
            val start = (end - n).coerceAtLeast(0)
            return buffer.substring(start, end)
        }

        override fun getTextAfterCursor(n: Int, flags: Int): CharSequence = ""
        override fun getSelectedText(flags: Int): CharSequence? =
            if (selStart == selEnd) null else buffer.substring(minOf(selStart, selEnd), maxOf(selStart, selEnd))
        override fun getCursorCapsMode(reqModes: Int): Int = 0
        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText =
            ExtractedText().apply {
                text = buffer.toString()
                startOffset = 0
                selectionStart = selStart
                selectionEnd = selEnd
            }
        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            val a = minOf(selStart, selEnd).coerceIn(0, buffer.length)
            val start = (a - beforeLength).coerceAtLeast(0)
            buffer.delete(start, a)
            selStart = start
            selEnd = start
            return true
        }
        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean = false
        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean = true
        override fun setComposingRegion(start: Int, end: Int): Boolean = true
        override fun finishComposingText(): Boolean = true
        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            val s = text?.toString().orEmpty()
            buffer.append(s)
            selStart = buffer.length
            selEnd = buffer.length
            return true
        }
        override fun commitCompletion(text: CompletionInfo?): Boolean = false
        override fun commitCorrection(correctionInfo: CorrectionInfo?): Boolean = false
        override fun setSelection(start: Int, end: Int): Boolean {
            selStart = start.coerceIn(0, buffer.length)
            selEnd = end.coerceIn(0, buffer.length)
            return true
        }
        override fun performEditorAction(editorAction: Int): Boolean = false
        override fun performContextMenuAction(id: Int): Boolean {
            contextMenuCalls += id
            return true
        }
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
