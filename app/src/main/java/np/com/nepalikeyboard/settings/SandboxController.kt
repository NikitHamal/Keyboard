package np.com.nepalikeyboard.settings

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
import np.com.nepalikeyboard.engine.PhoneticEngine
import np.com.nepalikeyboard.engine.unicode.Devanagari
import np.com.nepalikeyboard.engine.unicode.Graphemes
import np.com.nepalikeyboard.ime.CompositionController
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
    private val onHideKeyboardRequested: () -> Unit = {},
) : KeyboardActionSink, CandidateEngine.Callback {

    private val runtime = ImeRuntime.get(context)

    private val engine = CandidateEngine(
        scope = scope,
        learning = runtime.learning,
        lexiconProvider = { runtime.lexicon },
        tlmProvider = { runtime.tlm },
        englishLexiconProvider = { runtime.englishLexicon },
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
    private var generation = 0L
    private var clipboardEntries: List<ClipboardEntry> = emptyList()
    private var emojiRecents: List<String> = emptyList()
    private var emojiQuery = ""
    private var emojiSearchActive = false
    private var emojiCategory: EmojiCategory = EmojiCategory.SMILEYS
    private var lastCommit = ""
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
                    settings.nepanglishChatKeep != snapshot.nepanglishChatKeep
                val utilitiesChanged = settings.smartUtilitiesEnabled != snapshot.smartUtilitiesEnabled ||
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
                if (roman.isNotEmpty()) {
                    commitRoman(
                        corrected = null,
                        transliterate = KeyboardController.isTransliterationPunctuation(option),
                    )
                }
                insert(option)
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
        val next = (caret + characters).coerceIn(0, buffer.length)
        if (next == caret && selectionStart == selectionEnd) return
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
        selectionStart = nextStart
        selectionEnd = nextEnd
        caret = nextEnd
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
        if (mode != KeyboardMode.ROMAN || !isRomanKey(text)) {
            if (roman.isNotEmpty()) {
                val shouldConvert = mode == KeyboardMode.ROMAN &&
                    KeyboardController.isTransliterationPunctuation(text)
                commitRoman(corrected = null, transliterate = shouldConvert)
            }
            insert(text)
            afterInsert(text)
            return
        }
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
        afterInsert(out)
    }

    private fun clearSymbolsOnSpace(): Boolean {
        if (!showingSymbols && !symbolsAlt) return false
        showingSymbols = false
        symbolsAlt = false
        return true
    }

    private fun handleSpace() {
        val exitedSymbols = clearSymbolsOnSpace()
        if (roman.isNotEmpty()) {
            commitRoman(corrected = null, transliterate = true)
            insert(" ")
            afterInsert(" ", refreshLayout = exitedSymbols)
            return
        }
        insert(" ")
        afterInsert(" ", refreshLayout = exitedSymbols)
    }

    private fun handleEnter() {
        if (roman.isNotEmpty()) commitRoman(corrected = null, transliterate = false)
        insert("\n")
        afterInsert("\n")
    }

    private fun handleBackspace() {
        if (roman.isNotEmpty()) {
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
        if (caret == 0 || buffer.isEmpty()) return
        val before = buffer.substring(0, caret)
        val boundary = Graphemes.prevBoundary(before, before.length)
        val target = if (boundary >= caret) caret - 1 else boundary
        if (target < 0) return
        buffer.delete(target, caret)
        setCaret(target)
        if (mode == KeyboardMode.ROMAN && reopenTrailingAsciiWord()) {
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

    private fun commitRoman(corrected: String?, transliterate: Boolean = false): String {
        if (roman.isEmpty()) return ""
        val raw = roman.toString()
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
        insert(payload)
        roman.setLength(0)
        preview = ""
        candidates = emptyList()
        lastCommit = payload
        publish()
        return payload
    }

    private var joinNext = false

    private fun leftText(): String = buffer.substring(0, caret.coerceIn(0, buffer.length))

    private fun sandboxTlm(): Candidate? {
        val tlm = runtime.tlm ?: return null
        val r = roman.toString()
        for (c in r) if (!(c in 'a'..'z' || c in 'A'..'Z' || c == '\'')) return null
        if (tlm.keepsLatin(r) || runtime.learning.keepsLatin(r)) return Candidate(text = r, kind = CandidateKind.LITERAL)
        return try {
            val s = tlm.suggest(leftText(), r, 1, true, false)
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
        val boundary = text.length == 1 && (
            text[0] == '.' || text[0] == '!' || text[0] == '?' || text[0] == Devanagari.DANDA || text[0] == '\n'
            )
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
            panel = ImePanel.NONE
            emojiSearchActive = false
            publish()
            return
        }
        if (roman.isNotEmpty()) commitRoman(corrected = null)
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
    // Writing tools on the sandbox buffer (same engine as the keyboard)
    // -----------------------------------------------------------------------

    override fun onWriteToolRequested(tool: WriteTool) {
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
                var tools = runtime.textTools()
                var waited = 0L
                while (tools == null && waited < 15_000L) {
                    delay(100L); waited += 100L; tools = runtime.textTools()
                }
                tools?.let {
                    when (tool) {
                        WriteTool.FIX -> it.fix(target.text)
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
        if (roman.isNotEmpty()) {
            joinNext = candidate.joinPrev
            commitRoman(corrected = candidate.text)
        } else {
            insert(candidate.text)
        }
        refreshCandidates()
    }

    override fun onClipboardEntrySelected(entry: ClipboardEntry) {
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
        this.candidates = candidates
        this.candidatesLoading = false
        publish()
    }

    private fun refreshCandidates() {
        if (!snapshot.showSuggestions) {
            generation++
            candidates = emptyList()
            publish()
            return
        }
        generation++
        val request = generation
        val utilitiesEnabled = snapshot.smartUtilitiesEnabled && snapshot.showSuggestions
        if (roman.isNotEmpty()) {
            candidatesLoading = true
            engine.submitRoman(
                generation = request,
                buffer = roman.toString(),
                previousWord = lastCommit.ifEmpty { null },
                devanagariDigits = snapshot.devanagariNumerals,
                leftContext = leftText(),
                smartUtilitiesEnabled = utilitiesEnabled,
            )
            publish()
            return
        }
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

    private fun isRomanKey(text: String): Boolean {
        if (text.length != 1) return false
        val c = text[0]
        return c in 'a'..'z' || c in 'A'..'Z'
    }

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
            autoCorrect = false,
            longPressSymbols = snapshot.longPressSymbols,
            swipeDeleteEnabled = snapshot.swipeDeleteEnabled,
            cursorDragEnabled = snapshot.cursorDragEnabled,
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
        preview = ""
        candidates = emptyList()
        lastCommit = ""
        writeJob?.cancel()
        writeTarget = null
        write = WriteToolsState()
        publish()
    }

    private companion object {
        const val INITIAL_BUFFER = 128
    }
}
