package np.com.nepalikeyboard.ime

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import np.com.nepalikeyboard.data.ClipboardEntry
import np.com.nepalikeyboard.data.LayoutPreference
import np.com.nepalikeyboard.data.LearningRepository
import np.com.nepalikeyboard.data.OneHandedSide
import np.com.nepalikeyboard.data.SettingsSnapshot
import np.com.nepalikeyboard.engine.Candidate
import np.com.nepalikeyboard.engine.CandidateEngine
import np.com.nepalikeyboard.engine.CandidateKind
import np.com.nepalikeyboard.engine.Lexicon
import np.com.nepalikeyboard.engine.unicode.Devanagari
import np.com.nepalikeyboard.keyboard.FeedbackConfig
import np.com.nepalikeyboard.keyboard.KeyDef
import np.com.nepalikeyboard.keyboard.KeyKind
import np.com.nepalikeyboard.keyboard.KeyboardLayout
import np.com.nepalikeyboard.keyboard.LayoutCatalog
import np.com.nepalikeyboard.keyboard.LayoutId
import np.com.nepalikeyboard.keyboard.isLetterLayout
import np.com.nepalikeyboard.tlm.HybridEngine
import np.com.nepalikeyboard.tlm.TextTools
import np.com.nepalikeyboard.util.EmojiCategory
import np.com.nepalikeyboard.util.KeyboardLog

internal interface CandidateSource {
    fun submitRoman(
        generation: Long,
        buffer: String,
        previousWord: String?,
        devanagariDigits: Boolean,
        leftContext: String,
        smartUtilitiesEnabled: Boolean = true,
    )
    fun submitPrediction(
        generation: Long,
        previousWord: String?,
        devanagariPrefix: String?,
        devanagariDigits: Boolean = false,
        leftContext: String = "",
        smartUtilitiesEnabled: Boolean = true,
    )
    fun isFinal(generation: Long): Boolean
    fun awaitPublished(generation: Long, timeoutMs: Long): List<Candidate>?
}

internal interface ControllerRuntime {
    val settingsState: StateFlow<SettingsSnapshot>
    val clipboardEntries: StateFlow<List<ClipboardEntry>>
    val emojiRecents: StateFlow<List<String>>
    val lexiconReady: StateFlow<Boolean>
    val tlmReady: StateFlow<Boolean>
    val lexicon: Lexicon?
    val tlm: HybridEngine?
    fun ensureLexicon()
    fun ensureTlm()
    fun textTools(): TextTools?
    fun createCandidateSource(scope: CoroutineScope, callback: CandidateEngine.Callback): CandidateSource
    suspend fun setOneHanded(side: OneHandedSide)
    suspend fun setKeyboardHeightScale(scale: Float)
    fun recordWord(word: String, roman: String = "")
    fun addPersonalWord(word: String, roman: String)
    fun recordBigram(first: String, second: String)
    fun keepsLatin(roman: String): Boolean = false
    fun recordLatinSelection(roman: String) = Unit
    fun demoteLatinSelection(roman: String) = Unit
    fun recordRomanPick(roman: String, word: String): Boolean = false
    suspend fun flushLearning()
    fun recordEmoji(emoji: String)
    fun clearEmojiRecents()
    fun startClipboardObservation()
    fun stopClipboardObservation()
    fun removeClipboardEntry(entry: ClipboardEntry)
    fun togglePinClipboardEntry(entry: ClipboardEntry)
    fun clearClipboard()
    val hasAsrSupport: Boolean get() = false
    fun isAsrModelReady(): Boolean = false
    fun downloadAsrModel(
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
        isCancelled: () -> Boolean,
    ): java.io.File {
        throw UnsupportedOperationException("ASR model download is not available")
    }
    fun getOrLoadAsr(): np.com.nepalikeyboard.asr.ShrotaAsrEngine? = null
}

private class ImeRuntimeAdapter(private val runtime: ImeRuntime) : ControllerRuntime {
    override val settingsState: StateFlow<SettingsSnapshot> get() = runtime.settings.snapshotState
    override val clipboardEntries: StateFlow<List<ClipboardEntry>> get() = runtime.clipboard.entries
    override val emojiRecents: StateFlow<List<String>> get() = runtime.emoji.recents
    override val lexiconReady: StateFlow<Boolean> get() = runtime.lexiconReady
    override val tlmReady: StateFlow<Boolean> get() = runtime.tlmReady
    override val lexicon: Lexicon? get() = runtime.lexicon
    override val tlm: HybridEngine? get() = runtime.tlm
    override fun ensureLexicon() = runtime.ensureLexicon()
    override fun ensureTlm() = runtime.ensureTlm()
    override fun textTools(): TextTools? = runtime.textTools()
    override fun createCandidateSource(scope: CoroutineScope, callback: CandidateEngine.Callback): CandidateSource {
        val engine = CandidateEngine(
            scope = scope,
            learning = runtime.learning,
            lexiconProvider = { runtime.lexicon },
            tlmProvider = { runtime.tlm },
            callback = callback,
        )
        return object : CandidateSource {
            override fun submitRoman(
                generation: Long,
                buffer: String,
                previousWord: String?,
                devanagariDigits: Boolean,
                leftContext: String,
                smartUtilitiesEnabled: Boolean,
            ) = engine.submitRoman(
                generation = generation,
                buffer = buffer,
                previousWord = previousWord,
                devanagariDigits = devanagariDigits,
                leftContext = leftContext,
                smartUtilitiesEnabled = smartUtilitiesEnabled,
            )
            override fun submitPrediction(
                generation: Long,
                previousWord: String?,
                devanagariPrefix: String?,
                devanagariDigits: Boolean,
                leftContext: String,
                smartUtilitiesEnabled: Boolean,
            ) = engine.submitPrediction(
                generation = generation,
                previousWord = previousWord,
                devanagariPrefix = devanagariPrefix,
                devanagariDigits = devanagariDigits,
                leftContext = leftContext,
                smartUtilitiesEnabled = smartUtilitiesEnabled,
            )
            override fun isFinal(generation: Long): Boolean = engine.isFinal(generation)
            override fun awaitPublished(generation: Long, timeoutMs: Long): List<Candidate>? =
                engine.awaitPublished(generation, timeoutMs)
        }
    }
    override suspend fun setOneHanded(side: OneHandedSide) = runtime.settings.setOneHanded(side)
    override suspend fun setKeyboardHeightScale(scale: Float) = runtime.settings.setKeyboardHeightScale(scale)
    override fun recordWord(word: String, roman: String) = runtime.learning.recordWord(word, roman)
    override fun addPersonalWord(word: String, roman: String) = runtime.learning.addPersonalWord(word, roman)
    override fun recordBigram(first: String, second: String) = runtime.learning.recordBigram(first, second)
    override fun keepsLatin(roman: String): Boolean = runtime.learning.keepsLatin(roman)
    override fun recordLatinSelection(roman: String) = runtime.learning.recordLatinSelection(roman)
    override fun demoteLatinSelection(roman: String) = runtime.learning.demoteLatinSelection(roman)
    override fun recordRomanPick(roman: String, word: String): Boolean = runtime.learning.recordRomanPick(roman, word)
    override suspend fun flushLearning() {
        runtime.learning.flush()
    }
    override fun recordEmoji(emoji: String) = runtime.emoji.record(emoji)
    override fun clearEmojiRecents() = runtime.emoji.clear()
    override fun startClipboardObservation() = runtime.clipboard.startObservation()
    override fun stopClipboardObservation() = runtime.clipboard.stopObservation()
    override fun removeClipboardEntry(entry: ClipboardEntry) = runtime.clipboard.remove(entry)
    override fun togglePinClipboardEntry(entry: ClipboardEntry) = runtime.clipboard.togglePin(entry)
    override fun clearClipboard() = runtime.clipboard.clearAll()
    override val hasAsrSupport: Boolean get() = runtime.hasAsrSupport
    override fun isAsrModelReady(): Boolean = runtime.isAsrModelReady()
    override fun downloadAsrModel(
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
        isCancelled: () -> Boolean,
    ): java.io.File = runtime.downloadAsrModel(onProgress = onProgress, isCancelled = isCancelled)
    override fun getOrLoadAsr(): np.com.nepalikeyboard.asr.ShrotaAsrEngine? = runtime.getOrLoadAsr()
}

/**
 * The keyboard's brain: one state holder, one reducer, one thread.
 *
 * ## Threading
 *
 * Every field below is **main-thread confined**. The instance is created by
 * `NepaliImeService.onCreateInputView` (or by the settings sandbox) and is only
 * ever touched from
 *
 *  * pointer dispatch, through [ImeKeySink] / [KeyboardActionSink];
 *  * the service's editor and selection callbacks;
 *  * coroutines launched on the `Dispatchers.Main.immediate` scope handed in,
 *    which includes the settings / clipboard / emoji / lexicon-availability
 *    flows collected in [init];
 *  * `CandidateEngine`, which delivers results on the main thread by contract.
 *
 * That single-thread confinement is what keeps the keystroke path free of
 * locks, atomics and volatile reads: a key press is a plain field write plus,
 * only when something visible changed, one immutable snapshot for Compose.
 *
 * ## Two lanes, one reducer
 *
 * Latency-critical input does not allocate intent objects; the pointer machine
 * calls the [ImeKeySink] methods directly. Everything else - panels, settings,
 * clipboard, emoji, candidate results - arrives as a method call too, and all
 * of them funnel through the same private helpers into [publish]. There is no
 * second place where UI state can change.
 *
 * ## Where text goes
 *
 * This class never touches `InputConnection` itself: [CompositionController]
 * owns every read and write of the editor, so its invariants (whole-word
 * composition, grapheme-safe deletes, literal input in sensitive fields) hold on
 * every path that reaches the editor.
 */
internal class KeyboardController(
    private val target: EditorTarget,
    private val runtime: ControllerRuntime,
    private val scope: CoroutineScope,
    private val policy: ControllerPolicy = ControllerPolicy.Live,
) : KeyboardActionSink, CandidateEngine.Callback {

    constructor(
        target: EditorTarget,
        runtime: ImeRuntime,
        scope: CoroutineScope,
        policy: ControllerPolicy = ControllerPolicy.Live,
    ) : this(
        target = target,
        runtime = ImeRuntimeAdapter(runtime),
        scope = scope,
        policy = policy,
    )

    private val engine: CandidateSource = runtime.createCandidateSource(scope = scope, callback = this)

    private val _state = MutableStateFlow(ImeUiState())
    val state: StateFlow<ImeUiState> = _state.asStateFlow()

    // -----------------------------------------------------------------------
    // Main-thread state (the model behind ImeUiState)
    // -----------------------------------------------------------------------

    private var snapshot: SettingsSnapshot = SettingsSnapshot.Default
    private var ready = false
    private var defaultLayoutApplied = false

    private var mode: KeyboardMode = KeyboardMode.ROMAN
    private var activeNepaliMode: KeyboardMode = KeyboardMode.ROMAN
    private var shift: ShiftState = ShiftState.AUTO
    private var panel: ImePanel = ImePanel.NONE
    private var showingSymbols = false
    private var symbolsAlt = false
    private var devanagariAlt = false
    private var oneHanded: OneHandedSide = OneHandedSide.OFF
    private var voiceInputAvailable = false

    private var candidates: List<Candidate> = emptyList()
    private var candidatesLoading = false
    private var generation = 0L
    private var lastCommittedWord: String? = null
    private var composingPreview: String = ""
    private var justInsertedDanda = false

    private var clipboardEntries: List<ClipboardEntry> = emptyList()
    private var inputViewVisible = false
    private var clipboardObserving = false
    private var emojiRecents: List<String> = emptyList()
    private var emojiQuery = ""
    private var emojiCategory: EmojiCategory = EmojiCategory.SMILEYS

    private var write = WriteToolsState()
    private var writeTarget: ToolTarget? = null
    private var writeJob: Job? = null

    private var voice = VoiceTypingState()
    private var closeVoiceOnFinalCommit = false
    private var voiceDownloadJob: Job? = null
    private val voiceManager = np.com.nepalikeyboard.asr.VoiceTypingManager(
        scope = scope,
        loadEngine = { runtime.getOrLoadAsr() },
        onStateChanged = { next ->
            voice = next
            publish()
        },
        onFinalTranscript = { text ->
            commitVoiceTranscript(text)
        },
    )

    private var undo: UndoSnapshot? = null
    private var swipeDeleteGestureActive = false

    private var learningFlushJob: Job? = null
    private var heightPersistJob: Job? = null

    /** The roman buffer and generation of the last request handed to the model worker (for the Space commit). */
    private var submittedRoman: String = ""
    private var submittedGeneration = 0L

    // Space never blocks the UI thread. When the worker is still running the beam search for an unseen word, Space is
    // parked here (the composing word stays on screen) and completes the instant the final result arrives, or after
    // SPACE_DEFER_MS, or when any other input comes first - so what Space commits is always the model's final pick.
    private var pendingSpaceGeneration = -1L
    private var pendingSpaceJob: Job? = null
    private var spaceWaitMs = SPACE_WAIT_MS

    init {
        runtime.ensureLexicon()
        runtime.ensureTlm()
        scope.launch {
            runtime.tlmReady.collect { available ->
                if (available) refreshCandidates()
            }
        }
        scope.launch {
            runtime.settingsState.collect { settings -> applySettings(settings) }
        }
        scope.launch {
            runtime.clipboardEntries.collect { entries ->
                clipboardEntries = entries
                publish()
            }
        }
        scope.launch {
            runtime.emojiRecents.collect { recents ->
                emojiRecents = recents
                publish()
            }
        }
        // The dictionary is optional: until it lands, transliteration, literal
        // input and personal words all work, and this collector simply refreshes
        // the strip once the lexical candidates become available.
        scope.launch {
            runtime.lexiconReady.collect { available ->
                if (available) refreshCandidates()
            }
        }
    }

    // -----------------------------------------------------------------------
    // Settings
    // -----------------------------------------------------------------------

    /**
     * Applies a settings snapshot.
     *
     * The default-layout preference is applied on initial startup and whenever
     * the user explicitly changes [SettingsSnapshot.defaultLayout] in Settings;
     * toggling unrelated settings leaves the active session [mode] intact.
     */
    private fun applySettings(settings: SettingsSnapshot) {
        val previous = snapshot
        snapshot = settings
        ready = true
        if (!defaultLayoutApplied || settings.defaultLayout != previous.defaultLayout) {
            defaultLayoutApplied = true
            mode = modeForPreference(settings.defaultLayout)
            activeNepaliMode = resolveNepaliMode(mode)
            shift = initialShift()
        }
        oneHanded = settings.oneHanded
        runtime.tlm?.chatKeepEnabled = settings.nepanglishChatKeep
        if ((settings.autoTransliterate != previous.autoTransliterate ||
                settings.nepanglishChatKeep != previous.nepanglishChatKeep) && target.hasRomanInput
        ) {
            val roman = target.romanText()
            composingPreview = if (settings.autoTransliterate && !keepsLatin(roman)) {
                target.previewTransliteration(usesDevanagariNumerals())
            } else {
                roman
            }
            seedRomanCandidates(roman, composingPreview)
            refreshCandidates()
        } else if (
            settings.smartUtilitiesEnabled != previous.smartUtilitiesEnabled ||
            settings.devanagariNumerals != previous.devanagariNumerals
        ) {
            refreshCandidates()
        }
        if (settings.keyboardHeightScale != previous.keyboardHeightScale) {
            // The view applies its own size immediately; this keeps the persisted
            // value and the on-screen height in step without waiting for DataStore.
            target.applyKeyboardHeightScale(settings.keyboardHeightScale)
        }
        syncClipboardObservation()
        publish(layout = layoutForCurrentState())
    }

    private fun modeForPreference(preference: LayoutPreference): KeyboardMode = when (preference) {
        LayoutPreference.ROMAN -> KeyboardMode.ROMAN
        LayoutPreference.NATIVE -> KeyboardMode.NATIVE
        LayoutPreference.ENGLISH -> KeyboardMode.ENGLISH
    }

    // -----------------------------------------------------------------------
    // Session lifecycle (called by the service)
    // -----------------------------------------------------------------------

    /** Input view became visible: a fresh session starts here while preserving the active script mode. */
    fun onInputViewShown() {
        cancelPendingSpace()
        cancelVoiceDownload()
        voiceManager.cancel()
        closeVoiceOnFinalCommit = false
        inputViewVisible = true
        panel = ImePanel.NONE
        clearWrite()
        clearUndo()
        showingSymbols = false
        symbolsAlt = false
        devanagariAlt = false
        candidates = emptyList()
        lastCommittedWord = null
        emojiQuery = ""
        composingPreview = ""
        justInsertedDanda = false
        target.reset()
        voiceInputAvailable = runtime.hasAsrSupport || target.hasVoiceInputMethod()
        shift = initialShift()
        syncClipboardObservation()
        publish(layout = layoutForCurrentState())
        refreshCandidates()
    }

    /** Input view hidden: nothing may keep writing into the editor. */
    fun onInputViewHidden() {
        cancelPendingSpace()
        cancelVoiceDownload()
        voiceManager.cancel()
        closeVoiceOnFinalCommit = false
        inputViewVisible = false
        target.reset()
        panel = ImePanel.NONE
        clearWrite()
        clearUndo()
        showingSymbols = false
        symbolsAlt = false
        composingPreview = ""
        justInsertedDanda = false
        candidates = emptyList()
        generation++
        publish()
        syncClipboardObservation()
        flushLearning()
    }

    /**
     * A new editor took focus, or the same editor restarted.
     *
     * A composition belongs to the editor that started it; it is finished and
     * discarded here, never migrated, so text can never land in the wrong field.
     */
    fun editorChanged() {
        cancelPendingSpace()
        cancelVoiceDownload()
        voiceManager.cancel()
        closeVoiceOnFinalCommit = false
        if (panel == ImePanel.VOICE) panel = ImePanel.NONE
        target.reset()
        clearUndo()
        candidates = emptyList()
        composingPreview = ""
        justInsertedDanda = false
        lastCommittedWord = null
        emojiQuery = ""
        showingSymbols = false
        symbolsAlt = false
        devanagariAlt = false
        shift = initialShift()
        syncClipboardObservation()
        publish(layout = layoutForCurrentState())
        refreshCandidates()
    }

    /** The editor went away with no successor. */
    fun editorFinished() {
        cancelPendingSpace()
        cancelVoiceDownload()
        voiceManager.cancel()
        closeVoiceOnFinalCommit = false
        if (panel == ImePanel.VOICE) panel = ImePanel.NONE
        inputViewVisible = false
        target.reset()
        target.clearBuffer()
        clearUndo()
        candidates = emptyList()
        composingPreview = ""
        justInsertedDanda = false
        generation++
        syncClipboardObservation()
        publish()
        flushLearning()
    }

    /** Resets transient session state (used when clearing the practice sandbox). */
    fun clearSession() {
        cancelPendingSpace()
        cancelVoiceDownload()
        voiceManager.cancel()
        closeVoiceOnFinalCommit = false
        if (panel == ImePanel.VOICE) panel = ImePanel.NONE
        clearWrite()
        clearUndo()
        candidates = emptyList()
        candidatesLoading = false
        composingPreview = ""
        justInsertedDanda = false
        lastCommittedWord = null
        generation++
        shift = initialShift()
        publish(layout = layoutForCurrentState())
    }

    /** Service is being torn down: release any external listeners immediately. */
    fun onDestroy() {
        cancelPendingSpace()
        cancelVoiceDownload()
        voiceManager.destroy()
        inputViewVisible = false
        clipboardObserving = false
        runtime.stopClipboardObservation()
    }

    /**
     * Selection and composing-region report from `onUpdateSelection`.
     *
     * When the framework says our composing region is gone - the app rewrote the
     * text, the user tapped elsewhere - the roman buffer is stale and is
     * dropped. Without this a later backspace would delete the wrong characters,
     * which is the classic way an IME corrupts a word.
     */
    fun onSelectionChanged(
        selectionStart: Int,
        selectionEnd: Int,
        composingStart: Int,
        composingEnd: Int,
    ) {
        val externalMove = target.isExternalSelectionUpdate()
        target.noteSelectionUpdate(selectionStart, selectionEnd)
        val dropped = target.reconcileSelection(
            composingStart = composingStart,
            composingEnd = composingEnd,
            selectionStart = selectionStart,
            selectionEnd = selectionEnd,
        )
        if (dropped) {
            clearUndo()
            candidates = emptyList()
            composingPreview = ""
            publish()
            return
        }
        val undoCleared = if (externalMove && undo != null) {
            clearUndo()
            true
        } else {
            false
        }
        // Caret moved by the user or by the app: refresh the transient capital
        // state, but never override an explicit shift or caps lock.
        if (selectionStart != selectionEnd) {
            if (undoCleared) publish()
            return
        }
        if (shift == ShiftState.ON || shift == ShiftState.LOCKED) {
            if (undoCleared) publish()
            return
        }
        val shouldAuto = shouldAutoShift()
        val wasAuto = shift == ShiftState.AUTO
        if (shouldAuto != wasAuto) {
            shift = if (shouldAuto) ShiftState.AUTO else ShiftState.OFF
            publish(layout = layoutForCurrentState())
        } else if (undoCleared) {
            publish()
        }
    }

    // -----------------------------------------------------------------------
    // Hot lane: keys
    // -----------------------------------------------------------------------

    override fun onKeyPressed(key: KeyDef) {
        when (key.kind) {
            KeyKind.BACKSPACE -> {
                flushPendingSpace()
                handleBackspace()
            }
            else -> Unit
        }
    }

    override fun onKeyReleased(key: KeyDef) {
        flushPendingSpace()
        when (key.kind) {
            KeyKind.CHARACTER -> typeCharacter(key.output)
            KeyKind.COMMA, KeyKind.PERIOD -> typePunctuation(key)
            KeyKind.SPACE -> handleSpace()
            KeyKind.ENTER -> handleEnter()
            KeyKind.SHIFT -> handleShiftTap()
            KeyKind.SYMBOLS -> if (key.output == "page") toggleSymbolsPage() else toggleSymbols()
            KeyKind.LAYOUT_SWITCH -> cycleMode()
            KeyKind.EMOJI -> togglePanel(ImePanel.EMOJI)
            KeyKind.CLIPBOARD -> togglePanel(ImePanel.CLIPBOARD)
            KeyKind.SETTINGS -> onOpenSettings()
            KeyKind.HIDE -> target.hideInputView()
            KeyKind.VOICE -> onVoiceInputRequested()
            KeyKind.ONE_HANDED -> toggleOneHanded()
            else -> Unit
        }
    }

    override fun onKeyLongPressed(key: KeyDef, option: String?) {
        flushPendingSpace()
        if (option != null) {
            if (key.kind == KeyKind.PERIOD || key.kind == KeyKind.COMMA) {
                typePunctuationLiteral(option)
            } else {
                typeCharacter(option)
            }
            return
        }
        when (key.kind) {
            KeyKind.SHIFT -> if (mode == KeyboardMode.NATIVE) {
                devanagariAlt = !devanagariAlt
                publish(layout = layoutForCurrentState())
            } else {
                shift = ShiftState.LOCKED
                publish(layout = layoutForCurrentState())
            }

            KeyKind.LAYOUT_SWITCH -> togglePanel(ImePanel.LAYOUT)

            else -> Unit
        }
    }

    override fun onKeySlid(key: KeyDef) {
        // Slide-to-select only changes which key fires on release; the pointer
        // machine in KeyboardSurface owns that, so the model does not move.
    }

    override fun onCursorDrag(characters: Int) {
        flushPendingSpace()
        if (characters == 0 || !target.isConnected) return
        val hadUndo = undo != null
        clearUndo()
        target.moveCursor(characters)
        if (hadUndo) publish()
    }

    override fun onSwipeDelete(words: Int) {
        flushPendingSpace()
        if (words <= 0 || !target.isConnected) return
        if (target.hasRomanInput) {
            // The swipe started on the uncommitted word: consume that first, then
            // fall through to committed text for however many steps remain.
            target.reset()
            composingPreview = ""
            candidates = emptyList()
            publish()
        }
        val result = target.deleteWords(words)
        if (result.count > 0) {
            if (!target.editorDescriptor.sensitive && result.deletedText.isNotEmpty()) {
                val existing = undo
                undo = if (swipeDeleteGestureActive && existing != null && existing.kind == UndoKind.SWIPE_DELETE) {
                    existing.copy(originalText = result.deletedText + existing.originalText)
                } else {
                    UndoSnapshot(
                        kind = UndoKind.SWIPE_DELETE,
                        originalText = result.deletedText,
                    )
                }
                swipeDeleteGestureActive = true
            } else if (target.editorDescriptor.sensitive) {
                clearUndo()
            }
            refreshCandidates()
        }
    }

    override fun onGestureFinished() {
        swipeDeleteGestureActive = false
        publish()
    }

    // -----------------------------------------------------------------------
    // Hardware / API lane
    // -----------------------------------------------------------------------
    //
    // Physical keyboards and API integrations drive the same helpers as the
    // on-screen keys, so a hardware Delete and a swiped Backspace can never
    // diverge in behaviour.

    /** `KEYCODE_DEL`: identical to pressing the on-screen Backspace. */
    fun hardwareBackspace() {
        flushPendingSpace()
        handleBackspace()
    }

    /** `KEYCODE_FORWARD_DEL`: deletes active selection, or one grapheme cluster to the right of the caret. */
    fun hardwareForwardDelete() {
        flushPendingSpace()
        clearUndo()
        justInsertedDanda = false
        if (!target.isConnected) return
        if (target.deleteClusterForward()) {
            composingPreview = ""
            candidates = emptyList()
            lastCommittedWord = null
            updateShiftAfterEdit()
        }
        refreshCandidates()
    }

    /** `KEYCODE_ENTER` / `KEYCODE_NUMPAD_ENTER`. */
    fun hardwareEnter() {
        flushPendingSpace()
        handleEnter()
    }

    /** `KEYCODE_SPACE`. */
    fun hardwareSpace() {
        flushPendingSpace()
        handleSpace()
    }

    // -----------------------------------------------------------------------
    // Text insertion
    // -----------------------------------------------------------------------

    private fun typeCharacter(text: String) {
        if (text.isEmpty()) return
        clearUndo()
        justInsertedDanda = false
        val editor = target.editorDescriptor
        if (!target.isConnected) {
            publish()
            return
        }

        if (!usesComposition(editor) || !isRomanKey(text)) {
            if (target.hasRomanInput) {
                val shouldConvert = usesComposition(editor) && isTransliterationPunctuation(text)
                commitRoman(correctedWord = null, transliterate = shouldConvert)
            }
            target.commitText(
                text = text,
                addSpaceAfter = false,
                devanagariDigits = false,
            )
            afterLiteralCommit(text)
            return
        }

        if (!target.hasRomanInput) {
            val preceding = target.trailingAsciiWordAtCaret()
            if (preceding != null && !target.hasSelection() && !target.hasWordCharAfterCaret()) {
                target.reopenComposition(preceding, preceding)
            }
        }

        val devanagariDigits = usesDevanagariNumerals(editor)
        target.typeRoman(text)
        val roman = target.romanText()
        composingPreview = if (snapshot.autoTransliterate) {
            target.previewTransliteration(devanagariDigits)
        } else {
            roman
        }
        seedRomanCandidates(roman, composingPreview)
        if (shift == ShiftState.AUTO || shift == ShiftState.ON) shift = ShiftState.OFF
        // refreshCandidates() submits the model request first and publishes the UI state once.
        refreshCandidates()
    }

    private fun typePunctuation(key: KeyDef) {
        clearUndo()
        val text = key.output
        if (!target.isConnected) return
        val currentLayout = layoutId()
        val hadWord = target.hasRomanInput
        val allowPeriodTransliteration = currentLayout != LayoutId.EMAIL && currentLayout != LayoutId.URI
        val committedWord = if (hadWord) {
            val shouldTransliterate = (key.kind != KeyKind.PERIOD || allowPeriodTransliteration) && !target.isDigitOnlyBuffer()
            commitRoman(correctedWord = null, transliterate = shouldTransliterate)
        } else {
            ""
        }
        val out = if (key.kind == KeyKind.PERIOD &&
            mode != KeyboardMode.ENGLISH &&
            allowPeriodTransliteration
        ) {
            val prevChar = if (hadWord) committedWord.lastOrNull() else target.readTextBefore(1)?.lastOrNull()
            val afterAsciiToken = prevChar != null &&
                (prevChar in '0'..'9' || prevChar in 'a'..'z' || prevChar in 'A'..'Z')
            if (afterAsciiToken) "." else "\u0964"
        } else {
            text
        }
        target.commitText(out, addSpaceAfter = false, devanagariDigits = false)
        justInsertedDanda = out == "\u0964" && mode == KeyboardMode.ROMAN
        afterLiteralCommit(out)
    }

    private fun typePunctuationLiteral(text: String) {
        clearUndo()
        if (!target.isConnected) return
        if (target.hasRomanInput) {
            commitRoman(correctedWord = null, transliterate = isTransliterationPunctuation(text))
        }
        target.commitText(text, addSpaceAfter = false, devanagariDigits = false)
        justInsertedDanda = false
        afterLiteralCommit(text)
    }

    /** Space: accept the current word, then insert a space. */
    private fun handleSpace() {
        clearUndo()
        justInsertedDanda = false
        if (!target.isConnected) return
        if (target.hasRomanInput) {
            if (shouldDeferSpace()) {
                pendingSpaceGeneration = generation
                pendingSpaceJob?.cancel()
                pendingSpaceJob = scope.launch {
                    delay(SPACE_DEFER_MS)
                    flushPendingSpace()
                }
                return
            }
            completeSpace(waitMs = SPACE_WAIT_MS)
            return
        }
        // Double space after a Devanagari word turns into danda + space (Gboard's "double-space period").
        if (mode != KeyboardMode.ENGLISH) {
            val before = target.readTextBefore(2)
            if (before != null && before.length == 2 && before[1] == ' ' &&
                before[0] in '\u0900'..'\u097F' &&
                before[0] != '\u0964' && before[0] != '\u0965' &&
                !target.hasSelection()
            ) {
                target.deleteBefore(1)
                target.commitText("\u0964 ", addSpaceAfter = false, devanagariDigits = false)
                lastCommittedWord = null
                updateShiftAfterEdit()
                refreshCandidates()
                return
            }
        }
        target.commitText(" ", addSpaceAfter = false, devanagariDigits = false)
        lastCommittedWord = null
        updateShiftAfterEdit()
        refreshCandidates()
    }

    /** Enter: the editor's own action when it asked for one, a newline otherwise. */
    private fun handleEnter() {
        clearUndo()
        justInsertedDanda = false
        if (!target.isConnected) return
        val editor = target.editorDescriptor
        if (target.hasRomanInput) commitRoman(correctedWord = null, transliterate = false)
        candidates = emptyList()
        if (editor.enterInsertsNewline) {
            target.commitText("\n", addSpaceAfter = false, devanagariDigits = false)
            lastCommittedWord = null
        } else {
            target.invalidateMirror()
            target.performEditorAction()
        }
        updateShiftAfterEdit()
        refreshCandidates()
    }

    private fun handleBackspace() {
        clearUndo()
        justInsertedDanda = false
        if (!target.isConnected) return
        // 0. Active selection: replace the selected range with empty text.
        //    Android's deleteSurroundingText excludes the selection and getTextBeforeCursor
        //    is empty when the selection starts at index 0.
        if (target.deleteSelectedText() != null) {
            composingPreview = ""
            candidates = emptyList()
            lastCommittedWord = null
            updateShiftAfterEdit()
            refreshCandidates()
            return
        }
        // 1. Uncommitted romanized text: delete inside the buffer and keep literal
        //    Roman text in the composing region.
        if (target.hasRomanInput) {
            target.backspaceRoman()
            if (target.hasRomanInput) {
                val roman = target.romanText()
                composingPreview = if (snapshot.autoTransliterate) {
                    target.previewTransliteration(usesDevanagariNumerals())
                } else {
                    roman
                }
                seedRomanCandidates(roman, composingPreview)
            } else {
                composingPreview = ""
                candidates = emptyList()
            }
            publish()
            refreshCandidates()
            return
        }
        // 2. Committed text: delete one grapheme cluster. If Backspace just deleted a trailing space
        //    right after a recently committed word, re-open its Roman composition so the strip immediately
        //    shows the original English word + all alternatives (Gboard / Hamro standard).
        composingPreview = ""
        val deleted = target.deleteClusterAndReturn()
        if (mode == KeyboardMode.ROMAN && !target.editorDescriptor.sensitive) {
            if (deleted == " ") {
                val trailing = target.readTextBefore(CONTEXT_LOOKBACK)?.let { target.trailingWord(it) }
                if (trailing != null) {
                    val roman = target.popRecentCommitIfMatches(trailing)
                    if (roman != null && target.reopenComposition(trailing, roman)) {
                        composingPreview = trailing
                        seedRomanCandidates(roman, trailing)
                        publish()
                        refreshCandidates()
                        return
                    }
                }
            }
            if (deleted != null) {
                val trailingAscii = target.trailingAsciiWordAtCaret()
                if (trailingAscii != null &&
                    !target.hasWordCharAfterCaret() &&
                    target.reopenComposition(trailingAscii, trailingAscii)
                ) {
                    composingPreview = if (snapshot.autoTransliterate) {
                        target.previewTransliteration(usesDevanagariNumerals())
                    } else {
                        trailingAscii
                    }
                    seedRomanCandidates(trailingAscii, composingPreview)
                    publish()
                    refreshCandidates()
                    return
                }
            }
        }
        candidates = emptyList()
        updateShiftAfterEdit()
        refreshCandidates()
    }

    // -----------------------------------------------------------------------
    // Committing the romanized word
    // -----------------------------------------------------------------------

    /**
     * Ends the romanized composition.
     *
     * Words are replaced/transliterated when [correctedWord] is provided
     * (suggestion tap) or when [transliterate] is true (Space or punctuation
     * with [SettingsSnapshot.autoTransliterate] enabled). Other commit triggers
     * keep the literal Roman text as typed.
     */
    private fun commitRoman(
        correctedWord: String?,
        addSpaceAfter: Boolean = false,
        transliterate: Boolean = false,
        waitMs: Long = SPACE_WAIT_MS,
    ): String {
        if (!target.hasRomanInput) return ""
        val roman = target.romanText()
        val shouldTransliterate = correctedWord == null && transliterate && snapshot.autoTransliterate && !keepsLatin(roman)
        spaceWaitMs = waitMs
        val best = if (shouldTransliterate) tlmBest(roman) else null
        val payload = resolveRomanCommitPayload(
            roman = roman,
            composingFieldText = target.composingFieldText(roman),
            correctedWord = correctedWord,
            transliterate = transliterate,
            autoTransliterate = snapshot.autoTransliterate,
            keepLatin = keepsLatin(roman),
            tlmBestText = best?.text,
            bestCommitForm = if (shouldTransliterate && best == null) bestCommitForm() else null,
            phoneticFallback = if (shouldTransliterate && best == null) {
                target.previewTransliteration(usesDevanagariNumerals())
            } else {
                ""
            },
        )
        if (best?.joinPrev == true && snapshot.joinPadayog) {
            target.commitJoined(payload)
        } else {
            target.commitComposition(payload)
        }
        if (addSpaceAfter) {
            target.commitText(" ", addSpaceAfter = false, devanagariDigits = false)
        }
        val previous = lastCommittedWord
        learnWord(payload, roman)
        if (policy.recordLearning && previous != null && previous != payload) {
            runtime.recordBigram(previous, payload)
        }
        lastCommittedWord = payload
        composingPreview = ""
        return payload
    }

    /**
     * The word the space bar (and Enter) should commit, or null to commit exactly
     * what is on screen.
     *
     * Two tiers, both deliberately conservative:
     *
     * 1. **Exact dictionary key.** When the roman buffer is the exact key of a
     *    bundled word, the dictionary spelling is what the user meant: the
     *    deterministic layer cannot recover vowel length that the ASCII key threw
     *    away (`nepal` transliterates to नेपल, the word is नेपाल). This tier does
     *    not require the auto-correct setting, because it is a spelling rather
     *    than a guess - and it is only applied while suggestions are visible, so
     *    the word being committed is always the one the strip is showing.
     * 2. **Auto-correct.** Only for words the dictionary does not know, only with
     *    the setting on, and only when a lexical or personal candidate is on
     *    offer. Unknown proper nouns therefore survive untouched.
     *
     * Sensitive fields never reach either tier.
     */
    private fun bestCommitForm(): String? {
        val editor = target.editorDescriptor
        if (!snapshot.autoTransliterate) return null
        if (runtime.tlm != null && !editor.sensitive) return null
        if (editor.sensitive || !editor.autoCorrectAllowed) return null
        val roman = target.romanText()
        if (keepsLatin(roman)) return roman
        val transliteration = target.previewTransliteration(usesDevanagariNumerals(editor))
        if (transliteration.isEmpty()) return null
        val lexicon = runtime.lexicon ?: return null

        if (snapshot.showSuggestions && !target.isDigitOnlyBuffer()) {
            val exact = lexicon.entryForRoman(target.romanText().lowercase())
            if (exact != null && exact.word != transliteration) return exact.word
        }
        if (!snapshot.autoCorrect) return null
        if (lexicon.isKnownWord(transliteration)) return null
        for (index in candidates.indices) {
            val candidate = candidates[index]
            if (candidate.kind != CandidateKind.LEXICAL && candidate.kind != CandidateKind.PERSONAL) continue
            return if (candidate.text == transliteration) null else candidate.text
        }
        return null
    }

    /** Text before the caret outside our composing region, from the editor mirror (no binder round trip). */
    private fun leftContext(): String = target.leftContextText(LEFT_CONTEXT_CHARS)

    /**
     * The TinyLM pick for the roman buffer, so that Space commits exactly what the strip's first chip shows.
     *
     * Never calls the model on the main thread (the engine is single-flight and may be busy with the previous
     * keystroke): it reads the result the worker already published for the current request, waiting at most
     * [SPACE_WAIT_MS] for it. On a timeout the caller commits the text that is on screen.
     */
    private fun completeSpace(waitMs: Long) {
        spaceWaitMs = waitMs
        commitRoman(correctedWord = null, addSpaceAfter = true, transliterate = true, waitMs = waitMs)
        updateShiftAfterEdit()
        refreshCandidates()
    }

    private fun keepsLatin(roman: String): Boolean {
        if (runtime.tlm?.keepsLatin(roman) == true) return true
        if (target.editorDescriptor.sensitive) return false
        return runtime.keepsLatin(roman)
    }

    /** True when the worker has not yet produced its final answer for the word on screen. */
    private fun shouldDeferSpace(): Boolean {
        if (!snapshot.autoTransliterate) return false
        if (runtime.tlm == null || target.editorDescriptor.sensitive) return false
        val roman = target.romanText()
        if (submittedRoman != roman || submittedGeneration != generation) return false
        for (c in roman) if (!(c in 'a'..'z' || c in 'A'..'Z' || c == '\'')) return false
        if (keepsLatin(roman)) return false
        return !engine.isFinal(generation)
    }

    /** Completes a parked Space with the best result available right now (never waits). */
    private fun flushPendingSpace() {
        if (pendingSpaceGeneration < 0) return
        pendingSpaceGeneration = -1L
        pendingSpaceJob?.cancel()
        pendingSpaceJob = null
        if (!target.isConnected || !target.hasRomanInput) return
        completeSpace(waitMs = 0L)
    }

    private fun cancelPendingSpace() {
        pendingSpaceGeneration = -1L
        pendingSpaceJob?.cancel()
        pendingSpaceJob = null
    }

    private fun tlmBest(roman: String): Candidate? {
        val tlm = runtime.tlm ?: return null
        if (target.editorDescriptor.sensitive) return null
        if (!isTlmRomanBuffer(roman)) return null
        val keepLatin = tlm.keepsLatin(roman) || runtime.keepsLatin(roman)
        if (keepLatin) {
            return Candidate(text = roman, kind = CandidateKind.LITERAL)
        }
        if (submittedRoman != roman || submittedGeneration != generation) return null
        val list = engine.awaitPublished(submittedGeneration, spaceWaitMs)
        return selectTlmBestCandidate(
            roman = roman,
            sensitive = false,
            keepLatin = false,
            publishedCandidates = list,
        )
    }

    override fun onCandidateSelected(candidate: Candidate) {
        flushPendingSpace()
        clearUndo()
        if (!target.isConnected) return
        if (candidate.kind == CandidateKind.UTILITY) {
            // Replace the matched trigger span atomically and never learn utility outputs.
            target.commitUtility(
                replaceLeftChars = candidate.replaceLeftChars,
                replacement = candidate.text,
                addSpaceAfter = true,
            )
            lastCommittedWord = null
            composingPreview = ""
            justInsertedDanda = false
            candidates = emptyList()
            updateShiftAfterEdit()
            refreshCandidates()
            return
        }
        if (target.hasRomanInput) {
            val roman = target.romanText()
            if (candidate.joinPrev && snapshot.joinPadayog) {
                target.commitJoined(candidate.text)
            } else {
                target.commitComposition(candidate.text)
            }
            val previous = lastCommittedWord
            learnWord(candidate.text, roman)
            if (policy.recordLearning && !target.editorDescriptor.sensitive) {
                recordExplicitRomanSelection(runtime, roman, candidate, sensitive = false)
                if (previous != null && previous != candidate.text) {
                    runtime.recordBigram(previous, candidate.text)
                }
            }
            lastCommittedWord = candidate.text
            target.clearBuffer()
            // Like Gboard: accepting a suggestion leaves the caret ready for the next word.
            target.commitText(" ", addSpaceAfter = false, devanagariDigits = false)
        } else if (candidate.text == "." && candidate.hint == "\u0964" && target.readTextBefore(1) == "\u0964") {
            target.replaceBeforeCaret(deleteChars = 1, replacement = ".", addSpaceAfter = false)
            justInsertedDanda = false
            lastCommittedWord = null
        } else {
            val prefix = if (candidate.kind != CandidateKind.PREDICTION) wordPrefixBeforeCaret() else null
            if (prefix != null) {
                target.replaceBeforeCaret(deleteChars = prefix.length, replacement = candidate.text, addSpaceAfter = true)
            } else {
                target.commitText(
                    candidate.text,
                    addSpaceAfter = candidate.kind == CandidateKind.PREDICTION,
                    devanagariDigits = false,
                )
            }
            learnWord(candidate.text, roman = "")
            lastCommittedWord = candidate.text
        }
        composingPreview = ""
        justInsertedDanda = false
        candidates = emptyList()
        updateShiftAfterEdit()
        refreshCandidates()
    }

    // -----------------------------------------------------------------------
    // Script modes, shift and layers
    // -----------------------------------------------------------------------

    private fun cycleMode() {
        setMode(nextToggledMode(mode, activeNepaliMode))
    }

    override fun onCycleModeRequested() {
        cycleMode()
    }

    override fun onModeSelected(mode: KeyboardMode) {
        setMode(mode)
    }

    /** Switching scripts mid-sentence finishes the word in progress first. */
    private fun setMode(next: KeyboardMode) {
        flushPendingSpace()
        justInsertedDanda = false
        if (next == KeyboardMode.ROMAN || next == KeyboardMode.NATIVE) {
            activeNepaliMode = next
        }
        if (next == mode) {
            panel = ImePanel.NONE
            clearWrite()
            publish()
            return
        }
        if (target.isConnected && target.hasRomanInput) {
            commitRoman(correctedWord = null)
        }
        mode = next
        showingSymbols = false
        symbolsAlt = false
        devanagariAlt = false
        composingPreview = ""
        shift = if (next == KeyboardMode.NATIVE) ShiftState.OFF else initialShift()
        candidates = emptyList()
        panel = ImePanel.NONE
        clearWrite()
        publish(layout = layoutForCurrentState())
        refreshCandidates()
    }

    private fun toggleSymbolsPage() {
        symbolsAlt = !symbolsAlt
        publish(layout = layoutForCurrentState())
    }

    private fun toggleSymbols() {
        showingSymbols = !showingSymbols
        symbolsAlt = false
        publish(layout = layoutForCurrentState())
    }

    private fun handleShiftTap() {
        if (mode == KeyboardMode.NATIVE) {
            devanagariAlt = !devanagariAlt
            publish(layout = layoutForCurrentState())
            return
        }
        shift = when (shift) {
            ShiftState.OFF -> ShiftState.ON
            ShiftState.AUTO -> ShiftState.ON
            ShiftState.ON -> ShiftState.OFF
            ShiftState.LOCKED -> ShiftState.OFF
        }
        publish(layout = layoutForCurrentState())
    }

    private fun initialShift(): ShiftState = if (shouldAutoShift()) ShiftState.AUTO else ShiftState.OFF

    private fun shouldAutoShift(): Boolean {
        if (mode != KeyboardMode.ENGLISH) return false
        if (!snapshot.autoCapitalize) return false
        if (!supportsAutoCapitalization(target.editorDescriptor)) return false
        if (!target.isConnected) return false
        return target.isAtSentenceStart()
    }

    private fun updateShiftAfterEdit() {
        shift = when {
            shift == ShiftState.LOCKED -> ShiftState.LOCKED
            shouldAutoShift() -> ShiftState.AUTO
            else -> ShiftState.OFF
        }
        publish(layout = layoutForCurrentState())
    }

    private fun supportsAutoCapitalization(editor: EditorDescriptor): Boolean =
        !editor.sensitive && (editor.kind == EditorKind.TEXT || editor.kind == EditorKind.MULTILINE)

    private fun toggleOneHanded() {
        val next = if (oneHanded == OneHandedSide.OFF) OneHandedSide.LEFT else OneHandedSide.OFF
        onOneHandedChanged(next)
    }

    // -----------------------------------------------------------------------
    // Layout resolution
    // -----------------------------------------------------------------------

    private fun usesDevanagariNumerals(editor: EditorDescriptor = target.editorDescriptor): Boolean =
        snapshot.devanagariNumerals && allowsDevanagariNumerals(editor, mode)

    private fun layoutId(): LayoutId = resolveLayoutId(
        editor = target.editorDescriptor,
        mode = mode,
        showingSymbols = showingSymbols,
        symbolsAlt = symbolsAlt,
        devanagariAlt = devanagariAlt,
    )

    private fun layoutForCurrentState(): KeyboardLayout = resolveLayout(
        editor = target.editorDescriptor,
        mode = mode,
        showingSymbols = showingSymbols,
        symbolsAlt = symbolsAlt,
        devanagariAlt = devanagariAlt,
        shifted = shift.isShifted,
        numberRow = snapshot.numberRow,
        devanagariNumerals = snapshot.devanagariNumerals,
    )

    // -----------------------------------------------------------------------
    // Candidates
    // -----------------------------------------------------------------------

    /**
     * Recomputes the strip for whatever is in front of the caret.
     *
     * Never blocks: the request goes through a conflated channel and the result
     * comes back on the main thread through [onCandidatesReady], tagged with the
     * generation it was requested for. A result whose generation has been
     * superseded by a newer keystroke is dropped instead of displayed, which is
     * what stops the strip from flickering back to an older word.
     */
    /** Synchronously pins the typed English buffer in column 1 and immediate Devanagari preview in column 2. */
    private fun seedRomanCandidates(roman: String, preview: String) {
        if (roman.isEmpty() || !snapshot.showSuggestions || target.editorDescriptor.sensitive) return
        val shown = if (snapshot.autoTransliterate) preview else roman
        val list = ArrayList<Candidate>(2)
        list += Candidate(text = roman, kind = CandidateKind.LITERAL, score = Int.MAX_VALUE)
        val keepLat = keepsLatin(roman)
        if (!keepLat && shown.isNotEmpty() && shown != roman) {
            list += Candidate(
                text = shown,
                hint = roman,
                kind = CandidateKind.TRANSLITERATION,
                score = Int.MAX_VALUE - 1,
            )
        }
        candidates = list
    }

    private fun refreshCandidates() {
        val editor = target.editorDescriptor
        val romanComposing = target.hasRomanInput && !editor.sensitive
        // Hidden suggestion strip still runs the model for the word being typed so Space commits the TinyLM spelling.
        if (editor.sensitive || (!snapshot.showSuggestions && !romanComposing)) {
            generation++
            candidates = emptyList()
            candidatesLoading = false
            publish()
            return
        }
        generation++
        val request = generation

        val utilitiesEnabled = snapshot.smartUtilitiesEnabled && snapshot.showSuggestions && !editor.sensitive
        if (romanComposing) {
            candidatesLoading = true
            val roman = target.romanText()
            if (candidates.firstOrNull()?.text != roman) {
                seedRomanCandidates(roman, composingPreview)
            }
            submittedRoman = roman
            submittedGeneration = request
            engine.submitRoman(
                generation = request,
                buffer = roman,
                previousWord = contextWordBeforeCaret(),
                devanagariDigits = usesDevanagariNumerals(editor),
                leftContext = leftContext(),
                smartUtilitiesEnabled = utilitiesEnabled,
            )
            publish()
            return
        }

        val prefix = wordPrefixBeforeCaret()
        val previous = contextWordBeforeCaret()
        if (prefix == null && previous == null) {
            candidates = if (justInsertedDanda && snapshot.showSuggestions) {
                listOf(Candidate(text = ".", hint = "\u0964", kind = CandidateKind.LITERAL, score = Int.MAX_VALUE))
            } else {
                emptyList()
            }
            candidatesLoading = false
            publish()
            return
        }
        candidatesLoading = true
        if (justInsertedDanda && snapshot.showSuggestions) {
            candidates = listOf(Candidate(text = ".", hint = "\u0964", kind = CandidateKind.LITERAL, score = Int.MAX_VALUE))
        }
        engine.submitPrediction(
            generation = request,
            previousWord = previous,
            devanagariPrefix = prefix,
            devanagariDigits = usesDevanagariNumerals(editor),
            leftContext = leftContext(),
            smartUtilitiesEnabled = utilitiesEnabled,
        )
        publish()
    }

    override fun onCandidatesReady(generation: Long, candidates: List<Candidate>, predictionOnly: Boolean, isFinal: Boolean) {
        if (generation != this.generation) return
        val resolved = if (predictionOnly && justInsertedDanda && snapshot.showSuggestions && candidates.none { it.text == "." && it.hint == "\u0964" }) {
            listOf(Candidate(text = ".", hint = "\u0964", kind = CandidateKind.LITERAL, score = Int.MAX_VALUE)) + candidates
        } else {
            candidates
        }
        this.candidates = resolved
        this.candidatesLoading = false
        if (!predictionOnly && target.hasRomanInput && snapshot.autoTransliterate) {
            val roman = target.romanText()
            val top = if (!keepsLatin(roman)) {
                resolved.firstOrNull { it.kind != CandidateKind.LITERAL && it.kind != CandidateKind.UTILITY }
                    ?: resolved.firstOrNull { it.kind != CandidateKind.UTILITY }
            } else {
                resolved.firstOrNull { it.kind != CandidateKind.UTILITY }
            }
            if (top != null && top.kind != CandidateKind.PREDICTION && top.kind != CandidateKind.UTILITY) {
                composingPreview = top.text
            }
        }
        if (isFinal && pendingSpaceGeneration == generation) {
            // Space was parked waiting for exactly this answer: commit it now.
            flushPendingSpace()
            return
        }
        publish()
    }

    /**
     * The word immediately before the caret, ignoring our own composing text.
     *
     * `getTextBeforeCursor` happily returns the composition, so the composing
     * preview is stripped from the tail before the trailing word is taken.
     */
    private fun contextWordBeforeCaret(): String? {
        lastCommittedWord?.let { return it }
        if (!target.isConnected) return null
        val before = target.leftContextText(CONTEXT_LOOKBACK)
        if (before.isEmpty()) return null
        return target.trailingWord(before)
    }

    /** The run of word characters immediately left of the caret, capped. */
    private fun wordPrefixBeforeCaret(): String? {
        if (!target.isConnected) return null
        val before = target.readTextBefore(PREFIX_LOOKBACK) ?: return null
        if (before.isEmpty()) return null
        var start = before.length
        while (start > 0 && Devanagari.isWordChar(before[start - 1])) start--
        if (start == before.length) return null
        return before.substring(start)
    }

    // -----------------------------------------------------------------------
    // Panels, clipboard, emoji
    // -----------------------------------------------------------------------

    override fun onPanelRequested(panel: ImePanel) {
        flushPendingSpace()
        togglePanel(panel)
    }

    private fun togglePanel(target: ImePanel) {
        val next = if (panel == target) ImePanel.NONE else target
        if (panel == ImePanel.VOICE && next != ImePanel.VOICE) {
            cancelVoiceDownload()
            voiceManager.cancel()
            closeVoiceOnFinalCommit = false
        }
        panel = next
        if (panel != ImePanel.WRITE) clearWrite()
        if (panel == ImePanel.EMOJI) emojiQuery = ""
        publish()
    }

    // -----------------------------------------------------------------------
    // Writing tools (Fix) - all on device, see tlm/TextTools.kt
    // -----------------------------------------------------------------------

    private fun clearUndo() {
        undo = null
        swipeDeleteGestureActive = false
    }

    override fun onUndoRequested() {
        flushPendingSpace()
        val active = undo ?: return
        clearUndo()
        if (target.editorDescriptor.sensitive) {
            publish()
            return
        }
        if (!target.isConnected) {
            publish()
            return
        }
        if (target.hasRomanInput) {
            target.reset()
            composingPreview = ""
        }
        when (active.kind) {
            UndoKind.SWIPE_DELETE -> {
                target.commitText(
                    text = active.originalText,
                    addSpaceAfter = false,
                    devanagariDigits = false,
                )
            }

            UndoKind.WRITE_REPLACE -> {
                target.undoWriteReplacement(
                    startOffset = active.startOffset,
                    replacementLength = active.replacementLength,
                    expectedReplacement = active.replacementText,
                    originalText = active.originalText,
                )
            }
        }
        lastCommittedWord = null
        composingPreview = ""
        justInsertedDanda = false
        candidates = emptyList()
        updateShiftAfterEdit()
        refreshCandidates()
    }

    private fun clearWrite() {
        writeJob?.cancel()
        writeJob = null
        writeTarget = null
        write = WriteToolsState()
    }

    override fun onWriteToolRequested(tool: WriteTool) {
        flushPendingSpace()
        clearUndo()
        if (!target.isConnected) return
        if (target.editorDescriptor.sensitive) return
        if (target.hasRomanInput) {
            commitRoman(correctedWord = null, transliterate = false)
            candidates = emptyList()
        }
        writeJob?.cancel()
        val toolTarget = target.readToolTarget()
        writeTarget = toolTarget
        if (toolTarget == null) {
            write = WriteToolsState(tool = tool, status = WriteStatus.NO_TEXT)
            publish()
            return
        }
        write = WriteToolsState(tool = tool, status = WriteStatus.WORKING, source = toolTarget.text, selection = toolTarget.selection)
        publish()
        writeJob = scope.launch {
            val out = withContext(Dispatchers.Default) {
                // The tools share the TinyLM lexicon: wait for it if the keyboard was only just opened.
                var tools = runtime.textTools()
                var waited = 0L
                while (tools == null && waited < WRITE_WAIT_MS) {
                    delay(100L)
                    waited += 100L
                    tools = runtime.textTools()
                }
                tools?.let {
                    when (tool) {
                        WriteTool.FIX -> it.fix(toolTarget.text)
                    }
                }
            }
            if (writeTarget !== toolTarget) return@launch
            write = when {
                out == null -> write.copy(status = WriteStatus.NO_TEXT)
                out == toolTarget.text -> write.copy(status = WriteStatus.UNCHANGED, result = out)
                else -> write.copy(status = WriteStatus.READY, result = out)
            }
            publish()
        }
    }

    override fun onWriteApply() {
        if (!target.isConnected) return
        val toolTarget = writeTarget ?: return
        val tool = write.tool ?: return
        if (write.status != WriteStatus.READY) return
        val replacement = write.result
        if (!target.replaceToolTarget(toolTarget, replacement)) {
            // The text changed under the panel (another app edit, or the user moved the caret): read it again.
            onWriteToolRequested(tool)
            return
        }
        val nextUndo = if (!target.editorDescriptor.sensitive) {
            UndoSnapshot(
                kind = UndoKind.WRITE_REPLACE,
                originalText = toolTarget.text,
                startOffset = toolTarget.start,
                replacementText = replacement,
                replacementLength = replacement.length,
                selection = toolTarget.selection,
            )
        } else {
            null
        }
        lastCommittedWord = null
        composingPreview = ""
        candidates = emptyList()
        clearWrite()
        undo = nextUndo
        swipeDeleteGestureActive = false
        panel = ImePanel.NONE
        publish()
    }

    override fun onEmojiQueryChanged(query: String) {
        emojiQuery = query
        publish()
    }

    override fun onEmojiCategoryChanged(category: EmojiCategory) {
        emojiCategory = category
        emojiQuery = ""
        publish()
    }

    override fun onEmojiSelected(emoji: String) {
        flushPendingSpace()
        clearUndo()
        if (!target.isConnected) return
        if (target.hasRomanInput) commitRoman(correctedWord = null)
        target.commitText(emoji, addSpaceAfter = false, devanagariDigits = false)
        if (policy.recordEmojiRecents) runtime.recordEmoji(emoji)
        afterLiteralCommit(emoji)
    }

    override fun onClearEmojiRecents() {
        runtime.clearEmojiRecents()
    }

    override fun onClipboardEntrySelected(entry: ClipboardEntry) {
        flushPendingSpace()
        clearUndo()
        if (!target.isConnected) return
        if (target.hasRomanInput) commitRoman(correctedWord = null)
        target.commitText(entry.text, addSpaceAfter = false, devanagariDigits = false)
        afterLiteralCommit(entry.text)
    }

    override fun onClipboardEntryRemoved(entry: ClipboardEntry) {
        runtime.removeClipboardEntry(entry)
    }

    override fun onClipboardEntryPinned(entry: ClipboardEntry) {
        runtime.togglePinClipboardEntry(entry)
    }

    override fun onClipboardCleared() {
        runtime.clearClipboard()
    }

    override fun onOpenSettings() {
        if (policy.settingsKeyOpensLayoutPanel) {
            togglePanel(ImePanel.LAYOUT)
        } else {
            target.openSettings()
        }
    }

    override fun onHideKeyboard() {
        target.hideInputView()
    }

    override fun onSwitchInputMethod() {
        target.switchToNextInputMethod()
    }

    override fun onVoiceInputRequested() {
        flushPendingSpace()
        if (target.editorDescriptor.sensitive) return
        if (panel == ImePanel.VOICE) {
            if (voice.status == VoiceStatus.LISTENING) {
                onVoiceStopRequested()
            } else {
                onVoiceCancelRequested()
            }
            return
        }
        if (target.isConnected && target.hasRomanInput) {
            commitRoman(correctedWord = bestCommitForm())
            candidates = emptyList()
        }
        clearWrite()
        if (!runtime.hasAsrSupport) {
            panel = ImePanel.NONE
            publish()
            target.switchToVoiceInputMethod()
            return
        }
        panel = ImePanel.VOICE
        closeVoiceOnFinalCommit = false
        publish()
        startBuiltInVoice()
    }

    override fun onVoiceStopRequested() {
        if (voice.status == VoiceStatus.LOADING_MODEL || voice.status == VoiceStatus.DOWNLOADING_MODEL) {
            onVoiceCancelRequested()
            return
        }
        closeVoiceOnFinalCommit = true
        if (voice.status == VoiceStatus.LISTENING || voice.status == VoiceStatus.PROCESSING) {
            voiceManager.stopAndCommit()
        } else {
            panel = ImePanel.NONE
            closeVoiceOnFinalCommit = false
            publish()
        }
    }

    override fun onVoiceCancelRequested() {
        closeVoiceOnFinalCommit = false
        cancelVoiceDownload()
        voiceManager.cancel()
        if (panel == ImePanel.VOICE) {
            panel = ImePanel.NONE
        }
        publish()
    }

    override fun onVoiceRestartRequested() {
        if (target.editorDescriptor.sensitive) return
        closeVoiceOnFinalCommit = false
        panel = ImePanel.VOICE
        publish()
        startBuiltInVoice()
    }

    override fun onVoiceBackspaceRequested() {
        handleBackspace()
    }

    override fun onVoicePermissionRequested() {
        requestVoicePermission()
    }

    override fun onVoiceDownloadRequested() {
        if (target.editorDescriptor.sensitive) return
        val fallbackAvailable = target.hasVoiceInputMethod()
        if (runtime.isAsrModelReady()) {
            startBuiltInVoice()
            return
        }
        if (voiceDownloadJob?.isActive == true) return
        panel = ImePanel.VOICE
        val defaultTotalMb = ((np.com.nepalikeyboard.asr.AsrModelStore.MODEL_SIZE_BYTES + 524_288L) / 1_048_576L).toInt()
        voiceManager.showDownloadingModel(
            progress = 0f,
            downloadedMb = 0,
            totalMb = defaultTotalMb,
            systemFallbackAvailable = fallbackAvailable,
        )
        voiceDownloadJob = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    runtime.downloadAsrModel(
                        onProgress = { downloaded, total ->
                            val safeTotal = if (total > 0L) total else np.com.nepalikeyboard.asr.AsrModelStore.MODEL_SIZE_BYTES
                            val fraction = (downloaded.toFloat() / safeTotal.toFloat()).coerceIn(0f, 1f)
                            val dlMb = (downloaded / 1_048_576L).toInt()
                            val totMb = ((safeTotal + 524_288L) / 1_048_576L).toInt().coerceAtLeast(1)
                            scope.launch {
                                if (panel == ImePanel.VOICE && voice.status == VoiceStatus.DOWNLOADING_MODEL) {
                                    voiceManager.showDownloadingModel(
                                        progress = fraction,
                                        downloadedMb = dlMb,
                                        totalMb = totMb,
                                        systemFallbackAvailable = fallbackAvailable,
                                    )
                                }
                            }
                        },
                        isCancelled = { voiceDownloadJob?.isActive != true || panel != ImePanel.VOICE },
                    )
                }
                if (panel == ImePanel.VOICE) {
                    startBuiltInVoice()
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                // User cancelled or panel closed.
            } catch (_: java.util.concurrent.CancellationException) {
                // User cancelled or panel closed.
            } catch (error: Throwable) {
                KeyboardLog.e("Shrota Swara model download failed", error)
                if (panel == ImePanel.VOICE) {
                    voiceManager.showError(
                        message = error.message ?: "Could not download voice model. Check your connection.",
                        systemFallbackAvailable = fallbackAvailable,
                    )
                }
            } finally {
                voiceDownloadJob = null
            }
        }
    }

    override fun onVoiceSystemFallbackRequested() {
        closeVoiceOnFinalCommit = false
        cancelVoiceDownload()
        voiceManager.cancel()
        panel = ImePanel.NONE
        publish()
        target.switchToVoiceInputMethod()
    }

    private fun cancelVoiceDownload() {
        voiceDownloadJob?.cancel()
        voiceDownloadJob = null
    }

    private fun startBuiltInVoice() {
        val fallbackAvailable = target.hasVoiceInputMethod()
        if (!runtime.isAsrModelReady()) {
            voiceManager.showModelNotDownloaded(systemFallbackAvailable = fallbackAvailable)
            return
        }
        if (target.hasRecordAudioPermission()) {
            voiceManager.start(systemFallbackAvailable = fallbackAvailable)
        } else {
            voiceManager.showPermissionRequired(systemFallbackAvailable = fallbackAvailable)
            requestVoicePermission()
        }
    }

    private fun requestVoicePermission() {
        val fallbackAvailable = target.hasVoiceInputMethod()
        target.requestRecordAudioPermission { granted ->
            if (panel != ImePanel.VOICE) return@requestRecordAudioPermission
            if (granted) {
                voiceManager.start(systemFallbackAvailable = fallbackAvailable)
            } else {
                voiceManager.showPermissionRequired(systemFallbackAvailable = fallbackAvailable)
            }
        }
    }

    private fun commitVoiceTranscript(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            if (closeVoiceOnFinalCommit) {
                closeVoiceOnFinalCommit = false
                panel = ImePanel.NONE
                publish()
            }
            return
        }
        if (target.editorDescriptor.sensitive) return
        if (!target.isConnected) return
        clearUndo()
        val before = target.leftContextText(2)
        val needsLeadingSpace = before.isNotEmpty() &&
            !before.last().isWhitespace() &&
            before.last() !in "([\"'\n"
        val payload = if (needsLeadingSpace) " $trimmed" else trimmed
        target.commitText(
            text = payload,
            addSpaceAfter = true,
            devanagariDigits = usesDevanagariNumerals(),
        )
        if (closeVoiceOnFinalCommit) {
            closeVoiceOnFinalCommit = false
            panel = ImePanel.NONE
        }
        afterLiteralCommit(trimmed)
    }

    override fun onOneHandedChanged(side: OneHandedSide) {
        oneHanded = side
        if (policy.persistOneHanded) {
            scope.launch { runtime.setOneHanded(side) }
        }
        publish()
    }

    /**
     * Live height drag from the in-keyboard layout sheet.
     *
     * The input view resizes on every callback so the drag feels direct, but the
     * value is only written to DataStore once the drag settles: a slider gesture
     * otherwise produces one disk transaction per pixel.
     */
    override fun onKeyboardHeightRequested(scale: Float) {
        val coerced = scale.coerceIn(MIN_HEIGHT_SCALE, MAX_HEIGHT_SCALE)
        target.applyKeyboardHeightScale(coerced)
        heightPersistJob?.cancel()
        heightPersistJob = scope.launch {
            delay(HEIGHT_PERSIST_DELAY_MS)
            runCatching { runtime.setKeyboardHeightScale(coerced) }
                .onFailure { error -> KeyboardLog.w("Height persist failed: ${error.message}") }
        }
    }

    // -----------------------------------------------------------------------
    // Learning
    // -----------------------------------------------------------------------

    /**
     * Feeds one committed word to the personal model.
     *
     * Never called for password or opt-out fields, for single characters or for
     * pure digits: those carry no predictive value and are exactly what users do
     * not want remembered.
     */
    private fun learnWord(word: String, roman: String) {
        if (!policy.recordLearning) return
        if (word.length < 2) return
        if (target.editorDescriptor.sensitive) return
        if (!hasLetter(word)) return
        runtime.recordWord(word, roman)
    }

    private fun hasLetter(text: String): Boolean {
        for (index in text.indices) {
            val c = text[index]
            if (c in 'a'..'z' || c in 'A'..'Z' || Devanagari.isDevanagariBlock(c)) return true
        }
        return false
    }

    private fun flushLearning() {
        if (!policy.recordLearning) return
        learningFlushJob?.cancel()
        learningFlushJob = scope.launch {
            runCatching { runtime.flushLearning() }
                .onFailure { error -> KeyboardLog.w("Learning flush failed: ${error.message}") }
        }
    }

    // -----------------------------------------------------------------------
    // Clipboard observation
    // -----------------------------------------------------------------------

    private fun syncClipboardObservation() {
        val shouldObserve = policy.observeClipboard && shouldObserveClipboard(
            inputViewVisible = inputViewVisible,
            clipboardEnabled = snapshot.clipboardEnabled,
            editorSensitive = target.editorDescriptor.sensitive,
        )
        if (shouldObserve == clipboardObserving) return
        clipboardObserving = shouldObserve
        if (shouldObserve) {
            runtime.startClipboardObservation()
        } else {
            runtime.stopClipboardObservation()
        }
    }

    // -----------------------------------------------------------------------
    // Publishing
    // -----------------------------------------------------------------------

    private fun usesComposition(editor: EditorDescriptor): Boolean =
        mode == KeyboardMode.ROMAN && !editor.sensitive && !editor.kind.isNumericPad()

    private fun isRomanKey(text: String): Boolean {
        if (text.length != 1) return false
        val c = text[0]
        return c in 'a'..'z' || c in 'A'..'Z'
    }

    private fun afterLiteralCommit(text: String) {
        lastCommittedWord = null
        composingPreview = ""
        val boundary = text.length == 1 && (
            text[0] == '.' || text[0] == '!' || text[0] == '?' ||
                text[0] == Devanagari.DANDA || text[0] == '\n'
            )
        if (boundary) {
            updateShiftAfterEdit()
        } else {
            publish()
        }
        refreshCandidates()
    }

    private fun EditorKind.isNumericPad(): Boolean = when (this) {
        EditorKind.NUMBER, EditorKind.DECIMAL, EditorKind.PHONE, EditorKind.DATE, EditorKind.TIME -> true
        else -> false
    }

    /**
     * Publishes the model as one immutable snapshot.
     *
     * Called from every mutation path. The equality check means a gesture that
     * changes nothing visible (sliding a finger across keys, a released repeat)
     * costs one structural comparison and no state emission at all.
     */
    private fun publish(layout: KeyboardLayout? = null) {
        val current = _state.value
        val resolvedLayout = layout ?: current.layout ?: layoutForCurrentState()
        val editor = target.editorDescriptor
        val next = ImeUiState(
            ready = ready,
            mode = mode,
            layout = resolvedLayout,
            layoutId = resolvedLayout.id,
            shift = shift,
            panel = panel,
            showingSymbols = showingSymbols,
            symbolsAlt = symbolsAlt,
            devanagariAlt = devanagariAlt,
            editor = editor,
            candidates = candidates,
            candidatesLoading = candidatesLoading,
            romanBuffer = target.romanText(),
            composingPreview = composingPreview,
            suggestionsVisible = snapshot.showSuggestions,
            toolbarVisible = snapshot.showToolbar,
            voiceInputAvailable = voiceInputAvailable,
            numberRow = snapshot.numberRow,
            devanagariNumerals = snapshot.devanagariNumerals,
            autoTransliterate = snapshot.autoTransliterate,
            autoCorrect = snapshot.autoCorrect,
            longPressSymbols = snapshot.longPressSymbols,
            cursorDragEnabled = snapshot.cursorDragEnabled,
            swipeDeleteEnabled = snapshot.swipeDeleteEnabled,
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
            clipboardEntries = if (editor.sensitive) emptyList() else clipboardEntries,
            clipboardEnabled = snapshot.clipboardEnabled && !editor.sensitive,
            emojiRecents = emojiRecents,
            emojiQuery = emojiQuery,
            emojiCategory = emojiCategory,
            write = write,
            voice = voice,
            undo = if (editor.sensitive) null else undo,
            theme = snapshot,
        )
        if (next != current) _state.value = next
    }

    internal companion object {
        const val CONTEXT_LOOKBACK = 64
        const val LEFT_CONTEXT_CHARS = 120
        const val SPACE_WAIT_MS = 12L
        const val SPACE_DEFER_MS = 35L
        const val PREFIX_LOOKBACK = 24
        const val MIN_HEIGHT_SCALE = 0.7f
        const val MAX_HEIGHT_SCALE = 1.6f
        const val HEIGHT_PERSIST_DELAY_MS = 220L
        const val WRITE_WAIT_MS = 15_000L

        internal fun shouldObserveClipboard(
            inputViewVisible: Boolean,
            clipboardEnabled: Boolean,
            editorSensitive: Boolean,
        ): Boolean = inputViewVisible && clipboardEnabled && !editorSensitive

        /**
         * Devanagari numerals apply only in Nepali letter modes (`ROMAN` and `NATIVE`)
         * and their symbols layers on plain text fields, never in English mode or
         * structured/sensitive fields.
         */
        fun allowsDevanagariNumerals(editor: EditorDescriptor, mode: KeyboardMode): Boolean =
            !editor.sensitive &&
                (editor.kind == EditorKind.TEXT || editor.kind == EditorKind.MULTILINE) &&
                mode != KeyboardMode.ENGLISH

        fun resolveLayoutId(
            editor: EditorDescriptor,
            mode: KeyboardMode,
            showingSymbols: Boolean,
            symbolsAlt: Boolean,
            devanagariAlt: Boolean,
        ): LayoutId {
            when (editor.kind) {
                EditorKind.NUMBER, EditorKind.DECIMAL, EditorKind.DATE, EditorKind.TIME -> return LayoutId.NUMERIC
                EditorKind.PHONE -> return LayoutId.PHONE
                else -> Unit
            }
            if (editor.sensitive) return LayoutId.ENGLISH
            if (showingSymbols) return if (symbolsAlt) LayoutId.SYMBOLS_ALT else LayoutId.SYMBOLS
            return when (mode) {
                KeyboardMode.ROMAN -> when (editor.kind) {
                    EditorKind.EMAIL -> LayoutId.EMAIL
                    EditorKind.URI -> LayoutId.URI
                    else -> LayoutId.ROMAN
                }

                KeyboardMode.NATIVE -> if (devanagariAlt) LayoutId.DEVANAGARI_ALT else LayoutId.DEVANAGARI
                KeyboardMode.ENGLISH -> LayoutId.ENGLISH
            }
        }

        fun resolveLayout(
            editor: EditorDescriptor,
            mode: KeyboardMode,
            showingSymbols: Boolean,
            symbolsAlt: Boolean,
            devanagariAlt: Boolean,
            shifted: Boolean,
            numberRow: Boolean,
            devanagariNumerals: Boolean,
        ): KeyboardLayout {
            val id = resolveLayoutId(editor, mode, showingSymbols, symbolsAlt, devanagariAlt)
            return LayoutCatalog.resolve(
                id = id,
                shifted = shifted && id.isLetterLayout,
                numberRow = numberRow && id.isLetterLayout,
                devanagariNumerals = devanagariNumerals && allowsDevanagariNumerals(editor, mode),
            )
        }

        internal fun resolveNepaliMode(mode: KeyboardMode): KeyboardMode = when (mode) {
            KeyboardMode.ROMAN, KeyboardMode.NATIVE -> mode
            KeyboardMode.ENGLISH -> KeyboardMode.ROMAN
        }

        internal fun nextToggledMode(current: KeyboardMode, activeNepaliMode: KeyboardMode): KeyboardMode =
            if (current == KeyboardMode.ENGLISH) resolveNepaliMode(activeNepaliMode) else KeyboardMode.ENGLISH

        internal fun isTlmRomanBuffer(roman: String): Boolean {
            if (roman.isEmpty()) return false
            for (c in roman) if (!(c in 'a'..'z' || c in 'A'..'Z' || c == '\'')) return false
            return true
        }

        internal fun selectTlmBestCandidate(
            roman: String,
            sensitive: Boolean,
            keepLatin: Boolean,
            publishedCandidates: List<Candidate>?,
        ): Candidate? {
            if (sensitive) return null
            if (!isTlmRomanBuffer(roman)) return null
            if (keepLatin) return Candidate(text = roman, kind = CandidateKind.LITERAL)
            return publishedCandidates?.firstOrNull { it.kind == CandidateKind.TRANSLITERATION }
        }

        internal fun recordExplicitRomanSelection(
            learning: LearningRepository,
            roman: String,
            candidate: Candidate,
            sensitive: Boolean,
        ): Boolean {
            if (sensitive) return false
            if (candidate.kind == CandidateKind.LITERAL && isAsciiLatinMatch(candidate.text, roman)) {
                learning.recordLatinSelection(roman)
                return true
            }
            if (candidate.kind != CandidateKind.LITERAL) {
                if (candidate.usesDevanagari) {
                    learning.demoteLatinSelection(roman)
                }
                learning.recordRomanPick(roman, candidate.text)
                return true
            }
            return false
        }

        internal fun recordExplicitRomanSelection(
            runtime: ControllerRuntime,
            roman: String,
            candidate: Candidate,
            sensitive: Boolean,
        ): Boolean {
            if (sensitive) return false
            if (candidate.kind == CandidateKind.LITERAL && isAsciiLatinMatch(candidate.text, roman)) {
                runtime.recordLatinSelection(roman)
                return true
            }
            if (candidate.kind != CandidateKind.LITERAL) {
                if (candidate.usesDevanagari) {
                    runtime.demoteLatinSelection(roman)
                }
                runtime.recordRomanPick(roman, candidate.text)
                return true
            }
            return false
        }

        internal fun isAsciiLatinMatch(candidateText: String, roman: String): Boolean {
            if (roman.length < 2) return false
            if (!candidateText.equals(roman, ignoreCase = true)) return false
            var hasLetter = false
            for (index in roman.indices) {
                val c = roman[index]
                when {
                    c in 'a'..'z' || c in 'A'..'Z' -> hasLetter = true
                    c == '\'' -> Unit
                    else -> return false
                }
            }
            return hasLetter
        }

        internal fun isTransliterationPunctuation(text: String): Boolean {
            if (text.length != 1) return false
            return when (text[0]) {
                '.', ',', '!', '?', ';', ':', ')', ']', '}', '"', '\u0964', '\u0965', '\u2026' -> true
                else -> false
            }
        }

        internal fun resolveRomanCommitPayload(
            roman: String,
            composingFieldText: String,
            correctedWord: String?,
            transliterate: Boolean,
            autoTransliterate: Boolean,
            keepLatin: Boolean,
            tlmBestText: String?,
            bestCommitForm: String?,
            phoneticFallback: String,
        ): String {
            if (correctedWord != null) return correctedWord
            val shouldTransliterate = transliterate && autoTransliterate && !keepLatin
            return if (shouldTransliterate) {
                tlmBestText ?: bestCommitForm ?: phoneticFallback.ifEmpty { roman }
            } else {
                composingFieldText
            }
        }
    }
}
