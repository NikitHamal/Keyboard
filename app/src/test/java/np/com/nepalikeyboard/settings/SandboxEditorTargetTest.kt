package np.com.nepalikeyboard.settings

import np.com.nepalikeyboard.ime.ToolTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SandboxEditorTargetTest {

    @Test
    fun romanCompositionAndCommitUpdatesSandboxState() {
        val target = SandboxEditorTarget()

        val shown = target.typeRoman("namaste")
        assertEquals("namaste", shown)
        assertTrue(target.hasRomanInput)
        assertEquals("namaste", target.romanText())
        assertEquals("नमस्ते", target.previewTransliteration(devanagariDigits = false))
        assertEquals("namaste", target.composingFieldText(""))
        // Uncommitted composition is rendered via ImeUiState.composingPreview, not sandbox.text.
        assertEquals("", target.sandbox.value.text)
        assertEquals(0, target.sandbox.value.caret)

        val committed = target.commitComposition("नमस्ते")
        assertEquals("नमस्ते", committed)
        assertFalse(target.hasRomanInput)
        assertEquals("नमस्ते", target.sandbox.value.text)
        assertEquals(6, target.sandbox.value.caret)
        assertTrue(target.sandbox.value.caretAtEnd)
    }

    @Test
    fun backspaceRomanPreservesLiteralCompositionState() {
        val target = SandboxEditorTarget()

        target.typeRoman("nepal")
        assertEquals("nepal", target.composingFieldText(""))

        val afterBackspace = target.backspaceRoman()
        assertEquals("nepa", afterBackspace)
        assertEquals("nepa", target.romanText())

        // Backspace remaining 4 chars to empty composition.
        repeat(3) { target.backspaceRoman() }
        assertEquals("", target.backspaceRoman())
        assertFalse(target.hasRomanInput)
        assertNull(target.backspaceRoman())
    }

    @Test
    fun commitJoinedRemovesSingleSpaceBeforeCaret() {
        val target = SandboxEditorTarget()
        target.commitText("राम", addSpaceAfter = true)
        assertEquals("राम ", target.sandbox.value.text)

        target.typeRoman("ko")
        target.commitJoined("को")
        assertEquals("रामको", target.sandbox.value.text)
        assertEquals("रामको".length, target.sandbox.value.caret)
    }

    @Test
    fun reopenCompositionRestoresWordAndRomanBuffer() {
        val target = SandboxEditorTarget()
        target.typeRoman("ram")
        target.commitComposition("रम")
        target.commitText(" ")

        assertEquals(" ", target.deleteClusterAndReturn())
        val roman = target.popRecentCommitIfMatches("रम")
        assertEquals("ram", roman)
        assertTrue(target.reopenComposition("रम", roman!!))
        assertEquals("", target.sandbox.value.text)
        assertEquals(0, target.sandbox.value.caret)
        assertEquals("ram", target.romanText())
        assertEquals("रम", target.composingFieldText(""))
    }

    @Test
    fun commitTextSupportsDevanagariDigitsAndReplaceBeforeCaret() {
        val target = SandboxEditorTarget()
        target.commitText("123", addSpaceAfter = false, devanagariDigits = true)
        assertEquals("१२३", target.sandbox.value.text)

        target.replaceBeforeCaret(deleteChars = 1, replacement = "४", addSpaceAfter = true)
        assertEquals("१२४ ", target.sandbox.value.text)
    }

    @Test
    fun graphemeClusterDeletionHandlesDevanagariAndEmojiSurrogatePairs() {
        val target = SandboxEditorTarget()
        target.commitText("नम🙏")
        val deletedEmoji = target.deleteClusterAndReturn()
        assertEquals("🙏", deletedEmoji)
        assertEquals("नम", target.sandbox.value.text)

        val deletedChar = target.deleteClusterAndReturn()
        assertEquals("म", deletedChar)
        assertEquals("न", target.sandbox.value.text)
    }

    @Test
    fun cursorMovementForwardDeleteAndWordDeleteWorkAtCaret() {
        val target = SandboxEditorTarget()
        target.commitText("hello world test")
        assertEquals(16, target.sandbox.value.caret)

        assertTrue(target.moveCursor(-5))
        assertEquals(11, target.sandbox.value.caret)
        assertFalse(target.sandbox.value.caretAtEnd)
        assertEquals("hello world", target.leftContextText(32))

        // Forward-delete the space after "world".
        assertTrue(target.deleteClusterForward())
        assertEquals("hello worldtest", target.sandbox.value.text)
        assertEquals(11, target.sandbox.value.caret)

        // Delete one word left of caret ("world").
        val deleted = target.deleteWords(1)
        assertEquals(1, deleted.count)
        assertEquals("world", deleted.deletedText)
        assertEquals("hello test", target.sandbox.value.text)
        assertEquals(6, target.sandbox.value.caret)
    }

    @Test
    fun readTextBeforeIncludesActiveCompositionAndSentenceStartChecks() {
        val target = SandboxEditorTarget()
        assertTrue(target.isAtSentenceStart())

        target.commitText("नमस्ते। ")
        assertTrue(target.isAtSentenceStart())

        target.typeRoman("k")
        assertEquals("नमस्ते। k", target.readTextBefore(32))
        assertEquals("नमस्ते। ", target.leftContextText(32))
        assertFalse(target.isAtSentenceStart())
    }

    @Test
    fun trailingAsciiWordAndWordCharAfterCaretWorkAtCaret() {
        val target = SandboxEditorTarget()
        target.commitText("hello guys")
        assertEquals("guys", target.trailingAsciiWordAtCaret())
        assertFalse(target.hasWordCharAfterCaret())

        assertTrue(target.moveCursor(-1))
        assertEquals("guy", target.trailingAsciiWordAtCaret())
        assertTrue(target.hasWordCharAfterCaret())
    }

    @Test
    fun toolTargetReadAndReplaceVerifiesTextHasNotChanged() {
        val target = SandboxEditorTarget()
        assertNull(target.readToolTarget())

        target.commitText("मेरो नाम राम हो")
        val read = target.readToolTarget()
        assertNotNull(read)
        assertEquals("मेरो नाम राम हो", read!!.text)
        assertEquals(0, read.start)
        assertEquals("मेरो नाम राम हो".length, read.end)

        // Stale target is rejected.
        val stale = ToolTarget("अर्कै पाठ", 0, 9, selection = false)
        assertFalse(target.replaceToolTarget(stale, "नयाँ"))

        assertTrue(target.replaceToolTarget(read, "मेरो नाम राम हो।"))
        assertEquals("मेरो नाम राम हो।", target.sandbox.value.text)
        assertEquals("मेरो नाम राम हो।".length, target.sandbox.value.caret)
    }

    @Test
    fun clearDropsTextCaretAndRomanBuffer() {
        val target = SandboxEditorTarget()
        target.commitText("नमस्ते ")
        target.typeRoman("nepal")

        target.clear()
        assertEquals("", target.sandbox.value.text)
        assertEquals(0, target.sandbox.value.caret)
        assertFalse(target.hasRomanInput)
        assertEquals("", target.romanText())
    }
}
