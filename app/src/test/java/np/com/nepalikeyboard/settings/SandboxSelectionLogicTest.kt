package np.com.nepalikeyboard.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SandboxSelectionLogicTest {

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
}
