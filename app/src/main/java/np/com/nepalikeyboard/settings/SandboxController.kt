package np.com.nepalikeyboard.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import np.com.nepalikeyboard.data.ClipboardEntry
import np.com.nepalikeyboard.data.OneHandedSide
import np.com.nepalikeyboard.data.SettingsSnapshot
import np.com.nepalikeyboard.engine.Candidate
import np.com.nepalikeyboard.engine.CandidateEngine
import np.com.nepalikeyboard.engine.CandidateKind
import np.com.nepalikeyboard.engine.EnglishLexicon
import np.com.nepalikeyboard.engine.PhoneticEngine
import np.com.nepalikeyboard.engine.unicode.Devanagari
import np.com.nepalikeyboard.engine.unicode.Graphemes
import np.com.nepalikeyboard.ime.CompositionController
import np.com.nepalikeyboard.ime.CursorDirection
import np.com.nepalikeyboard.ime.EditorDescriptor
import np.com.nepalikeyboard.ime.EmojiSearchRouter
import np.com.nepalikeyboard.ime.HandwritingState
import np.com.nepalikeyboard.ime.ImePanel
import np.com.nepalikeyboard.ime.ImeRuntime
import np.com.nepalikeyboard.ime.ImeUiState
import np.com.nepalikeyboard.ime.KeyboardActionSink
import np.com.nepalikeyboard.ime.KeyboardController
import np.com.nepalikeyboard.ime.KeyboardMode
import np.com.nepalikeyboard.ime.ShiftState
import np.com.nepalikeyboard.ime.UndoKind
import np.com.nepalikeyboard.ime.UndoSnapshot
import np.com.nepalikeyboard.ime.WriteStatus
import np.com.nepalikeyboard.ime.WriteTool
import np.com.nepalikeyboard.ime.WriteToolsState
import np.com.nepalikeyboard.keyboard.FeedbackConfig
import np.com.nepalikeyboard.keyboard.KeyDef
import np.com.nepalikeyboard.keyboard.KeyKind
import np.com.nepalikeyboard.keyboard.KeyboardLayout
import np.com.nepalikeyboard.keyboard.LayoutCatalog
import np.com.nepalikeyboard.keyboard.LayoutId
import np.com.nepalikeyboard.keyboard.isLetterLayout
import np.com.nepalikeyboard.util.EmojiCategory

/** What the sandbox exposes to its screen. */
@Immutable
data class SandboxState(
    val text: String = "",
    val caret: Int = 0,
    val selectionStart: Int = caret,
    val selectionEnd: Int = caret,
) {
    /** True when the user has dragged a non-empty text selection in the preview. */
    val hasSelection: Boolean get() = selectionStart != selectionEnd

    /** The cluster the caret sits after, used for the caret marker. */
    val caretAtEnd: Boolean get() = !hasSelection && text.length == caret
}

internal data class SandboxWriteTarget(
    val start: Int,
    val end: Int,
    val text: String,
    val selection: Boolean,
)

internal fun resolveSandboxWriteTarget(
    text: String,
    selectionStart: Int,
    selectionEnd: Int,
): SandboxWriteTarget? {
    val safeStart = minOf(selectionStart, selectionEnd).coerceIn(0, text.length)
    val safeEnd = maxOf(selectionStart, selectionEnd).coerceIn(0, text.length)
    if (safeStart < safeEnd) {
        val selected = text.substring(safeStart, safeEnd)
        if (selected.isNotBlank()) {
            return SandboxWriteTarget(
                start = safeStart,
                end = safeEnd,
                text = selected,
                selection = true,
            )
        }
    }
    if (text.isBlank()) return null
    return SandboxWriteTarget(
        start = 0,
        end = text.length,
        text = text,
        selection = false,
    )
}

internal fun applySandboxWriteReplacement(
    text: String,
    target: SandboxWriteTarget,
    replacement: String,
): Pair<String, Int>? {
    if (target.start < 0 || target.end > text.length || target.start > target.end) return null
    if (text.substring(target.start, target.end) != target.text) return null
    val updated = buildString(text.length - target.text.length + replacement.length) {
        append(text, 0, target.start)
        append(replacement)
        append(text, target.end, text.length)
    }
    return updated to (target.start + replacement.length)
}

internal fun isSandboxComposingKey(
    mode: KeyboardMode,
    text: String,
    hasComposition: Boolean,
): Boolean {
    if (text.length != 1) return false
    val c = text[0]
    if (c in 'a'..'z' || c in 'A'..'Z') return true
    return mode == KeyboardMode.ENGLISH && c == '\'' && hasComposition
}

internal fun resolveSandboxDoubleSpace(
    buffer: CharSequence,
    caret: Int,
    selectionStart: Int,
    selectionEnd: Int,
    mode: KeyboardMode,
): String? {
    if (selectionStart != selectionEnd) return null
    val clampedCaret = caret.coerceIn(0, buffer.length)
    if (clampedCaret < 2) return null
    val before = buffer.subSequence(clampedCaret - 2, clampedCaret).toString()
    return KeyboardController.doubleSpacePunctuation(
        mode = mode,
        editor = EditorDescriptor.Text,
        before = before,
    )
}

internal fun resolveSandboxEnglishAutoCorrectEnabled(
    autoCorrect: Boolean,
    suppressedBuffer: String?,
    currentRoman: String,
): Boolean = autoCorrect && suppressedBuffer != currentRoman

internal fun applySandboxAutocorrectUndo(
    buffer: StringBuilder,
    caret: Int,
    snapshot: UndoSnapshot,
    preserveTrailingSpace: Boolean,
): Int? {
    if (snapshot.kind != UndoKind.AUTOCORRECT) return null
    val expected = if (snapshot.trailingSpace) "${snapshot.replacementText} " else snapshot.replacementText
    if (expected.isEmpty()) return null
    val safeCaret = caret.coerceIn(0, buffer.length)
    if (safeCaret < expected.length) return null
    val start = safeCaret - expected.length
    if (buffer.substring(start, safeCaret) != expected) return null
    val replacement = if (preserveTrailingSpace && snapshot.trailingSpace) {
        "${snapshot.originalText} "
    } else {
        snapshot.originalText
    }
    buffer.replace(start, safeCaret, replacement)
    return start + replacement.length
}

/**
 * Pure in-memory text editing session for [SandboxController].
 *
 * Manages sticky Select mode, selection anchor tracking, grapheme-safe
 * navigation (including multi-line Up/Down and Home/End), Select All,
 * plain-text Cut/Copy/Paste, and Backspace on the sandbox buffer.
 */
internal class SandboxTextEditingEngine(
    private val buffer: StringBuilder,
    private val getCaret: () -> Int,
    private val getSelectionStart: () -> Int,
    private val getSelectionEnd: () -> Int,
    private val setSelection: (caret: Int, start: Int, end: Int) -> Unit,
    private val flushComposition: () -> Unit,
    private val readClipboard: () -> String,
    private val writeClipboard: (String) -> Unit,
    private val performBackspace: () -> Unit,
    private val onStateChanged: () -> Unit,
    private val onBufferMutated: (insertedText: String?) -> Unit,
) {
    var selecting: Boolean = false
        private set

    var anchor: Int = 0
        private set

    fun onPanelOpened() {
        flushComposition()
        selecting = false
        anchor = getCaret().coerceIn(0, buffer.length)
    }

    fun resetSelectionMode(): Boolean {
        if (!selecting) return false
        selecting = false
        return true
    }

    fun syncAnchor(position: Int) {
        anchor = position.coerceIn(0, buffer.length)
    }

    fun toggleSelect() {
        flushComposition()
        selecting = !selecting
        if (selecting) {
            val len = buffer.length
            val selStart = getSelectionStart().coerceIn(0, len)
            val selEnd = getSelectionEnd().coerceIn(0, len)
            val curCaret = getCaret().coerceIn(0, len)
            anchor = when {
                selStart == selEnd -> curCaret
                curCaret == selStart -> selEnd
                else -> selStart
            }
        }
        onStateChanged()
    }

    fun move(direction: CursorDirection) {
        flushComposition()
        val len = buffer.length
        val curCaret = getCaret().coerceIn(0, len)
        val selStart = getSelectionStart().coerceIn(0, len)
        val selEnd = getSelectionEnd().coerceIn(0, len)
        val nextCaret = when (direction) {
            CursorDirection.LEFT -> {
                if (!selecting && selStart != selEnd) {
                    minOf(selStart, selEnd)
                } else {
                    Graphemes.prevBoundary(buffer, curCaret)
                }
            }
            CursorDirection.RIGHT -> {
                if (!selecting && selStart != selEnd) {
                    maxOf(selStart, selEnd)
                } else {
                    Graphemes.nextBoundary(buffer, curCaret, len)
                }
            }
            CursorDirection.UP -> moveVertical(buffer, curCaret, up = true)
            CursorDirection.DOWN -> moveVertical(buffer, curCaret, up = false)
        }
        applyNavigationTarget(nextCaret)
        onStateChanged()
    }

    fun moveToLineBoundary(toStart: Boolean) {
        flushComposition()
        val len = buffer.length
        val curCaret = getCaret().coerceIn(0, len)
        val nextCaret = if (toStart) lineStart(buffer, curCaret) else lineEnd(buffer, curCaret)
        applyNavigationTarget(nextCaret)
        onStateChanged()
    }

    fun selectAll() {
        flushComposition()
        val len = buffer.length
        anchor = 0
        setSelection(len, 0, len)
        onStateChanged()
    }

    fun cut() {
        flushComposition()
        selecting = false
        val len = buffer.length
        val start = minOf(getSelectionStart(), getSelectionEnd()).coerceIn(0, len)
        val end = maxOf(getSelectionStart(), getSelectionEnd()).coerceIn(0, len)
        if (start < end) {
            val selected = buffer.substring(start, end)
            writeClipboard(selected)
            buffer.delete(start, end)
            anchor = start
            setSelection(start, start, start)
            onBufferMutated(null)
        } else {
            onStateChanged()
        }
    }

    fun copy() {
        flushComposition()
        selecting = false
        val len = buffer.length
        val start = minOf(getSelectionStart(), getSelectionEnd()).coerceIn(0, len)
        val end = maxOf(getSelectionStart(), getSelectionEnd()).coerceIn(0, len)
        if (start < end) {
            writeClipboard(buffer.substring(start, end))
        }
        onStateChanged()
    }

    fun paste() {
        flushComposition()
        selecting = false
        val clipText = readClipboard()
        if (clipText.isNotEmpty()) {
            val len = buffer.length
            val start = minOf(getSelectionStart(), getSelectionEnd()).coerceIn(0, len)
            val end = maxOf(getSelectionStart(), getSelectionEnd()).coerceIn(0, len)
            if (start < end) {
                buffer.delete(start, end)
            }
            buffer.insert(start, clipText)
            val nextCaret = start + clipText.length
            anchor = nextCaret
            setSelection(nextCaret, nextCaret, nextCaret)
            onBufferMutated(clipText)
        } else {
            onStateChanged()
        }
    }

    fun backspace() {
        flushComposition()
        selecting = false
        performBackspace()
        anchor = getCaret().coerceIn(0, buffer.length)
        onStateChanged()
    }

    private fun applyNavigationTarget(nextCaret: Int) {
        val len = buffer.length
        val clamped = nextCaret.coerceIn(0, len)
        if (selecting) {
            val clampedAnchor = anchor.coerceIn(0, len)
            setSelection(clamped, clampedAnchor, clamped)
        } else {
            anchor = clamped
            setSelection(clamped, clamped, clamped)
        }
    }

    internal companion object {
        fun lineStart(text: CharSequence, pos: Int): Int {
            var idx = pos.coerceIn(0, text.length)
            while (idx > 0 && text[idx - 1] != '\n') idx--
            return idx
        }

        fun lineEnd(text: CharSequence, pos: Int): Int {
            var idx = pos.coerceIn(0, text.length)
            while (idx < text.length && text[idx] != '\n') idx++
            return idx
        }

        fun moveVertical(text: CharSequence, pos: Int, up: Boolean): Int {
            val clamped = pos.coerceIn(0, text.length)
            val curStart = lineStart(text, clamped)
            val curEnd = lineEnd(text, clamped)
            val column = countGraphemes(text, curStart, clamped)
            return if (up) {
                if (curStart == 0) {
                    0
                } else {
                    val prevEnd = curStart - 1
                    val prevStart = lineStart(text, prevEnd)
                    advanceGraphemes(text, prevStart, prevEnd, column)
                }
            } else {
                if (curEnd == text.length) {
                    text.length
                } else {
                    val nextStart = curEnd + 1
                    val nextEnd = lineEnd(text, nextStart)
                    advanceGraphemes(text, nextStart, nextEnd, column)
                }
            }
        }

        private fun countGraphemes(text: CharSequence, start: Int, end: Int): Int {
            var idx = start
            var count = 0
            while (idx < end) {
                val next = Graphemes.nextBoundary(text, idx, end)
                if (next <= idx) break
                idx = next
                count++
            }
            return count
        }

        private fun advanceGraphemes(text: CharSequence, start: Int, limit: Int, steps: Int): Int {
            var idx = start
            var remaining = steps
            while (remaining > 0 && idx < limit) {
                val next = Graphemes.nextBoundary(text, idx, limit)
                if (next <= idx) break
                idx = next
                remaining--
            }
            return idx
        }
    }
}

/**
 * A real keyboard that types into nothing.
 *
 * The sandbox mounts the *same* [np.com.nepalikeyboard.keyboard.KeyboardHost] the
 * IME window uses and drives it with this sink, so what the user tests here is
 * literally the production key grid, gesture machine, transliteration engine and
 * candidate ranker. The difference is where the text goes:
 *
 *  * the target is an in-memory [StringBuilder] owned by this screen - closing
 *    the screen drops the text, and no `InputConnection`, `EditorInfo` or other
 *    app's field is ever involved;
 *  * nothing is learned. [CandidateEngine] is only ever *read* here, never
 *    written, so personal-dictionary entries and bigram counts are untouched;
 *  * no clipboard capture happens: the panel reads history but the sandbox does
 *    not call `capture`.
 *
 * That is what "stateless zero-retention sandbox" means concretely: the only
 * thing that survives a rotation is nothing at all.
 */
class SandboxController(
    context: Context,
    private val scope: CoroutineScope,
    private val onOpenSettingsRequested: () -> Unit = {},
    private val onOpenVoiceSettingsRequested: () -> Unit = onOpenSettingsRequested,
    private val onHideKeyboardRequested: () -> Unit = {},
) : KeyboardActionSink, CandidateEngine.Callback {

    private val appContext = context.applicationContext
    private val runtime = ImeRuntime.get(appContext)
    private val clipboardManager: ClipboardManager? =
        appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager

    private val engine = CandidateEngine(
        scope = scope,
        learning = runtime.learning,
        lexiconProvider = { runtime.lexicon },
        tlmProvider = { runtime.tlm },
        englishLexiconProvider = { runtime.englishLexicon },
        emojiRecentsProvider = { runtime.emoji.recents.value },
        callback = this,
    )

    private val _state = MutableStateFlow(ImeUiState(ready = true))
    val state: StateFlow<ImeUiState> = _state.asStateFlow()

    private val _sandbox = MutableStateFlow(SandboxState())
    val sandbox: StateFlow<SandboxState> = _sandbox.asStateFlow()

    private val buffer = StringBuilder(INITIAL_BUFFER)
    private var caret = 0
    private var selectionStart = 0
    private var selectionEnd = 0
    private var caretInitialised = false

    private val roman = StringBuilder(INITIAL_BUFFER)
    private var preview = ""

    private var snapshot: SettingsSnapshot = runtime.settings.current
    private var mode = KeyboardMode.ROMAN
    private var activeNepaliMode = KeyboardMode.ROMAN
    private var shift = ShiftState.AUTO
    private var panel = ImePanel.NONE
    private var showingSymbols = false
    private var symbolsAlt = false
    private var devanagariAlt = false
    private var oneHanded = OneHandedSide.OFF
    private var candidates: List<Candidate> = emptyList()
    private var candidatesLoading = false
    private val localSuppressedWords = HashSet<String>()
    private var generation = 0L
    private var submittedRoman = ""
    private var submittedGeneration = 0L
    private var clipboardEntries: List<ClipboardEntry> = emptyList()
    private var emojiRecents: List<String> = emptyList()
    private var emojiQuery = ""
    private var emojiSearchActive = false
    private var emojiCategory: EmojiCategory = EmojiCategory.SMILEYS
    private var lastCommit = ""
    private var undo: UndoSnapshot? = null
    private var suppressEnglishAutoCorrectForBuffer: String? = null
    private var write = WriteToolsState()
    private var writeTarget: SandboxWriteTarget? = null
    private var writeJob: Job? = null
    private var handwriting = HandwritingState()
    private val handwritingManager = np.com.nepalikeyboard.handwriting.HandwritingManager(
        scope = scope,
        onStateChanged = { next ->
            handwriting = next
            publish()
        },
        onCandidatesRecognized = { recognized ->
            if (panel == ImePanel.HANDWRITING) {
                candidates = recognized.take(np.com.nepalikeyboard.handwriting.HandwritingManager.MAX_CANDIDATES)
                    .mapIndexed { idx, text ->
                        Candidate(text = text, kind = CandidateKind.HANDWRITING, score = Int.MAX_VALUE - idx)
                    }
                candidatesLoading = false
                publish()
            }
        },
    )

    private val textEditing = SandboxTextEditingEngine(
        buffer = buffer,
        getCaret = { caret },
        getSelectionStart = { selectionStart },
        getSelectionEnd = { selectionEnd },
        setSelection = { nextCaret, nextStart, nextEnd ->
            caret = nextCaret
            selectionStart = nextStart
            selectionEnd = nextEnd
        },
        flushComposition = ::flushCompositionForTextEditing,
        readClipboard = ::readPlainClipboard,
        writeClipboard = ::writePlainClipboard,
        performBackspace = ::handleBackspace,
        onStateChanged = { publish() },
        onBufferMutated = { inserted ->
            clearUndo()
            if (inserted != null) {
                lastCommit = inserted
                afterInsert(inserted)
            } else {
                refreshCandidates()
                publish()
            }
        },
    )

    init {
        runtime.ensureLexicon()
        runtime.ensureEnglishLexicon()
        mode = when (snapshot.defaultLayout) {
            np.com.nepalikeyboard.data.LayoutPreference.ROMAN -> KeyboardMode.ROMAN
            np.com.nepalikeyboard.data.LayoutPreference.NATIVE -> KeyboardMode.NATIVE
            np.com.nepalikeyboard.data.LayoutPreference.ENGLISH -> KeyboardMode.ENGLISH
        }
        activeNepaliMode = if (mode == KeyboardMode.NATIVE) KeyboardMode.NATIVE else KeyboardMode.ROMAN
        scope.launch {
            runtime.settings.snapshotState.collect { settings ->
                val transliterationChanged = settings.autoTransliterate != snapshot.autoTransliterate ||
                    settings.nepanglishChatKeep != snapshot.nepanglishChatKeep ||
                    settings.autoCorrect != snapshot.autoCorrect
                val utilitiesChanged = settings.smartUtilitiesEnabled != snapshot.smartUtilitiesEnabled ||
                    settings.emojiSuggestionsEnabled != snapshot.emojiSuggestionsEnabled ||
                    settings.devanagariNumerals != snapshot.devanagariNumerals
                snapshot = settings
                runtime.tlm?.chatKeepEnabled = settings.nepanglishChatKeep
                oneHanded = settings.oneHanded
                if (transliterationChanged && roman.isNotEmpty()) {
                    preview = roman.toString()
                    refreshCandidates()
                } else if (utilitiesChanged) {
                    refreshCandidates()
                }
                publish(layout = layoutForCurrentState())
            }
        }
        scope.launch {
            runtime.clipboard.entries.collect { entries ->
                clipboardEntries = entries
                publish()
            }
        }
        scope.launch {
            runtime.emoji.recents.collect { recents ->
                emojiRecents = recents
                publish()
            }
        }
        scope.launch {
            runtime.lexiconReady.collect { available ->
                if (available) refreshCandidates()
            }
        }
        scope.launch {
            runtime.englishLexiconReady.collect { available ->
                if (available && mode == KeyboardMode.ENGLISH) refreshCandidates()
            }
        }
        runtime.ensureTlm()
        scope.launch {
            runtime.tlmReady.collect { available ->
                if (available) refreshCandidates()
            }
        }
        publish(layout = layoutForCurrentState())
    }

    // -----------------------------------------------------------------------
    // Hot lane
    // -----------------------------------------------------------------------

    override fun onKeyPressed(key: KeyDef) {
        val searchStep = EmojiSearchRouter.onKeyPressed(panel, emojiSearchActive, emojiQuery, key)
        if (searchStep.outcome != EmojiSearchRouter.Outcome.PASS_THROUGH) {
            applyEmojiSearchStep(searchStep)
            return
        }
        when (key.kind) {
            KeyKind.BACKSPACE -> handleBackspace()
            else -> Unit
        }
    }

    override fun onKeyReleased(key: KeyDef) {
        val searchStep = EmojiSearchRouter.onKeyReleased(panel, emojiSearchActive, emojiQuery, key)
        if (searchStep.outcome != EmojiSearchRouter.Outcome.PASS_THROUGH) {
            applyEmojiSearchStep(searchStep)
            return
        }
        when (key.kind) {
            KeyKind.CHARACTER -> typeCharacter(key.output)
            KeyKind.COMMA, KeyKind.PERIOD -> typePunctuation(key)
            KeyKind.SPACE -> handleSpace()
            KeyKind.ENTER -> handleEnter()
            KeyKind.SHIFT -> handleShiftTap()
            KeyKind.SYMBOLS -> {
                if (key.output == "page") {
                    symbolsAlt = !symbolsAlt
                } else {
                    showingSymbols = !showingSymbols
                    symbolsAlt = false
                }
                publish(layout = layoutForCurrentState())
            }

            KeyKind.LAYOUT_SWITCH -> cycleMode()
            KeyKind.EMOJI -> togglePanel(ImePanel.EMOJI)
            KeyKind.CLIPBOARD -> togglePanel(ImePanel.CLIPBOARD)
            KeyKind.SETTINGS -> onOpenSettings()
            KeyKind.HIDE -> onHideKeyboard()
            KeyKind.VOICE -> onVoiceInputRequested()
            KeyKind.ONE_HANDED -> onOneHandedChanged(
                if (oneHanded == OneHandedSide.OFF) OneHandedSide.LEFT else OneHandedSide.OFF,
            )

            else -> Unit
        }
    }

    override fun onKeyLongPressed(key: KeyDef, option: String?) {
        val searchStep = EmojiSearchRouter.onKeyLongPressed(panel, emojiSearchActive, emojiQuery, option)
        if (searchStep.outcome != EmojiSearchRouter.Outcome.PASS_THROUGH) {
            applyEmojiSearchStep(searchStep)
            return
        }
        if (option != null) {
            if (key.kind == KeyKind.PERIOD || key.kind == KeyKind.COMMA) {
                clearUndo()
                if (roman.isNotEmpty()) {
                    commitRoman(
                        corrected = null,
                        transliterate = KeyboardController.isTransliterationPunctuation(option),
                    )
                }
                insert(option)
                undo = KeyboardController.appendTrailingToAutocorrectUndo(undo, option)
                afterInsert(option)
            } else {
                typeCharacter(option)
            }
            return
        }
        if (key.kind == KeyKind.SHIFT) {
            if (mode == KeyboardMode.NATIVE) {
                devanagariAlt = true
            } else {
                shift = ShiftState.LOCKED
            }
            publish(layout = layoutForCurrentState())
        }
    }

    override fun onKeySlid(key: KeyDef) = Unit

    override fun onCursorDrag(characters: Int) {
        if (EmojiSearchRouter.isActive(panel, emojiSearchActive)) return
        if (characters == 0) return
        val hadUndo = undo != null
        clearUndo()
        val next = (caret + characters).coerceIn(0, buffer.length)
        if (next == caret && selectionStart == selectionEnd) {
            if (hadUndo) publish()
            return
        }
        setCaret(next)
        publish()
    }

    /** Synchronizes tap-to-caret and drag selection from the sandbox preview field. */
    fun onPreviewSelectionChanged(start: Int, end: Int) {
        if (roman.isNotEmpty()) {
            val composingEnd = caret + preview.length
            if (start == end && start == composingEnd) return
            commitRoman(corrected = null, transliterate = false)
        }
        val nextStart = start.coerceIn(0, buffer.length)
        val nextEnd = end.coerceIn(0, buffer.length)
        if (nextStart == selectionStart && nextEnd == selectionEnd) return
        clearUndo()
        selectionStart = nextStart
        selectionEnd = nextEnd
        caret = nextEnd
        textEditing.syncAnchor(nextStart)
        refreshCandidates()
        publish()
    }

    override fun onSwipeDelete(words: Int) {
        val searchStep = EmojiSearchRouter.onSwipeDelete(panel, emojiSearchActive, emojiQuery, words)
        if (searchStep.outcome != EmojiSearchRouter.Outcome.PASS_THROUGH) {
            applyEmojiSearchStep(searchStep)
            return
        }
        if (words <= 0) return
        clearUndo()
        if (roman.isNotEmpty()) {
            roman.setLength(0)
            preview = ""
            candidates = emptyList()
            refreshCandidates()
            publish()
            return
        }
        if (deleteSelectionIfAny()) {
            refreshCandidates()
            publish()
            return
        }
        var remaining = words
        while (remaining > 0 && caret > 0) {
            val before = buffer.substring(0, caret)
            val boundary = Graphemes.prevWordBoundary(before, before.length)
            val target = if (boundary >= caret) caret - 1 else boundary
            if (target < 0) break
            buffer.delete(target, caret)
            setCaret(target)
            remaining--
        }
        refreshCandidates()
        publish()
    }

    override fun onSymbolsSlideStarted() {
        if (!showingSymbols || symbolsAlt) {
            showingSymbols = true
            symbolsAlt = false
            publish(layout = layoutForCurrentState())
        }
    }

    override fun onSymbolsSlideEnded() {
        if (showingSymbols || symbolsAlt) {
            showingSymbols = false
            symbolsAlt = false
            publish(layout = layoutForCurrentState())
        }
    }

    override fun onGestureFinished() = Unit

    // -----------------------------------------------------------------------
    // Typing
    // -----------------------------------------------------------------------

    private fun typeCharacter(text: String) {
        if (text.isEmpty()) return
        clearUndo()
        if (!usesComposition() || !isSandboxComposingKey(mode, text, roman.isNotEmpty())) {
            if (roman.isNotEmpty()) {
                val shouldConvert = usesComposition() &&
                    KeyboardController.isTransliterationPunctuation(text)
                commitRoman(corrected = null, transliterate = shouldConvert)
            }
            insert(text)
            undo = KeyboardController.appendTrailingToAutocorrectUndo(undo, text)
            afterInsert(text)
            return
        }
        suppressEnglishAutoCorrectForBuffer = null
        if (roman.isEmpty()) {
            deleteSelectionIfAny()
            reopenTrailingAsciiWord()
        }
        roman.append(text)
        preview = roman.toString()
        if (shift == ShiftState.AUTO || shift == ShiftState.ON) shift = ShiftState.OFF
        publish()
        refreshCandidates()
    }

    private fun typePunctuation(key: KeyDef) {
        clearUndo()
        val text = key.output
        val hadWord = roman.isNotEmpty()
        val committedWord = if (hadWord) commitRoman(corrected = null, transliterate = true) else ""
        val out = if (key.kind == KeyKind.PERIOD && mode != KeyboardMode.ENGLISH) {
            val prevChar = if (hadWord) committedWord.lastOrNull() else buffer.substring(0, caret).lastOrNull()
            val afterAscii = prevChar != null &&
                (prevChar in '0'..'9' || prevChar in 'a'..'z' || prevChar in 'A'..'Z')
            if (afterAscii) "." else "\u0964"
        } else {
            text
        }
        insert(out)
        undo = KeyboardController.appendTrailingToAutocorrectUndo(undo, out)
        afterInsert(out)
    }

    private fun clearSymbolsOnSpace(): Boolean {
        if (!showingSymbols && !symbolsAlt) return false
        showingSymbols = false
        symbolsAlt = false
        return true
    }

    private fun handleSpace() {
        clearUndo()
        val exitedSymbols = clearSymbolsOnSpace()
        if (roman.isNotEmpty()) {
            commitRoman(corrected = null, transliterate = true, addSpaceAfter = true)
            afterInsert(" ", refreshLayout = exitedSymbols)
            return
        }
        val doubleSpace = resolveSandboxDoubleSpace(
            buffer = buffer,
            caret = caret,
            selectionStart = selectionStart,
            selectionEnd = selectionEnd,
            mode = mode,
        )
        if (doubleSpace != null) {
            buffer.deleteCharAt(caret - 1)
            setCaret(caret - 1)
            insert(doubleSpace)
            afterInsert(doubleSpace)
            return
        }
        insert(" ")
        afterInsert(" ", refreshLayout = exitedSymbols)
    }

    private fun handleEnter() {
        clearUndo()
        if (roman.isNotEmpty()) commitRoman(corrected = null, transliterate = false)
        insert("\n")
        afterInsert("\n")
    }

    private fun handleBackspace() {
        val activeUndo = undo
        clearUndo()
        if (roman.isNotEmpty()) {
            suppressEnglishAutoCorrectForBuffer = null
            val last = roman.length - 1
            if (last > 0 &&
                Character.isLowSurrogate(roman[last]) &&
                Character.isHighSurrogate(roman[last - 1])
            ) {
                roman.setLength(last - 1)
            } else {
                roman.setLength(last)
            }
            preview = roman.toString()
            publish()
            refreshCandidates()
            return
        }
        if (deleteSelectionIfAny()) {
            refreshCandidates()
            publish()
            return
        }
        if (KeyboardController.shouldRevertAutoCorrectOnBackspace(
                activeUndo = activeUndo,
                hasRomanInput = roman.isNotEmpty(),
                hasSelection = selectionStart != selectionEnd,
                sensitive = false,
            )
        ) {
            val nextCaret = applySandboxAutocorrectUndo(
                buffer = buffer,
                caret = caret,
                snapshot = activeUndo!!,
                preserveTrailingSpace = false,
            )
            if (nextCaret != null) {
                setCaret(nextCaret)
                preview = ""
                candidates = emptyList()
                lastCommit = ""
                refreshCandidates()
                publish()
                return
            }
        }
        if (caret == 0 || buffer.isEmpty()) return
        val before = buffer.substring(0, caret)
        val boundary = Graphemes.prevBoundary(before, before.length)
        val target = if (boundary >= caret) caret - 1 else boundary
        if (target < 0) return
        buffer.delete(target, caret)
        setCaret(target)
        if (usesComposition() && reopenTrailingAsciiWord()) {
            preview = roman.toString()
            publish()
            refreshCandidates()
            return
        }
        publish()
    }

    private fun reopenTrailingAsciiWord(): Boolean {
        if (caret <= 0 || caret > buffer.length) return false
        if (caret < buffer.length) {
            val next = buffer[caret]
            if (next in 'a'..'z' || next in 'A'..'Z' || Devanagari.isDevanagariBlock(next)) return false
        }
        val trailing = CompositionController.trailingAsciiWord(buffer.substring(0, caret)) ?: return false
        buffer.delete(caret - trailing.length, caret)
        setCaret(caret - trailing.length)
        roman.setLength(0)
        roman.append(trailing)
        return true
    }

    private fun commitRoman(
        corrected: String?,
        transliterate: Boolean = false,
        addSpaceAfter: Boolean = false,
    ): String {
        if (roman.isEmpty()) return ""
        val raw = roman.toString()
        if (mode == KeyboardMode.ENGLISH) {
            val precomputedCorrection = if (submittedRoman == raw && submittedGeneration == generation) {
                engine.publishedEnglishAutoCorrection(submittedGeneration)
            } else {
                null
            }
            val suppressed = suppressEnglishAutoCorrectForBuffer == raw
            suppressEnglishAutoCorrectForBuffer = null
            val payload = KeyboardController.resolveEnglishCommitPayload(
                buffer = raw,
                correctedWord = corrected,
                allowAutoCorrect = transliterate && snapshot.autoCorrect && !suppressed,
                lexicon = runtime.englishLexicon,
                precomputedAutoCorrection = precomputedCorrection,
                isPersonalWord = ::isPersonalEnglishWord,
            )
            joinNext = false
            insert(if (addSpaceAfter) "$payload " else payload)
            undo = KeyboardController.buildEnglishAutocorrectUndo(
                originalBuffer = raw,
                committedPayload = payload,
                correctedWord = corrected,
                transliterate = transliterate,
                sensitive = false,
                addSpaceAfter = addSpaceAfter,
            )
            roman.setLength(0)
            submittedRoman = ""
            submittedGeneration = 0L
            preview = ""
            candidates = emptyList()
            lastCommit = payload
            publish()
            return payload
        }
        val keepLatin = runtime.tlm?.keepsLatin(raw) == true || runtime.learning.keepsLatin(raw)
        val shouldTransliterate = corrected == null && transliterate && snapshot.autoTransliterate && !keepLatin
        val best = if (shouldTransliterate) sandboxTlm() else null
        val payload = when {
            corrected != null -> corrected
            shouldTransliterate -> best?.text
                ?: runtime.lexicon?.entryForRoman(raw.lowercase())?.word
                ?: PhoneticEngine.transliterate(raw, snapshot.devanagariNumerals).ifEmpty { raw }
            else -> raw
        }
        if ((best?.joinPrev == true || joinNext) && snapshot.joinPadayog) trimSpaceBeforeCaret()
        joinNext = false
        insert(if (addSpaceAfter) "$payload " else payload)
        roman.setLength(0)
        preview = ""
        candidates = emptyList()
        lastCommit = payload
        publish()
        return payload
    }

    private fun isPersonalEnglishWord(word: String): Boolean {
        if (runtime.learning.isPersonal(word)) return true
        val lower = EnglishLexicon.asciiLowercase(word)
        if (runtime.learning.isPersonal(lower)) return true
        return runtime.learning.personalState.value.any { it.word.equals(word, ignoreCase = true) }
    }

    private var joinNext = false

    private fun leftText(): String = buffer.substring(0, caret.coerceIn(0, buffer.length))

    private fun sandboxTlm(): Candidate? {
        val tlm = runtime.tlm ?: return null
        val r = roman.toString()
        for (c in r) if (!(c in 'a'..'z' || c in 'A'..'Z' || c == '\'')) return null
        if (tlm.keepsLatin(r) || runtime.learning.keepsLatin(r)) return Candidate(text = r, kind = CandidateKind.LITERAL)
        return try {
            val s = tlm.suggest(leftText(), r, 1, true)
            val w = s.words.firstOrNull() ?: return null
            Candidate(text = w, kind = CandidateKind.TRANSLITERATION, joinPrev = s.joins.firstOrNull() == true)
        } catch (error: Throwable) {
            null
        }
    }

    private fun setCaret(position: Int) {
        val clamped = position.coerceIn(0, buffer.length)
        caret = clamped
        selectionStart = clamped
        selectionEnd = clamped
        textEditing.syncAnchor(clamped)
    }

    private fun deleteSelectionIfAny(): Boolean {
        val start = minOf(selectionStart, selectionEnd).coerceIn(0, buffer.length)
        val end = maxOf(selectionStart, selectionEnd).coerceIn(0, buffer.length)
        if (start >= end) return false
        buffer.delete(start, end)
        setCaret(start)
        return true
    }

    private fun trimSpaceBeforeCaret() {
        val p = caret.coerceIn(0, buffer.length)
        if (p >= 2 && buffer[p - 1] == ' ' && buffer[p - 2] != ' ') {
            buffer.deleteCharAt(p - 1)
            setCaret(p - 1)
        }
    }

    private fun insert(text: String) {
        if (text.isEmpty()) return
        deleteSelectionIfAny()
        val position = caret.coerceIn(0, buffer.length)
        buffer.insert(position, text)
        setCaret(position + text.length)
    }

    private fun afterInsert(text: String, refreshLayout: Boolean = false) {
        val trimmed = text.trimEnd(' ')
        val boundary = (text.length == 1 && (
            text[0] == '.' || text[0] == '!' || text[0] == '?' || text[0] == Devanagari.DANDA || text[0] == '\n'
            )) || (trimmed.length == 1 && (trimmed[0] == '.' || trimmed[0] == Devanagari.DANDA))
        if (boundary) {
            shift = if (snapshot.autoCapitalize) ShiftState.AUTO else ShiftState.OFF
            publish(layout = layoutForCurrentState())
        } else if (refreshLayout) {
            publish(layout = layoutForCurrentState())
        } else {
            publish()
        }
        refreshCandidates()
    }

    private fun cycleMode() {
        setMode(
            if (mode == KeyboardMode.ENGLISH) activeNepaliMode else KeyboardMode.ENGLISH,
        )
    }

    private fun setMode(next: KeyboardMode) {
        if (next == KeyboardMode.ROMAN || next == KeyboardMode.NATIVE) {
            activeNepaliMode = next
        }
        if (next == mode) {
            if (panel == ImePanel.TEXT_EDITING) textEditing.resetSelectionMode()
            panel = ImePanel.NONE
            emojiSearchActive = false
            publish()
            return
        }
        if (roman.isNotEmpty()) commitRoman(corrected = null)
        clearUndo()
        suppressEnglishAutoCorrectForBuffer = null
        if (panel == ImePanel.TEXT_EDITING) textEditing.resetSelectionMode()
        mode = next
        showingSymbols = false
        symbolsAlt = false
        devanagariAlt = false
        // The sandbox always restarts a script switch from a clean lowercase
        // state; the IME's auto-capitalisation is driven by the real editor.
        shift = ShiftState.OFF
        candidates = emptyList()
        panel = ImePanel.NONE
        emojiSearchActive = false
        publish(layout = layoutForCurrentState())
        refreshCandidates()
    }

    private fun handleShiftTap() {
        if (mode == KeyboardMode.NATIVE) {
            devanagariAlt = !devanagariAlt
        } else {
            shift = when (shift) {
                ShiftState.OFF -> ShiftState.ON
                ShiftState.AUTO -> ShiftState.ON
                ShiftState.ON -> ShiftState.OFF
                ShiftState.LOCKED -> ShiftState.OFF
            }
        }
        publish(layout = layoutForCurrentState())
    }

    private fun togglePanel(target: ImePanel) {
        val next = if (panel == target) ImePanel.NONE else target
        if (panel == ImePanel.HANDWRITING && next != ImePanel.HANDWRITING) {
            handwritingManager.deactivate()
            candidates = emptyList()
        }
        if (panel == ImePanel.TEXT_EDITING && next != ImePanel.TEXT_EDITING) {
            textEditing.resetSelectionMode()
        }
        if (next == ImePanel.TEXT_EDITING) {
            textEditing.onPanelOpened()
            panel = ImePanel.TEXT_EDITING
            emojiSearchActive = false
            writeJob?.cancel()
            writeTarget = null
            write = WriteToolsState()
            publish()
            return
        }
        panel = next
        emojiSearchActive = false
        if (panel != ImePanel.WRITE) { writeJob?.cancel(); writeTarget = null; write = WriteToolsState() }
        if (panel == ImePanel.EMOJI || panel == ImePanel.NONE) emojiQuery = ""
        if (panel == ImePanel.HANDWRITING) {
            if (roman.isNotEmpty()) commitRoman(corrected = null)
            candidates = emptyList()
            handwritingManager.activate()
        }
        publish()
    }

    // -----------------------------------------------------------------------
    // Text editing panel
    // -----------------------------------------------------------------------

    private fun flushCompositionForTextEditing() {
        if (roman.isNotEmpty()) {
            commitRoman(corrected = null, transliterate = false)
        }
    }

    private fun writePlainClipboard(text: String) {
        if (text.isEmpty()) return
        try {
            clipboardManager?.setPrimaryClip(ClipData.newPlainText(SANDBOX_CLIP_LABEL, text))
        } catch (_: RuntimeException) {
            // Keep sandbox editing resilient if clipboard access is restricted.
        }
    }

    private fun readPlainClipboard(): String {
        return try {
            val clip = clipboardManager?.primaryClip ?: return ""
            if (clip.itemCount <= 0) return ""
            clip.getItemAt(0)?.coerceToText(appContext)?.toString().orEmpty()
        } catch (_: RuntimeException) {
            ""
        }
    }

    override fun onTextEditToggleSelect() {
        textEditing.toggleSelect()
    }

    override fun onTextEditMove(direction: CursorDirection) {
        textEditing.move(direction)
    }

    override fun onTextEditLineBoundary(toStart: Boolean) {
        textEditing.moveToLineBoundary(toStart)
    }

    override fun onTextEditSelectAll() {
        textEditing.selectAll()
    }

    override fun onTextEditCut() {
        textEditing.cut()
    }

    override fun onTextEditCopy() {
        textEditing.copy()
    }

    override fun onTextEditPaste() {
        textEditing.paste()
    }

    override fun onTextEditBackspace() {
        textEditing.backspace()
    }

    // -----------------------------------------------------------------------
    // Writing tools on the sandbox buffer (same engine as the keyboard)
    // -----------------------------------------------------------------------

    private fun clearUndo() {
        undo = null
    }

    override fun onUndoRequested() {
        val active = undo ?: return
        clearUndo()
        suppressEnglishAutoCorrectForBuffer = null
        if (roman.isNotEmpty()) {
            roman.setLength(0)
            submittedRoman = ""
            submittedGeneration = 0L
            preview = ""
        }
        when (active.kind) {
            UndoKind.AUTOCORRECT -> {
                val nextCaret = applySandboxAutocorrectUndo(
                    buffer = buffer,
                    caret = caret,
                    snapshot = active,
                    preserveTrailingSpace = true,
                )
                if (nextCaret != null) {
                    setCaret(nextCaret)
                }
            }

            else -> Unit
        }
        lastCommit = ""
        candidates = emptyList()
        refreshCandidates()
        publish()
    }

    override fun onWriteToolRequested(tool: WriteTool) {
        clearUndo()
        if (roman.isNotEmpty()) commitRoman(corrected = null)
        writeJob?.cancel()
        val target = resolveSandboxWriteTarget(
            text = buffer.toString(),
            selectionStart = selectionStart,
            selectionEnd = selectionEnd,
        )
        writeTarget = target
        if (target == null) {
            write = WriteToolsState(tool = tool, status = WriteStatus.NO_TEXT)
            publish()
            return
        }
        write = WriteToolsState(
            tool = tool,
            status = WriteStatus.WORKING,
            source = target.text,
            selection = target.selection,
        )
        publish()
        writeJob = scope.launch {
            val out = withContext(Dispatchers.Default) {
                when (tool) {
                    WriteTool.FIX -> {
                        if (runtime.settings.current.byakaranEnabled && runtime.isByakaranReady()) {
                            runtime.fixText(target.text, fallbackTools = runtime.textTools())
                        } else {
                            var tools = runtime.textTools()
                            var waited = 0L
                            while (tools == null && waited < 15_000L) {
                                delay(100L); waited += 100L; tools = runtime.textTools()
                            }
                            runtime.fixText(target.text, fallbackTools = tools)
                        }
                    }
                }
            }
            if (writeTarget !== target) return@launch
            write = when {
                out == null -> write.copy(status = WriteStatus.NO_TEXT)
                out == target.text -> write.copy(status = WriteStatus.UNCHANGED, result = out)
                else -> write.copy(status = WriteStatus.READY, result = out)
            }
            publish()
        }
    }

    override fun onWriteApply() {
        clearUndo()
        val target = writeTarget ?: return
        if (write.status != WriteStatus.READY) return
        val applied = applySandboxWriteReplacement(buffer.toString(), target, write.result) ?: return
        buffer.setLength(0)
        buffer.append(applied.first)
        setCaret(applied.second)
        writeTarget = null
        write = WriteToolsState()
        panel = ImePanel.NONE
        publish()
    }

    // -----------------------------------------------------------------------
    // Panels, candidates, layout
    // -----------------------------------------------------------------------

    override fun onOpenSettings() {
        onOpenSettingsRequested()
    }

    override fun onOpenVoiceSettings() {
        onOpenVoiceSettingsRequested()
    }

    override fun onHideKeyboard() {
        onHideKeyboardRequested()
    }

    override fun onPanelRequested(panel: ImePanel) {
        togglePanel(panel)
    }

    override fun onEmojiQueryChanged(query: String) {
        emojiQuery = query
        publish()
    }

    override fun onEmojiSearchActiveChanged(active: Boolean) {
        if (active) {
            panel = ImePanel.EMOJI
            emojiSearchActive = true
            if (shift == ShiftState.AUTO) {
                shift = ShiftState.OFF
                publish(layout = layoutForCurrentState())
                return
            }
        } else {
            emojiSearchActive = false
        }
        publish()
    }

    override fun onEmojiBackspaceRequested() {
        handleBackspace()
    }

    override fun onEmojiCategoryChanged(category: EmojiCategory) {
        emojiCategory = category
        emojiQuery = ""
        emojiSearchActive = false
        publish()
    }

    private fun applyEmojiSearchStep(step: EmojiSearchRouter.StepResult) {
        emojiQuery = step.query
        if (step.outcome == EmojiSearchRouter.Outcome.EXIT_SEARCH) {
            emojiSearchActive = false
        }
        if (step.consumeTransientShift && (shift == ShiftState.AUTO || shift == ShiftState.ON)) {
            shift = ShiftState.OFF
            publish(layout = layoutForCurrentState())
        } else {
            publish()
        }
    }

    override fun onEmojiSelected(emoji: String) {
        clearUndo()
        if (roman.isNotEmpty()) commitRoman(corrected = null)
        insert(emoji)
        // Deliberately not recorded: the sandbox must not write to emoji recents
        // or anywhere else the user's real typing history lives.
        publish()
    }

    override fun onClearEmojiRecents() {
        // Emoji recency is picker state, not typed text: clearing it here is the
        // same action the IME window offers.
        runtime.emoji.clear()
    }

    override fun onCandidateSelected(candidate: Candidate) {
        clearUndo()
        suppressEnglishAutoCorrectForBuffer = null
        if (candidate.kind == CandidateKind.HANDWRITING) {
            insert(candidate.text)
            lastCommit = candidate.text
            candidates = emptyList()
            handwritingManager.clearCanvas()
            publish()
            return
        }
        if (candidate.kind == CandidateKind.UTILITY) {
            roman.setLength(0)
            preview = ""
            val deleteCount = minOf(candidate.replaceLeftChars, caret)
            if (deleteCount > 0) {
                buffer.delete(caret - deleteCount, caret)
                setCaret(caret - deleteCount)
            }
            insert(candidate.text + " ")
            lastCommit = ""
            candidates = emptyList()
            refreshCandidates()
            return
        }
        if (candidate.kind == CandidateKind.EMOJI) {
            roman.setLength(0)
            preview = ""
            insert(candidate.text + " ")
            lastCommit = ""
            candidates = emptyList()
            refreshCandidates()
            return
        }
        if (roman.isNotEmpty()) {
            joinNext = candidate.joinPrev
            commitRoman(corrected = candidate.text)
        } else {
            insert(candidate.text)
        }
        refreshCandidates()
    }

    override fun onCandidateRemoved(candidate: Candidate) {
        if (!np.com.nepalikeyboard.keyboard.isRemovableCandidate(candidate)) return
        val key = np.com.nepalikeyboard.data.LearningRepository.normalizeSuppressedKey(candidate.text)
        if (key.isNotEmpty()) {
            localSuppressedWords.add(key)
        }
        candidates = candidates.filterNot { it == candidate }
        publish()
        refreshCandidates()
    }

    override fun onClipboardEntrySelected(entry: ClipboardEntry) {
        clearUndo()
        if (roman.isNotEmpty()) commitRoman(corrected = null)
        insert(entry.text)
        lastCommit = entry.text
        publish()
    }

    // Clipboard *management* is shared with the IME window (removing or pinning a
    // remembered snippet is not typed text). Only the sandbox's own output buffer
    // is ephemeral, and nothing is ever captured from it.
    override fun onClipboardEntryRemoved(entry: ClipboardEntry) {
        runtime.clipboard.remove(entry)
    }

    override fun onClipboardEntryPinned(entry: ClipboardEntry) {
        runtime.clipboard.togglePin(entry)
    }

    override fun onClipboardCleared() {
        runtime.clipboard.clearAll()
    }

    override fun onOneHandedChanged(side: OneHandedSide) {
        oneHanded = side
        publish()
    }

    override fun onKeyboardHeightRequested(scale: Float) {
        // Height is a real setting, so the slider here behaves exactly like the
        // one in the IME window; nothing about the typed text is persisted.
        scope.launch { runtime.settings.setKeyboardHeightScale(scale) }
    }

    override fun onCycleModeRequested() {
        cycleMode()
    }

    override fun onModeSelected(mode: KeyboardMode) {
        setMode(mode)
    }

    override fun onSwitchInputMethod() = Unit

    override fun onVoiceInputRequested() = Unit

    override fun onHandwritingStrokesChanged(strokes: List<np.com.nepalikeyboard.handwriting.InkStroke>) {
        if (panel != ImePanel.HANDWRITING) return
        handwritingManager.onStrokesChanged(strokes)
    }

    override fun onHandwritingUndoRequested() {
        if (panel != ImePanel.HANDWRITING) return
        handwritingManager.undoLastStroke()
    }

    override fun onHandwritingClearRequested() {
        if (panel != ImePanel.HANDWRITING) return
        handwritingManager.clearCanvas()
    }

    override fun onHandwritingSpaceRequested() {
        if (panel != ImePanel.HANDWRITING) return
        val top = candidates.firstOrNull { it.kind == CandidateKind.HANDWRITING }
        if (handwritingManager.hasStrokes && top != null) {
            insert(top.text + " ")
            lastCommit = top.text
            candidates = emptyList()
            handwritingManager.clearCanvas()
        } else {
            insert(" ")
        }
        publish()
    }

    override fun onHandwritingBackspaceRequested() {
        if (panel != ImePanel.HANDWRITING) return
        handleBackspace()
    }

    override fun onHandwritingCloseRequested() {
        if (panel == ImePanel.HANDWRITING) {
            handwritingManager.deactivate()
            candidates = emptyList()
            panel = ImePanel.NONE
            publish()
        }
    }

    override fun onCandidatesReady(generation: Long, candidates: List<Candidate>, predictionOnly: Boolean, isFinal: Boolean) {
        if (generation != this.generation) return
        this.candidates = if (localSuppressedWords.isEmpty()) {
            candidates
        } else {
            candidates.filterNot { candidate ->
                np.com.nepalikeyboard.keyboard.isRemovableCandidate(candidate) &&
                    np.com.nepalikeyboard.data.LearningRepository.normalizeSuppressedKey(candidate.text) in localSuppressedWords
            }
        }
        this.candidatesLoading = false
        publish()
    }

    private fun refreshCandidates() {
        val romanComposing = roman.isNotEmpty()
        if (!KeyboardController.shouldSubmitCandidates(
                editorSensitive = false,
                showSuggestions = snapshot.showSuggestions,
                romanComposing = romanComposing,
                mode = mode,
                autoCorrect = snapshot.autoCorrect,
                editorAutoCorrectAllowed = true,
            )
        ) {
            generation++
            submittedRoman = ""
            submittedGeneration = 0L
            candidates = emptyList()
            publish()
            return
        }
        generation++
        val request = generation
        val utilitiesEnabled = snapshot.smartUtilitiesEnabled && snapshot.showSuggestions
        val emojiEnabled = snapshot.emojiSuggestionsEnabled && snapshot.showSuggestions
        if (romanComposing) {
            candidatesLoading = true
            val currentRoman = roman.toString()
            submittedRoman = currentRoman
            submittedGeneration = request
            if (mode == KeyboardMode.ENGLISH) {
                engine.submitEnglish(
                    generation = request,
                    buffer = currentRoman,
                    previousWord = lastCommit.ifEmpty { null },
                    leftContext = leftText(),
                    smartUtilitiesEnabled = utilitiesEnabled,
                    emojiSuggestionsEnabled = emojiEnabled,
                    autoCorrectEnabled = resolveSandboxEnglishAutoCorrectEnabled(
                        autoCorrect = snapshot.autoCorrect,
                        suppressedBuffer = suppressEnglishAutoCorrectForBuffer,
                        currentRoman = currentRoman,
                    ),
                )
            } else {
                engine.submitRoman(
                    generation = request,
                    buffer = currentRoman,
                    previousWord = lastCommit.ifEmpty { null },
                    devanagariDigits = snapshot.devanagariNumerals,
                    leftContext = leftText(),
                    smartUtilitiesEnabled = utilitiesEnabled,
                    emojiSuggestionsEnabled = emojiEnabled,
                )
            }
            publish()
            return
        }
        submittedRoman = ""
        submittedGeneration = 0L
        val previous = trailingWordBefore()
        if (previous == null) {
            candidates = emptyList()
            candidatesLoading = false
            publish()
            return
        }
        candidatesLoading = true
        engine.submitPrediction(
            generation = request,
            previousWord = previous,
            devanagariPrefix = null,
            devanagariDigits = snapshot.devanagariNumerals,
            leftContext = leftText(),
            smartUtilitiesEnabled = utilitiesEnabled,
            emojiSuggestionsEnabled = emojiEnabled,
            englishMode = mode == KeyboardMode.ENGLISH,
        )
        publish()
    }

    private fun trailingWordBefore(): String? {
        if (caret == 0) return null
        val before = buffer.substring(0, caret)
        var end = before.length
        while (end > 0 && !Devanagari.isWordChar(before[end - 1])) end--
        if (end == 0) return null
        val start = Graphemes.prevWordBoundary(before, end)
        if (start >= end) return null
        return before.substring(start, end)
    }

    private fun layoutId(): LayoutId {
        if (showingSymbols) return if (symbolsAlt) LayoutId.SYMBOLS_ALT else LayoutId.SYMBOLS
        return when (mode) {
            KeyboardMode.ROMAN -> LayoutId.ROMAN
            KeyboardMode.NATIVE -> if (devanagariAlt) LayoutId.DEVANAGARI_ALT else LayoutId.DEVANAGARI
            KeyboardMode.ENGLISH -> LayoutId.ENGLISH
        }
    }

    private fun layoutForCurrentState(): KeyboardLayout {
        val id = layoutId()
        return LayoutCatalog.resolve(
            id = id,
            shifted = shift.isShifted && id.isLetterLayout,
            numberRow = snapshot.numberRow && id.isLetterLayout,
            devanagariNumerals = snapshot.devanagariNumerals && mode != KeyboardMode.ENGLISH,
        )
    }

    private fun usesComposition(): Boolean =
        KeyboardController.usesCompositionFor(mode, EditorDescriptor.Text)

    private fun publish(layout: KeyboardLayout? = null) {
        val current = _state.value
        val resolvedLayout = layout ?: current.layout ?: layoutForCurrentState()
        val next = ImeUiState(
            ready = true,
            mode = mode,
            layout = resolvedLayout,
            layoutId = resolvedLayout.id,
            shift = shift,
            panel = panel,
            showingSymbols = showingSymbols,
            symbolsAlt = symbolsAlt,
            devanagariAlt = devanagariAlt,
            editor = EditorDescriptor.Text,
            candidates = candidates,
            candidatesLoading = candidatesLoading,
            romanBuffer = roman.toString(),
            composingPreview = preview,
            suggestionsVisible = snapshot.showSuggestions,
            toolbarVisible = snapshot.showToolbar,
            voiceInputAvailable = false,
            numberRow = snapshot.numberRow,
            devanagariNumerals = snapshot.devanagariNumerals,
            autoTransliterate = snapshot.autoTransliterate,
            autoCorrect = snapshot.autoCorrect,
            longPressSymbols = snapshot.longPressSymbols,
            swipeDeleteEnabled = snapshot.swipeDeleteEnabled,
            cursorDragEnabled = snapshot.cursorDragEnabled,
            glideTypingEnabled = snapshot.glideTypingEnabled,
            glideTrailEnabled = snapshot.glideTrailEnabled,
            cursorGlideSpeed = snapshot.cursorGlideSpeed,
            feedback = FeedbackConfig(
                hapticsEnabled = snapshot.hapticsEnabled,
                soundEnabled = snapshot.soundEnabled,
                strength = snapshot.hapticStrength,
            ),
            oneHanded = oneHanded,
            oneHandedWidthFraction = snapshot.oneHandedWidthFraction,
            keyboardHeightScale = snapshot.keyboardHeightScale,
            keyRoundnessScale = snapshot.keyRoundnessScale,
            clipboardEntries = clipboardEntries,
            clipboardEnabled = snapshot.clipboardEnabled,
            emojiRecents = emojiRecents,
            emojiQuery = emojiQuery,
            emojiSearchActive = emojiSearchActive,
            emojiCategory = emojiCategory,
            write = write,
            handwriting = handwriting,
            textEditingSelecting = panel == ImePanel.TEXT_EDITING && textEditing.selecting,
            undo = undo,
            theme = snapshot,
        )
        if (next != current) _state.value = next

        if (!caretInitialised) {
            caretInitialised = true
            setCaret(buffer.length)
        }
        val sandboxState = SandboxState(
            text = buffer.toString(),
            caret = caret,
            selectionStart = selectionStart,
            selectionEnd = selectionEnd,
        )
        if (sandboxState != _sandbox.value) _sandbox.value = sandboxState
    }

    /** Drops the ephemeral buffer. Called when the sandbox leaves composition. */
    fun clear() {
        buffer.setLength(0)
        setCaret(0)
        roman.setLength(0)
        submittedRoman = ""
        submittedGeneration = 0L
        preview = ""
        candidates = emptyList()
        lastCommit = ""
        writeJob?.cancel()
        writeTarget = null
        write = WriteToolsState()
        textEditing.resetSelectionMode()
        publish()
    }

    private companion object {
        const val INITIAL_BUFFER = 128
        const val SANDBOX_CLIP_LABEL = "sandbox"
    }
}
