package np.com.nepalikeyboard.ime

import np.com.nepalikeyboard.engine.PhoneticEngine
import np.com.nepalikeyboard.engine.unicode.Devanagari
import np.com.nepalikeyboard.engine.unicode.Graphemes

/** Text a writing tool works on, with its absolute range in the document. */
internal class ToolTarget(val text: String, val start: Int, val end: Int, val selection: Boolean)

/**
 * Policy flags controlling persistence and host behavior for [KeyboardController].
 * [Sandbox] enforces strict zero-retention.
 */
internal data class ControllerPolicy(
    val recordLearning: Boolean = true,
    val recordEmojiRecents: Boolean = true,
    val observeClipboard: Boolean = true,
    val persistOneHanded: Boolean = true,
    val settingsKeyOpensLayoutPanel: Boolean = false,
) {
    companion object {
        val Live = ControllerPolicy()
        val Sandbox = ControllerPolicy(
            recordLearning = false,
            recordEmojiRecents = false,
            observeClipboard = false,
            persistOneHanded = false,
            settingsKeyOpensLayoutPanel = true,
        )
    }
}

/** Abstracts the editor surface that [KeyboardController] reads and mutates. */
internal interface EditorTarget {
    val editorDescriptor: EditorDescriptor
    val isConnected: Boolean
    val hasRomanInput: Boolean
    fun romanText(): String
    fun isDigitOnlyBuffer(): Boolean
    fun previewTransliteration(devanagariDigits: Boolean): String
    fun composingFieldText(fallbackPreview: String): String
    fun reset()
    fun clearBuffer()
    fun isExternalSelectionUpdate(): Boolean = false
    fun noteSelectionUpdate(selectionStart: Int = -1, selectionEnd: Int = -1) = Unit
    fun hasSelection(): Boolean = false
    fun deleteSelectedText(): String? = null
    fun reconcileSelection(composingStart: Int, composingEnd: Int, selectionStart: Int, selectionEnd: Int): Boolean = false
    fun invalidateMirror() = Unit
    fun typeRoman(text: String): String?
    fun backspaceRoman(): String?
    fun commitComposition(text: String?): String
    fun commitJoined(text: String): String
    fun popRecentCommitIfMatches(trailingWord: String): String?
    fun reopenComposition(word: String, roman: String): Boolean
    fun commitText(text: String, addSpaceAfter: Boolean = false, devanagariDigits: Boolean = false)
    fun replaceBeforeCaret(deleteChars: Int, replacement: String, addSpaceAfter: Boolean = false)
    fun commitUtility(replaceLeftChars: Int, replacement: String, addSpaceAfter: Boolean = true)
    fun deleteClusterAndReturn(): String?
    fun deleteBefore(count: Int)
    fun deleteClusterForward(): Boolean
    fun deleteWords(count: Int): CompositionController.DeleteWordsResult
    fun moveCursor(characters: Int): Boolean
    fun leftContextText(max: Int): String
    fun readTextBefore(count: Int): String?
    fun isAtSentenceStart(): Boolean
    fun trailingWord(text: String): String? = trailingWordOf(text)
    fun trailingAsciiWordAtCaret(): String?
    fun hasWordCharAfterCaret(): Boolean
    fun readToolTarget(): ToolTarget?
    fun replaceToolTarget(target: ToolTarget, replacement: String): Boolean
    fun undoWriteReplacement(
        startOffset: Int,
        replacementLength: Int,
        expectedReplacement: String,
        originalText: String,
    ): Boolean = false
    fun performEditorAction() = Unit
    fun hideInputView() = Unit
    fun openSettings() = Unit
    fun applyKeyboardHeightScale(scale: Float) = Unit
    fun switchToNextInputMethod() = Unit
    fun hasVoiceInputMethod(): Boolean = false
    fun switchToVoiceInputMethod() = Unit
    fun hasRecordAudioPermission(): Boolean = false
    fun requestRecordAudioPermission(onResult: (Boolean) -> Unit) = onResult(false)
}

/** Shared romanized composition state used by [CompositionController] and `SandboxEditorTarget`. */
internal class CompositionBuffer {
    val roman = StringBuilder(64)
    private val previewBuilder = StringBuilder(128)
    var composingActive = false
    var fieldText = ""
    private val recentCommits = ArrayDeque<Pair<String, String>>(16)

    val hasRomanInput: Boolean get() = roman.isNotEmpty()
    fun romanText(): String = roman.toString()
    fun isDigitOnly(): Boolean = roman.isNotEmpty() && roman.all { it in '0'..'9' }

    fun previewTransliteration(devanagariDigits: Boolean): String {
        if (roman.isEmpty()) return ""
        previewBuilder.setLength(0)
        PhoneticEngine.transliterateInto(roman, previewBuilder, devanagariDigits)
        return previewBuilder.toString()
    }

    fun composingFieldText(fallbackPreview: String): String =
        if (composingActive && fieldText.isNotEmpty()) fieldText else fallbackPreview

    fun resetField() {
        fieldText = ""
    }

    fun clear() {
        roman.setLength(0); composingActive = false; resetField()
    }

    fun clearAll() {
        clear(); recentCommits.clear()
    }

    fun clearRecentCommits() = recentCommits.clear()

    fun recordCommit(word: String, romanKey: String) {
        if (word.isEmpty() || romanKey.isEmpty()) return
        if (recentCommits.size >= 16) recentCommits.removeFirst()
        recentCommits.addLast(word to romanKey)
    }

    fun popRecentCommitIfMatches(trailingWord: String): String? {
        val last = recentCommits.lastOrNull() ?: return null
        if (last.first != trailingWord) return null
        recentCommits.removeLast()
        return last.second
    }

    fun setReopened(word: String, romanKey: String) {
        roman.setLength(0); roman.append(romanKey)
        fieldText = word
        composingActive = true
    }

    fun backspaceCodePoint(): Boolean {
        if (roman.isEmpty()) return false
        val n = if (roman.length >= 2 &&
            Character.isLowSurrogate(roman[roman.length - 1]) &&
            Character.isHighSurrogate(roman[roman.length - 2])
        ) 2 else 1
        roman.setLength(roman.length - n)
        return true
    }
}

/** Live IME target wrapping [ImeHost] and [CompositionController]. */
internal class LiveEditorTarget(
    private val host: ImeHost,
    private val composer: CompositionController = CompositionController(host),
) : EditorTarget {
    override val editorDescriptor: EditorDescriptor get() = host.editorDescriptor
    override val isConnected: Boolean get() = host.inputConnection != null
    override val hasRomanInput: Boolean get() = composer.hasRomanInput
    override fun romanText(): String = composer.romanText()
    override fun isDigitOnlyBuffer(): Boolean = composer.isDigitOnlyBuffer()
    override fun previewTransliteration(devanagariDigits: Boolean): String = composer.previewTransliteration(devanagariDigits)
    override fun composingFieldText(fallbackPreview: String): String = composer.composingFieldText(fallbackPreview)
    override fun reset() = composer.reset(host.inputConnection)
    override fun clearBuffer() = composer.clearBuffer()
    override fun isExternalSelectionUpdate(): Boolean = composer.isExternalSelectionUpdate()
    override fun noteSelectionUpdate(selectionStart: Int, selectionEnd: Int) =
        composer.noteSelectionUpdate(selectionStart, selectionEnd)
    override fun hasSelection(): Boolean =
        host.inputConnection?.let { composer.hasSelection(it) } ?: false
    override fun deleteSelectedText(): String? =
        host.inputConnection?.let { composer.deleteSelectedText(it) }
    override fun reconcileSelection(composingStart: Int, composingEnd: Int, selectionStart: Int, selectionEnd: Int): Boolean =
        composer.reconcileSelection(composingStart, composingEnd, selectionStart, selectionEnd)
    override fun invalidateMirror() = composer.invalidateMirror()
    override fun typeRoman(text: String): String? =
        host.inputConnection?.let { composer.typeRoman(it, text) }
    override fun backspaceRoman(): String? =
        host.inputConnection?.let { composer.backspaceRoman(it) }
    override fun commitComposition(text: String?): String =
        host.inputConnection?.let { composer.commitComposition(it, text) } ?: ""
    override fun commitJoined(text: String): String =
        host.inputConnection?.let { composer.commitJoined(it, text) } ?: ""
    override fun popRecentCommitIfMatches(trailingWord: String): String? = composer.popRecentCommitIfMatches(trailingWord)
    override fun reopenComposition(word: String, roman: String): Boolean =
        host.inputConnection?.let { composer.reopenComposition(it, word, roman) } ?: false
    override fun commitText(text: String, addSpaceAfter: Boolean, devanagariDigits: Boolean) {
        host.inputConnection?.let { composer.commitText(it, text, addSpaceAfter, devanagariDigits) }
    }
    override fun replaceBeforeCaret(deleteChars: Int, replacement: String, addSpaceAfter: Boolean) {
        host.inputConnection?.let { composer.replaceBeforeCaret(it, deleteChars, replacement, addSpaceAfter) }
    }
    override fun commitUtility(replaceLeftChars: Int, replacement: String, addSpaceAfter: Boolean) {
        host.inputConnection?.let { composer.commitUtility(it, replaceLeftChars, replacement, addSpaceAfter) }
    }
    override fun deleteClusterAndReturn(): String? = host.inputConnection?.let { composer.deleteClusterAndReturn(it) }
    override fun deleteBefore(count: Int) { host.inputConnection?.let { composer.deleteBefore(it, count) } }
    override fun deleteClusterForward(): Boolean = host.inputConnection?.let { composer.deleteClusterForward(it) } ?: false
    override fun deleteWords(count: Int): CompositionController.DeleteWordsResult =
        host.inputConnection?.let { composer.deleteWords(it, count) } ?: CompositionController.DeleteWordsResult(0, "")
    override fun moveCursor(characters: Int): Boolean = host.inputConnection?.let { composer.moveCursor(it, characters) } ?: false
    override fun leftContextText(max: Int): String = host.inputConnection?.let { composer.leftContextText(it, max) } ?: ""
    override fun readTextBefore(count: Int): String? = host.inputConnection?.let { composer.readTextBefore(it, count) }
    override fun isAtSentenceStart(): Boolean = host.inputConnection?.let { composer.isAtSentenceStart(it) } ?: false
    override fun trailingAsciiWordAtCaret(): String? =
        host.inputConnection?.let { composer.trailingAsciiWordAtCaret(it) }
    override fun hasWordCharAfterCaret(): Boolean =
        host.inputConnection?.let { composer.hasWordCharAfterCaret(it) } ?: false
    override fun readToolTarget(): ToolTarget? = host.inputConnection?.let { composer.readToolTarget(it) }
    override fun replaceToolTarget(target: ToolTarget, replacement: String): Boolean =
        host.inputConnection?.let { composer.replaceToolTarget(it, target, replacement) } ?: false
    override fun undoWriteReplacement(
        startOffset: Int,
        replacementLength: Int,
        expectedReplacement: String,
        originalText: String,
    ): Boolean = host.inputConnection?.let {
        composer.undoWriteReplacement(it, startOffset, replacementLength, expectedReplacement, originalText)
    } ?: false
    override fun performEditorAction() = host.performEditorAction()
    override fun hideInputView() = host.hideInputView()
    override fun openSettings() = host.openSettings()
    override fun applyKeyboardHeightScale(scale: Float) = host.applyKeyboardHeightScale(scale)
    override fun switchToNextInputMethod() = host.switchToNextInputMethod()
    override fun hasVoiceInputMethod(): Boolean = host.hasVoiceInputMethod()
    override fun switchToVoiceInputMethod() = host.switchToVoiceInputMethod()
    override fun hasRecordAudioPermission(): Boolean = host.hasRecordAudioPermission()
    override fun requestRecordAudioPermission(onResult: (Boolean) -> Unit) =
        host.requestRecordAudioPermission(onResult)
}

internal fun trailingWordOf(text: String): String? {
    var end = text.length
    while (end > 0 && !Devanagari.isWordChar(text[end - 1])) end--
    if (end == 0) return null
    val start = Graphemes.prevWordBoundary(text, end)
    return if (start < end) text.substring(start, end) else null
}

internal fun isSentenceStartText(before: String): Boolean {
    val trimmed = before.trimEnd()
    if (trimmed.isEmpty()) return true
    val last = trimmed[trimmed.length - 1]
    return last == '.' || last == '!' || last == '?' || last == '\n' ||
        last == Devanagari.DANDA || last == Devanagari.DOUBLE_DANDA || last == '\u2026'
}
