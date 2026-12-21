package np.com.nepalikeyboard.settings

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import np.com.nepalikeyboard.engine.unicode.Devanagari
import np.com.nepalikeyboard.engine.unicode.Graphemes
import np.com.nepalikeyboard.ime.CompositionBuffer
import np.com.nepalikeyboard.ime.CompositionController
import np.com.nepalikeyboard.ime.EditorDescriptor
import np.com.nepalikeyboard.ime.EditorTarget
import np.com.nepalikeyboard.ime.ToolTarget
import np.com.nepalikeyboard.ime.isSentenceStartText

/** What the sandbox exposes to its screen. */
@Immutable
data class SandboxState(
    val text: String = "",
    val caret: Int = 0,
) {
    /** The cluster the caret sits after, used for the caret marker. */
    val caretAtEnd: Boolean get() = text.length == caret
}

/**
 * In-memory [EditorTarget] backing the Settings typing sandbox.
 * Committed text lives in [text] with caret [caret]; active composition lives in [comp].
 */
internal class SandboxEditorTarget(
    override val editorDescriptor: EditorDescriptor = EditorDescriptor.Text,
) : EditorTarget {

    private val text = StringBuilder(128)
    private var caret = 0
    private val comp = CompositionBuffer()

    private val _sandbox = MutableStateFlow(SandboxState())
    val sandbox: StateFlow<SandboxState> = _sandbox.asStateFlow()

    override val isConnected: Boolean = true
    override val hasRomanInput: Boolean get() = comp.hasRomanInput
    override fun romanText(): String = comp.romanText()
    override fun isDigitOnlyBuffer(): Boolean = comp.isDigitOnly()
    override fun previewTransliteration(devanagariDigits: Boolean): String = comp.previewTransliteration(devanagariDigits)
    override fun composingFieldText(fallbackPreview: String): String = comp.composingFieldText(fallbackPreview)
    override fun reset() = comp.clearAll()
    override fun clearBuffer() = comp.clear()
    override fun popRecentCommitIfMatches(trailingWord: String): String? = comp.popRecentCommitIfMatches(trailingWord)

    override fun typeRoman(text: String): String? {
        if (text.isEmpty()) return null
        if (comp.roman.length + text.length > MAX_BUFFER) commitComposition(comp.romanText())
        comp.roman.append(text)
        return renderRoman()
    }

    override fun backspaceRoman(): String? {
        if (!comp.backspaceCodePoint()) return null
        if (comp.roman.isEmpty()) { comp.clear(); return "" }
        return renderRoman()
    }

    override fun commitComposition(text: String?): String {
        val r = comp.romanText()
        val payload = text ?: comp.fieldText.ifEmpty { r }
        comp.clear()
        if (payload.isNotEmpty()) { insert(payload); comp.recordCommit(payload, r); emitSandbox() }
        return payload
    }

    override fun commitJoined(text: String): String {
        val r = comp.romanText()
        comp.clear()
        val p = caret.coerceIn(0, this.text.length)
        if (p >= 2 && this.text[p - 1] == ' ' && this.text[p - 2] != ' ') { this.text.deleteCharAt(p - 1); caret = p - 1 }
        insert(text); comp.recordCommit(text, r); emitSandbox()
        return text
    }

    override fun reopenComposition(word: String, roman: String): Boolean {
        if (word.isEmpty() || roman.isEmpty() || caret < word.length) return false
        if (text.substring(caret - word.length, caret) != word) return false
        text.delete(caret - word.length, caret); caret -= word.length
        comp.setReopened(word, roman); emitSandbox()
        return true
    }

    override fun commitText(text: String, addSpaceAfter: Boolean, devanagariDigits: Boolean) {
        if (text.isEmpty()) return
        comp.clear()
        val payload = if (devanagariDigits && text.any { it in '0'..'9' }) Devanagari.digitsToDevanagari(text) else text
        insert(payload)
        if (addSpaceAfter) insert(" ")
        emitSandbox()
    }

    override fun replaceBeforeCaret(deleteChars: Int, replacement: String, addSpaceAfter: Boolean) {
        if (replacement.isEmpty() && deleteChars <= 0) return
        comp.clear()
        val n = deleteChars.coerceIn(0, caret)
        if (n > 0) { text.delete(caret - n, caret); caret -= n }
        if (replacement.isNotEmpty()) insert(replacement)
        if (addSpaceAfter) insert(" ")
        emitSandbox()
    }

    override fun commitUtility(replaceLeftChars: Int, replacement: String, addSpaceAfter: Boolean) {
        comp.clear()
        val n = replaceLeftChars.coerceIn(0, caret)
        if (n > 0) { text.delete(caret - n, caret); caret -= n }
        if (replacement.isNotEmpty()) insert(replacement)
        if (addSpaceAfter) insert(" ")
        emitSandbox()
    }

    override fun deleteClusterAndReturn(): String? {
        if (caret <= 0 || text.isEmpty()) return null
        val before = text.substring(0, caret)
        val boundary = Graphemes.prevBoundary(before, before.length)
        val start = if (boundary >= caret) caret - 1 else boundary
        if (start < 0) return null
        val deleted = text.substring(start, caret)
        text.delete(start, caret); caret = start; emitSandbox()
        return deleted
    }

    override fun deleteBefore(count: Int) {
        val n = count.coerceIn(0, caret)
        if (n <= 0) return
        text.delete(caret - n, caret); caret -= n; emitSandbox()
    }

    override fun deleteClusterForward(): Boolean {
        if (caret >= text.length) return false
        val boundary = Graphemes.nextBoundary(text.substring(caret), 0)
        val count = if (boundary <= 0) 1 else boundary
        text.delete(caret, (caret + count).coerceAtMost(text.length)); emitSandbox()
        return true
    }

    override fun deleteWords(count: Int): CompositionController.DeleteWordsResult {
        if (count <= 0 || caret <= 0) return CompositionController.DeleteWordsResult(0, "")
        val originalCaret = caret
        var cursor = caret
        var consumed = 0
        while (consumed < count && cursor > 0) {
            val next = Graphemes.prevWordBoundary(text.substring(0, cursor), cursor)
            if (next >= cursor) break
            cursor = next
            consumed++
        }
        if (consumed == 0) return CompositionController.DeleteWordsResult(0, "")
        val deletedText = text.substring(cursor, originalCaret)
        text.delete(cursor, originalCaret)
        caret = cursor
        emitSandbox()
        return CompositionController.DeleteWordsResult(consumed, deletedText)
    }

    override fun moveCursor(characters: Int): Boolean {
        if (characters == 0) return false
        val next = (caret + characters).coerceIn(0, text.length)
        if (next == caret) return false
        caret = next; emitSandbox()
        return true
    }

    override fun leftContextText(max: Int): String {
        val end = caret.coerceIn(0, text.length)
        return text.substring((end - max).coerceAtLeast(0), end)
    }

    override fun readTextBefore(count: Int): String {
        val field = if (comp.composingActive) comp.fieldText else ""
        val committedLen = caret.coerceIn(0, text.length)
        val total = committedLen + field.length
        if (total <= count) return text.substring(0, committedLen) + field
        val from = total - count
        return if (from >= committedLen) field.substring(from - committedLen)
        else text.substring(from, committedLen) + field
    }

    override fun isAtSentenceStart(): Boolean = isSentenceStartText(readTextBefore(CAPITALIZATION_LOOKBACK))

    override fun trailingAsciiWordAtCaret(): String? =
        CompositionController.trailingAsciiWord(readTextBefore(PREVIOUS_WORD_LOOKBACK))

    override fun hasWordCharAfterCaret(): Boolean {
        if (caret < 0 || caret >= text.length) return false
        val c = text[caret]
        return c in 'a'..'z' || c in 'A'..'Z' || Devanagari.isDevanagariBlock(c)
    }

    override fun readToolTarget(): ToolTarget? {
        val s = text.toString()
        return if (s.isBlank() || s.length > TOOL_MAX_CHARS) null else ToolTarget(s, 0, s.length, selection = false)
    }

    override fun replaceToolTarget(target: ToolTarget, replacement: String): Boolean {
        if (text.length != target.end || text.toString() != target.text) return false
        reset(); text.setLength(0); text.append(replacement); caret = text.length; emitSandbox()
        return true
    }

    override fun undoWriteReplacement(
        startOffset: Int,
        replacementLength: Int,
        expectedReplacement: String,
        originalText: String,
    ): Boolean {
        if (startOffset < 0 || replacementLength < 0) return false
        val endOffset = startOffset + replacementLength
        if (endOffset > text.length) return false
        if (text.substring(startOffset, endOffset) != expectedReplacement) return false
        reset()
        text.replace(startOffset, endOffset, originalText)
        caret = startOffset + originalText.length
        emitSandbox()
        return true
    }

    /** Drops the ephemeral buffer and resets the caret. */
    fun clear() {
        reset(); text.setLength(0); caret = 0; emitSandbox()
    }

    private fun renderRoman(): String {
        val shown = comp.romanText()
        comp.fieldText = shown
        comp.composingActive = true
        return shown
    }

    private fun insert(value: String) {
        if (value.isEmpty()) return
        val pos = caret.coerceIn(0, text.length)
        text.insert(pos, value); caret = pos + value.length
    }

    private fun emitSandbox() {
        val next = SandboxState(text = text.toString(), caret = caret)
        if (next != _sandbox.value) _sandbox.value = next
    }

    private companion object {
        const val MAX_BUFFER = 128
        const val CAPITALIZATION_LOOKBACK = 16
        const val PREVIOUS_WORD_LOOKBACK = 64
        const val TOOL_MAX_CHARS = 20_000
    }
}
