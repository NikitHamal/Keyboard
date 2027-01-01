package np.com.nepalikeyboard.ime

import android.os.Handler
import android.os.Looper
import android.view.inputmethod.InputConnection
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
import np.com.nepalikeyboard.engine.EnglishLexicon
import np.com.nepalikeyboard.engine.GlidePath
import np.com.nepalikeyboard.engine.unicode.Devanagari
import np.com.nepalikeyboard.keyboard.FeedbackConfig
import np.com.nepalikeyboard.keyboard.KeyDef
import np.com.nepalikeyboard.keyboard.KeyKind
import np.com.nepalikeyboard.keyboard.KeyboardLayout
import np.com.nepalikeyboard.keyboard.LayoutCatalog
import np.com.nepalikeyboard.keyboard.LayoutId
import np.com.nepalikeyboard.keyboard.isLetterLayout
import np.com.nepalikeyboard.util.EmojiCategory
import np.com.nepalikeyboard.util.KeyboardLog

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
    private val host: ImeHost,
    private val runtime: ImeRuntime,
    private val scope: CoroutineScope,
    private val clockMillis: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val wallClockMillis: () -> Long = System::currentTimeMillis,
) : KeyboardActionSink, CandidateEngine.Callback {

    private val composer = CompositionController(host)

    private val engine = CandidateEngine(
        scope = scope,
        learning = runtime.learning,
        lexiconProvider = { runtime.lexicon },
        tlmProvider = { runtime.tlm },
        englishLexiconProvider = { runtime.englishLexicon },
        emojiRecentsProvider = { runtime.emoji.recents.value },
        callback = this,
    )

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
    private var lastShiftTapAtMs: Long = NO_SHIFT_TAP_MS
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
    private var dismissedClipboardChip: ClipboardEntry? = null
    private var inputViewVisible = false
    private var clipboardObserving = false
    private var emojiRecents: List<String> = emptyList()
    private var emojiQuery = ""
    private var emojiSearchActive = false
    private var emojiCategory: EmojiCategory = EmojiCategory.SMILEYS

    private var write = WriteToolsState()
    private var writeTarget: CompositionController.ToolTarget? = null
    private var writeJob: Job? = null

    private var voice = VoiceTypingState()
    private var closeVoiceOnFinalCommit = false
    private var voiceDownloadProgress = np.com.nepalikeyboard.asr.ModelDownloadProgress()
    private var voiceDownloadMobileDataOverride = false
    private var pendingVoiceAfterPermissionUntilMs: Long = 0L
    private var voicePermissionPermanentlyDenied: Boolean = false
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
        isAedReady = { runtime.isAedRescorerReady() },
        isEnglishKeepEnabled = { snapshot.voiceKeepEnglish },
        englishKeepPostprocessorProvider = { runtime.asrEnglishKeepPostprocessor() },
        onFinalTranscriptWithOriginal = { text, originalDevanagariText, englishKeepCount ->
            commitVoiceTranscript(
                text = text,
                originalDevanagariText = originalDevanagariText,
                englishKeepCount = englishKeepCount,
            )
        },
        onSessionStarted = { runtime.onAsrSessionStarted() },
        onSessionEnded = { runtime.onAsrSessionEnded() },
    )
    val voiceMeterLevel: StateFlow<Float> = voiceManager.meterLevel

    private var handwriting = HandwritingState()
    private val handwritingManager = np.com.nepalikeyboard.handwriting.HandwritingManager(
        scope = scope,
        onStateChanged = { next ->
            handwriting = next
            publish()
        },
        onCandidatesRecognized = { recognized ->
            applyHandwritingCandidates(recognized)
        },
    )

    private var undo: UndoSnapshot? = null
    private var lastGlideCommitWord: String? = null
    private var lastGlideRomanKey: String? = null
    private var suppressEnglishAutoCorrectForBuffer: String? = null
    private var swipeDeleteGestureActive = false
    private val textEditing = TextEditingSession(
        composer = composer,
        inputConnection = { host.inputConnection },
        isSensitive = { host.editorDescriptor.sensitive },
        flushComposition = { flushCompositionForTextEditing() },
        clearUndo = { clearUndo() },
        performBackspace = { handleBackspace() },
        onStateChanged = { publish() },
        onEditorMutated = {
            composingPreview = ""
            candidates = emptyList()
            lastCommittedWord = null
            updateShiftAfterEdit()
            refreshCandidates()
        },
    )

    private var learningFlushJob: Job? = null
    private var heightPersistJob: Job? = null

    /** The roman buffer and generation of the last request handed to the model worker (for the Space commit). */
    private var submittedRoman: String = ""
    private var submittedGeneration = 0L

    // Phase 4: primitive 2D tap coordinate buffer for Romanized QWERTY spatial correction
    // (declared before init {} per AGENTS.md).
    private val romanTapXs = FloatArray(64)
    private val romanTapYs = FloatArray(64)
    private var romanTapCount = 0

    // Phase 4: 1-word retrospective homograph disambiguation state (auto-commits only; never
    // overwrites explicit user candidate chip picks).
    private var lastAutoCommitWord: String? = null
    private var lastAutoCommitRoman: String? = null
    private var lastAutoCommitLeftWords: List<String> = emptyList()
    private var lastAutoCommitExplicit = false

    private fun clearRomanTaps() {
        romanTapCount = 0
    }

    private fun clearLastAutoCommit() {
        lastAutoCommitWord = null
        lastAutoCommitRoman = null
        lastAutoCommitLeftWords = emptyList()
        lastAutoCommitExplicit = false
    }

    // Space and English punctuation commits never block the UI thread. When the worker is still
    // running for an unseen word, the commit is parked here (the composing word stays on screen)
    // and completes the instant the final result arrives, or after SPACE_DEFER_MS, or when any
    // other input comes first - so committed text stays in exact keystroke order.
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingCommits = PendingCommitCoordinator(
        delayMs = SPACE_DEFER_MS,
        schedule = { delayMs, runnable -> mainHandler.postDelayed(runnable, delayMs) },
        cancelScheduled = { runnable -> mainHandler.removeCallbacks(runnable) },
        onExecute = ::executePendingCommit,
    )
    private val clipboardChipExpiry = Runnable { publish() }

    init {
        runtime.ensureLexicon()
        runtime.ensureEnglishLexicon()
        runtime.ensureTlm()
        scope.launch {
            runtime.tlmReady.collect { available ->
                if (available) refreshCandidates()
            }
        }
        scope.launch {
            runtime.settings.snapshotState.collect { settings -> applySettings(settings) }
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
        // The dictionary is optional: until it lands, transliteration, literal
        // input and personal words all work, and this collector simply refreshes
        // the strip once the lexical candidates become available.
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
        scope.launch {
            runtime.observeVoiceDownload().collect { progress ->
                applyVoiceDownloadProgress(progress)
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
        voiceManager.setKeepEnglishEnabled(settings.voiceKeepEnglish)
        if ((settings.autoTransliterate != previous.autoTransliterate ||
                settings.nepanglishChatKeep != previous.nepanglishChatKeep) && composer.hasRomanInput
        ) {
            val roman = composer.romanText()
            composingPreview = if (settings.autoTransliterate && !keepsLatin(roman)) {
                composer.previewTransliteration(usesDevanagariNumerals())
            } else {
                roman
            }
            seedRomanCandidates(roman, composingPreview)
            refreshCandidates()
        } else if (
            settings.smartUtilitiesEnabled != previous.smartUtilitiesEnabled ||
            settings.emojiSuggestionsEnabled != previous.emojiSuggestionsEnabled ||
            settings.devanagariNumerals != previous.devanagariNumerals
        ) {
            refreshCandidates()
        }
        if (settings.keyboardHeightScale != previous.keyboardHeightScale) {
            // The view applies its own size immediately; this keeps the persisted
            // value and the on-screen height in step without waiting for DataStore.
            host.applyKeyboardHeightScale(settings.keyboardHeightScale)
        }
        if (settings.voiceDownloadWifiOnly != previous.voiceDownloadWifiOnly) {
            voiceDownloadMobileDataOverride = false
            if (panel == ImePanel.VOICE && voiceDownloadProgress.isActive) {
                applyVoiceDownloadProgress(voiceDownloadProgress)
            }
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
        cancelPendingCommit()
        voiceManager.cancel()
        closeVoiceOnFinalCommit = false
        handwritingManager.deactivate()
        inputViewVisible = true
        panel = ImePanel.NONE
        textEditing.resetSelectionMode()
        clearWrite()
        clearUndo()
        suppressEnglishAutoCorrectForBuffer = null
        showingSymbols = false
        symbolsAlt = false
        devanagariAlt = false
        candidates = emptyList()
        lastCommittedWord = null
        emojiQuery = ""
        emojiSearchActive = false
        composingPreview = ""
        justInsertedDanda = false
        composer.reset(host.inputConnection)
        voiceInputAvailable = runtime.hasAsrSupport || host.hasVoiceInputMethod()
        lastShiftTapAtMs = NO_SHIFT_TAP_MS
        shift = initialShift()
        syncClipboardObservation()
        publish(layout = layoutForCurrentState())
        refreshCandidates()

        val resumeVoice = !host.editorDescriptor.sensitive &&
            runtime.hasAsrSupport &&
            pendingVoiceAfterPermissionUntilMs > 0L &&
            clockMillis() <= pendingVoiceAfterPermissionUntilMs
        if (resumeVoice) {
            pendingVoiceAfterPermissionUntilMs = 0L
            panel = ImePanel.VOICE
            publish()
            if (host.hasRecordAudioPermission()) {
                voicePermissionPermanentlyDenied = false
                startBuiltInVoice()
            } else {
                voiceManager.showPermissionRequired(
                    systemFallbackAvailable = host.hasVoiceInputMethod(),
                    permanentlyDenied = voicePermissionPermanentlyDenied,
                )
            }
        }
    }

    /** Input view hidden: nothing may keep writing into the editor. */
    fun onInputViewHidden() {
        cancelPendingCommit()
        cancelClipboardChipExpiry()
        voiceManager.cancel()
        closeVoiceOnFinalCommit = false
        deactivateHandwritingAndRelease()
        inputViewVisible = false
        composer.reset(host.inputConnection)
        panel = ImePanel.NONE
        textEditing.resetSelectionMode()
        emojiQuery = ""
        emojiSearchActive = false
        clearWrite()
        clearUndo()
        suppressEnglishAutoCorrectForBuffer = null
        showingSymbols = false
        symbolsAlt = false
        composingPreview = ""
        justInsertedDanda = false
        lastShiftTapAtMs = NO_SHIFT_TAP_MS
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
        cancelPendingCommit()
        voiceManager.cancel()
        closeVoiceOnFinalCommit = false
        if (panel == ImePanel.VOICE) panel = ImePanel.NONE
        if (panel == ImePanel.HANDWRITING) {
            deactivateHandwritingAndRelease()
            panel = ImePanel.NONE
        }
        if (panel == ImePanel.TEXT_EDITING) {
            panel = ImePanel.NONE
        }
        textEditing.resetSelectionMode()
        composer.reset(host.inputConnection)
        clearRomanTaps()
        clearLastAutoCommit()
        clearUndo()
        suppressEnglishAutoCorrectForBuffer = null
        candidates = emptyList()
        composingPreview = ""
        justInsertedDanda = false
        lastCommittedWord = null
        emojiQuery = ""
        emojiSearchActive = false
        showingSymbols = false
        symbolsAlt = false
        devanagariAlt = false
        lastShiftTapAtMs = NO_SHIFT_TAP_MS
        shift = initialShift()
        syncClipboardObservation()
        publish(layout = layoutForCurrentState())
        refreshCandidates()
    }

    /** The editor went away with no successor. */
    fun editorFinished() {
        cancelPendingCommit()
        cancelClipboardChipExpiry()
        voiceManager.cancel()
        closeVoiceOnFinalCommit = false
        if (panel == ImePanel.VOICE) panel = ImePanel.NONE
        if (panel == ImePanel.HANDWRITING) {
            deactivateHandwritingAndRelease()
            panel = ImePanel.NONE
        }
        if (panel == ImePanel.TEXT_EDITING) {
            panel = ImePanel.NONE
        }
        textEditing.resetSelectionMode()
        emojiQuery = ""
        emojiSearchActive = false
        inputViewVisible = false
        composer.reset(host.inputConnection)
        composer.clearBuffer()
        clearUndo()
        suppressEnglishAutoCorrectForBuffer = null
        candidates = emptyList()
        composingPreview = ""
        justInsertedDanda = false
        lastShiftTapAtMs = NO_SHIFT_TAP_MS
        generation++
        syncClipboardObservation()
        publish()
        flushLearning()
    }

    /** Service is being torn down: release any external listeners immediately. */
    fun onDestroy() {
        cancelPendingCommit()
        cancelClipboardChipExpiry()
        voiceManager.destroy()
        deactivateHandwritingAndRelease()
        inputViewVisible = false
        clipboardObserving = false
        runtime.clipboard.stopObservation()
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
        lastShiftTapAtMs = NO_SHIFT_TAP_MS
        val externalMove = composer.isExternalSelectionUpdate()
        composer.noteSelectionUpdate(selectionStart, selectionEnd)
        val dropped = composer.reconcileSelection(
            composingStart = composingStart,
            composingEnd = composingEnd,
            selectionStart = selectionStart,
            selectionEnd = selectionEnd,
        )
        if (dropped) {
            cancelPendingCommit()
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
        if (externalMove && mode == KeyboardMode.ENGLISH && !composer.hasRomanInput && !host.editorDescriptor.sensitive) {
            refreshCandidates()
        }
    }

    // -----------------------------------------------------------------------
    // Hot lane: keys
    // -----------------------------------------------------------------------

    override fun onKeyPressed(key: KeyDef) {
        val searchStep = EmojiSearchRouter.onKeyPressed(panel, emojiSearchActive, emojiQuery, key)
        if (searchStep.outcome != EmojiSearchRouter.Outcome.PASS_THROUGH) {
            applyEmojiSearchStep(searchStep)
            return
        }
        if (key.kind != KeyKind.SHIFT) {
            lastShiftTapAtMs = NO_SHIFT_TAP_MS
        }
        when (key.kind) {
            KeyKind.BACKSPACE -> {
                if (pendingCommits.hasPending) {
                    cancelPendingCommit()
                    return
                }
                handleBackspace()
            }
            else -> Unit
        }
    }

    override fun onKeyReleased(key: KeyDef) {
        onKeyReleased(key, Float.NaN, Float.NaN)
    }

    override fun onKeyReleased(key: KeyDef, tapX: Float, tapY: Float) {
        val searchStep = EmojiSearchRouter.onKeyReleased(panel, emojiSearchActive, emojiQuery, key)
        if (searchStep.outcome != EmojiSearchRouter.Outcome.PASS_THROUGH) {
            applyEmojiSearchStep(searchStep)
            return
        }
        flushPendingCommit()
        if (key.kind != KeyKind.SHIFT) {
            lastShiftTapAtMs = NO_SHIFT_TAP_MS
        }
        when (key.kind) {
            KeyKind.CHARACTER -> {
                if (mode == KeyboardMode.ROMAN &&
                    !showingSymbols &&
                    key.output.length == 1 &&
                    (key.output[0] in 'a'..'z' || key.output[0] in 'A'..'Z') &&
                    romanTapCount == composer.romanLength &&
                    romanTapCount < romanTapXs.size
                ) {
                    romanTapXs[romanTapCount] = tapX
                    romanTapYs[romanTapCount] = tapY
                    romanTapCount++
                } else if (key.kind == KeyKind.CHARACTER) {
                    clearRomanTaps()
                }
                typeCharacter(key.output)
            }
            KeyKind.COMMA, KeyKind.PERIOD -> typePunctuation(key)
            KeyKind.SPACE -> handleSpace()
            KeyKind.ENTER -> handleEnter()
            KeyKind.SHIFT -> handleShiftTap()
            KeyKind.SYMBOLS -> if (key.output == "page") toggleSymbolsPage() else toggleSymbols()
            KeyKind.LAYOUT_SWITCH -> cycleMode()
            KeyKind.EMOJI -> togglePanel(ImePanel.EMOJI)
            KeyKind.CLIPBOARD -> togglePanel(ImePanel.CLIPBOARD)
            KeyKind.SETTINGS -> host.openSettings()
            KeyKind.HIDE -> host.hideInputView()
            KeyKind.VOICE -> onVoiceInputRequested()
            KeyKind.ONE_HANDED -> toggleOneHanded()
            else -> Unit
        }
    }

    override fun onKeyLongPressed(key: KeyDef, option: String?) {
        val searchStep = EmojiSearchRouter.onKeyLongPressed(panel, emojiSearchActive, emojiQuery, option)
        if (searchStep.outcome != EmojiSearchRouter.Outcome.PASS_THROUGH) {
            applyEmojiSearchStep(searchStep)
            return
        }
        flushPendingCommit()
        lastShiftTapAtMs = NO_SHIFT_TAP_MS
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
        if (EmojiSearchRouter.isActive(panel, emojiSearchActive)) return
        flushPendingCommit()
        if (characters == 0) return
        val hadUndo = undo != null
        clearUndo()
        composer.moveCursor(host.inputConnection ?: return, characters)
        if (hadUndo) publish()
    }

    override fun onSwipeDelete(words: Int) {
        val searchStep = EmojiSearchRouter.onSwipeDelete(panel, emojiSearchActive, emojiQuery, words)
        if (searchStep.outcome != EmojiSearchRouter.Outcome.PASS_THROUGH) {
            applyEmojiSearchStep(searchStep)
            return
        }
        flushPendingCommit()
        if (words <= 0) return
        val ic = host.inputConnection ?: return
        dismissRecentClipboardChip()
        if (composer.hasRomanInput) {
            // The swipe started on the uncommitted word: consume that first, then
            // fall through to committed text for however many steps remain.
            composer.reset(ic)
            composingPreview = ""
            candidates = emptyList()
            publish()
        }
        val result = composer.deleteWords(ic, words)
        if (result.count > 0) {
            if (!host.editorDescriptor.sensitive && result.deletedText.isNotEmpty()) {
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
            } else if (host.editorDescriptor.sensitive) {
                clearUndo()
            }
            refreshCandidates()
        }
    }

    override fun onGestureFinished() {
        swipeDeleteGestureActive = false
        publish()
    }

    override fun onGlidePathCommitted(path: GlidePath) {
        if (EmojiSearchRouter.isActive(panel, emojiSearchActive)) return
        val editor = host.editorDescriptor
        if (!snapshot.glideTypingEnabled || editor.sensitive) return
        if (mode != KeyboardMode.ENGLISH && mode != KeyboardMode.ROMAN) return
        if (path.layoutId != LayoutId.ENGLISH && path.layoutId != LayoutId.ROMAN) return
        flushPendingCommit()
        dismissRecentClipboardChip()
        generation++
        val request = generation
        candidatesLoading = true
        val shiftMode = when (shift) {
            ShiftState.LOCKED -> CandidateEngine.GLIDE_SHIFT_LOCKED
            ShiftState.AUTO, ShiftState.ON -> CandidateEngine.GLIDE_SHIFT_TITLE
            ShiftState.OFF -> CandidateEngine.GLIDE_SHIFT_OFF
        }
        engine.submitGlide(
            generation = request,
            path = path,
            englishMode = mode == KeyboardMode.ENGLISH,
            autoTransliterate = snapshot.autoTransliterate,
            devanagariDigits = usesDevanagariNumerals(editor),
            previousWord = contextWordBeforeCaret(),
            leftContext = leftContext(),
            shiftMode = shiftMode,
        )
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
        if (EmojiSearchRouter.isActive(panel, emojiSearchActive)) {
            emojiQuery = EmojiSearchRouter.backspace(emojiQuery)
            publish()
            return
        }
        if (pendingCommits.hasPending) {
            cancelPendingCommit()
            return
        }
        handleBackspace()
    }

    /** `KEYCODE_FORWARD_DEL`: deletes active selection, or one grapheme cluster to the right of the caret. */
    fun hardwareForwardDelete() {
        flushPendingCommit()
        clearUndo()
        justInsertedDanda = false
        val ic = host.inputConnection ?: return
        if (composer.deleteClusterForward(ic)) {
            composingPreview = ""
            candidates = emptyList()
            lastCommittedWord = null
            updateShiftAfterEdit()
        }
        refreshCandidates()
    }

    /** `KEYCODE_ENTER` / `KEYCODE_NUMPAD_ENTER`. */
    fun hardwareEnter() {
        if (EmojiSearchRouter.isActive(panel, emojiSearchActive)) {
            emojiSearchActive = false
            publish()
            return
        }
        flushPendingCommit()
        handleEnter()
    }

    /** `KEYCODE_SPACE`. */
    fun hardwareSpace() {
        if (EmojiSearchRouter.isActive(panel, emojiSearchActive)) {
            emojiQuery = EmojiSearchRouter.append(emojiQuery, " ")
            publish()
            return
        }
        flushPendingCommit()
        handleSpace()
    }

    // -----------------------------------------------------------------------
    // Text insertion
    // -----------------------------------------------------------------------

    private fun typeCharacter(text: String) {
        if (text.isEmpty()) return
        clearUndo()
        dismissRecentClipboardChip()
        justInsertedDanda = false
        val editor = host.editorDescriptor
        val ic = host.inputConnection
        if (ic == null) {
            publish()
            return
        }

        if (!usesComposition(editor) || !isComposingKey(text)) {
            val shouldConvert = usesComposition(editor) && isTransliterationPunctuation(text)
            if (composer.hasRomanInput) {
                val roman = composer.romanText()
                if (hasCurrentEnglishSubmission(roman) &&
                    shouldDeferEnglishCharacterCommit(
                        mode = mode,
                        usesComposition = usesComposition(editor),
                        hasRomanInput = true,
                        text = text,
                        buffer = roman,
                        autoCorrect = snapshot.autoCorrect,
                        editor = editor,
                        lexicon = runtime.englishLexicon,
                        isPersonalWord = ::isPersonalEnglishWord,
                        isFinal = engine.isFinal(generation),
                        suppressed = suppressEnglishAutoCorrectForBuffer == roman,
                    )
                ) {
                    pendingCommits.park(
                        PendingCommit.Punctuation(
                            generation = generation,
                            text = text,
                            transliterate = true,
                        ),
                    )
                    return
                }
                commitRoman(ic, correctedWord = null, transliterate = shouldConvert)
            }
            composer.commitText(
                ic = ic,
                text = text,
                addSpaceAfter = false,
                devanagariDigits = false,
            )
            undo = appendTrailingToAutocorrectUndo(undo, text)
            afterLiteralCommit(text)
            return
        }
        suppressEnglishAutoCorrectForBuffer = null

        if (!composer.hasRomanInput) {
            val preceding = composer.trailingAsciiWordAtCaret(ic)
            if (preceding != null && !composer.hasSelection(ic) && !composer.hasWordCharAfterCaret(ic)) {
                composer.reopenComposition(ic, preceding, preceding)
            }
        }

        val devanagariDigits = usesDevanagariNumerals(editor)
        composer.typeRoman(ic, text)
        val roman = composer.romanText()
        composingPreview = if (mode == KeyboardMode.ROMAN && snapshot.autoTransliterate) {
            composer.previewTransliteration(devanagariDigits)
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
        dismissRecentClipboardChip()
        val text = key.output
        val ic = host.inputConnection ?: return
        val currentLayout = layoutId()
        val hadWord = composer.hasRomanInput
        val allowPeriodTransliteration = currentLayout != LayoutId.EMAIL && currentLayout != LayoutId.URI
        if (hadWord) {
            val roman = composer.romanText()
            if (hasCurrentEnglishSubmission(roman) &&
                shouldDeferEnglishPunctuationCommit(
                    mode = mode,
                    hasRomanInput = true,
                    keyKind = key.kind,
                    layoutId = currentLayout,
                    buffer = roman,
                    autoCorrect = snapshot.autoCorrect,
                    editor = host.editorDescriptor,
                    lexicon = runtime.englishLexicon,
                    isPersonalWord = ::isPersonalEnglishWord,
                    isFinal = engine.isFinal(generation),
                    suppressed = suppressEnglishAutoCorrectForBuffer == roman,
                )
            ) {
                pendingCommits.park(
                    PendingCommit.Punctuation(
                        generation = generation,
                        text = text,
                        transliterate = true,
                    ),
                )
                return
            }
        }
        val committedWord = if (hadWord) {
            val shouldTransliterate = key.kind != KeyKind.PERIOD || allowPeriodTransliteration
            commitRoman(ic, correctedWord = null, transliterate = shouldTransliterate)
        } else {
            ""
        }
        val out = if (key.kind == KeyKind.PERIOD &&
            mode != KeyboardMode.ENGLISH &&
            allowPeriodTransliteration
        ) {
            val prevChar = if (hadWord) committedWord.lastOrNull() else composer.readTextBefore(ic, 1)?.lastOrNull()
            val afterAsciiToken = prevChar != null &&
                (prevChar in '0'..'9' || prevChar in 'a'..'z' || prevChar in 'A'..'Z')
            if (afterAsciiToken) "." else "\u0964"
        } else {
            text
        }
        composer.commitText(ic, out, addSpaceAfter = false, devanagariDigits = false)
        undo = appendTrailingToAutocorrectUndo(undo, out)
        justInsertedDanda = out == "\u0964" && mode == KeyboardMode.ROMAN
        afterLiteralCommit(out)
    }

    private fun typePunctuationLiteral(text: String) {
        clearUndo()
        dismissRecentClipboardChip()
        val ic = host.inputConnection ?: return
        val shouldTransliterate = isTransliterationPunctuation(text)
        if (composer.hasRomanInput) {
            val roman = composer.romanText()
            if (hasCurrentEnglishSubmission(roman) &&
                shouldDeferEnglishPunctuationLiteralCommit(
                    mode = mode,
                    hasRomanInput = true,
                    text = text,
                    buffer = roman,
                    autoCorrect = snapshot.autoCorrect,
                    editor = host.editorDescriptor,
                    lexicon = runtime.englishLexicon,
                    isPersonalWord = ::isPersonalEnglishWord,
                    isFinal = engine.isFinal(generation),
                    suppressed = suppressEnglishAutoCorrectForBuffer == roman,
                )
            ) {
                pendingCommits.park(
                    PendingCommit.Punctuation(
                        generation = generation,
                        text = text,
                        transliterate = true,
                    ),
                )
                return
            }
        }
        completePunctuation(ic, text = text, transliterate = shouldTransliterate)
    }

    /** Space: accept the current word, then insert a space. */
    private fun handleSpace() {
        clearUndo()
        dismissRecentClipboardChip()
        justInsertedDanda = false
        val ic = host.inputConnection ?: return
        if (composer.hasRomanInput) {
            if (shouldDeferSpace()) {
                pendingCommits.park(PendingCommit.Space(generation = generation))
                return
            }
            completeSpace(ic, waitMs = SPACE_WAIT_MS)
            return
        }
        clearSymbolsOnSpace()
        // Double-space punctuation: ". " after an English ASCII letter/digit, or danda + space after Devanagari.
        val before = composer.readTextBefore(ic, 2)
        val doubleSpace = doubleSpacePunctuation(mode, host.editorDescriptor, before)
        if (doubleSpace != null && !composer.hasSelection(ic)) {
            composer.deleteBefore(ic, 1)
            composer.commitText(ic, doubleSpace, addSpaceAfter = false, devanagariDigits = false)
            lastCommittedWord = null
            updateShiftAfterEdit()
            refreshCandidates()
            return
        }
        composer.commitText(ic, " ", addSpaceAfter = false, devanagariDigits = false)
        lastCommittedWord = null
        updateShiftAfterEdit()
        refreshCandidates()
    }

    /** Enter: the editor's own action when it asked for one, a newline otherwise. */
    private fun handleEnter() {
        clearUndo()
        dismissRecentClipboardChip()
        justInsertedDanda = false
        val ic = host.inputConnection ?: return
        val editor = host.editorDescriptor
        if (composer.hasRomanInput) commitRoman(ic, correctedWord = null, transliterate = false)
        candidates = emptyList()
        if (editor.enterInsertsNewline) {
            composer.commitText(ic, "\n", addSpaceAfter = false, devanagariDigits = false)
            lastCommittedWord = null
        } else {
            composer.invalidateMirror()
            host.performEditorAction()
        }
        updateShiftAfterEdit()
        refreshCandidates()
    }

    private fun handleBackspace() {
        val activeUndo = undo
        clearUndo()
        dismissRecentClipboardChip()
        justInsertedDanda = false
        if (composer.hasRomanInput) {
            if (romanTapCount > 0) romanTapCount = (romanTapCount - 1).coerceAtMost((composer.romanLength - 1).coerceAtLeast(0))
        } else {
            clearRomanTaps()
            clearLastAutoCommit()
        }
        val ic = host.inputConnection ?: return
        // 0. Active selection: replace the selected range with empty text.
        //    Android's deleteSurroundingText excludes the selection and getTextBeforeCursor
        //    is empty when the selection starts at index 0.
        if (composer.deleteSelectedText(ic) != null) {
            composingPreview = ""
            candidates = emptyList()
            lastCommittedWord = null
            updateShiftAfterEdit()
            refreshCandidates()
            return
        }
        // 0.5. Single-tap Backspace immediately after an automatic correction restores the
        //      original typed text literally without reopening composition.
        if (shouldRevertAutoCorrectOnBackspace(
                activeUndo = activeUndo,
                hasRomanInput = composer.hasRomanInput,
                hasSelection = composer.hasSelection(ic),
                sensitive = host.editorDescriptor.sensitive,
            ) &&
            revertAutoCorrect(ic, activeUndo!!)
        ) {
            composingPreview = ""
            candidates = emptyList()
            lastCommittedWord = null
            updateShiftAfterEdit()
            refreshCandidates()
            return
        }
        // 0.6. Single-tap Backspace immediately after a glided commit removes the entire
        //      glided word and its auto-inserted leading space in one step.
        if (shouldRevertGlideCommitOnBackspace(
                activeUndo = activeUndo,
                hasRomanInput = composer.hasRomanInput,
                hasSelection = composer.hasSelection(ic),
                sensitive = host.editorDescriptor.sensitive,
            ) &&
            revertGlideCommit(composer, ic, activeUndo!!)
        ) {
            composingPreview = ""
            candidates = emptyList()
            lastCommittedWord = null
            updateShiftAfterEdit()
            refreshCandidates()
            return
        }
        // 1. Uncommitted romanized text: delete inside the buffer and keep literal
        //    Roman text in the composing region.
        if (composer.hasRomanInput) {
            suppressEnglishAutoCorrectForBuffer = null
            composer.backspaceRoman(ic)
            if (composer.hasRomanInput) {
                val roman = composer.romanText()
                composingPreview = if (mode == KeyboardMode.ROMAN && snapshot.autoTransliterate) {
                    composer.previewTransliteration(usesDevanagariNumerals())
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
        //    right after a recently committed word, re-open its composition so the strip immediately
        //    shows the word + alternatives (Gboard / Hamro standard).
        composingPreview = ""
        val deleted = composer.deleteClusterAndReturn(ic)
        if (usesComposition(host.editorDescriptor)) {
            if ((mode == KeyboardMode.ROMAN || mode == KeyboardMode.ENGLISH) && deleted == " ") {
                val reopened = reopenRecentCommitAfterSpace(mode, composer, ic)
                if (reopened != null) {
                    val (roman, composing) = reopened
                    suppressEnglishAutoCorrectForBuffer = if (mode == KeyboardMode.ENGLISH && roman != reopened.third) {
                        roman
                    } else {
                        null
                    }
                    composingPreview = composing
                    seedRomanCandidates(roman, composing)
                    publish()
                    refreshCandidates()
                    return
                }
            }
            if (deleted != null) {
                val trailingAscii = composer.trailingAsciiWordAtCaret(ic)
                if (trailingAscii != null &&
                    !composer.hasWordCharAfterCaret(ic) &&
                    composer.reopenComposition(ic, trailingAscii, trailingAscii)
                ) {
                    composingPreview = if (mode == KeyboardMode.ROMAN && snapshot.autoTransliterate) {
                        composer.previewTransliteration(usesDevanagariNumerals())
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
        ic: InputConnection,
        correctedWord: String?,
        addSpaceAfter: Boolean = false,
        transliterate: Boolean = false,
        waitMs: Long = SPACE_WAIT_MS,
    ): String {
        if (!composer.hasRomanInput) return ""
        val roman = composer.romanText()
        val editor = host.editorDescriptor
        if (mode == KeyboardMode.ENGLISH) {
            val precomputedCorrection = if (submittedRoman == roman && submittedGeneration == generation) {
                engine.publishedEnglishAutoCorrection(submittedGeneration)
            } else {
                null
            }
            val suppressed = suppressEnglishAutoCorrectForBuffer == roman
            suppressEnglishAutoCorrectForBuffer = null
            val payload = resolveEnglishCommitPayload(
                buffer = roman,
                correctedWord = correctedWord,
                allowAutoCorrect = transliterate && snapshot.autoCorrect && editor.autoCorrectAllowed && !suppressed,
                lexicon = runtime.englishLexicon,
                precomputedAutoCorrection = precomputedCorrection,
                isPersonalWord = ::isPersonalEnglishWord,
            )
            composer.commitComposition(ic, payload, addSpaceAfter = addSpaceAfter)
            undo = buildEnglishAutocorrectUndo(
                originalBuffer = roman,
                committedPayload = payload,
                correctedWord = correctedWord,
                transliterate = transliterate,
                sensitive = editor.sensitive,
                addSpaceAfter = addSpaceAfter,
            )
            val previous = lastCommittedWord
            learnWord(payload, roman = "")
            if (canLearnInEditor(editor) && previous != null && previous != payload) {
                runtime.learning.recordBigram(previous, payload)
            }
            lastCommittedWord = payload
            composingPreview = ""
            return payload
        }
        val shouldTransliterate = correctedWord == null && transliterate && snapshot.autoTransliterate && !keepsLatin(roman)
        spaceWaitMs = waitMs
        val best = if (shouldTransliterate) tlmBest(roman) else null
        val commitFormResolution = if (shouldTransliterate && best == null) resolveBestCommitForm() else null
        val payload = resolveRomanCommitPayload(
            roman = roman,
            composingFieldText = composer.composingFieldText(roman),
            correctedWord = correctedWord,
            transliterate = transliterate,
            autoTransliterate = snapshot.autoTransliterate,
            keepLatin = keepsLatin(roman),
            tlmBestText = best?.text,
            bestCommitForm = commitFormResolution?.text,
            phoneticFallback = if (shouldTransliterate && best == null) {
                composer.previewTransliteration(usesDevanagariNumerals())
            } else {
                ""
            },
        )
        val prevLeftWords = np.com.nepalikeyboard.tlm.ContextualReranker.extractLeftWords(leftContext(), maxWords = 4)
        val joinedPrev = best?.joinPrev == true && snapshot.joinPadayog
        if (joinedPrev) {
            composer.commitJoined(ic, payload)
            if (addSpaceAfter) {
                composer.commitText(ic, " ", addSpaceAfter = false, devanagariDigits = false)
            }
        } else {
            composer.commitComposition(ic, payload, addSpaceAfter = addSpaceAfter)
        }
        clearRomanTaps()
        // Phase 4: 1-word retrospective homograph disambiguation on the previously auto-committed
        // word when strongly disambiguated by [payload]. Explicit user picks are NEVER overwritten.
        val prevAutoWord = lastAutoCommitWord
        val prevAutoRoman = lastAutoCommitRoman
        val prevAutoLeft = lastAutoCommitLeftWords
        val prevWasExplicit = lastAutoCommitExplicit
        if (!prevWasExplicit &&
            !joinedPrev &&
            !editor.sensitive &&
            prevAutoWord != null &&
            prevAutoRoman != null &&
            snapshot.autoTransliterate
        ) {
            val disambiguated = runtime.tlm?.rerankPreviousWord(
                prevCommitted = prevAutoWord,
                prevRoman = prevAutoRoman,
                prevLeftWords = prevAutoLeft,
                nextWord = payload,
            )
            if (disambiguated != null && disambiguated != prevAutoWord) {
                val trailing = " " + payload + (if (addSpaceAfter) " " else "")
                composer.replaceWordBeforeCaret(
                    ic = ic,
                    oldWord = prevAutoWord,
                    newWord = disambiguated,
                    trailingText = trailing,
                )
            }
        }
        if (correctedWord == null && shouldTransliterate && !joinedPrev && !editor.sensitive) {
            lastAutoCommitWord = payload
            lastAutoCommitRoman = roman
            lastAutoCommitLeftWords = prevLeftWords
            lastAutoCommitExplicit = false
        } else {
            clearLastAutoCommit()
            lastAutoCommitExplicit = true
        }
        val previous = lastCommittedWord
        learnWord(payload, roman)
        if (canLearnInEditor(editor) && previous != null && previous != payload) {
            runtime.learning.recordBigram(previous, payload)
        }
        lastCommittedWord = payload
        composingPreview = ""
        if (commitFormResolution != null && commitFormResolution.autoCorrected && payload == commitFormResolution.text) {
            undo = buildAutoCorrectUndoSnapshot(
                originalText = commitFormResolution.originalText,
                committedText = payload,
                addSpaceAfter = addSpaceAfter,
                sensitive = editor.sensitive,
            )
        }
        return payload
    }

    private fun isPersonalEnglishWord(word: String): Boolean {
        if (runtime.learning.isPersonal(word)) return true
        val lower = EnglishLexicon.asciiLowercase(word)
        if (runtime.learning.isPersonal(lower)) return true
        return runtime.learning.personalState.value.any { it.word.equals(word, ignoreCase = true) }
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
    private data class CommitFormResolution(
        val text: String,
        val autoCorrected: Boolean,
        val originalText: String = "",
    )

    private fun bestCommitForm(): String? = resolveBestCommitForm()?.text

    private fun resolveBestCommitForm(): CommitFormResolution? {
        val editor = host.editorDescriptor
        if (!snapshot.autoTransliterate) return null
        if (runtime.tlm != null && !editor.sensitive) return null
        if (editor.sensitive) return null
        val roman = composer.romanText()
        if (keepsLatin(roman)) return CommitFormResolution(text = roman, autoCorrected = false)
        val transliteration = composer.previewTransliteration(usesDevanagariNumerals(editor))
        if (transliteration.isEmpty()) return null
        val lexicon = runtime.lexicon ?: return null

        if (snapshot.showSuggestions && !composer.isDigitOnlyBuffer()) {
            val exact = lexicon.entryForRoman(composer.romanText().lowercase())
            if (exact != null && exact.word != transliteration) {
                return CommitFormResolution(text = exact.word, autoCorrected = false)
            }
        }
        if (!snapshot.autoCorrect || !editor.autoCorrectAllowed) return null
        if (lexicon.isKnownWord(transliteration)) return null
        for (index in candidates.indices) {
            val candidate = candidates[index]
            if (candidate.kind != CandidateKind.LEXICAL && candidate.kind != CandidateKind.PERSONAL) continue
            return if (candidate.text == transliteration) {
                null
            } else {
                CommitFormResolution(
                    text = candidate.text,
                    autoCorrected = true,
                    originalText = transliteration,
                )
            }
        }
        return null
    }

    /** Text before the caret outside our composing region, from the editor mirror (no binder round trip). */
    private fun leftContext(): String {
        val ic = host.inputConnection ?: return ""
        return composer.leftContextText(ic, LEFT_CONTEXT_CHARS)
    }

    /**
     * The TinyLM pick for the roman buffer, so that Space commits exactly what the strip's first chip shows.
     *
     * Never calls the model on the main thread (the engine is single-flight and may be busy with the previous
     * keystroke): it reads the result the worker already published for the current request, waiting at most
     * [SPACE_WAIT_MS] for it. On a timeout the caller commits the text that is on screen.
     */
    private fun completeSpace(ic: InputConnection, waitMs: Long) {
        spaceWaitMs = waitMs
        commitRoman(ic, correctedWord = null, addSpaceAfter = true, transliterate = true)
        clearSymbolsOnSpace()
        updateShiftAfterEdit()
        refreshCandidates()
    }

    private var spaceWaitMs = SPACE_WAIT_MS

    private fun keepsLatin(roman: String): Boolean {
        if (runtime.tlm?.keepsLatin(roman) == true) return true
        if (host.editorDescriptor.sensitive) return false
        return runtime.learning.keepsLatin(roman)
    }

    private fun completePunctuation(ic: InputConnection, text: String, transliterate: Boolean) {
        if (composer.hasRomanInput) {
            commitRoman(ic, correctedWord = null, transliterate = transliterate)
        }
        composer.commitText(ic, text, addSpaceAfter = false, devanagariDigits = false)
        undo = appendTrailingToAutocorrectUndo(undo, text)
        justInsertedDanda = false
        afterLiteralCommit(text)
    }

    private fun hasCurrentEnglishSubmission(roman: String): Boolean =
        submittedRoman == roman && submittedGeneration == generation

    /** True when the worker has not yet produced its final answer for the word on screen. */
    private fun shouldDeferSpace(): Boolean {
        val roman = composer.romanText()
        if (!hasCurrentEnglishSubmission(roman)) return false
        if (mode == KeyboardMode.ENGLISH) {
            if (suppressEnglishAutoCorrectForBuffer == roman) return false
            return shouldDeferEnglishSpace(
                buffer = roman,
                autoCorrect = snapshot.autoCorrect,
                editor = host.editorDescriptor,
                lexicon = runtime.englishLexicon,
                isPersonalWord = ::isPersonalEnglishWord,
                isFinal = engine.isFinal(generation),
            )
        }
        if (!snapshot.autoTransliterate) return false
        if (runtime.tlm == null || host.editorDescriptor.sensitive) return false
        for (c in roman) if (!(c in 'a'..'z' || c in 'A'..'Z' || c == '\'')) return false
        if (keepsLatin(roman)) return false
        return !engine.isFinal(generation)
    }

    private fun executePendingCommit(pending: PendingCommit) {
        val ic = host.inputConnection ?: return
        if (!composer.hasRomanInput) return
        when (pending) {
            is PendingCommit.Space -> completeSpace(ic, waitMs = 0L)
            is PendingCommit.Punctuation -> completePunctuation(
                ic = ic,
                text = pending.text,
                transliterate = pending.transliterate,
            )
        }
    }

    /** Completes any parked Space or punctuation commit with the best result available right now (never waits). */
    private fun flushPendingCommit() {
        pendingCommits.flush()
    }

    private fun cancelPendingCommit() {
        pendingCommits.cancel()
    }

    private fun tlmBest(roman: String): Candidate? {
        val tlm = runtime.tlm ?: return null
        if (host.editorDescriptor.sensitive) return null
        if (!isTlmRomanBuffer(roman)) return null
        val keepLatin = tlm.keepsLatin(roman) || runtime.learning.keepsLatin(roman)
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
        flushPendingCommit()
        clearRomanTaps()
        clearLastAutoCommit()
        lastAutoCommitExplicit = true
        val glideWord = lastGlideCommitWord
        val glideRoman = lastGlideRomanKey
        clearUndo()
        suppressEnglishAutoCorrectForBuffer = null
        dismissRecentClipboardChip()
        val ic = host.inputConnection ?: return
        if (candidate.kind == CandidateKind.HANDWRITING) {
            composer.commitText(
                ic = ic,
                text = candidate.text,
                addSpaceAfter = false,
                devanagariDigits = false,
            )
            learnWord(candidate.text, roman = "")
            lastCommittedWord = candidate.text
            composingPreview = ""
            justInsertedDanda = false
            candidates = emptyList()
            handwritingManager.clearCanvas()
            updateShiftAfterEdit()
            publish()
            return
        }
        if (candidate.kind == CandidateKind.UTILITY) {
            // Replace the matched trigger span atomically and never learn utility outputs.
            composer.commitUtility(
                ic = ic,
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
        if (candidate.kind == CandidateKind.EMOJI) {
            if (composer.hasRomanInput) {
                composer.commitComposition(ic, candidate.text, addSpaceAfter = true)
            } else {
                composer.commitText(
                    ic = ic,
                    text = candidate.text,
                    addSpaceAfter = true,
                    devanagariDigits = false,
                )
            }
            if (!host.editorDescriptor.sensitive) {
                runtime.emoji.record(candidate.text)
            }
            lastCommittedWord = null
            composingPreview = ""
            justInsertedDanda = false
            candidates = emptyList()
            updateShiftAfterEdit()
            refreshCandidates()
            return
        }
        if (composer.hasRomanInput) {
            val roman = composer.romanText()
            if (candidate.joinPrev && snapshot.joinPadayog) {
                composer.commitJoined(ic, candidate.text)
            } else {
                composer.commitComposition(ic, candidate.text)
            }
            val previous = lastCommittedWord
            val editor = host.editorDescriptor
            if (mode == KeyboardMode.ENGLISH) {
                learnWord(candidate.text, roman = "")
            } else {
                learnWord(candidate.text, roman)
                recordExplicitRomanSelection(
                    learning = runtime.learning,
                    roman = roman,
                    candidate = candidate,
                    sensitive = editor.sensitive,
                    noPersonalizedLearning = editor.noPersonalizedLearning,
                )
            }
            if (canLearnInEditor(editor) && previous != null && previous != candidate.text) {
                runtime.learning.recordBigram(previous, candidate.text)
            }
            lastCommittedWord = candidate.text
            composer.clearBuffer()
            // Like Gboard: accepting a suggestion leaves the caret ready for the next word.
            composer.commitText(ic, " ", addSpaceAfter = false, devanagariDigits = false)
        } else if (candidate.text == "." && candidate.hint == "\u0964" && composer.readTextBefore(ic, 1) == "\u0964") {
            composer.replaceBeforeCaret(ic, deleteChars = 1, replacement = ".", addSpaceAfter = false)
            justInsertedDanda = false
            lastCommittedWord = null
        } else if (glideWord != null && candidate.kind != CandidateKind.PREDICTION) {
            if (candidate.text != glideWord && composer.leftContextText(ic, glideWord.length) == glideWord) {
                composer.replaceBeforeCaret(
                    ic = ic,
                    deleteChars = glideWord.length,
                    replacement = candidate.text,
                    addSpaceAfter = false,
                )
            }
            val previous = lastCommittedWord
            val editor = host.editorDescriptor
            if (mode == KeyboardMode.ENGLISH) {
                learnWord(candidate.text, roman = "")
            } else {
                val roman = glideRoman.orEmpty()
                learnWord(candidate.text, roman)
                if (roman.isNotEmpty()) {
                    recordExplicitRomanSelection(
                        learning = runtime.learning,
                        roman = roman,
                        candidate = candidate,
                        sensitive = editor.sensitive,
                        noPersonalizedLearning = editor.noPersonalizedLearning,
                    )
                }
            }
            if (canLearnInEditor(editor) && previous != null && previous != candidate.text) {
                runtime.learning.recordBigram(previous, candidate.text)
            }
            lastCommittedWord = candidate.text
        } else {
            val prefix = if (candidate.kind != CandidateKind.PREDICTION) wordPrefixBeforeCaret() else null
            if (prefix != null) {
                composer.replaceBeforeCaret(ic, deleteChars = prefix.length, replacement = candidate.text, addSpaceAfter = true)
            } else {
                composer.commitText(
                    ic,
                    candidate.text,
                    addSpaceAfter = candidate.kind == CandidateKind.PREDICTION,
                    devanagariDigits = false,
                )
            }
            val previous = lastCommittedWord
            learnWord(candidate.text, roman = "")
            if (canLearnInEditor(host.editorDescriptor) && previous != null && previous != candidate.text) {
                runtime.learning.recordBigram(previous, candidate.text)
            }
            lastCommittedWord = candidate.text
        }
        composingPreview = ""
        justInsertedDanda = false
        candidates = emptyList()
        updateShiftAfterEdit()
        refreshCandidates()
    }

    override fun onCandidateRemoved(candidate: Candidate) {
        if (!np.com.nepalikeyboard.keyboard.isRemovableCandidate(candidate)) return
        if (!host.editorDescriptor.sensitive) {
            runtime.learning.forgetWord(candidate.text)
        }
        candidates = candidates.filterNot { it == candidate }
        publish()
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
        flushPendingCommit()
        justInsertedDanda = false
        lastShiftTapAtMs = NO_SHIFT_TAP_MS
        if (next == KeyboardMode.ROMAN || next == KeyboardMode.NATIVE) {
            activeNepaliMode = next
        }
        if (next == mode) {
            if (panel == ImePanel.HANDWRITING) deactivateHandwritingAndRelease()
            panel = ImePanel.NONE
            textEditing.resetSelectionMode()
            emojiSearchActive = false
            clearWrite()
            publish()
            return
        }
        host.inputConnection?.let { ic ->
            if (composer.hasRomanInput) commitRoman(ic, correctedWord = null)
        }
        mode = next
        clearUndo()
        suppressEnglishAutoCorrectForBuffer = null
        showingSymbols = false
        symbolsAlt = false
        devanagariAlt = false
        composingPreview = ""
        shift = if (next == KeyboardMode.NATIVE) ShiftState.OFF else initialShift()
        candidates = emptyList()
        if (panel == ImePanel.HANDWRITING) deactivateHandwritingAndRelease()
        panel = ImePanel.NONE
        textEditing.resetSelectionMode()
        emojiSearchActive = false
        clearWrite()
        publish(layout = layoutForCurrentState())
        refreshCandidates()
    }

    private fun clearSymbolsOnSpace() {
        if (showingSymbols) {
            showingSymbols = false
            symbolsAlt = false
        }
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
        val outcome = resolveShiftTap(
            mode = mode,
            shift = shift,
            devanagariAlt = devanagariAlt,
            lastShiftTapAtMs = lastShiftTapAtMs,
            nowMs = clockMillis(),
            composer = composer,
            ic = host.inputConnection,
        )
        shift = outcome.shift
        devanagariAlt = outcome.devanagariAlt
        lastShiftTapAtMs = outcome.lastShiftTapAtMs
        publish(layout = layoutForCurrentState())
    }

    private fun initialShift(): ShiftState = if (shouldAutoShift()) ShiftState.AUTO else ShiftState.OFF

    private fun shouldAutoShift(): Boolean {
        if (mode != KeyboardMode.ENGLISH) return false
        if (!snapshot.autoCapitalize) return false
        if (!supportsAutoCapitalization(host.editorDescriptor)) return false
        val ic = host.inputConnection ?: return false
        return composer.isAtSentenceStart(ic)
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

    private fun usesDevanagariNumerals(editor: EditorDescriptor = host.editorDescriptor): Boolean =
        snapshot.devanagariNumerals && allowsDevanagariNumerals(editor, mode)

    private fun layoutId(): LayoutId = resolveLayoutId(
        editor = host.editorDescriptor,
        mode = mode,
        showingSymbols = showingSymbols,
        symbolsAlt = symbolsAlt,
        devanagariAlt = devanagariAlt,
    )

    private fun layoutForCurrentState(): KeyboardLayout = resolveLayout(
        editor = host.editorDescriptor,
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
    /** Synchronously pins the typed buffer in column 1 and immediate Devanagari preview in column 2 (Roman mode). */
    private fun seedRomanCandidates(roman: String, preview: String) {
        if (roman.isEmpty() || !snapshot.showSuggestions || host.editorDescriptor.sensitive) return
        val list = ArrayList<Candidate>(2)
        list += Candidate(text = roman, kind = CandidateKind.LITERAL, score = Int.MAX_VALUE)
        if (mode == KeyboardMode.ROMAN) {
            val shown = if (snapshot.autoTransliterate) preview else roman
            val keepLat = keepsLatin(roman)
            if (!keepLat && shown.isNotEmpty() && shown != roman && !runtime.learning.isSuppressed(shown)) {
                list += Candidate(
                    text = shown,
                    hint = roman,
                    kind = CandidateKind.TRANSLITERATION,
                    score = Int.MAX_VALUE - 1,
                )
            }
        }
        candidates = list
    }

    private fun refreshCandidates() {
        val editor = host.editorDescriptor
        val romanComposing = composer.hasRomanInput && !editor.sensitive
        // Hidden suggestion strip still runs the worker for Roman transliteration and English autocorrect.
        if (!shouldSubmitCandidates(
                editorSensitive = editor.sensitive,
                showSuggestions = snapshot.showSuggestions,
                romanComposing = romanComposing,
                mode = mode,
                autoCorrect = snapshot.autoCorrect,
                editorAutoCorrectAllowed = editor.autoCorrectAllowed,
            )
        ) {
            generation++
            candidates = emptyList()
            candidatesLoading = false
            publish()
            return
        }
        generation++
        val request = generation

        val utilitiesEnabled = snapshot.smartUtilitiesEnabled && snapshot.showSuggestions && !editor.sensitive
        val emojiEnabled = snapshot.emojiSuggestionsEnabled && snapshot.showSuggestions && !editor.sensitive
        if (romanComposing) {
            candidatesLoading = true
            val roman = composer.romanText()
            if (candidates.firstOrNull()?.text != roman) {
                seedRomanCandidates(roman, composingPreview)
            }
            submittedRoman = roman
            submittedGeneration = request
            if (mode == KeyboardMode.ENGLISH) {
                engine.submitEnglish(
                    generation = request,
                    buffer = roman,
                    previousWord = contextWordBeforeCaret(),
                    leftContext = leftContext(),
                    smartUtilitiesEnabled = utilitiesEnabled,
                    emojiSuggestionsEnabled = emojiEnabled,
                    autoCorrectEnabled = snapshot.autoCorrect &&
                        editor.autoCorrectAllowed &&
                        suppressEnglishAutoCorrectForBuffer != roman,
                )
            } else {
                val hasTaps = romanTapCount == roman.length && romanTapCount > 0
                engine.submitRoman(
                    generation = request,
                    buffer = roman,
                    previousWord = contextWordBeforeCaret(),
                    devanagariDigits = usesDevanagariNumerals(editor),
                    leftContext = leftContext(),
                    smartUtilitiesEnabled = utilitiesEnabled,
                    emojiSuggestionsEnabled = emojiEnabled,
                    tapXs = if (hasTaps) romanTapXs.copyOf(romanTapCount) else null,
                    tapYs = if (hasTaps) romanTapYs.copyOf(romanTapCount) else null,
                )
            }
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
            emojiSuggestionsEnabled = emojiEnabled,
            englishMode = mode == KeyboardMode.ENGLISH,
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
        if (!predictionOnly && composer.hasRomanInput && mode == KeyboardMode.ROMAN && snapshot.autoTransliterate) {
            val roman = composer.romanText()
            val top = if (!keepsLatin(roman)) {
                resolved.firstOrNull {
                    it.kind != CandidateKind.LITERAL &&
                        it.kind != CandidateKind.UTILITY &&
                        it.kind != CandidateKind.EMOJI
                } ?: resolved.firstOrNull {
                    it.kind != CandidateKind.UTILITY && it.kind != CandidateKind.EMOJI
                }
            } else {
                resolved.firstOrNull { it.kind != CandidateKind.UTILITY && it.kind != CandidateKind.EMOJI }
            }
            if (top != null &&
                top.kind != CandidateKind.PREDICTION &&
                top.kind != CandidateKind.UTILITY &&
                top.kind != CandidateKind.EMOJI
            ) {
                composingPreview = top.text
            }
        }
        if (isFinal && pendingCommits.onCandidatesFinal(generation)) {
            // A Space or English punctuation commit was parked waiting for this answer and just flushed.
            return
        }
        publish()
    }

    override fun onGlideCandidatesReady(
        generation: Long,
        candidates: List<Candidate>,
        topRomanKey: String?,
    ) {
        if (generation != this.generation) return
        candidatesLoading = false
        val editor = host.editorDescriptor
        if (!snapshot.glideTypingEnabled || editor.sensitive) {
            publish()
            return
        }
        val top = candidates.firstOrNull()
        if (top == null || top.text.isEmpty()) {
            publish()
            return
        }
        val ic = host.inputConnection
        if (ic == null) {
            publish()
            return
        }
        if (composer.hasRomanInput) {
            commitRoman(ic, correctedWord = null, transliterate = mode == KeyboardMode.ROMAN)
        }
        val beforeChar = composer.readTextBefore(ic, 1)?.lastOrNull()
        val leadingSpace = shouldInsertLeadingSpaceBeforeGlide(beforeChar)
        val committedText = if (leadingSpace) " ${top.text}" else top.text
        composer.commitText(
            ic = ic,
            text = committedText,
            addSpaceAfter = false,
            devanagariDigits = false,
        )
        val previous = lastCommittedWord
        val roman = if (mode == KeyboardMode.ROMAN) (topRomanKey ?: top.hint.orEmpty()) else ""
        learnWord(top.text, roman = roman)
        if (canLearnInEditor(editor) && previous != null && previous != top.text) {
            runtime.learning.recordBigram(previous, top.text)
        }
        lastCommittedWord = top.text
        composingPreview = ""
        justInsertedDanda = false
        undo = buildGlideCommitUndo(
            committedTextWithLeadingSpace = committedText,
            sensitive = editor.sensitive,
        )
        lastGlideCommitWord = top.text
        lastGlideRomanKey = roman.ifEmpty { null }
        this.candidates = if (snapshot.showSuggestions) candidates else emptyList()
        updateShiftAfterEdit()
    }

    /**
     * The word immediately before the caret, ignoring our own composing text.
     *
     * `getTextBeforeCursor` happily returns the composition, so the composing
     * preview is stripped from the tail before the trailing word is taken.
     */
    private fun contextWordBeforeCaret(): String? {
        lastCommittedWord?.let { return it }
        val ic = host.inputConnection ?: return null
        val before = composer.leftContextText(ic, CONTEXT_LOOKBACK)
        if (before.isEmpty()) return null
        return composer.trailingWord(before)
    }

    /** The run of word characters immediately left of the caret, capped. */
    private fun wordPrefixBeforeCaret(): String? {
        val ic = host.inputConnection ?: return null
        val before = composer.readTextBefore(ic, PREFIX_LOOKBACK) ?: return null
        return extractWordPrefix(before, mode)
    }

    // -----------------------------------------------------------------------
    // Panels, clipboard, emoji
    // -----------------------------------------------------------------------

    override fun onPanelRequested(panel: ImePanel) {
        flushPendingCommit()
        togglePanel(panel)
    }

    private fun togglePanel(target: ImePanel) {
        if (target == ImePanel.HANDWRITING && host.editorDescriptor.sensitive) return
        val next = if (panel == target) ImePanel.NONE else target
        if (panel == ImePanel.VOICE && next != ImePanel.VOICE) {
            voiceManager.cancel()
            closeVoiceOnFinalCommit = false
        }
        if (panel == ImePanel.HANDWRITING && next != ImePanel.HANDWRITING) {
            deactivateHandwritingAndRelease()
            candidates = emptyList()
        }
        if (panel == ImePanel.TEXT_EDITING && next != ImePanel.TEXT_EDITING) {
            textEditing.resetSelectionMode()
        }
        if (next == ImePanel.TEXT_EDITING) {
            textEditing.onPanelOpened()
            panel = ImePanel.TEXT_EDITING
            emojiSearchActive = false
            clearWrite()
            publish()
            return
        }
        if (next == ImePanel.HANDWRITING) {
            host.inputConnection?.let { ic ->
                if (composer.hasRomanInput) {
                    commitRoman(ic, correctedWord = bestCommitForm())
                }
            }
            candidates = emptyList()
            panel = ImePanel.HANDWRITING
            emojiSearchActive = false
            clearWrite()
            handwritingManager.activate()
            publish()
            return
        }
        panel = next
        emojiSearchActive = false
        if (panel != ImePanel.WRITE) clearWrite()
        if (panel == ImePanel.EMOJI || next == ImePanel.NONE) emojiQuery = ""
        publish()
    }

    // -----------------------------------------------------------------------
    // Text editing panel
    // -----------------------------------------------------------------------

    private fun flushCompositionForTextEditing() {
        flushPendingCommit()
        if (!composer.hasRomanInput && !composer.hasComposition) return
        val ic = host.inputConnection
        if (ic != null && composer.hasRomanInput) {
            commitRoman(ic, correctedWord = null, transliterate = false)
        } else {
            composer.reset(ic)
        }
        composingPreview = ""
        candidates = emptyList()
        justInsertedDanda = false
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
    // Writing tools (Fix) - all on device, see tlm/TextTools.kt
    // -----------------------------------------------------------------------

    private fun clearUndo() {
        undo = null
        lastGlideCommitWord = null
        lastGlideRomanKey = null
        swipeDeleteGestureActive = false
    }

    private fun appendAutoCorrectSeparator(separator: String) {
        val active = undo ?: return
        val updated = appendAutoCorrectUndoSeparator(active, separator)
        if (updated != active) {
            undo = updated
        }
    }

    private fun revertAutoCorrect(ic: InputConnection, active: UndoSnapshot): Boolean =
        revertAutoCorrectSnapshot(composer, ic, active)

    override fun onUndoRequested() {
        flushPendingCommit()
        val active = undo ?: return
        clearUndo()
        suppressEnglishAutoCorrectForBuffer = null
        if (host.editorDescriptor.sensitive) {
            publish()
            return
        }
        val ic = host.inputConnection
        if (ic == null) {
            publish()
            return
        }
        if (composer.hasRomanInput) {
            composer.reset(ic)
            composingPreview = ""
        }
        when (active.kind) {
            UndoKind.SWIPE_DELETE -> {
                composer.commitText(
                    ic = ic,
                    text = active.originalText,
                    addSpaceAfter = false,
                    devanagariDigits = false,
                )
            }

            UndoKind.WRITE_REPLACE -> {
                composer.undoWriteReplacement(
                    ic = ic,
                    startOffset = active.startOffset,
                    replacementLength = active.replacementLength,
                    expectedReplacement = active.replacementText,
                    originalText = active.originalText,
                )
            }

            UndoKind.VOICE_ENGLISH_KEEP -> {
                val expected = active.replacementText
                val before = composer.leftContextText(ic, expected.length)
                if (expected.isNotEmpty() && before == expected) {
                    composer.replaceBeforeCaret(
                        ic = ic,
                        deleteChars = expected.length,
                        replacement = active.originalText,
                        addSpaceAfter = false,
                    )
                }
            }

            UndoKind.AUTOCORRECT -> {
                applyAutocorrectUndo(composer, ic, active)
            }

            UndoKind.GLIDE_COMMIT -> {
                revertGlideCommit(composer, ic, active)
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
        flushPendingCommit()
        clearUndo()
        val ic = host.inputConnection ?: return
        if (host.editorDescriptor.sensitive) return
        if (composer.hasRomanInput) {
            commitRoman(ic, correctedWord = null, transliterate = false)
            candidates = emptyList()
        }
        writeJob?.cancel()
        val target = composer.readToolTarget(ic)
        writeTarget = target
        if (target == null) {
            write = WriteToolsState(tool = tool, status = WriteStatus.NO_TEXT)
            publish()
            return
        }
        write = WriteToolsState(tool = tool, status = WriteStatus.WORKING, source = target.text, selection = target.selection)
        publish()
        writeJob = scope.launch {
            val out = withContext(Dispatchers.Default) {
                when (tool) {
                    WriteTool.FIX -> {
                        if (runtime.settings.current.byakaranEnabled && runtime.isByakaranReady()) {
                            runtime.fixText(target.text, fallbackTools = runtime.textTools())
                        } else {
                            // Rule-based fallback shares the TinyLM lexicon: wait briefly if just opened.
                            var tools = runtime.textTools()
                            var waited = 0L
                            while (tools == null && waited < WRITE_WAIT_MS) {
                                delay(100L)
                                waited += 100L
                                tools = runtime.textTools()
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
        val ic = host.inputConnection ?: return
        val target = writeTarget ?: return
        val tool = write.tool ?: return
        if (write.status != WriteStatus.READY) return
        val replacement = write.result
        if (!composer.replaceToolTarget(ic, target, replacement)) {
            // The text changed under the panel (another app edit, or the user moved the caret): read it again.
            onWriteToolRequested(tool)
            return
        }
        val nextUndo = if (!host.editorDescriptor.sensitive) {
            UndoSnapshot(
                kind = UndoKind.WRITE_REPLACE,
                originalText = target.text,
                startOffset = target.start,
                replacementText = replacement,
                replacementLength = replacement.length,
                selection = target.selection,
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

    override fun onEmojiSearchActiveChanged(active: Boolean) {
        flushPendingCommit()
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
        flushPendingCommit()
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
        flushPendingCommit()
        clearUndo()
        dismissRecentClipboardChip()
        val ic = host.inputConnection ?: return
        if (composer.hasRomanInput) commitRoman(ic, correctedWord = null)
        composer.commitText(ic, emoji, addSpaceAfter = false, devanagariDigits = false)
        if (host.editorDescriptor.learningAllowed) {
            runtime.emoji.record(emoji)
        }
        afterLiteralCommit(emoji)
    }

    override fun onClearEmojiRecents() {
        runtime.emoji.clear()
    }

    override fun onClipboardEntrySelected(entry: ClipboardEntry) {
        flushPendingCommit()
        clearUndo()
        val ic = host.inputConnection ?: return
        dismissRecentClipboardChip()
        if (composer.hasRomanInput) commitRoman(ic, correctedWord = null)
        composer.commitText(ic, entry.text, addSpaceAfter = false, devanagariDigits = false)
        afterLiteralCommit(entry.text)
    }

    override fun onClipboardEntryRemoved(entry: ClipboardEntry) {
        runtime.clipboard.remove(entry)
    }

    override fun onClipboardEntryPinned(entry: ClipboardEntry) {
        runtime.clipboard.togglePin(entry)
    }

    override fun onClipboardCleared() {
        dismissedClipboardChip = null
        cancelClipboardChipExpiry()
        runtime.clipboard.clearAll()
        publish()
    }

    override fun onOpenSettings() {
        host.openSettings()
    }

    override fun onOpenVoiceSettings() {
        host.openVoiceSettings()
    }

    override fun onHideKeyboard() {
        host.hideInputView()
    }

    override fun onSwitchInputMethod() {
        host.switchToNextInputMethod()
    }

    override fun onVoiceInputRequested() {
        flushPendingCommit()
        if (host.editorDescriptor.sensitive) return
        if (panel == ImePanel.VOICE) {
            if (voice.status == VoiceStatus.LISTENING) {
                onVoiceStopRequested()
            } else {
                onVoiceClosePanelRequested()
            }
            return
        }
        host.inputConnection?.let { ic ->
            if (composer.hasRomanInput) {
                commitRoman(ic, correctedWord = bestCommitForm())
                candidates = emptyList()
            }
        }
        clearWrite()
        emojiSearchActive = false
        if (!runtime.hasAsrSupport) {
            panel = ImePanel.NONE
            publish()
            host.switchToVoiceInputMethod()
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
            releaseAsrAsync()
        }
    }

    override fun onVoiceCancelRequested() {
        closeVoiceOnFinalCommit = false
        pendingVoiceAfterPermissionUntilMs = 0L
        voiceDownloadMobileDataOverride = false
        if (voice.status == VoiceStatus.DOWNLOADING_MODEL || voiceDownloadProgress.isActive) {
            runtime.cancelVoiceModelDownload()
        }
        voiceManager.cancel()
        if (panel == ImePanel.VOICE) {
            panel = ImePanel.NONE
        }
        publish()
    }

    override fun onVoiceClosePanelRequested() {
        closeVoiceOnFinalCommit = false
        pendingVoiceAfterPermissionUntilMs = 0L
        voiceManager.cancel()
        if (panel == ImePanel.VOICE) {
            panel = ImePanel.NONE
        }
        publish()
        releaseAsrAsync()
    }

    override fun onVoiceRestartRequested() {
        if (host.editorDescriptor.sensitive) return
        closeVoiceOnFinalCommit = false
        if (shouldRestartViaDownload(
                voiceStatus = voice.status,
                errorCode = voice.errorCode,
                modelReady = runtime.isAsrModelReady(),
                downloadActive = voiceDownloadProgress.isActive,
            )
        ) {
            onVoiceDownloadRequested()
            return
        }
        panel = ImePanel.VOICE
        publish()
        startBuiltInVoice()
    }

    override fun onVoiceBackspaceRequested() {
        handleBackspace()
    }

    override fun onVoicePunctuationRequested(symbol: String) {
        if (symbol.isEmpty()) return
        if (host.editorDescriptor.sensitive) return
        if (voice.status == VoiceStatus.LISTENING && voice.partialText.isNotBlank()) {
            voiceManager.flushCurrentUtterance(trailingPunctuation = symbol)
            return
        }
        commitVoicePunctuation(symbol)
    }

    override fun onVoicePermissionRequested() {
        requestVoicePermission()
    }

    override fun onVoiceOpenAppSettingsRequested() {
        pendingVoiceAfterPermissionUntilMs = clockMillis() + PENDING_VOICE_PERMISSION_WINDOW_MS
        host.openAppSettings()
    }

    override fun onVoiceDownloadRequested() {
        if (host.editorDescriptor.sensitive) return
        if (!np.com.nepalikeyboard.BuildConfig.ALLOW_NETWORK_DOWNLOADS) {
            host.openSettings()
            return
        }
        val fallbackAvailable = host.hasVoiceInputMethod()
        if (runtime.isAsrModelReady()) {
            voiceDownloadMobileDataOverride = false
            startBuiltInVoice()
            return
        }
        voiceDownloadMobileDataOverride = false
        panel = ImePanel.VOICE
        val initialBytes = maxOf(voiceDownloadProgress.downloadedBytes, runtime.partialAsrDownloadBytes())
        val initialProgress = np.com.nepalikeyboard.asr.ModelDownloadProgress(
            phase = np.com.nepalikeyboard.asr.ModelDownloadPhase.ENQUEUED,
            downloadedBytes = initialBytes,
            totalBytes = np.com.nepalikeyboard.asr.AsrModelStore.MODEL_SIZE_BYTES,
            requiresUnmeteredNetwork = snapshot.voiceDownloadWifiOnly,
        )
        voiceManager.showDownloadingModel(
            progress = initialProgress.fraction,
            downloadedMb = initialProgress.downloadedMb,
            totalMb = initialProgress.totalMb,
            systemFallbackAvailable = fallbackAvailable,
            waitingForWifi = isVoiceDownloadWaitingForWifi(
                progress = initialProgress,
                wifiOnly = snapshot.voiceDownloadWifiOnly,
            ),
            waitingForNetwork = isVoiceDownloadWaitingForNetwork(
                progress = initialProgress,
                wifiOnly = snapshot.voiceDownloadWifiOnly,
            ),
        )
        runtime.startVoiceModelDownload(wifiOnly = snapshot.voiceDownloadWifiOnly)
    }

    override fun onVoiceUseMobileDataRequested() {
        if (host.editorDescriptor.sensitive) return
        if (!np.com.nepalikeyboard.BuildConfig.ALLOW_NETWORK_DOWNLOADS) {
            host.openSettings()
            return
        }
        val fallbackAvailable = host.hasVoiceInputMethod()
        if (runtime.isAsrModelReady()) {
            voiceDownloadMobileDataOverride = false
            startBuiltInVoice()
            return
        }
        voiceDownloadMobileDataOverride = true
        panel = ImePanel.VOICE
        val initialBytes = maxOf(voiceDownloadProgress.downloadedBytes, runtime.partialAsrDownloadBytes())
        val initialProgress = np.com.nepalikeyboard.asr.ModelDownloadProgress(
            phase = np.com.nepalikeyboard.asr.ModelDownloadPhase.ENQUEUED,
            downloadedBytes = initialBytes,
            totalBytes = np.com.nepalikeyboard.asr.AsrModelStore.MODEL_SIZE_BYTES,
            requiresUnmeteredNetwork = false,
        )
        voiceManager.showDownloadingModel(
            progress = initialProgress.fraction,
            downloadedMb = initialProgress.downloadedMb,
            totalMb = initialProgress.totalMb,
            systemFallbackAvailable = fallbackAvailable,
            waitingForWifi = false,
            waitingForNetwork = true,
        )
        runtime.startVoiceModelDownload(wifiOnly = false, replaceExisting = true)
    }

    override fun onVoiceKeepEnglishToggled() {
        val next = !snapshot.voiceKeepEnglish
        snapshot = snapshot.copy(voiceKeepEnglish = next)
        voiceManager.setKeepEnglishEnabled(next)
        scope.launch {
            runCatching { runtime.settings.setVoiceKeepEnglish(next) }
                .onFailure { error -> KeyboardLog.w("voiceKeepEnglish persist failed: ${error.message}") }
        }
        publish()
    }

    override fun onVoiceRevertEnglishRequested() {
        val active = voice.lastEnglishRevert ?: return
        if (host.editorDescriptor.sensitive) {
            voiceManager.setLastEnglishRevert(null)
            return
        }
        val ic = host.inputConnection ?: return
        val trailing = if (active.addedSpaceAfter) " " else ""
        val currentInEditor = (if (active.reverted) active.devanagariText else active.restoredText) + trailing
        val targetInEditor = (if (active.reverted) active.restoredText else active.devanagariText) + trailing
        val before = composer.leftContextText(ic, currentInEditor.length)
        if (before != currentInEditor) {
            voiceManager.setLastEnglishRevert(null)
            return
        }
        composer.replaceBeforeCaret(
            ic = ic,
            deleteChars = currentInEditor.length,
            replacement = targetInEditor,
            addSpaceAfter = false,
        )
        voiceManager.setLastEnglishRevert(active.copy(reverted = !active.reverted))
        if (!active.reverted) {
            clearUndo()
        }
        publish()
    }

    override fun onVoiceSystemFallbackRequested() {
        closeVoiceOnFinalCommit = false
        pendingVoiceAfterPermissionUntilMs = 0L
        voiceManager.cancel()
        panel = ImePanel.NONE
        publish()
        releaseAsrAsync()
        host.switchToVoiceInputMethod()
    }

    private fun effectiveVoiceDownloadWifiOnly(): Boolean =
        snapshot.voiceDownloadWifiOnly && !voiceDownloadMobileDataOverride

    private fun applyVoiceDownloadProgress(progress: np.com.nepalikeyboard.asr.ModelDownloadProgress) {
        val previous = voiceDownloadProgress
        voiceDownloadProgress = progress
        if (progress.phase == np.com.nepalikeyboard.asr.ModelDownloadPhase.SUCCEEDED ||
            progress.phase == np.com.nepalikeyboard.asr.ModelDownloadPhase.FAILED ||
            progress.phase == np.com.nepalikeyboard.asr.ModelDownloadPhase.IDLE
        ) {
            voiceDownloadMobileDataOverride = false
        }
        if (panel != ImePanel.VOICE) return
        val fallbackAvailable = host.hasVoiceInputMethod()
        when (
            val action = resolveVoiceDownloadAction(
                previous = previous,
                progress = progress,
                currentVoiceStatus = voice.status,
                wifiOnly = effectiveVoiceDownloadWifiOnly(),
                modelReady = runtime.isAsrModelReady(),
            )
        ) {
            is VoiceDownloadAction.ShowDownloading -> {
                voiceManager.showDownloadingModel(
                    progress = action.progress,
                    downloadedMb = action.downloadedMb,
                    totalMb = action.totalMb,
                    systemFallbackAvailable = fallbackAvailable,
                    waitingForWifi = action.waitingForWifi,
                    waitingForNetwork = action.waitingForNetwork,
                )
            }

            VoiceDownloadAction.StartVoice -> startBuiltInVoice()

            is VoiceDownloadAction.ShowError -> {
                voiceManager.showError(
                    errorCode = action.errorCode,
                    systemFallbackAvailable = fallbackAvailable,
                )
            }

            VoiceDownloadAction.ShowModelNotDownloaded -> {
                voiceManager.showModelNotDownloaded(systemFallbackAvailable = fallbackAvailable)
            }

            VoiceDownloadAction.None -> Unit
        }
    }

    private fun releaseAsrAsync() {
        if (voice.status == VoiceStatus.LISTENING || voice.status == VoiceStatus.PROCESSING) {
            runtime.markAsrReloadPending()
            return
        }
        scope.launch(Dispatchers.IO) {
            runtime.releaseAsr()
        }
    }

    private fun startBuiltInVoice() {
        val fallbackAvailable = host.hasVoiceInputMethod()
        if (!runtime.isAsrModelReady()) {
            if (voiceDownloadProgress.isActive) {
                voiceManager.showDownloadingModel(
                    progress = voiceDownloadProgress.fraction,
                    downloadedMb = voiceDownloadProgress.downloadedMb,
                    totalMb = voiceDownloadProgress.totalMb,
                    systemFallbackAvailable = fallbackAvailable,
                    waitingForWifi = isVoiceDownloadWaitingForWifi(
                        progress = voiceDownloadProgress,
                        wifiOnly = effectiveVoiceDownloadWifiOnly(),
                    ),
                    waitingForNetwork = isVoiceDownloadWaitingForNetwork(
                        progress = voiceDownloadProgress,
                        wifiOnly = effectiveVoiceDownloadWifiOnly(),
                    ),
                )
            } else {
                voiceManager.showModelNotDownloaded(systemFallbackAvailable = fallbackAvailable)
            }
            return
        }
        if (host.hasRecordAudioPermission()) {
            voicePermissionPermanentlyDenied = false
            voiceManager.start(systemFallbackAvailable = fallbackAvailable)
        } else {
            voiceManager.showPermissionRequired(
                systemFallbackAvailable = fallbackAvailable,
                permanentlyDenied = voicePermissionPermanentlyDenied,
            )
            if (!voicePermissionPermanentlyDenied) {
                requestVoicePermission()
            }
        }
    }

    private fun requestVoicePermission() {
        val fallbackAvailable = host.hasVoiceInputMethod()
        pendingVoiceAfterPermissionUntilMs = clockMillis() + PENDING_VOICE_PERMISSION_WINDOW_MS
        host.requestRecordAudioPermission { result ->
            if (result.granted) {
                voicePermissionPermanentlyDenied = false
                if (panel == ImePanel.VOICE && inputViewVisible) {
                    pendingVoiceAfterPermissionUntilMs = 0L
                    voiceManager.start(systemFallbackAvailable = fallbackAvailable)
                }
            } else {
                voicePermissionPermanentlyDenied = result.permanentlyDenied
                if (panel == ImePanel.VOICE && inputViewVisible) {
                    pendingVoiceAfterPermissionUntilMs = 0L
                    voiceManager.showPermissionRequired(
                        systemFallbackAvailable = fallbackAvailable,
                        permanentlyDenied = result.permanentlyDenied,
                    )
                }
            }
        }
    }

    private fun commitVoicePunctuation(symbol: String) {
        if (host.editorDescriptor.sensitive) return
        val ic = host.inputConnection ?: return
        val before = composer.leftContextText(ic, 4)
        val plan = computeVoiceCommitPlan(before, symbol) ?: return
        clearUndo()
        if (plan.deleteBefore > 0) {
            composer.replaceBeforeCaret(
                ic = ic,
                deleteChars = plan.deleteBefore,
                replacement = plan.text,
                addSpaceAfter = plan.addSpaceAfter,
            )
        } else {
            composer.commitText(
                ic = ic,
                text = plan.text,
                addSpaceAfter = plan.addSpaceAfter,
                devanagariDigits = usesDevanagariNumerals(),
            )
        }
        afterLiteralCommit(plan.text)
    }

    private fun commitVoiceTranscript(
        text: String,
        originalDevanagariText: String = text,
        englishKeepCount: Int = 0,
    ) {
        val beforeCheck = text.trim(' ', '\t')
        if (beforeCheck.isEmpty()) {
            if (closeVoiceOnFinalCommit) {
                closeVoiceOnFinalCommit = false
                panel = ImePanel.NONE
                publish()
                releaseAsrAsync()
            }
            return
        }
        if (host.editorDescriptor.sensitive) return
        val ic = host.inputConnection ?: return
        clearUndo()
        dismissRecentClipboardChip()
        val before = composer.leftContextText(ic, 4)
        val plan = computeVoiceCommitPlan(before, text) ?: return
        val devaPlan = if (englishKeepCount > 0 && originalDevanagariText != text) {
            computeVoiceCommitPlan(before, originalDevanagariText)
        } else {
            null
        }
        if (plan.deleteBefore > 0) {
            composer.replaceBeforeCaret(
                ic = ic,
                deleteChars = plan.deleteBefore,
                replacement = plan.text,
                addSpaceAfter = plan.addSpaceAfter,
            )
        } else {
            composer.commitText(
                ic = ic,
                text = plan.text,
                addSpaceAfter = plan.addSpaceAfter,
                devanagariDigits = usesDevanagariNumerals(),
            )
        }
        val revertInfo = if (devaPlan != null && devaPlan.text != plan.text) {
            VoiceEnglishRevert(
                restoredText = plan.text,
                devanagariText = devaPlan.text,
                addedSpaceAfter = plan.addSpaceAfter,
                reverted = false,
            )
        } else {
            null
        }
        voiceManager.setLastEnglishRevert(revertInfo)
        val closingPanel = closeVoiceOnFinalCommit
        if (closingPanel) {
            closeVoiceOnFinalCommit = false
            panel = ImePanel.NONE
        }
        afterLiteralCommit(plan.text)
        if (revertInfo != null) {
            val trailing = if (revertInfo.addedSpaceAfter) " " else ""
            undo = UndoSnapshot(
                kind = UndoKind.VOICE_ENGLISH_KEEP,
                originalText = revertInfo.devanagariText + trailing,
                replacementText = revertInfo.restoredText + trailing,
            )
            publish()
        }
        if (closingPanel) {
            releaseAsrAsync()
        }
    }

    // -----------------------------------------------------------------------
    // Handwriting pad (offline Devanagari ink recognition)
    // -----------------------------------------------------------------------

    private fun applyHandwritingCandidates(recognized: List<String>) {
        if (panel != ImePanel.HANDWRITING || host.editorDescriptor.sensitive) return
        candidates = recognized.take(np.com.nepalikeyboard.handwriting.HandwritingManager.MAX_CANDIDATES)
            .mapIndexed { idx, text ->
                Candidate(
                    text = text,
                    kind = CandidateKind.HANDWRITING,
                    score = Int.MAX_VALUE - idx,
                )
            }
        candidatesLoading = false
        publish()
    }

    private fun deactivateHandwritingAndRelease() {
        handwritingManager.deactivate()
    }

    override fun onHandwritingStrokesChanged(strokes: List<np.com.nepalikeyboard.handwriting.InkStroke>) {
        if (panel != ImePanel.HANDWRITING || host.editorDescriptor.sensitive) return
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
        val ic = host.inputConnection ?: return
        clearUndo()
        val topCandidate = candidates.firstOrNull { it.kind == CandidateKind.HANDWRITING }
        if (handwritingManager.hasStrokes && topCandidate != null) {
            composer.commitText(ic, topCandidate.text, addSpaceAfter = true, devanagariDigits = false)
            learnWord(topCandidate.text, roman = "")
            lastCommittedWord = topCandidate.text
            candidates = emptyList()
            handwritingManager.clearCanvas()
            updateShiftAfterEdit()
            publish()
        } else {
            composer.commitText(ic, " ", addSpaceAfter = false, devanagariDigits = false)
            lastCommittedWord = null
            updateShiftAfterEdit()
            publish()
        }
    }

    override fun onHandwritingBackspaceRequested() {
        if (panel != ImePanel.HANDWRITING) return
        handleBackspace()
    }

    override fun onHandwritingCloseRequested() {
        if (panel == ImePanel.HANDWRITING) {
            deactivateHandwritingAndRelease()
            candidates = emptyList()
            panel = ImePanel.NONE
            publish()
            refreshCandidates()
        }
    }

    override fun onOneHandedChanged(side: OneHandedSide) {
        oneHanded = side
        scope.launch { runtime.settings.setOneHanded(side) }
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
        host.applyKeyboardHeightScale(coerced)
        heightPersistJob?.cancel()
        heightPersistJob = scope.launch {
            delay(HEIGHT_PERSIST_DELAY_MS)
            runCatching { runtime.settings.setKeyboardHeightScale(coerced) }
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
        if (word.length < 2) return
        if (!canLearnInEditor(host.editorDescriptor)) return
        if (!hasLetter(word)) return
        runtime.learning.recordWord(word, roman)
    }

    private fun canLearnInEditor(editor: EditorDescriptor): Boolean =
        editor.learningAllowed && editor.kind != EditorKind.EMAIL && editor.kind != EditorKind.URI

    private fun hasLetter(text: String): Boolean {
        for (index in text.indices) {
            val c = text[index]
            if (c in 'a'..'z' || c in 'A'..'Z' || Devanagari.isDevanagariBlock(c)) return true
        }
        return false
    }

    private fun flushLearning() {
        learningFlushJob?.cancel()
        learningFlushJob = scope.launch {
            runCatching { runtime.learning.flush() }
                .onFailure { error -> KeyboardLog.w("Learning flush failed: ${error.message}") }
        }
    }

    // -----------------------------------------------------------------------
    // Clipboard observation
    // -----------------------------------------------------------------------

    private fun syncClipboardObservation() {
        val editor = host.editorDescriptor
        val shouldObserve = shouldObserveClipboard(
            inputViewVisible = inputViewVisible,
            clipboardEnabled = snapshot.clipboardEnabled,
            editorSensitive = editor.sensitive,
            noPersonalizedLearning = editor.noPersonalizedLearning,
        )
        if (shouldObserve == clipboardObserving) return
        clipboardObserving = shouldObserve
        if (shouldObserve) {
            runtime.clipboard.startObservation()
        } else {
            runtime.clipboard.stopObservation()
        }
    }

    private fun dismissRecentClipboardChip() {
        val editor = host.editorDescriptor
        val active = resolveRecentClipboardChip(
            entries = clipboardEntries,
            clipboardEnabled = snapshot.clipboardEnabled,
            editorSensitive = editor.sensitive,
            noPersonalizedLearning = editor.noPersonalizedLearning,
            nowMillis = wallClockMillis(),
            dismissedEntry = dismissedClipboardChip,
        ) ?: return
        dismissedClipboardChip = active
        cancelClipboardChipExpiry()
    }

    private fun cancelClipboardChipExpiry() {
        mainHandler.removeCallbacks(clipboardChipExpiry)
    }

    private fun scheduleClipboardChipExpiry(entry: ClipboardEntry?, nowMillis: Long) {
        mainHandler.removeCallbacks(clipboardChipExpiry)
        if (entry == null || !inputViewVisible) return
        val remainingMs = (entry.timestampMillis + RECENT_CLIPBOARD_CHIP_TTL_MS - nowMillis).coerceAtLeast(1L)
        mainHandler.postDelayed(clipboardChipExpiry, remainingMs)
    }

    // -----------------------------------------------------------------------
    // Publishing
    // -----------------------------------------------------------------------

    private fun usesComposition(editor: EditorDescriptor): Boolean =
        usesCompositionFor(mode, editor)

    private fun isComposingKey(text: String): Boolean {
        if (text.length != 1) return false
        val c = text[0]
        if (c in 'a'..'z' || c in 'A'..'Z') return true
        return mode == KeyboardMode.ENGLISH && c == '\'' && composer.hasRomanInput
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
        val editor = host.editorDescriptor
        val nowMillis = wallClockMillis()
        val recentClipboardChip = resolveRecentClipboardChip(
            entries = clipboardEntries,
            clipboardEnabled = snapshot.clipboardEnabled,
            editorSensitive = editor.sensitive,
            noPersonalizedLearning = editor.noPersonalizedLearning,
            nowMillis = nowMillis,
            dismissedEntry = dismissedClipboardChip,
        )
        scheduleClipboardChipExpiry(recentClipboardChip, nowMillis)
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
            romanBuffer = composer.romanText(),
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
            clipboardEntries = if (editor.sensitive) emptyList() else clipboardEntries,
            clipboardEnabled = snapshot.clipboardEnabled && !editor.sensitive,
            recentClipboardChip = recentClipboardChip,
            emojiRecents = emojiRecents,
            emojiQuery = emojiQuery,
            emojiSearchActive = emojiSearchActive,
            emojiCategory = emojiCategory,
            write = write,
            voice = voice,
            handwriting = handwriting,
            textEditingSelecting = panel == ImePanel.TEXT_EDITING && textEditing.selecting,
            undo = if (host.editorDescriptor.sensitive) null else undo,
            theme = snapshot,
        )
        if (next != current) _state.value = next
    }

    internal sealed class PendingCommit {
        abstract val generation: Long

        data class Space(override val generation: Long) : PendingCommit()

        data class Punctuation(
            override val generation: Long,
            val text: String,
            val transliterate: Boolean,
        ) : PendingCommit()
    }

    internal class PendingCommitCoordinator(
        private val delayMs: Long = SPACE_DEFER_MS,
        private val schedule: (delayMs: Long, runnable: Runnable) -> Unit,
        private val cancelScheduled: (runnable: Runnable) -> Unit,
        private val onExecute: (PendingCommit) -> Unit,
    ) {
        private var pending: PendingCommit? = null
        private val timeoutRunnable = Runnable { flush() }

        val hasPending: Boolean
            get() = pending != null

        val current: PendingCommit?
            get() = pending

        fun matchesGeneration(generation: Long): Boolean = pending?.generation == generation

        fun park(commit: PendingCommit) {
            cancelScheduled(timeoutRunnable)
            pending = commit
            schedule(delayMs, timeoutRunnable)
        }

        fun flush(): Boolean {
            val active = pending ?: return false
            pending = null
            cancelScheduled(timeoutRunnable)
            onExecute(active)
            return true
        }

        fun cancel(): Boolean {
            val hadPending = pending != null
            pending = null
            cancelScheduled(timeoutRunnable)
            return hadPending
        }

        fun onCandidatesFinal(generation: Long): Boolean {
            if (pending?.generation != generation) return false
            return flush()
        }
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
        const val RECENT_CLIPBOARD_CHIP_TTL_MS = 2 * 60 * 1000L

        internal fun shouldObserveClipboard(
            inputViewVisible: Boolean,
            clipboardEnabled: Boolean,
            editorSensitive: Boolean,
            noPersonalizedLearning: Boolean = false,
        ): Boolean = inputViewVisible && clipboardEnabled && !editorSensitive && !noPersonalizedLearning

        internal fun resolveRecentClipboardChip(
            entries: List<ClipboardEntry>,
            clipboardEnabled: Boolean,
            editorSensitive: Boolean,
            noPersonalizedLearning: Boolean = false,
            nowMillis: Long,
            dismissedEntry: ClipboardEntry? = null,
            ttlMillis: Long = RECENT_CLIPBOARD_CHIP_TTL_MS,
        ): ClipboardEntry? {
            if (!clipboardEnabled || editorSensitive || noPersonalizedLearning) return null
            val newest = entries.maxByOrNull { it.timestampMillis } ?: return null
            if (newest.text.isBlank() || newest.timestampMillis <= 0L) return null
            val ageMillis = nowMillis - newest.timestampMillis
            if (ageMillis < 0L || ageMillis > ttlMillis) return null
            if (dismissedEntry != null &&
                dismissedEntry.text == newest.text &&
                dismissedEntry.timestampMillis == newest.timestampMillis
            ) {
                return null
            }
            return newest
        }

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
            noPersonalizedLearning: Boolean = false,
        ): Boolean {
            if (sensitive || noPersonalizedLearning) return false
            if (candidate.kind == CandidateKind.LITERAL && isAsciiLatinMatch(candidate.text, roman)) {
                learning.recordLatinSelection(roman)
                return true
            }
            if (candidate.kind == CandidateKind.EMOJI || candidate.kind == CandidateKind.UTILITY) {
                return false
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

        internal data class VoiceCommitPlan(
            val deleteBefore: Int,
            val text: String,
            val addSpaceAfter: Boolean,
        )

        private fun isVoiceAttachingPunctuation(c: Char): Boolean =
            c == '\u0964' || c == ',' || c == '?' || c == '.' || c == '!' || c == ';' || c == ':' || c == '\n'

        internal fun computeVoiceCommitPlan(before: String, rawText: String): VoiceCommitPlan? {
            val trimmed = rawText.trim(' ', '\t')
            if (trimmed.isEmpty()) return null
            val addSpaceAfter = !trimmed.endsWith('\n')
            if (isVoiceAttachingPunctuation(trimmed[0])) {
                var trailingSpaces = 0
                var idx = before.length - 1
                while (idx >= 0 && before[idx] == ' ') {
                    trailingSpaces++
                    idx--
                }
                return VoiceCommitPlan(
                    deleteBefore = trailingSpaces,
                    text = trimmed,
                    addSpaceAfter = addSpaceAfter,
                )
            }
            val needsLeadingSpace = before.isNotEmpty() &&
                !before.last().isWhitespace() &&
                before.last() !in "([\"'\n"
            val payload = if (needsLeadingSpace) " $trimmed" else trimmed
            return VoiceCommitPlan(
                deleteBefore = 0,
                text = payload,
                addSpaceAfter = addSpaceAfter,
            )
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

        internal fun usesCompositionFor(mode: KeyboardMode, editor: EditorDescriptor): Boolean {
            if (editor.sensitive || editor.kind.isNumericPadKind()) return false
            return when (mode) {
                KeyboardMode.ROMAN -> true
                KeyboardMode.ENGLISH -> editor.kind != EditorKind.EMAIL && editor.kind != EditorKind.URI
                KeyboardMode.NATIVE -> false
            }
        }

        internal fun extractWordPrefix(before: String, mode: KeyboardMode): String? {
            if (before.isEmpty()) return null
            if (mode == KeyboardMode.ENGLISH) {
                var start = before.length
                while (start > 0) {
                    val c = before[start - 1]
                    if (c in 'a'..'z' || c in 'A'..'Z' || c == '\'') {
                        start--
                    } else {
                        break
                    }
                }
                while (start < before.length && before[start] == '\'') start++
                if (start >= before.length) return null
                return before.substring(start)
            }
            var start = before.length
            while (start > 0 && Devanagari.isWordChar(before[start - 1])) start--
            if (start == before.length) return null
            return before.substring(start)
        }

        internal fun doubleSpacePunctuation(
            mode: KeyboardMode,
            editor: EditorDescriptor,
            before: String?,
        ): String? {
            if (editor.sensitive ||
                editor.kind == EditorKind.EMAIL ||
                editor.kind == EditorKind.URI ||
                editor.kind.isNumericPadKind()
            ) {
                return null
            }
            if (before == null || before.length < 2 || before[before.length - 1] != ' ') return null
            val prev = before[before.length - 2]
            return if (mode == KeyboardMode.ENGLISH) {
                if (prev in 'a'..'z' || prev in 'A'..'Z' || prev in '0'..'9') ". " else null
            } else {
                if (prev in '\u0900'..'\u097F' && prev != '\u0964' && prev != '\u0965') "\u0964 " else null
            }
        }

        internal fun shouldSubmitCandidates(
            editorSensitive: Boolean,
            showSuggestions: Boolean,
            romanComposing: Boolean,
            mode: KeyboardMode,
            autoCorrect: Boolean,
            editorAutoCorrectAllowed: Boolean,
        ): Boolean {
            if (editorSensitive) return false
            if (showSuggestions) return true
            if (!romanComposing) return false
            return when (mode) {
                KeyboardMode.ROMAN -> true
                KeyboardMode.ENGLISH -> autoCorrect && editorAutoCorrectAllowed
                KeyboardMode.NATIVE -> false
            }
        }

        internal fun shouldDeferEnglishSpace(
            buffer: String,
            autoCorrect: Boolean,
            editor: EditorDescriptor,
            lexicon: EnglishLexicon?,
            isPersonalWord: (String) -> Boolean = { false },
            isFinal: Boolean,
        ): Boolean {
            if (isFinal) return false
            if (!autoCorrect || editor.sensitive || !editor.autoCorrectAllowed) return false
            if (lexicon == null || buffer.length < 2) return false
            if (lexicon.isKnownWord(buffer) || isPersonalWord(buffer)) return false
            return true
        }

        internal fun shouldDeferEnglishCharacterCommit(
            mode: KeyboardMode,
            usesComposition: Boolean,
            hasRomanInput: Boolean,
            text: String,
            buffer: String,
            autoCorrect: Boolean,
            editor: EditorDescriptor,
            lexicon: EnglishLexicon?,
            isPersonalWord: (String) -> Boolean = { false },
            isFinal: Boolean,
            suppressed: Boolean = false,
        ): Boolean {
            if (mode != KeyboardMode.ENGLISH || !usesComposition || !hasRomanInput || suppressed) return false
            if (!isTransliterationPunctuation(text)) return false
            return shouldDeferEnglishSpace(
                buffer = buffer,
                autoCorrect = autoCorrect,
                editor = editor,
                lexicon = lexicon,
                isPersonalWord = isPersonalWord,
                isFinal = isFinal,
            )
        }

        internal fun shouldDeferEnglishPunctuationCommit(
            mode: KeyboardMode,
            hasRomanInput: Boolean,
            keyKind: KeyKind,
            layoutId: LayoutId,
            buffer: String,
            autoCorrect: Boolean,
            editor: EditorDescriptor,
            lexicon: EnglishLexicon?,
            isPersonalWord: (String) -> Boolean = { false },
            isFinal: Boolean,
            suppressed: Boolean = false,
        ): Boolean {
            if (mode != KeyboardMode.ENGLISH || !hasRomanInput || suppressed) return false
            val allowPeriodTransliteration = layoutId != LayoutId.EMAIL && layoutId != LayoutId.URI
            val shouldTransliterate = keyKind != KeyKind.PERIOD || allowPeriodTransliteration
            if (!shouldTransliterate) return false
            return shouldDeferEnglishSpace(
                buffer = buffer,
                autoCorrect = autoCorrect,
                editor = editor,
                lexicon = lexicon,
                isPersonalWord = isPersonalWord,
                isFinal = isFinal,
            )
        }

        internal fun shouldDeferEnglishPunctuationLiteralCommit(
            mode: KeyboardMode,
            hasRomanInput: Boolean,
            text: String,
            buffer: String,
            autoCorrect: Boolean,
            editor: EditorDescriptor,
            lexicon: EnglishLexicon?,
            isPersonalWord: (String) -> Boolean = { false },
            isFinal: Boolean,
            suppressed: Boolean = false,
        ): Boolean {
            if (mode != KeyboardMode.ENGLISH || !hasRomanInput || suppressed) return false
            if (!isTransliterationPunctuation(text)) return false
            return shouldDeferEnglishSpace(
                buffer = buffer,
                autoCorrect = autoCorrect,
                editor = editor,
                lexicon = lexicon,
                isPersonalWord = isPersonalWord,
                isFinal = isFinal,
            )
        }

        internal fun resolveEnglishCommitPayload(
            buffer: String,
            correctedWord: String?,
            allowAutoCorrect: Boolean,
            lexicon: EnglishLexicon?,
            precomputedAutoCorrection: String? = null,
            isPersonalWord: (String) -> Boolean = { false },
        ): String {
            if (correctedWord != null) return correctedWord
            if (!allowAutoCorrect || lexicon == null || buffer.length < 2) return buffer
            if (lexicon.isKnownWord(buffer) || isPersonalWord(buffer)) return buffer
            return precomputedAutoCorrection ?: buffer
        }

        internal fun buildAutoCorrectUndoSnapshot(
            originalText: String,
            committedText: String,
            addSpaceAfter: Boolean,
            sensitive: Boolean,
        ): UndoSnapshot? {
            if (sensitive || originalText.isEmpty() || committedText.isEmpty() || committedText == originalText) {
                return null
            }
            val committedWithSeparator = if (addSpaceAfter) "$committedText " else committedText
            return UndoSnapshot(
                kind = UndoKind.AUTOCORRECT,
                originalText = originalText,
                replacementText = committedWithSeparator,
            )
        }

        internal fun appendAutoCorrectUndoSeparator(
            snapshot: UndoSnapshot?,
            separator: String,
        ): UndoSnapshot? {
            if (snapshot == null || snapshot.kind != UndoKind.AUTOCORRECT || separator.isEmpty()) {
                return snapshot
            }
            val updatedReplacement = snapshot.replacementText + separator
            return snapshot.copy(
                replacementText = updatedReplacement,
                replacementLength = updatedReplacement.length,
            )
        }

        internal fun buildEnglishAutocorrectUndo(
            originalBuffer: String,
            committedPayload: String,
            correctedWord: String?,
            transliterate: Boolean,
            sensitive: Boolean,
            addSpaceAfter: Boolean,
        ): UndoSnapshot? {
            if (sensitive || !transliterate || correctedWord != null) return null
            if (originalBuffer.isEmpty() || committedPayload.isEmpty() || committedPayload == originalBuffer) return null
            return UndoSnapshot(
                kind = UndoKind.AUTOCORRECT,
                originalText = originalBuffer,
                replacementText = committedPayload,
                trailingSpace = addSpaceAfter,
            )
        }

        internal fun appendTrailingToAutocorrectUndo(
            snapshot: UndoSnapshot?,
            trailing: String,
        ): UndoSnapshot? {
            if (snapshot == null || trailing.isEmpty()) return snapshot
            if (snapshot.kind != UndoKind.AUTOCORRECT || snapshot.trailingSpace) return snapshot
            val updatedReplacement = snapshot.replacementText + trailing
            return snapshot.copy(
                originalText = snapshot.originalText + trailing,
                replacementText = updatedReplacement,
                replacementLength = updatedReplacement.length,
            )
        }

        internal fun shouldRevertAutoCorrectOnBackspace(
            activeUndo: UndoSnapshot?,
            hasRomanInput: Boolean,
            hasSelection: Boolean,
            sensitive: Boolean,
        ): Boolean =
            activeUndo != null &&
                activeUndo.kind == UndoKind.AUTOCORRECT &&
                !hasRomanInput &&
                !hasSelection &&
                !sensitive

        internal fun revertAutoCorrectSnapshot(
            composer: CompositionController,
            ic: InputConnection,
            active: UndoSnapshot,
        ): Boolean {
            if (active.kind != UndoKind.AUTOCORRECT) return false
            val expected = if (active.trailingSpace) "${active.replacementText} " else active.replacementText
            if (expected.isEmpty()) return false
            if (composer.leftContextText(ic, expected.length) != expected) return false
            composer.replaceBeforeCaret(
                ic = ic,
                deleteChars = expected.length,
                replacement = active.originalText,
                addSpaceAfter = false,
            )
            return true
        }

        internal fun applyAutocorrectUndo(
            composer: CompositionController,
            ic: InputConnection,
            snapshot: UndoSnapshot,
        ): Boolean {
            if (snapshot.kind != UndoKind.AUTOCORRECT) return false
            val expected = if (snapshot.trailingSpace) "${snapshot.replacementText} " else snapshot.replacementText
            if (expected.isEmpty()) return false
            val before = composer.leftContextText(ic, expected.length)
            if (before != expected) return false
            composer.replaceBeforeCaret(
                ic = ic,
                deleteChars = expected.length,
                replacement = snapshot.originalText,
                addSpaceAfter = snapshot.trailingSpace,
            )
            return true
        }

        internal fun shouldInsertLeadingSpaceBeforeGlide(charBeforeCaret: Char?): Boolean {
            if (charBeforeCaret == null) return false
            if (charBeforeCaret.isWhitespace()) return false
            return when (charBeforeCaret) {
                '(', '[', '{', '"', '\'', '/', '-', '\u2018', '\u201C' -> false
                else -> true
            }
        }

        internal fun buildGlideCommitUndo(
            committedTextWithLeadingSpace: String,
            sensitive: Boolean,
        ): UndoSnapshot? {
            if (sensitive || committedTextWithLeadingSpace.isEmpty()) return null
            return UndoSnapshot(
                kind = UndoKind.GLIDE_COMMIT,
                originalText = "",
                replacementText = committedTextWithLeadingSpace,
                replacementLength = committedTextWithLeadingSpace.length,
            )
        }

        internal fun shouldRevertGlideCommitOnBackspace(
            activeUndo: UndoSnapshot?,
            hasRomanInput: Boolean,
            hasSelection: Boolean,
            sensitive: Boolean,
        ): Boolean =
            activeUndo != null &&
                activeUndo.kind == UndoKind.GLIDE_COMMIT &&
                !hasRomanInput &&
                !hasSelection &&
                !sensitive

        internal fun revertGlideCommit(
            composer: CompositionController,
            ic: InputConnection,
            active: UndoSnapshot,
        ): Boolean {
            if (active.kind != UndoKind.GLIDE_COMMIT) return false
            val expected = active.replacementText
            if (expected.isEmpty()) return false
            if (composer.leftContextText(ic, expected.length) != expected) return false
            composer.replaceBeforeCaret(
                ic = ic,
                deleteChars = expected.length,
                replacement = "",
                addSpaceAfter = false,
            )
            return true
        }

        internal fun reopenRecentCommitAfterSpace(
            mode: KeyboardMode,
            composer: CompositionController,
            ic: InputConnection,
        ): Triple<String, String, String>? {
            val before = composer.readTextBefore(ic, CONTEXT_LOOKBACK) ?: return null
            val trailing = when (mode) {
                KeyboardMode.ENGLISH -> extractWordPrefix(before, KeyboardMode.ENGLISH)
                KeyboardMode.ROMAN -> composer.trailingWord(before)
                KeyboardMode.NATIVE -> null
            } ?: return null
            if (mode == KeyboardMode.ENGLISH && composer.hasWordCharAfterCaret(ic)) return null
            val roman = composer.popRecentCommitIfMatches(trailing) ?: return null
            val composing = if (mode == KeyboardMode.ENGLISH) roman else trailing
            if (!composer.reopenComposition(ic, trailing, roman, composing)) return null
            return Triple(roman, composing, trailing)
        }
        private fun EditorKind.isNumericPadKind(): Boolean = when (this) {
            EditorKind.NUMBER, EditorKind.DECIMAL, EditorKind.PHONE, EditorKind.DATE, EditorKind.TIME -> true
            else -> false
        }

        internal sealed interface VoiceDownloadAction {
            data class ShowDownloading(
                val progress: Float,
                val downloadedMb: Int,
                val totalMb: Int,
                val waitingForWifi: Boolean,
                val waitingForNetwork: Boolean = false,
            ) : VoiceDownloadAction

            data object StartVoice : VoiceDownloadAction

            data class ShowError(val errorCode: VoiceErrorCode) : VoiceDownloadAction

            data object ShowModelNotDownloaded : VoiceDownloadAction

            data object None : VoiceDownloadAction
        }

        internal fun isVoiceDownloadWaitingForWifi(
            progress: np.com.nepalikeyboard.asr.ModelDownloadProgress,
            wifiOnly: Boolean,
        ): Boolean = progress.isWaitingForWifi(wifiOnly)

        internal fun isVoiceDownloadWaitingForNetwork(
            progress: np.com.nepalikeyboard.asr.ModelDownloadProgress,
            wifiOnly: Boolean,
        ): Boolean = progress.isWaitingForNetwork(wifiOnly)

        internal fun resolveVoiceDownloadAction(
            previous: np.com.nepalikeyboard.asr.ModelDownloadProgress,
            progress: np.com.nepalikeyboard.asr.ModelDownloadProgress,
            currentVoiceStatus: VoiceStatus,
            wifiOnly: Boolean,
            modelReady: Boolean,
        ): VoiceDownloadAction = when (progress.phase) {
            np.com.nepalikeyboard.asr.ModelDownloadPhase.ENQUEUED,
            np.com.nepalikeyboard.asr.ModelDownloadPhase.RUNNING,
            -> VoiceDownloadAction.ShowDownloading(
                progress = progress.fraction,
                downloadedMb = progress.downloadedMb,
                totalMb = progress.totalMb,
                waitingForWifi = isVoiceDownloadWaitingForWifi(progress, wifiOnly),
                waitingForNetwork = isVoiceDownloadWaitingForNetwork(progress, wifiOnly),
            )

            np.com.nepalikeyboard.asr.ModelDownloadPhase.SUCCEEDED -> {
                if (currentVoiceStatus == VoiceStatus.DOWNLOADING_MODEL ||
                    currentVoiceStatus == VoiceStatus.MODEL_NOT_DOWNLOADED
                ) {
                    VoiceDownloadAction.StartVoice
                } else {
                    VoiceDownloadAction.None
                }
            }

            np.com.nepalikeyboard.asr.ModelDownloadPhase.FAILED -> {
                if (previous.isActive || currentVoiceStatus == VoiceStatus.DOWNLOADING_MODEL) {
                    VoiceDownloadAction.ShowError(
                        errorCode = progress.errorCode ?: VoiceErrorCode.DOWNLOAD_NETWORK_ERROR,
                    )
                } else {
                    VoiceDownloadAction.None
                }
            }

            np.com.nepalikeyboard.asr.ModelDownloadPhase.CANCELLED,
            np.com.nepalikeyboard.asr.ModelDownloadPhase.IDLE,
            -> {
                if (currentVoiceStatus == VoiceStatus.DOWNLOADING_MODEL) {
                    if (modelReady) {
                        VoiceDownloadAction.StartVoice
                    } else {
                        VoiceDownloadAction.ShowModelNotDownloaded
                    }
                } else {
                    VoiceDownloadAction.None
                }
            }
        }

        internal fun isVoiceDownloadError(errorCode: VoiceErrorCode?): Boolean =
            errorCode == VoiceErrorCode.DOWNLOAD_NETWORK_ERROR ||
                errorCode == VoiceErrorCode.DOWNLOAD_HTTP_ERROR ||
                errorCode == VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED

        internal fun shouldRestartViaDownload(
            voiceStatus: VoiceStatus,
            errorCode: VoiceErrorCode?,
            modelReady: Boolean,
            downloadActive: Boolean,
        ): Boolean {
            if (modelReady || downloadActive) return false
            return (voiceStatus == VoiceStatus.ERROR && isVoiceDownloadError(errorCode)) || !modelReady
        }

        internal const val PENDING_VOICE_PERMISSION_WINDOW_MS = 60_000L
        internal const val DOUBLE_TAP_CAPS_LOCK_MS = 350L
        internal const val NO_SHIFT_TAP_MS = -1L

        internal data class ShiftTapOutcome(
            val shift: ShiftState,
            val devanagariAlt: Boolean,
            val lastShiftTapAtMs: Long,
            val cycledSelection: Boolean = false,
        )

        internal fun resolveShiftTap(
            mode: KeyboardMode,
            shift: ShiftState,
            devanagariAlt: Boolean,
            lastShiftTapAtMs: Long,
            nowMs: Long,
            composer: CompositionController,
            ic: InputConnection?,
        ): ShiftTapOutcome {
            if (mode == KeyboardMode.NATIVE) {
                return ShiftTapOutcome(
                    shift = shift,
                    devanagariAlt = !devanagariAlt,
                    lastShiftTapAtMs = NO_SHIFT_TAP_MS,
                    cycledSelection = false,
                )
            }
            if (ic != null) {
                var appliedCase: CompositionController.SelectionCase? = null
                if (composer.cycleSelectedTextCase(ic) { appliedCase = it }) {
                    val syncedShift = when (appliedCase) {
                        CompositionController.SelectionCase.LOWERCASE -> ShiftState.OFF
                        CompositionController.SelectionCase.TITLE_CASE,
                        CompositionController.SelectionCase.UPPERCASE,
                        -> ShiftState.ON
                        null -> shift
                    }
                    return ShiftTapOutcome(
                        shift = syncedShift,
                        devanagariAlt = devanagariAlt,
                        lastShiftTapAtMs = NO_SHIFT_TAP_MS,
                        cycledSelection = true,
                    )
                }
            }
            val withinDoubleTapWindow =
                lastShiftTapAtMs >= 0L && (nowMs - lastShiftTapAtMs) in 0L..DOUBLE_TAP_CAPS_LOCK_MS
            return when (shift) {
                ShiftState.OFF, ShiftState.AUTO -> ShiftTapOutcome(
                    shift = ShiftState.ON,
                    devanagariAlt = devanagariAlt,
                    lastShiftTapAtMs = nowMs,
                )

                ShiftState.ON -> if (withinDoubleTapWindow) {
                    ShiftTapOutcome(
                        shift = ShiftState.LOCKED,
                        devanagariAlt = devanagariAlt,
                        lastShiftTapAtMs = NO_SHIFT_TAP_MS,
                    )
                } else {
                    ShiftTapOutcome(
                        shift = ShiftState.OFF,
                        devanagariAlt = devanagariAlt,
                        lastShiftTapAtMs = NO_SHIFT_TAP_MS,
                    )
                }

                ShiftState.LOCKED -> ShiftTapOutcome(
                    shift = ShiftState.OFF,
                    devanagariAlt = devanagariAlt,
                    lastShiftTapAtMs = NO_SHIFT_TAP_MS,
                )
            }
        }
    }
}
