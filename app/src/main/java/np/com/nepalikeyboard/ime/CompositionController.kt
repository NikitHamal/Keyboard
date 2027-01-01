package np.com.nepalikeyboard.ime

import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import java.util.Locale
import np.com.nepalikeyboard.engine.PhoneticEngine
import np.com.nepalikeyboard.engine.unicode.Devanagari
import np.com.nepalikeyboard.engine.unicode.Graphemes

/** What the IME service exposes to the controller. */
interface ImeHost {
    /** Current connection of the focused editor, or null while none is focused. */
    val inputConnection: InputConnection?

    val editorDescriptor: EditorDescriptor

    /** `performEditorAction` for the action the editor asked for. */
    fun performEditorAction()

    /** `requestHideSelf(0)` with the right flags. */
    fun hideInputView()

    /** Launches the settings activity. */
    fun openSettings()

    /** Launches the settings activity directly on the Voice Settings screen. */
    fun openVoiceSettings() = openSettings()

    /** Applies a new keyboard height scale to the input view. */
    fun applyKeyboardHeightScale(scale: Float)

    /** Switches to the next input method (system picker when only one is enabled). */
    fun switchToNextInputMethod()

    /** True when at least one enabled system IME exposes a voice subtype. */
    fun hasVoiceInputMethod(): Boolean = false

    /** Switches directly to an enabled system voice IME subtype, falling back to the picker. */
    fun switchToVoiceInputMethod() = Unit

    /** True when the app holds `android.permission.RECORD_AUDIO` for on-device voice typing. */
    fun hasRecordAudioPermission(): Boolean = false

    /** Launches the transparent runtime permission prompt and reports the result to [onResult]. */
    fun requestRecordAudioPermission(
        onResult: (np.com.nepalikeyboard.asr.VoicePermissionResult) -> Unit,
    ) = onResult(np.com.nepalikeyboard.asr.VoicePermissionResult(granted = false))

    /** Opens Android App Details settings for this package. */
    fun openAppSettings() = Unit
}

/**
 * Owns everything that mutates the editor through `InputConnection`.
 *
 * Invariants enforced here
 * ------------------------
 * 1. **Composing text is the single source of truth in the field.** In
 *    romanized mode the *roman* buffer is the source of truth and the Devanagari
 *    preview is always re-rendered from it, so deleting, switching scripts or
 *    re-rendering can never desynchronise the two.
 * 2. **Every delete is grapheme-cluster aligned.** Surrogate pairs (emoji) and
 *    Devanagari clusters (म + ा + त + ् + र) are never split, because
 *    `deleteSurroundingText` counts UTF-16 units.
 * 3. **Sensitive fields are literal-only.** No composition, no learning, no
 *    candidates; the caller guarantees the same for suggestions.
 * 4. **Reusable scratch buffers.** The roman buffer and the transliteration
 *    builder are reused across keystrokes; the only allocation on the hot path
 *    is the immutable String handed to the UI and the candidate worker.
 */
internal class CompositionController(
    private val host: ImeHost,
    private val uptimeMillis: () -> Long = SystemClock::uptimeMillis,
    private val keyEventDispatcher: (InputConnection, KeyEventSpec) -> Boolean = ::dispatchKeyEventToConnection,
) {

    /** Case states cycled by [cycleSelectedTextCase] on selected Latin text. */
    internal enum class SelectionCase {
        LOWERCASE,
        TITLE_CASE,
        UPPERCASE,
    }

    /** Lightweight key-event payload so JVM tests can assert action, keyCode, and metaState. */
    internal data class KeyEventSpec(
        val action: Int,
        val keyCode: Int,
        val metaState: Int = 0,
        val eventTime: Long = 0L,
    )

    private val buffer = StringBuilder(INITIAL_BUFFER)
    private val previewBuilder = StringBuilder(INITIAL_BUFFER * 2)
    private val extractedRequest by lazy(LazyThreadSafetyMode.NONE) {
        ExtractedTextRequest().also {
            it.flags = 0
            it.hintMaxChars = EXTRACT_HINT_CHARS
            it.hintMaxLines = 1
        }
    }

    private var composingActive = false

    // -----------------------------------------------------------------------
    // Left-of-caret text mirror
    // -----------------------------------------------------------------------
    //
    // `getTextBeforeCursor` is a *blocking* binder call into the app being typed in; on a busy editor (WebView,
    // chat apps, big documents) it routinely takes 5-50 ms and it used to run on every word start, every shift
    // refresh and every backspace. All writes go through this class, so it keeps a mirror of the text before the
    // caret (excluding our composing region) and serves every read from memory. The mirror is filled by one real
    // read, kept in sync by our own edits, and dropped whenever the editor might have changed behind our back
    // (focus change, caret moved by the user, composition dropped, Enter action, cursor glide).
    private val leftMirror = StringBuilder(MIRROR_MAX * 2)
    private var mirrorValid = false
    private var mirrorComplete = false
    private var lastSelfEditAt = 0L
    private var hasActiveSelection = false
    private var selectionStart = -1
    private var selectionEnd = -1

    private fun clearSelectionTracking() {
        hasActiveSelection = false
        selectionStart = -1
        selectionEnd = -1
    }

    fun invalidateMirror() {
        mirrorValid = false
        mirrorComplete = false
        leftMirror.setLength(0)
    }

    /** True when the current selection callback is outside our recent self-edit window (user/app moved the caret). */
    fun isExternalSelectionUpdate(): Boolean = uptimeMillis() - lastSelfEditAt > SELF_EDIT_WINDOW_MS

    /** Called for every `onUpdateSelection`: an update long after our last edit is the user/app moving the caret. */
    fun noteSelectionUpdate(selectionStart: Int = -1, selectionEnd: Int = -1) {
        if (selectionStart >= 0 && selectionEnd >= 0) {
            this.selectionStart = selectionStart
            this.selectionEnd = selectionEnd
            hasActiveSelection = selectionStart != selectionEnd
        } else {
            this.selectionStart = -1
            this.selectionEnd = -1
        }
        if (mirrorValid && (hasActiveSelection || isExternalSelectionUpdate())) invalidateMirror()
    }

    /** True when the editor currently has a non-empty text selection. */
    fun hasSelection(ic: InputConnection): Boolean {
        val selected = try {
            ic.getSelectedText(0)
        } catch (_: RuntimeException) {
            null
        }
        if (!selected.isNullOrEmpty()) return true
        return hasActiveSelection
    }

    private fun touched() {
        lastSelfEditAt = uptimeMillis()
    }

    private fun mirrorAppend(text: String) {
        if (!mirrorValid) return
        leftMirror.append(text)
        if (leftMirror.length > MIRROR_MAX * 2) {
            leftMirror.delete(0, leftMirror.length - MIRROR_MAX)
            mirrorComplete = false
        }
    }

    private fun mirrorDeleteLast(count: Int) {
        if (!mirrorValid) return
        val n = minOf(count, leftMirror.length)
        leftMirror.setLength(leftMirror.length - n)
        if (n < count) invalidateMirror()
    }

    private fun ensureMirror(ic: InputConnection): Boolean {
        if (mirrorValid) return true
        val raw = try {
            ic.getTextBeforeCursor(MIRROR_MAX, 0)?.toString()
        } catch (_: RuntimeException) {
            null
        } ?: return false
        val field = if (composingActive) fieldText else ""
        val stripped = if (field.isNotEmpty() && raw.endsWith(field)) raw.substring(0, raw.length - field.length) else raw
        leftMirror.setLength(0)
        leftMirror.append(stripped)
        mirrorValid = true
        mirrorComplete = raw.length < MIRROR_MAX
        return true
    }

    /** Text before the caret *outside* our composing region (the context the language model should see). */
    fun leftContextText(ic: InputConnection, max: Int): String {
        if (!ensureMirror(ic)) return ""
        val len = leftMirror.length
        return if (len <= max) leftMirror.toString() else leftMirror.substring(len - max)
    }

    /**
     * Atomically replaces [oldWord] immediately preceding [trailingText] before the caret with
     * [newWord], keeping the left-context mirror in sync. Used for 1-word retrospective homograph
     * disambiguation on auto-committed words. Returns true if the replacement was applied.
     */
    fun replaceWordBeforeCaret(
        ic: InputConnection,
        oldWord: String,
        newWord: String,
        trailingText: String,
    ): Boolean {
        if (oldWord.isEmpty() || newWord.isEmpty() || oldWord == newWord) return false
        if (composingActive) return false
        val expectedSuffix = oldWord + trailingText
        if (!ensureMirror(ic)) return false
        if (leftMirror.length < expectedSuffix.length) return false
        val start = leftMirror.length - expectedSuffix.length
        for (i in expectedSuffix.indices) {
            if (leftMirror[start + i] != expectedSuffix[i]) return false
        }
        val replacement = newWord + trailingText
        touched()
        val ok = try {
            ic.beginBatchEdit()
            try {
                ic.deleteSurroundingText(expectedSuffix.length, 0)
                ic.commitText(replacement, 1)
                true
            } finally {
                ic.endBatchEdit()
            }
        } catch (_: RuntimeException) {
            invalidateMirror()
            false
        }
        if (ok) {
            mirrorDeleteLast(expectedSuffix.length)
            mirrorAppend(replacement)
        }
        return ok
    }

    /** True while the editor holds an active composing region of ours. */
    val hasComposition: Boolean get() = composingActive

    val romanLength: Int get() = buffer.length

    val hasRomanInput: Boolean get() = buffer.length > 0

    /** Immutable snapshot of the roman buffer for the UI and candidate worker. */
    fun romanText(): String = buffer.toString()

    fun isDigitOnlyBuffer(): Boolean {
        if (buffer.isEmpty()) return false
        for (index in buffer.indices) {
            if (buffer[index] !in '0'..'9') return false
        }
        return true
    }

    // -----------------------------------------------------------------------
    // Lifecycle
    // -----------------------------------------------------------------------

    /** Drops any composition (editor switch, input view hidden, mode switch). */
    fun reset(ic: InputConnection?) {
        if (composingActive) {
            try {
                ic?.finishComposingText()
            } catch (_: RuntimeException) {
                // The editor may already be gone; nothing to clean up.
            }
        }
        composingActive = false
        clearSelectionTracking()
        buffer.setLength(0)
        resetField()
        recentCommits.clear()
        invalidateMirror()
    }

    private fun resetField() {
        fieldText = ""
    }

    /**
     * Recent `(committedWord, romanBuffer)` pairs so backspacing a trailing space restores the word's composition.
     */
    private val recentCommits = ArrayDeque<Pair<String, String>>(16)

    private fun recordCommit(word: String, roman: String) {
        if (word.isEmpty() || roman.isEmpty()) return
        if (recentCommits.size >= 16) recentCommits.removeFirst()
        recentCommits.addLast(word to roman)
    }

    fun popRecentCommitIfMatches(trailingWord: String): String? {
        val last = recentCommits.lastOrNull() ?: return null
        if (last.first != trailingWord) return null
        recentCommits.removeLast()
        return last.second
    }

    private var lastReopenAt = 0L

    fun reopenComposition(
        ic: InputConnection,
        word: String,
        roman: String,
        composingText: String = word,
    ): Boolean {
        if (word.isEmpty() || roman.isEmpty() || composingText.isEmpty()) return false
        return try {
            var deleted = false
            var setOk = false
            ic.beginBatchEdit()
            try {
                deleted = ic.deleteSurroundingText(word.length, 0)
                if (deleted) {
                    setOk = ic.setComposingText(composingText, 1)
                    if (!setOk) {
                        ic.commitText(word, 1)
                    }
                }
            } finally {
                ic.endBatchEdit()
            }
            if (!deleted || !setOk) {
                invalidateMirror()
                return false
            }
            val now = uptimeMillis()
            lastSelfEditAt = now
            lastReopenAt = now
            mirrorDeleteLast(word.length)
            buffer.setLength(0)
            buffer.append(roman)
            fieldText = composingText
            composingActive = true
            true
        } catch (_: RuntimeException) {
            invalidateMirror()
            false
        }
    }

    /**
     * Called from `onUpdateSelection`. When the framework reports that our
     * composing region vanished (the app rewrote the text, the user moved the
     * caret out of the composition), the roman buffer is stale and must be
     * dropped so the next keystroke starts a clean word instead of corrupting
     * what is already on screen.
     */
    fun reconcileSelection(composingStart: Int, composingEnd: Int, selectionStart: Int, selectionEnd: Int): Boolean {
        if (!composingActive) return false
        val compositionGone = composingStart < 0 || composingEnd < 0
        if (compositionGone) {
            // An async onUpdateSelection(-1, -1) from the prior Space commit can arrive right after
            // reopenComposition() sets a new composing span. Ignore that stale callback during the
            // brief grace window when there is no active range selection.
            if (selectionStart == selectionEnd && uptimeMillis() - lastReopenAt <= REOPEN_GRACE_MS) {
                return false
            }
            composingActive = false
            buffer.setLength(0)
            resetField()
            invalidateMirror()
            return true
        }
        // Any selection outside the composing region means the caret was moved
        // (or the text was edited) underneath us.
        val outside = selectionStart < composingStart || selectionEnd > composingEnd
        if (outside) {
            composingActive = false
            buffer.setLength(0)
            resetField()
            recentCommits.clear()
            invalidateMirror()
            return true
        }
        return false
    }

    // -----------------------------------------------------------------------
    // Romanized (phonetic) input
    // -----------------------------------------------------------------------

    /** Appends a roman character and updates the composing region with the literal Roman text. */
    fun typeRoman(ic: InputConnection, text: String): String? {
        if (text.isEmpty()) return null
        if (buffer.length + text.length > MAX_BUFFER) {
            // Extremely long uncommitted word: flush instead of growing forever.
            commitComposition(ic, buffer.toString())
        }
        buffer.append(text)
        return renderRoman(ic)
    }

    /** Removes one roman code point. Returns the remaining Roman text, or empty string when cleared. */
    fun backspaceRoman(ic: InputConnection): String? {
        if (buffer.isEmpty()) return null
        val deleteCount = if (buffer.length >= 2 &&
            Character.isLowSurrogate(buffer[buffer.length - 1]) &&
            Character.isHighSurrogate(buffer[buffer.length - 2])
        ) {
            2
        } else {
            1
        }
        buffer.setLength(buffer.length - deleteCount)
        if (buffer.isEmpty()) {
            try {
                ic.setComposingText("", 1)
                ic.finishComposingText()
                touched()
            } catch (_: RuntimeException) {
            }
            composingActive = false
            resetField()
            return ""
        }
        return renderRoman(ic)
    }

    /** Transliteration of the current buffer without touching the editor. */
    fun previewTransliteration(devanagariDigits: Boolean): String {
        if (buffer.isEmpty()) return ""
        previewBuilder.setLength(0)
        PhoneticEngine.transliterateInto(buffer, previewBuilder, devanagariDigits)
        return previewBuilder.toString()
    }

    /**
     * What the composing region currently shows. Kept as literal Roman text while typing so the editor is
     * only replaced with Devanagari when the user presses Space or selects a suggestion.
     */
    private var fieldText: String = ""

    /** Exactly what the composing region currently shows. */
    fun composingFieldText(fallbackPreview: String): String =
        if (composingActive && fieldText.isNotEmpty()) fieldText else fallbackPreview

    private fun renderRoman(ic: InputConnection): String {
        val shown = buffer.toString()
        try {
            if (shown != fieldText || !composingActive) ic.setComposingText(shown, 1)
            touched()
            clearSelectionTracking()
            fieldText = shown
            composingActive = true
        } catch (_: RuntimeException) {
            composingActive = false
        }
        return shown
    }

    /**
     * Ends the composition, replacing it with [text] when provided.
     * Returns the text that was actually committed (may be empty).
     */
    fun commitComposition(ic: InputConnection, text: String?, addSpaceAfter: Boolean = false): String {
        val roman = buffer.toString()
        val payload = text ?: fieldText.ifEmpty { roman }
        buffer.setLength(0)
        composingActive = false
        clearSelectionTracking()
        resetField()
        if (payload.isNotEmpty() || addSpaceAfter) {
            try {
                // commitText replaces the composing region in place; finishComposingText first would leave the
                // old composing text behind and the payload would be appended after it (duplicated words).
                if (addSpaceAfter && payload.isNotEmpty()) {
                    ic.beginBatchEdit()
                    try {
                        ic.commitText(payload, 1)
                        ic.commitText(" ", 1)
                    } finally {
                        ic.endBatchEdit()
                    }
                    touched()
                    mirrorAppend(payload)
                    mirrorAppend(" ")
                    recordCommit(payload, roman)
                } else if (payload.isNotEmpty()) {
                    ic.commitText(payload, 1)
                    touched()
                    mirrorAppend(payload)
                    recordCommit(payload, roman)
                } else {
                    ic.commitText(" ", 1)
                    touched()
                    mirrorAppend(" ")
                }
            } catch (_: RuntimeException) {
                invalidateMirror()
                return payload
            }
        }
        return payload
    }

    // -----------------------------------------------------------------------
    // Literal input (English, Devanagari layouts, digits, emoji)
    // -----------------------------------------------------------------------

    fun commitText(ic: InputConnection, text: String, addSpaceAfter: Boolean = false, devanagariDigits: Boolean = false) {
        if (text.isEmpty()) return
        buffer.setLength(0)
        composingActive = false
        clearSelectionTracking()
        resetField()
        val payload = when {
            devanagariDigits && text.any { it in '0'..'9' } -> Devanagari.digitsToDevanagari(text)
            else -> text
        }
        try {
            if (addSpaceAfter) {
                ic.commitText(payload, 1)
                ic.commitText(" ", 1)
                touched()
                mirrorAppend(payload)
                mirrorAppend(" ")
            } else {
                ic.commitText(payload, 1)
                touched()
                mirrorAppend(payload)
            }
        } catch (_: RuntimeException) {
            // Editor went away between keystrokes.
            invalidateMirror()
        }
    }

    // -----------------------------------------------------------------------
    // Deletion (grapheme aware)
    // -----------------------------------------------------------------------

    /**
     * Deletes the editor's active selection if any.
     *
     * On Android `InputConnection`, `deleteSurroundingText` deletes characters
     * *excluding* the selection, and `getTextBeforeCursor` is empty when the
     * selection starts at index 0. Replacing the selection with `commitText("", 1)`
     * deletes the selected range cleanly across all editors.
     *
     * Returns the deleted selected text (or `""` if the editor reported a
     * selection via `onUpdateSelection` but returned null from `getSelectedText`),
     * or `null` when nothing was selected.
     */
    fun deleteSelectedText(ic: InputConnection): String? {
        val selected = try {
            ic.getSelectedText(0)?.toString()
        } catch (_: RuntimeException) {
            null
        }
        if (selected != null && selected.isEmpty()) {
            // Editor explicitly reported an empty selection; clear stale tracking so Backspace falls through.
            clearSelectionTracking()
            return null
        }
        if (selected == null) {
            if (!hasActiveSelection) return null
            // Verify with ExtractedText when available so a stale hasActiveSelection does not turn
            // Backspace into a no-op commitText("", 1) on editors that missed a selection collapse.
            val extracted = try {
                ic.getExtractedText(extractedRequest, 0)
            } catch (_: RuntimeException) {
                null
            }
            if (extracted != null && extracted.selectionStart >= 0 && extracted.selectionStart == extracted.selectionEnd) {
                clearSelectionTracking()
                return null
            }
        }
        val hadComposition = composingActive
        buffer.setLength(0)
        composingActive = false
        resetField()
        recentCommits.clear()
        return try {
            if (hadComposition) {
                ic.finishComposingText()
            }
            ic.commitText("", 1)
            touched()
            clearSelectionTracking()
            invalidateMirror()
            selected ?: ""
        } catch (_: RuntimeException) {
            clearSelectionTracking()
            invalidateMirror()
            null
        }
    }

    /**
     * Cycles the capitalization of the currently selected Latin text across
     * `lowercase -> Title Case -> UPPERCASE -> lowercase` in a single batch edit,
     * preserving the active selection range when valid bounds are available.
     *
     * Returns `false` in sensitive fields, when nothing is selected, or when the
     * selected text contains no cased letters (e.g. Devanagari, digits, or punctuation).
     */
    fun cycleSelectedTextCase(
        ic: InputConnection,
        onCaseApplied: (SelectionCase) -> Unit = {},
    ): Boolean {
        if (host.editorDescriptor.sensitive) return false
        val selected = try {
            ic.getSelectedText(0)?.toString()
        } catch (_: RuntimeException) {
            null
        }
        if (selected != null && selected.isEmpty()) {
            clearSelectionTracking()
            return false
        }
        if (selected.isNullOrEmpty()) return false

        val cycled = nextCasedText(selected) ?: return false
        val restoreStart = resolveSelectionStart(ic)

        val hadComposition = composingActive
        buffer.setLength(0)
        composingActive = false
        resetField()
        recentCommits.clear()

        val applied = try {
            ic.beginBatchEdit()
            if (hadComposition) {
                ic.finishComposingText()
            }
            ic.commitText(cycled.first, 1)
            if (restoreStart >= 0) {
                val restoreEnd = restoreStart + cycled.first.length
                ic.setSelection(restoreStart, restoreEnd)
                selectionStart = restoreStart
                selectionEnd = restoreEnd
                hasActiveSelection = restoreStart != restoreEnd
            } else {
                clearSelectionTracking()
            }
            touched()
            true
        } catch (_: RuntimeException) {
            clearSelectionTracking()
            false
        } finally {
            try {
                ic.endBatchEdit()
            } catch (_: RuntimeException) {
                // Editor connection may have closed mid-edit; nothing further to unwind.
            }
            invalidateMirror()
        }
        if (applied) {
            onCaseApplied(cycled.second)
        }
        return applied
    }

    private fun resolveSelectionStart(ic: InputConnection): Int {
        val extracted = try {
            ic.getExtractedText(extractedRequest, 0)
        } catch (_: RuntimeException) {
            null
        }
        if (extracted != null &&
            extracted.selectionStart >= 0 &&
            extracted.selectionEnd >= 0 &&
            extracted.selectionStart != extracted.selectionEnd
        ) {
            val absoluteStart = extracted.startOffset + minOf(extracted.selectionStart, extracted.selectionEnd)
            if (absoluteStart >= 0) return absoluteStart
        }
        if (selectionStart >= 0 && selectionEnd >= 0 && selectionStart != selectionEnd) {
            return minOf(selectionStart, selectionEnd)
        }
        return -1
    }

    private fun nextCasedText(selected: String): Pair<String, SelectionCase>? {
        var hasCasedLetter = false
        for (i in selected.indices) {
            val ch = selected[i]
            if (ch.isLowerCase() || ch.isUpperCase() || ch.isTitleCase()) {
                hasCasedLetter = true
                break
            }
        }
        if (!hasCasedLetter) return null

        val lower = selected.lowercase(Locale.ROOT)
        val upper = selected.uppercase(Locale.ROOT)
        if (lower == upper) return null
        val title = toTitleCase(selected)

        return when {
            selected == lower -> if (title != selected) title to SelectionCase.TITLE_CASE else upper to SelectionCase.UPPERCASE
            selected == upper -> lower to SelectionCase.LOWERCASE
            selected == title -> upper to SelectionCase.UPPERCASE
            else -> if (title != selected) title to SelectionCase.TITLE_CASE else upper to SelectionCase.UPPERCASE
        }
    }

    private fun toTitleCase(text: String): String {
        val out = StringBuilder(text.length)
        var startOfWord = true
        for (i in text.indices) {
            val ch = text[i]
            if (ch.isLowerCase() || ch.isUpperCase() || ch.isTitleCase()) {
                out.append(if (startOfWord) ch.uppercaseChar() else ch.lowercaseChar())
                startOfWord = false
            } else {
                out.append(ch)
                val isInternalApostrophe = (ch == '\'' || ch == '’') && !startOfWord
                if (!isInternalApostrophe) {
                    startOfWord = !ch.isLetterOrDigit()
                }
            }
        }
        return out.toString()
    }

    /** Replaces [deleteChars] left of the caret and commits [replacement] in one batch edit. */
    fun replaceBeforeCaret(ic: InputConnection, deleteChars: Int, replacement: String, addSpaceAfter: Boolean = false) {
        if (replacement.isEmpty() && deleteChars <= 0) return
        buffer.setLength(0)
        composingActive = false
        clearSelectionTracking()
        resetField()
        try {
            ic.beginBatchEdit()
            try {
                if (deleteChars > 0) {
                    ic.deleteSurroundingText(deleteChars, 0)
                    mirrorDeleteLast(deleteChars)
                }
                if (replacement.isNotEmpty()) {
                    ic.commitText(replacement, 1)
                    mirrorAppend(replacement)
                }
                if (addSpaceAfter) {
                    ic.commitText(" ", 1)
                    mirrorAppend(" ")
                }
            } finally {
                ic.endBatchEdit()
            }
            touched()
        } catch (_: RuntimeException) {
            invalidateMirror()
        }
    }

    /**
     * Commits a utility chip replacement: clears any active composing region, deletes
     * [replaceLeftChars] UTF-16 characters immediately left of it, and inserts [replacement]
     * in one batch edit without recording it as a learned/reopenable roman commit.
     */
    fun commitUtility(
        ic: InputConnection,
        replaceLeftChars: Int,
        replacement: String,
        addSpaceAfter: Boolean = true,
    ) {
        val hadComposition = composingActive
        buffer.setLength(0)
        composingActive = false
        clearSelectionTracking()
        resetField()
        try {
            ic.beginBatchEdit()
            try {
                if (hadComposition) {
                    ic.setComposingText("", 1)
                }
                if (replaceLeftChars > 0) {
                    ic.deleteSurroundingText(replaceLeftChars, 0)
                    mirrorDeleteLast(replaceLeftChars)
                }
                if (replacement.isNotEmpty()) {
                    ic.commitText(replacement, 1)
                    mirrorAppend(replacement)
                }
                if (addSpaceAfter) {
                    ic.commitText(" ", 1)
                    mirrorAppend(" ")
                }
            } finally {
                ic.endBatchEdit()
            }
            touched()
        } catch (_: RuntimeException) {
            invalidateMirror()
        }
    }
    /** Deletes one grapheme cluster and returns the deleted text, or null if nothing was deleted. */
    fun deleteClusterAndReturn(ic: InputConnection): String? {
        var before = readTextBefore(ic, DELETE_LOOKBACK)
        if (before.isNullOrEmpty() && mirrorValid) {
            // Re-read directly from the editor in case the local mirror drifted (e.g. Instagram/WebView).
            invalidateMirror()
            before = try {
                ic.getTextBeforeCursor(DELETE_LOOKBACK, 0)?.toString()
            } catch (_: RuntimeException) {
                null
            }
        }
        if (before.isNullOrEmpty()) {
            // Some editors (e.g. Instagram DMs/comments, WebViews) return null or empty from
            // getTextBeforeCursor even when text exists before the caret. Fall back to KEYCODE_DEL.
            return if (sendBackspaceKey(ic)) {
                touched()
                invalidateMirror()
                ""
            } else {
                null
            }
        }
        val boundary = Graphemes.prevBoundary(before, before.length)
        val count = before.length - boundary
        if (count <= 0) return null
        val deleted = before.substring(boundary)
        return try {
            if (ic.deleteSurroundingText(count, 0)) {
                touched()
                mirrorDeleteLast(count)
                deleted
            } else {
                invalidateMirror()
                if (sendBackspaceKey(ic)) {
                    touched()
                    ""
                } else {
                    null
                }
            }
        } catch (_: RuntimeException) {
            invalidateMirror()
            if (sendBackspaceKey(ic)) {
                touched()
                ""
            } else {
                null
            }
        }
    }

    private fun sendBackspaceKey(ic: InputConnection): Boolean {
        return try {
            val down = ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
            val up = ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
            down || up
        } catch (_: RuntimeException) {
            false
        }
    }

    /** Deletes [count] UTF-16 units left of the caret (used by the double-space period). */
    fun deleteBefore(ic: InputConnection, count: Int) {
        try {
            ic.deleteSurroundingText(count, 0)
            touched()
            mirrorDeleteLast(count)
        } catch (_: RuntimeException) {
            invalidateMirror()
        }
    }

    /**
     * Deletes exactly one grapheme cluster to the right of the caret, or the
     * active selection when text is selected.
     *
     * The mirror of [deleteClusterAndReturn]; used by the hardware Delete key. A cluster
     * is measured with the same rules as deletion to the left, so a surrogate
     * pair or a Devanagari conjunct is never cut in half.
     */
    fun deleteClusterForward(ic: InputConnection): Boolean {
        if (deleteSelectedText(ic) != null) return true
        touched()
        val after = try {
            ic.getTextAfterCursor(DELETE_LOOKBACK, 0)?.toString()
        } catch (_: RuntimeException) {
            null
        } ?: return false
        if (after.isEmpty()) return false
        val boundary = Graphemes.nextBoundary(after, 0)
        val count = if (boundary <= 0) 1 else boundary
        return try {
            ic.deleteSurroundingText(0, count)
            true
        } catch (_: RuntimeException) {
            false
        }
    }

    /** Result of [deleteWords]: how many words were consumed and the exact deleted substring. */
    data class DeleteWordsResult(val count: Int, val deletedText: String)

    /**
     * Deletes [count] whole words to the left of the caret, cluster aligned.
     * If text is currently selected, deletes the selection instead.
     * Returns how many words were actually consumed along with the exact deleted substring.
     */
    fun deleteWords(ic: InputConnection, count: Int): DeleteWordsResult {
        if (count <= 0) return DeleteWordsResult(0, "")
        val selected = deleteSelectedText(ic)
        if (selected != null) {
            return DeleteWordsResult(1, selected)
        }
        val before = readTextBefore(ic, DELETE_WORD_LOOKBACK) ?: return DeleteWordsResult(0, "")
        if (before.isEmpty()) return DeleteWordsResult(0, "")
        var cursor = before.length
        var consumed = 0
        while (consumed < count) {
            val next = Graphemes.prevWordBoundary(before, cursor)
            if (next == cursor) break
            cursor = next
            consumed++
        }
        if (consumed == 0) return DeleteWordsResult(0, "")
        val deletedText = before.substring(cursor)
        val deleteCount = deletedText.length
        return try {
            ic.deleteSurroundingText(deleteCount, 0)
            touched()
            mirrorDeleteLast(deleteCount)
            DeleteWordsResult(consumed, deletedText)
        } catch (_: RuntimeException) {
            invalidateMirror()
            DeleteWordsResult(0, "")
        }
    }

    // -----------------------------------------------------------------------
    // Cursor movement (space-bar glide)
    // -----------------------------------------------------------------------

    /**
     * Moves the caret by [characters] positions using absolute offsets derived
     * from [InputConnection.getExtractedText].
     *
     * `getTextBeforeCursor` alone cannot express "move one character right", and
     * `setSelection` needs absolute document coordinates, so the extracted text
     * is the only correct tool here. The request object is reused to avoid
     * allocaring one per gesture step.
     */
    fun moveCursor(ic: InputConnection, characters: Int): Boolean {
        if (characters == 0) return false
        invalidateMirror()
        val extracted = try {
            ic.getExtractedText(extractedRequest, 0)
        } catch (_: RuntimeException) {
            null
        } ?: return false
        val text = extracted.text ?: return false
        val startOffset = extracted.startOffset
        val currentStart = extracted.selectionStart
        val currentEnd = extracted.selectionEnd
        if (currentStart < 0 || currentEnd < 0) return false
        if (currentStart != currentEnd) {
            // Collapse a selection to its edge in the direction of travel.
            val collapseTo = if (characters < 0) currentStart else currentEnd
            val target = (startOffset + collapseTo).coerceIn(startOffset, startOffset + text.length)
            return setSelectionSafely(ic, target)
        }
        val absolute = startOffset + currentStart
        val target = (absolute + characters).coerceIn(startOffset, startOffset + text.length)
        if (target == absolute) return false
        return setSelectionSafely(ic, target)
    }

    private fun setSelectionSafely(ic: InputConnection, position: Int): Boolean = try {
        ic.setSelection(position, position)
        true
    } catch (_: RuntimeException) {
        false
    }

    // -----------------------------------------------------------------------
    // Text editing panel (DPAD navigation, line jumps, context menu actions)
    // -----------------------------------------------------------------------

    /**
     * Dispatches a directional DPAD key event (DOWN + UP) to move the caret across
     * characters or lines. When [extendSelection] is true, [KeyEvent.META_SHIFT_ON]
     * is attached so the editor extends the active selection.
     */
    fun moveCursorDirection(
        ic: InputConnection,
        direction: CursorDirection,
        extendSelection: Boolean = false,
    ): Boolean {
        val keyCode = when (direction) {
            CursorDirection.UP -> KeyEvent.KEYCODE_DPAD_UP
            CursorDirection.DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
            CursorDirection.LEFT -> KeyEvent.KEYCODE_DPAD_LEFT
            CursorDirection.RIGHT -> KeyEvent.KEYCODE_DPAD_RIGHT
        }
        return sendNavigationKey(ic, keyCode, extendSelection)
    }

    /**
     * Dispatches `KEYCODE_MOVE_HOME` ([toStart] = true) or `KEYCODE_MOVE_END`
     * ([toStart] = false), optionally with [KeyEvent.META_SHIFT_ON] when
     * [extendSelection] is true.
     */
    fun moveCursorToLineBoundary(
        ic: InputConnection,
        toStart: Boolean,
        extendSelection: Boolean = false,
    ): Boolean {
        val keyCode = if (toStart) KeyEvent.KEYCODE_MOVE_HOME else KeyEvent.KEYCODE_MOVE_END
        return sendNavigationKey(ic, keyCode, extendSelection)
    }

    private fun sendNavigationKey(
        ic: InputConnection,
        keyCode: Int,
        extendSelection: Boolean,
    ): Boolean {
        invalidateMirror()
        val metaState = if (extendSelection) KeyEvent.META_SHIFT_ON else 0
        val now = uptimeMillis()
        val down = sendKeySpec(
            ic,
            KeyEventSpec(
                action = KeyEvent.ACTION_DOWN,
                keyCode = keyCode,
                metaState = metaState,
                eventTime = now,
            ),
        )
        val up = sendKeySpec(
            ic,
            KeyEventSpec(
                action = KeyEvent.ACTION_UP,
                keyCode = keyCode,
                metaState = metaState,
                eventTime = now,
            ),
        )
        if (down || up) {
            touched()
            return true
        }
        return false
    }

    private fun sendKeySpec(ic: InputConnection, spec: KeyEventSpec): Boolean = try {
        keyEventDispatcher(ic, spec)
    } catch (_: RuntimeException) {
        false
    }

    /** Selects all text via `performContextMenuAction(android.R.id.selectAll)`, falling back to [selectAll]. */
    fun performSelectAll(ic: InputConnection): Boolean {
        invalidateMirror()
        val handled = try {
            ic.performContextMenuAction(android.R.id.selectAll)
        } catch (_: RuntimeException) {
            false
        }
        if (handled) {
            touched()
            return true
        }
        val fallback = selectAll(ic)
        if (fallback) touched()
        return fallback
    }

    /** Cuts the current selection via `performContextMenuAction(android.R.id.cut)`. */
    fun performCut(ic: InputConnection): Boolean {
        invalidateMirror()
        val handled = try {
            ic.performContextMenuAction(android.R.id.cut)
        } catch (_: RuntimeException) {
            false
        }
        if (handled) {
            clearSelectionTracking()
            touched()
        }
        return handled
    }

    /** Copies the current selection via `performContextMenuAction(android.R.id.copy)`. */
    fun performCopy(ic: InputConnection): Boolean = try {
        ic.performContextMenuAction(android.R.id.copy)
    } catch (_: RuntimeException) {
        false
    }

    /** Pastes from the system clipboard via `performContextMenuAction(android.R.id.paste)`. */
    fun performPaste(ic: InputConnection): Boolean {
        invalidateMirror()
        val handled = try {
            ic.performContextMenuAction(android.R.id.paste)
        } catch (_: RuntimeException) {
            false
        }
        if (handled) {
            clearSelectionTracking()
            touched()
        }
        return handled
    }

    // -----------------------------------------------------------------------
    // Writing tools
    // -----------------------------------------------------------------------

    /** Text a writing tool works on, with its absolute range in the document. */
    class ToolTarget(val text: String, val start: Int, val end: Int, val selection: Boolean)

    private val toolRequest by lazy(LazyThreadSafetyMode.NONE) {
        ExtractedTextRequest().also {
            it.flags = 0
            it.hintMaxChars = TOOL_MAX_CHARS + 1
            it.hintMaxLines = Int.MAX_VALUE
        }
    }

    /** The selection, or the whole field when nothing is selected; null if the app exposes no text or it is too long. */
    fun readToolTarget(ic: InputConnection): ToolTarget? {
        invalidateMirror()
        val extracted = try {
            ic.getExtractedText(toolRequest, 0)
        } catch (_: RuntimeException) {
            null
        } ?: return null
        val text = extracted.text?.toString() ?: return null
        val s = extracted.selectionStart
        val e = extracted.selectionEnd
        if (s < 0 || e < 0) return null
        val selection = s != e
        val a = if (selection) minOf(s, e) else 0
        val b = if (selection) maxOf(s, e) else text.length
        if (b <= a || b > text.length || b - a > TOOL_MAX_CHARS || text.substring(a, b).isBlank()) return null
        return ToolTarget(text.substring(a, b), extracted.startOffset + a, extracted.startOffset + b, selection)
    }

    /** Replaces [target]'s range with [replacement] in one batch edit; false if the field changed since it was read. */
    fun replaceToolTarget(ic: InputConnection, target: ToolTarget, replacement: String): Boolean {
        val now = readToolTarget(ic)
        if (now == null || now.text != target.text || now.start != target.start) return false
        resetField()
        recentCommits.clear()
        return try {
            ic.beginBatchEdit()
            ic.setSelection(target.start, target.end)
            ic.commitText(replacement, 1)
            touched()
            true
        } catch (_: RuntimeException) {
            false
        } finally {
            try {
                ic.endBatchEdit()
            } catch (_: RuntimeException) {
            }
            invalidateMirror()
        }
    }

    /**
     * Reverts a writing-tool replacement in one batch edit after verifying that the text at
     * `[startOffset, startOffset + replacementLength)` still matches [expectedReplacement].
     */
    fun undoWriteReplacement(
        ic: InputConnection,
        startOffset: Int,
        replacementLength: Int,
        expectedReplacement: String,
        originalText: String,
    ): Boolean {
        if (startOffset < 0 || replacementLength < 0) return false
        invalidateMirror()
        val extracted = try {
            ic.getExtractedText(toolRequest, 0)
        } catch (_: RuntimeException) {
            null
        } ?: return false
        val text = extracted.text?.toString() ?: return false
        val relStart = startOffset - extracted.startOffset
        val relEnd = relStart + replacementLength
        if (relStart < 0 || relEnd < relStart || relEnd > text.length) return false
        if (text.substring(relStart, relEnd) != expectedReplacement) return false
        resetField()
        recentCommits.clear()
        return try {
            ic.beginBatchEdit()
            ic.setSelection(startOffset, startOffset + replacementLength)
            ic.commitText(originalText, 1)
            touched()
            true
        } catch (_: RuntimeException) {
            false
        } finally {
            try {
                ic.endBatchEdit()
            } catch (_: RuntimeException) {
            }
            invalidateMirror()
        }
    }

    /** Selects the whole document (used by the clipboard panel's "select all"). */
    fun selectAll(ic: InputConnection): Boolean {
        invalidateMirror()
        val extracted = try {
            ic.getExtractedText(extractedRequest, 0)
        } catch (_: RuntimeException) {
            null
        } ?: return false
        val text = extracted.text ?: return false
        return try {
            ic.setSelection(extracted.startOffset, extracted.startOffset + text.length)
        } catch (_: RuntimeException) {
            false
        }
    }
    // -----------------------------------------------------------------------
    // Context helpers (capitalization, predictions)
    // -----------------------------------------------------------------------

    /**
     * Padayog commit: removes the single space in front of the composing word and commits [text]
     * directly behind the previous word (राम + को -> रामको).
     */
    fun commitJoined(ic: InputConnection, text: String): String {
        val roman = buffer.toString()
        buffer.setLength(0)
        composingActive = false
        clearSelectionTracking()
        resetField()
        try {
            ic.beginBatchEdit()
            try {
                ic.setComposingText("", 1)
                val before = readTextBefore(ic, 2).orEmpty()
                if (before.endsWith(" ") && before.length == 2 && before[0] != ' ') {
                    ic.deleteSurroundingText(1, 0)
                    mirrorDeleteLast(1)
                }
                ic.commitText(text, 1)
            } finally {
                ic.endBatchEdit()
            }
            touched()
            mirrorAppend(text)
            recordCommit(text, roman)
        } catch (_: RuntimeException) {
            // editor went away
            invalidateMirror()
        }
        return text
    }

    /**
     * Last [count] characters before the caret (including our composing text, like the framework call), or null when
     * unavailable. Served from the in-memory mirror whenever it holds enough text; otherwise one real read.
     */
    fun readTextBefore(ic: InputConnection, count: Int): String? {
        if (ensureMirror(ic) && (leftMirror.length + fieldLengthIfComposing() >= count || mirrorComplete)) {
            val field = if (composingActive) fieldText else ""
            val total = leftMirror.length + field.length
            if (total <= count) return leftMirror.toString() + field
            val from = total - count
            return if (from >= leftMirror.length) field.substring(from - leftMirror.length)
            else leftMirror.substring(from) + field
        }
        return try {
            ic.getTextBeforeCursor(count, 0)?.toString()
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun fieldLengthIfComposing(): Int = if (composingActive) fieldText.length else 0

    /**
     * True when the caret sits at a sentence start, which is what drives
     * auto-capitalization and the transient [ShiftState.AUTO].
     */
    fun isAtSentenceStart(ic: InputConnection): Boolean {
        val before = readTextBefore(ic, CAPITALIZATION_LOOKBACK) ?: return false
        if (before.isEmpty()) return true
        val trimmed = before.trimEnd()
        if (trimmed.isEmpty()) {
            // Only whitespace typed so far (e.g. after pressing space at the very
            // beginning): keep the sentence-start state across newlines only.
            for (index in before.indices.reversed()) {
                if (before[index] == '\n') return true
            }
            return true
        }
        val last = trimmed[trimmed.length - 1]
        return last == '.' || last == '!' || last == '?' || last == '\n' ||
            last == Devanagari.DANDA || last == Devanagari.DOUBLE_DANDA ||
            last == '\u2026'
    }

    /** The word immediately left of the caret, used for bigram prediction. */
    fun previousWord(ic: InputConnection): String? {
        val before = readTextBefore(ic, PREVIOUS_WORD_LOOKBACK) ?: return null
        return trailingWord(before)
    }

    /**
     * The last word of [text], or null when there is none.
     *
     * Pure: no editor access, so callers that already hold a string (for example
     * after stripping their own composing region off the tail) can reuse the
     * exact same word-boundary rules.
     */
    fun trailingWord(text: String): String? {
        if (text.isEmpty()) return null
        var end = text.length
        // Skip trailing whitespace and punctuation.
        while (end > 0 && !Devanagari.isWordChar(text[end - 1])) end--
        if (end == 0) return null
        val start = Graphemes.prevWordBoundary(text, end)
        if (start >= end) return null
        return text.substring(start, end)
    }

    /**
     * Contiguous ASCII Latin word immediately ending at the caret (no trailing space or punctuation),
     * or null when the caret is not right after a standalone Latin word.
     */
    fun trailingAsciiWordAtCaret(ic: InputConnection): String? {
        val before = readTextBefore(ic, PREVIOUS_WORD_LOOKBACK) ?: return null
        return trailingAsciiWord(before)
    }

    /** True when the character immediately after the caret is a word letter (caret is mid-word). */
    fun hasWordCharAfterCaret(ic: InputConnection): Boolean {
        val after = try {
            ic.getTextAfterCursor(1, 0)?.toString()
        } catch (_: RuntimeException) {
            null
        } ?: return false
        if (after.isEmpty()) return false
        val c = after[0]
        return c in 'a'..'z' || c in 'A'..'Z' || Devanagari.isDevanagariBlock(c)
    }

    /** Clears the roman buffer without touching the editor's composed text. */
    fun clearBuffer() {
        buffer.setLength(0)
        composingActive = false
        resetField()
    }

    internal companion object {
        private fun dispatchKeyEventToConnection(ic: InputConnection, spec: KeyEventSpec): Boolean {
            val event = KeyEvent(
                spec.eventTime,
                spec.eventTime,
                spec.action,
                spec.keyCode,
                0,
                spec.metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD,
                0,
                KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE,
            )
            return ic.sendKeyEvent(event)
        }

        internal const val MIRROR_MAX = 320
        const val SELF_EDIT_WINDOW_MS = 400L
        const val REOPEN_GRACE_MS = 250L
        const val INITIAL_BUFFER = 64
        const val MAX_BUFFER = 128
        const val DELETE_LOOKBACK = 32
        const val DELETE_WORD_LOOKBACK = 160
        const val CAPITALIZATION_LOOKBACK = 16
        const val PREVIOUS_WORD_LOOKBACK = 64
        const val EXTRACT_HINT_CHARS = 512
        const val TOOL_MAX_CHARS = 20_000

        /**
         * Extracts a standalone ASCII Latin word immediately ending at the end of [text], or null
         * when [text] ends with whitespace/punctuation/non-ASCII or is attached to a token boundary
         * such as an email (`@`), URL (`/` or `.`), identifier (`_`), or digit.
         */
        internal fun trailingAsciiWord(text: String): String? {
            if (text.isEmpty()) return null
            val last = text[text.length - 1]
            if (last !in 'a'..'z' && last !in 'A'..'Z') return null
            var start = text.length
            while (start > 0) {
                val c = text[start - 1]
                when {
                    c in 'a'..'z' || c in 'A'..'Z' -> start--
                    c == '\'' && start >= 2 && (text[start - 2] in 'a'..'z' || text[start - 2] in 'A'..'Z') -> start--
                    else -> break
                }
            }
            if (start >= text.length || text.length - start > MAX_BUFFER) return null
            if (start > 0) {
                val boundary = text[start - 1]
                if (boundary in '0'..'9' || boundary == '_' || boundary == '@' ||
                    boundary == '/' || boundary == '.' || Devanagari.isDevanagariBlock(boundary)
                ) {
                    return null
                }
            }
            return text.substring(start)
        }
    }
}
