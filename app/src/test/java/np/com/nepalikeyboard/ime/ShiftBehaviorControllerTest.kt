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

class ShiftBehaviorControllerTest {

    @Test
    fun shiftTapWithLatinSelection_cyclesCaseSyncsShiftAndDoesNotTriggerCapsLock() {
        val ic = SelectionInputConnection(initialText = "say hello world!", selectionStart = 4, selectionEnd = 15)
        val composer = CompositionController(TestImeHost(ic), uptimeMillis = { 1_000L })

        var shift = ShiftState.OFF
        var devanagariAlt = false
        var lastTapAt = KeyboardController.NO_SHIFT_TAP_MS
        var now = 1_000L

        // Tap 1: lowercase -> Title Case, shift synced to ON, timer cleared
        val tap1 = KeyboardController.resolveShiftTap(
            mode = KeyboardMode.ENGLISH,
            shift = shift,
            devanagariAlt = devanagariAlt,
            lastShiftTapAtMs = lastTapAt,
            nowMs = now,
            composer = composer,
            ic = ic,
        )
        assertTrue(tap1.cycledSelection)
        assertEquals("say Hello World!", ic.text)
        assertEquals(4, ic.selectionStart)
        assertEquals(15, ic.selectionEnd)
        assertEquals(ShiftState.ON, tap1.shift)
        assertEquals(KeyboardController.NO_SHIFT_TAP_MS, tap1.lastShiftTapAtMs)
        shift = tap1.shift
        lastTapAt = tap1.lastShiftTapAtMs

        // Tap 2 within 100 ms (< 350 ms): Title Case -> UPPERCASE, still does NOT trigger Caps Lock
        now += 100L
        val tap2 = KeyboardController.resolveShiftTap(
            mode = KeyboardMode.ENGLISH,
            shift = shift,
            devanagariAlt = devanagariAlt,
            lastShiftTapAtMs = lastTapAt,
            nowMs = now,
            composer = composer,
            ic = ic,
        )
        assertTrue(tap2.cycledSelection)
        assertEquals("say HELLO WORLD!", ic.text)
        assertEquals(4, ic.selectionStart)
        assertEquals(15, ic.selectionEnd)
        assertEquals(ShiftState.ON, tap2.shift)
        assertEquals(KeyboardController.NO_SHIFT_TAP_MS, tap2.lastShiftTapAtMs)
        shift = tap2.shift
        lastTapAt = tap2.lastShiftTapAtMs

        // Tap 3 within 100 ms: UPPERCASE -> lowercase, shift synced to OFF
        now += 100L
        val tap3 = KeyboardController.resolveShiftTap(
            mode = KeyboardMode.ENGLISH,
            shift = shift,
            devanagariAlt = devanagariAlt,
            lastShiftTapAtMs = lastTapAt,
            nowMs = now,
            composer = composer,
            ic = ic,
        )
        assertTrue(tap3.cycledSelection)
        assertEquals("say hello world!", ic.text)
        assertEquals(4, ic.selectionStart)
        assertEquals(15, ic.selectionEnd)
        assertEquals(ShiftState.OFF, tap3.shift)
        assertEquals(KeyboardController.NO_SHIFT_TAP_MS, tap3.lastShiftTapAtMs)
    }

    @Test
    fun shiftTapWithLatinSelection_alsoWorksInRomanMode() {
        val ic = SelectionInputConnection(initialText = "namaste nepal", selectionStart = 0, selectionEnd = 13)
        val composer = CompositionController(TestImeHost(ic), uptimeMillis = { 1_000L })

        val tap1 = KeyboardController.resolveShiftTap(
            mode = KeyboardMode.ROMAN,
            shift = ShiftState.OFF,
            devanagariAlt = false,
            lastShiftTapAtMs = KeyboardController.NO_SHIFT_TAP_MS,
            nowMs = 1_000L,
            composer = composer,
            ic = ic,
        )
        assertTrue(tap1.cycledSelection)
        assertEquals("Namaste Nepal", ic.text)
        assertEquals(ShiftState.ON, tap1.shift)
    }

    @Test
    fun doubleTapShiftWithin350Ms_locksCapsLockAndNextTapUnlocks() {
        val ic = SelectionInputConnection(initialText = "hello", selectionStart = 5, selectionEnd = 5)
        val composer = CompositionController(TestImeHost(ic), uptimeMillis = { 1_000L })

        // First tap: OFF -> ON, records timestamp
        val tap1 = KeyboardController.resolveShiftTap(
            mode = KeyboardMode.ENGLISH,
            shift = ShiftState.OFF,
            devanagariAlt = false,
            lastShiftTapAtMs = KeyboardController.NO_SHIFT_TAP_MS,
            nowMs = 2_000L,
            composer = composer,
            ic = ic,
        )
        assertFalse(tap1.cycledSelection)
        assertEquals(ShiftState.ON, tap1.shift)
        assertEquals(2_000L, tap1.lastShiftTapAtMs)

        // Second tap exactly at 350 ms boundary -> LOCKED
        val tap2 = KeyboardController.resolveShiftTap(
            mode = KeyboardMode.ENGLISH,
            shift = tap1.shift,
            devanagariAlt = tap1.devanagariAlt,
            lastShiftTapAtMs = tap1.lastShiftTapAtMs,
            nowMs = 2_350L,
            composer = composer,
            ic = ic,
        )
        assertFalse(tap2.cycledSelection)
        assertEquals(ShiftState.LOCKED, tap2.shift)
        assertEquals(KeyboardController.NO_SHIFT_TAP_MS, tap2.lastShiftTapAtMs)

        // Third tap -> unlocks to OFF
        val tap3 = KeyboardController.resolveShiftTap(
            mode = KeyboardMode.ENGLISH,
            shift = tap2.shift,
            devanagariAlt = tap2.devanagariAlt,
            lastShiftTapAtMs = tap2.lastShiftTapAtMs,
            nowMs = 2_450L,
            composer = composer,
            ic = ic,
        )
        assertEquals(ShiftState.OFF, tap3.shift)
        assertEquals(KeyboardController.NO_SHIFT_TAP_MS, tap3.lastShiftTapAtMs)
    }

    @Test
    fun slowShiftTapsOver350Ms_toggleOffOnOffWithoutCapsLock() {
        val ic = SelectionInputConnection(initialText = "hello", selectionStart = 5, selectionEnd = 5)
        val composer = CompositionController(TestImeHost(ic), uptimeMillis = { 1_000L })

        val tap1 = KeyboardController.resolveShiftTap(
            mode = KeyboardMode.ENGLISH,
            shift = ShiftState.OFF,
            devanagariAlt = false,
            lastShiftTapAtMs = KeyboardController.NO_SHIFT_TAP_MS,
            nowMs = 5_000L,
            composer = composer,
            ic = ic,
        )
        assertEquals(ShiftState.ON, tap1.shift)
        assertEquals(5_000L, tap1.lastShiftTapAtMs)

        // 351 ms later -> slow toggle back to OFF (not LOCKED)
        val tap2 = KeyboardController.resolveShiftTap(
            mode = KeyboardMode.ENGLISH,
            shift = tap1.shift,
            devanagariAlt = tap1.devanagariAlt,
            lastShiftTapAtMs = tap1.lastShiftTapAtMs,
            nowMs = 5_351L,
            composer = composer,
            ic = ic,
        )
        assertEquals(ShiftState.OFF, tap2.shift)
        assertEquals(KeyboardController.NO_SHIFT_TAP_MS, tap2.lastShiftTapAtMs)
    }

    @Test
    fun doubleTapFromAutoShift_locksCapsLock() {
        val ic = SelectionInputConnection(initialText = "", selectionStart = 0, selectionEnd = 0)
        val composer = CompositionController(TestImeHost(ic), uptimeMillis = { 1_000L })

        val tap1 = KeyboardController.resolveShiftTap(
            mode = KeyboardMode.ENGLISH,
            shift = ShiftState.AUTO,
            devanagariAlt = false,
            lastShiftTapAtMs = KeyboardController.NO_SHIFT_TAP_MS,
            nowMs = 1_000L,
            composer = composer,
            ic = ic,
        )
        assertEquals(ShiftState.ON, tap1.shift)
        assertEquals(1_000L, tap1.lastShiftTapAtMs)

        val tap2 = KeyboardController.resolveShiftTap(
            mode = KeyboardMode.ENGLISH,
            shift = tap1.shift,
            devanagariAlt = tap1.devanagariAlt,
            lastShiftTapAtMs = tap1.lastShiftTapAtMs,
            nowMs = 1_200L,
            composer = composer,
            ic = ic,
        )
        assertEquals(ShiftState.LOCKED, tap2.shift)
    }

    @Test
    fun nativeModeShiftTap_alwaysTogglesDevanagariAltAndLeavesSelectionUntouched() {
        val ic = SelectionInputConnection(initialText = "hello world", selectionStart = 0, selectionEnd = 11)
        val composer = CompositionController(TestImeHost(ic), uptimeMillis = { 1_000L })

        val tap1 = KeyboardController.resolveShiftTap(
            mode = KeyboardMode.NATIVE,
            shift = ShiftState.OFF,
            devanagariAlt = false,
            lastShiftTapAtMs = KeyboardController.NO_SHIFT_TAP_MS,
            nowMs = 1_000L,
            composer = composer,
            ic = ic,
        )
        assertFalse(tap1.cycledSelection)
        assertTrue(tap1.devanagariAlt)
        assertEquals(ShiftState.OFF, tap1.shift)
        assertEquals("hello world", ic.text)
        assertEquals(KeyboardController.NO_SHIFT_TAP_MS, tap1.lastShiftTapAtMs)

        // Rapid second tap still toggles devanagariAlt back to false without Caps Lock
        val tap2 = KeyboardController.resolveShiftTap(
            mode = KeyboardMode.NATIVE,
            shift = tap1.shift,
            devanagariAlt = tap1.devanagariAlt,
            lastShiftTapAtMs = tap1.lastShiftTapAtMs,
            nowMs = 1_100L,
            composer = composer,
            ic = ic,
        )
        assertFalse(tap2.cycledSelection)
        assertFalse(tap2.devanagariAlt)
        assertEquals(ShiftState.OFF, tap2.shift)
        assertEquals("hello world", ic.text)
    }

    @Test
    fun sensitiveField_skipsSelectionCaseCyclingAndFallsThroughToNormalShiftToggle() {
        val ic = SelectionInputConnection(initialText = "secret", selectionStart = 0, selectionEnd = 6)
        val composer = CompositionController(TestImeHost(ic, sensitive = true), uptimeMillis = { 1_000L })

        val tap1 = KeyboardController.resolveShiftTap(
            mode = KeyboardMode.ENGLISH,
            shift = ShiftState.OFF,
            devanagariAlt = false,
            lastShiftTapAtMs = KeyboardController.NO_SHIFT_TAP_MS,
            nowMs = 1_000L,
            composer = composer,
            ic = ic,
        )
        assertFalse(tap1.cycledSelection)
        assertEquals("secret", ic.text)
        assertEquals(ShiftState.ON, tap1.shift)
    }

    private class TestImeHost(
        override val inputConnection: InputConnection?,
        private val sensitive: Boolean = false,
    ) : ImeHost {
        override val editorDescriptor: EditorDescriptor = EditorDescriptor.Text.copy(sensitive = sensitive)
        override fun performEditorAction() = Unit
        override fun hideInputView() = Unit
        override fun openSettings() = Unit
        override fun applyKeyboardHeightScale(scale: Float) = Unit
        override fun switchToNextInputMethod() = Unit
    }

    private class SelectionInputConnection(
        initialText: String,
        var selectionStart: Int,
        var selectionEnd: Int,
    ) : InputConnection {
        private val buffer = StringBuilder(initialText)
        val text: String get() = buffer.toString()

        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence {
            val end = minOf(selectionStart, selectionEnd).coerceIn(0, buffer.length)
            val start = (end - n).coerceAtLeast(0)
            return buffer.substring(start, end)
        }

        override fun getTextAfterCursor(n: Int, flags: Int): CharSequence = ""

        override fun getSelectedText(flags: Int): CharSequence? {
            if (selectionStart == selectionEnd) return null
            val a = minOf(selectionStart, selectionEnd).coerceIn(0, buffer.length)
            val b = maxOf(selectionStart, selectionEnd).coerceIn(0, buffer.length)
            return buffer.substring(a, b)
        }

        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText =
            ExtractedText().apply {
                text = buffer.toString()
                startOffset = 0
                selectionStart = this@SelectionInputConnection.selectionStart
                selectionEnd = this@SelectionInputConnection.selectionEnd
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
            selectionStart = start.coerceIn(0, buffer.length)
            selectionEnd = end.coerceIn(0, buffer.length)
            return true
        }

        override fun beginBatchEdit(): Boolean = true
        override fun endBatchEdit(): Boolean = true
        override fun getCursorCapsMode(reqModes: Int): Int = 0
        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean = false
        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean = false
        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean = true
        override fun setComposingRegion(start: Int, end: Int): Boolean = true
        override fun finishComposingText(): Boolean = true
        override fun commitCompletion(text: CompletionInfo?): Boolean = false
        override fun commitCorrection(correctionInfo: CorrectionInfo?): Boolean = false
        override fun performEditorAction(editorAction: Int): Boolean = false
        override fun performContextMenuAction(id: Int): Boolean = false
        override fun sendKeyEvent(event: KeyEvent?): Boolean = false
        override fun clearMetaKeyStates(states: Int): Boolean = false
        override fun reportFullscreenMode(enabled: Boolean): Boolean = false
        override fun performPrivateCommand(action: String?, data: Bundle?): Boolean = false
        override fun requestCursorUpdates(cursorUpdateMode: Int): Boolean = false
        override fun getHandler(): Handler? = null
        override fun closeConnection() = Unit
        override fun commitContent(inputContentInfo: InputContentInfo, flags: Int, opts: Bundle?): Boolean = false
    }
}
