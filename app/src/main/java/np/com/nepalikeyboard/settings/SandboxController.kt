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
) {
    /** The cluster the caret sits after, used for the caret marker. */
    val caretAtEnd: Boolean get() = text.length == caret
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
class SandboxController internal constructor(
    private val runtime: ImeRuntime,
    private val scope: CoroutineScope,
) : KeyboardActionSink, CandidateEngine.Callback {

    constructor(
        context: Context,
        scope: CoroutineScope,
    ) : this(ImeRuntime.get(context), scope)

    private val engine = CandidateEngine(
        scope = scope,
        learning = runtime.learning,
        lexiconProvider = { runtime.lexicon },
        tlmProvider = { runtime.tlm },
        callback = this,
    )

    private val _state = MutableStateFlow(ImeUiState(ready = true))
    val state: StateFlow<ImeUiState> = _state.asStateFlow()

    private val _sandbox = MutableStateFlow(SandboxState())
    val sandbox: StateFlow<SandboxState> = _sandbox.asStateFlow()

    private val buffer = StringBuilder(INITIAL_BUFFER)
    private var caret = 0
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
    private var writeJob: Job? = null

    init {
        runtime.ensureLexicon()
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
        when (key.kind) {
            KeyKind.BACKSPACE -> handleBackspace()
            else -> Unit
        }
    }

    override fun onKeyReleased(key: KeyDef) {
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
            KeyKind.SETTINGS -> togglePanel(ImePanel.LAYOUT)
            KeyKind.HIDE -> { /* the sandbox has nothing to hide */ }
            KeyKind.VOICE -> onVoiceInputRequested()
            KeyKind.ONE_HANDED -> onOneHandedChanged(
                if (oneHanded == OneHandedSide.OFF) OneHandedSide.LEFT else OneHandedSide.OFF,
            )

            else -> Unit
        }
    }

    override fun onKeyLongPressed(key: KeyDef, option: String?) {
        if (option != null) {
            if (isEmojiSearchRouting()) {
                appendEmojiQuery(option)
                return
            }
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
        if (isEmojiSearchRouting()) return
        if (characters == 0) return
        val next = (caret + characters).coerceIn(0, buffer.length)
        if (next == caret) return
        caret = next
        publish()
    }

    override fun onSwipeDelete(words: Int) {
        if (words <= 0) return
        if (isEmojiSearchRouting()) {
            swipeDeleteEmojiQuery(words)
            return
        }
        if (roman.isNotEmpty()) {
            roman.setLength(0)
            preview = ""
            candidates = emptyList()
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
            caret = target
            remaining--
        }
        refreshCandidates()
        publish()
    }

    override fun onGestureFinished() = Unit

    // -----------------------------------------------------------------------
    // Typing
    // -----------------------------------------------------------------------

    private fun typeCharacter(text: String) {
        if (text.isEmpty()) return
        if (isEmojiSearchRouting()) {
            appendEmojiQuery(text)
            return
        }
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
            reopenTrailingAsciiWord()
        }
        roman.append(text)
        preview = roman.toString()
        if (shift == ShiftState.AUTO || shift == ShiftState.ON) shift = ShiftState.OFF
        publish()
        refreshCandidates()
    }

    private fun typePunctuation(key: KeyDef) {
        if (isEmojiSearchRouting()) {
            appendEmojiQuery(key.output)
            return
        }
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

    private fun handleSpace() {
        if (isEmojiSearchRouting()) {
            appendEmojiQuery(" ")
            return
        }
        if (roman.isNotEmpty()) {
            commitRoman(corrected = null, transliterate = true)
            insert(" ")
            afterInsert(" ")
            return
        }
        insert(" ")
        afterInsert(" ")
    }

    private fun handleEnter() {
        if (isEmojiSearchRouting()) {
            exitEmojiSearch()
            return
        }
        if (roman.isNotEmpty()) commitRoman(corrected = null, transliterate = false)
        insert("\n")
        afterInsert("\n")
    }

    private fun handleBackspace() {
        if (isEmojiSearchRouting()) {
            backspaceEmojiQuery()
            return
        }
        handleBufferBackspace()
    }

    private fun handleBufferBackspace() {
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
        if (caret == 0 || buffer.isEmpty()) return
        val before = buffer.substring(0, caret)
        val boundary = Graphemes.prevBoundary(before, before.length)
        val target = if (boundary >= caret) caret - 1 else boundary
        if (target < 0) return
        buffer.delete(target, caret)
        caret = target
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
        caret -= trailing.length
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

    private fun trimSpaceBeforeCaret() {
        val p = caret.coerceIn(0, buffer.length)
        if (p >= 2 && buffer[p - 1] == ' ' && buffer[p - 2] != ' ') {
            buffer.deleteCharAt(p - 1)
            caret = p - 1
        }
    }

    private fun insert(text: String) {
        if (text.isEmpty()) return
        val position = caret.coerceIn(0, buffer.length)
        buffer.insert(position, text)
        caret = position + text.length
    }

    private fun afterInsert(text: String) {
        val boundary = text.length == 1 && (
            text[0] == '.' || text[0] == '!' || text[0] == '?' || text[0] == Devanagari.DANDA || text[0] == '\n'
            )
        if (boundary) {
            shift = if (snapshot.autoCapitalize) ShiftState.AUTO else ShiftState.OFF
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
        val keepEmojiSearch = isEmojiSearchRouting()
        if (next == KeyboardMode.ROMAN || next == KeyboardMode.NATIVE) {
            activeNepaliMode = next
        }
        if (next == mode) {
            if (!keepEmojiSearch) {
                panel = ImePanel.NONE
            }
            publish()
            return
        }
        if (!keepEmojiSearch && roman.isNotEmpty()) commitRoman(corrected = null)
        mode = next
        showingSymbols = false
        symbolsAlt = false
        devanagariAlt = false
        // The sandbox always restarts a script switch from a clean lowercase
        // state; the IME's auto-capitalisation is driven by the real editor.
        shift = ShiftState.OFF
        candidates = emptyList()
        if (!keepEmojiSearch) {
            panel = ImePanel.NONE
        }
        publish(layout = layoutForCurrentState())
        if (!keepEmojiSearch) {
            refreshCandidates()
        }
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
        panel = if (panel == target) ImePanel.NONE else target
        if (panel != ImePanel.WRITE) { writeJob?.cancel(); write = WriteToolsState() }
        emojiSearchActive = false
        emojiQuery = ""
        publish()
    }

    // -----------------------------------------------------------------------
    // Writing tools on the sandbox buffer (same engine as the keyboard)
    // -----------------------------------------------------------------------

    override fun onWriteToolRequested(tool: WriteTool) {
        if (roman.isNotEmpty()) commitRoman(corrected = null)
        writeJob?.cancel()
        val source = buffer.toString()
        if (source.isBlank()) {
            write = WriteToolsState(tool = tool, status = WriteStatus.NO_TEXT)
            publish()
            return
        }
        write = WriteToolsState(tool = tool, status = WriteStatus.WORKING, source = source)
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
                        WriteTool.FIX -> it.fix(source)
                    }
                }
            }
            write = when {
                out == null -> write.copy(status = WriteStatus.NO_TEXT)
                out == source -> write.copy(status = WriteStatus.UNCHANGED, result = out)
                else -> write.copy(status = WriteStatus.READY, result = out)
            }
            publish()
        }
    }

    override fun onWriteApply() {
        if (write.status != WriteStatus.READY || buffer.toString() != write.source) return
        buffer.setLength(0)
        buffer.append(write.result)
        caret = buffer.length
        write = WriteToolsState()
        panel = ImePanel.NONE
        publish()
    }

    // -----------------------------------------------------------------------
    // Panels, candidates, layout
    // -----------------------------------------------------------------------

    override fun onOpenSettings() {
        togglePanel(ImePanel.LAYOUT)
    }

    override fun onHideKeyboard() = Unit

    override fun onPanelRequested(panel: ImePanel) {
        togglePanel(panel)
    }

    private fun isEmojiSearchRouting(): Boolean = panel == ImePanel.EMOJI && emojiSearchActive

    private fun appendEmojiQuery(text: String) {
        if (text.isEmpty()) return
        emojiQuery += text
        if (shift == ShiftState.AUTO || shift == ShiftState.ON) {
            shift = ShiftState.OFF
            publish(layout = layoutForCurrentState())
        } else {
            publish()
        }
    }

    private fun backspaceEmojiQuery() {
        if (emojiQuery.isEmpty()) return
        val boundary = Graphemes.prevBoundary(emojiQuery, emojiQuery.length)
        val target = if (boundary >= emojiQuery.length) emojiQuery.length - 1 else boundary
        emojiQuery = if (target <= 0) "" else emojiQuery.substring(0, target)
        publish()
    }

    private fun swipeDeleteEmojiQuery(words: Int) {
        var remaining = words
        var current = emojiQuery
        while (remaining > 0 && current.isNotEmpty()) {
            val boundary = Graphemes.prevWordBoundary(current, current.length)
            val target = if (boundary >= current.length) current.length - 1 else boundary
            current = if (target <= 0) "" else current.substring(0, target)
            remaining--
        }
        if (current != emojiQuery) {
            emojiQuery = current
            publish()
        }
    }

    private fun exitEmojiSearch() {
        emojiSearchActive = false
        emojiQuery = ""
        publish()
    }

    override fun onEmojiQueryChanged(query: String) {
        emojiQuery = query
        publish()
    }

    override fun onEmojiSearchActiveChanged(active: Boolean) {
        if (active) {
            if (roman.isNotEmpty()) commitRoman(corrected = null)
            panel = ImePanel.EMOJI
            emojiSearchActive = true
            showingSymbols = false
            symbolsAlt = false
            devanagariAlt = false
            shift = ShiftState.OFF
            candidates = emptyList()
            publish(layout = layoutForCurrentState())
        } else {
            exitEmojiSearch()
        }
    }

    override fun onEmojiBackspaceRequested() {
        handleBufferBackspace()
    }

    override fun onEmojiCategoryChanged(category: EmojiCategory) {
        emojiCategory = category
        emojiQuery = ""
        publish()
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
        if (candidate.kind == CandidateKind.UTILITY) {
            roman.setLength(0)
            preview = ""
            val deleteCount = minOf(candidate.replaceLeftChars, caret)
            if (deleteCount > 0) {
                buffer.delete(caret - deleteCount, caret)
                caret -= deleteCount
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
            theme = snapshot,
        )
        if (next != current) _state.value = next

        if (!caretInitialised) {
            caretInitialised = true
            caret = buffer.length
        }
        val sandboxState = SandboxState(text = buffer.toString(), caret = caret)
        if (sandboxState != _sandbox.value) _sandbox.value = sandboxState
    }

    /** Drops the ephemeral buffer. Called when the sandbox leaves composition. */
    fun clear() {
        buffer.setLength(0)
        caret = 0
        roman.setLength(0)
        preview = ""
        candidates = emptyList()
        lastCommit = ""
        emojiSearchActive = false
        emojiQuery = ""
        publish()
    }

    private companion object {
        const val INITIAL_BUFFER = 128
    }
}
