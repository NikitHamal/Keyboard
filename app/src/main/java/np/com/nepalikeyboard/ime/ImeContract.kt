package np.com.nepalikeyboard.ime

import androidx.compose.runtime.Immutable
import np.com.nepalikeyboard.data.ClipboardEntry
import np.com.nepalikeyboard.data.OneHandedSide
import np.com.nepalikeyboard.data.SettingsSnapshot
import np.com.nepalikeyboard.engine.Candidate
import np.com.nepalikeyboard.engine.GlidePath
import np.com.nepalikeyboard.handwriting.InkStroke
import np.com.nepalikeyboard.keyboard.FeedbackConfig
import np.com.nepalikeyboard.keyboard.KeyDef
import np.com.nepalikeyboard.keyboard.KeyboardLayout
import np.com.nepalikeyboard.keyboard.LayoutId
import np.com.nepalikeyboard.util.EmojiCategory

/** Which script the keyboard is currently driving. */
enum class KeyboardMode {
    /** Romanized Nepali -> Devanagari through the phonetic engine. */
    ROMAN,

    /** Direct Devanagari key layout. */
    NATIVE,

    /** Plain ASCII QWERTY. */
    ENGLISH,
}

/** Shift / caps-lock state. [AUTO] is the transient sentence-start shift. */
enum class ShiftState {
    OFF,
    AUTO,
    ON,
    LOCKED;

    val isShifted: Boolean get() = this != OFF
}

/** Which auxiliary panel replaces the key grid. */
enum class ImePanel {
    NONE,
    EMOJI,
    CLIPBOARD,
    LAYOUT,

    /** Writing tools: Fix on the selected text or the whole field. */
    WRITE,

    /** On-device Shrota Swara Nepali voice typing panel. */
    VOICE,

    /** Offline Devanagari handwriting pad panel. */
    HANDWRITING,

    /** Four-way cursor pad, selection toggle, line jumps, and clipboard actions. */
    TEXT_EDITING,
}

/** Four-way caret navigation directions used by the text editing panel. */
enum class CursorDirection {
    UP,
    DOWN,
    LEFT,
    RIGHT,
}

/** Lifecycle status of the Devanagari handwriting pad session. */
enum class HandwritingStatus {
    IDLE,
    READY,
    RECOGNIZING,
}

/** UI state rendered by the in-window HandwritingPanel. */
@Immutable
data class HandwritingState(
    val status: HandwritingStatus = HandwritingStatus.IDLE,
    val strokeCount: Int = 0,
    /** Monotonic counter incremented when the controller requests clearing the canvas. */
    val clearToken: Int = 0,
    /** Monotonic counter incremented when the controller requests popping the last stroke. */
    val undoToken: Int = 0,
) {
    val canUndo: Boolean get() = strokeCount > 0
}

/** Lifecycle status of the built-in Shrota Swara voice typing session. */
enum class VoiceStatus {
    IDLE,
    MODEL_NOT_DOWNLOADED,
    DOWNLOADING_MODEL,
    LOADING_MODEL,
    LISTENING,
    PROCESSING,
    PERMISSION_REQUIRED,
    ERROR,
}

/** Typed error codes for voice typing, mapped to localized string resources in UI. */
enum class VoiceErrorCode {
    MODEL_UNAVAILABLE,
    AUDIO_HARDWARE_UNAVAILABLE,
    MIC_INIT_FAILED,
    MIC_START_FAILED,
    MIC_READ_ERROR,
    MIC_CAPTURE_FAILED,
    RECOGNITION_FAILED,
    DOWNLOAD_NETWORK_ERROR,
    DOWNLOAD_HTTP_ERROR,
    DOWNLOAD_INTEGRITY_FAILED,
}

/** Tracks the most recent voice utterance with restored English terms so the user can toggle/revert inline. */
@Immutable
data class VoiceEnglishRevert(
    val restoredText: String,
    val devanagariText: String,
    val addedSpaceAfter: Boolean = true,
    val reverted: Boolean = false,
)

/** UI state rendered by the in-window VoicePanel. */
@Immutable
data class VoiceTypingState(
    val status: VoiceStatus = VoiceStatus.IDLE,
    val partialText: String = "",
    val isSpeaking: Boolean = false,
    val errorCode: VoiceErrorCode? = null,
    val systemFallbackAvailable: Boolean = false,
    val permissionPermanentlyDenied: Boolean = false,
    val silenceTimedOut: Boolean = false,
    val downloadProgress: Float = 0f,
    val downloadedMb: Int = 0,
    val totalMb: Int = 30,
    val waitingForWifi: Boolean = false,
    val waitingForNetwork: Boolean = false,
    val aedRescorerReady: Boolean = false,
    val keepEnglishEnabled: Boolean = true,
    val lastEnglishRevert: VoiceEnglishRevert? = null,
)

/** The on-device writing tools (see `tlm/TextTools.kt`). */
enum class WriteTool { FIX }

enum class WriteStatus {
    /** No tool chosen yet. */
    IDLE,

    /** Running (or waiting for the language model to finish loading). */
    WORKING,

    /** [WriteToolsState.result] is ready to apply. */
    READY,

    /** The tool found nothing to change. */
    UNCHANGED,

    /** The field is empty, too long, or the app does not expose its text. */
    NO_TEXT,
}

/** What the writing-tools panel shows. [source] is the text the tool read; [result] is the proposal. */
@Immutable
data class WriteToolsState(
    val tool: WriteTool? = null,
    val status: WriteStatus = WriteStatus.IDLE,
    val source: String = "",
    val result: String = "",
    /** True when the tool works on a selection rather than the whole field. */
    val selection: Boolean = false,
)

/** What kind of destructive edit can be reverted by the one-tap Undo chip. */
enum class UndoKind {
    /** Words removed by swiping left on Backspace. */
    SWIPE_DELETE,

    /** Text replaced by a writing tool (Fix). */
    WRITE_REPLACE,

    /** English-keep restoration applied to a voice transcript (one-tap revert to Devanagari). */
    VOICE_ENGLISH_KEEP,

    /** Automatic spelling correction applied on Space or punctuation commit. */
    AUTOCORRECT,

    /** Whole word (and optional auto-inserted leading space) committed by glide typing. */
    GLIDE_COMMIT,
}

/**
 * In-memory snapshot for one-tap Undo in the suggestion strip.
 *
 * Never persisted to disk and never captured in sensitive fields.
 */
@Immutable
data class UndoSnapshot(
    val kind: UndoKind,
    /** Text to restore: deleted substring for [UndoKind.SWIPE_DELETE], original tool target for [UndoKind.WRITE_REPLACE], or original typed text for [UndoKind.AUTOCORRECT]. */
    val originalText: String,
    /** Absolute start offset in the document where a writing-tool replacement was written. */
    val startOffset: Int = 0,
    /** Replacement text written into the field, used to verify the field before reverting. */
    val replacementText: String = "",
    /** Length of the replacement text written into the field. */
    val replacementLength: Int = replacementText.length,
    /** True when the original writing-tool target was a selection rather than the whole field. */
    val selection: Boolean = false,
    /** True when a trailing space was committed after [replacementText] (used by [UndoKind.AUTOCORRECT]). */
    val trailingSpace: Boolean = false,
)

/**
 * Everything the keyboard UI renders from.
 *
 * This is the single source of truth for the IME surface. It is immutable, so
 * Compose can diff it cheaply, and every collection inside it is published as a
 * fresh, never-mutated list (documented invariant of this module). It is written
 * only on the main thread and read only on the main thread.
 *
 * There is intentionally no separate "word model" field: the live word is
 * exactly the triple ([romanBuffer], [composingPreview], [candidates]), with the
 * script [mode] and the shift state deciding which slot is committed when. See
 * AGENTS.md, "The word model is a triple".
 */
@Immutable
data class ImeUiState(
    /** False until the first settings emission arrives; the UI shows no strip until then. */
    val ready: Boolean = false,

    val mode: KeyboardMode = KeyboardMode.ROMAN,
    val layout: KeyboardLayout? = null,
    val layoutId: LayoutId = LayoutId.ROMAN,
    val shift: ShiftState = ShiftState.OFF,
    val panel: ImePanel = ImePanel.NONE,
    val showingSymbols: Boolean = false,
    val symbolsAlt: Boolean = false,
    val devanagariAlt: Boolean = false,

    /** Pre-digested `EditorInfo` of the focused editor. */
    val editor: EditorDescriptor = EditorDescriptor.Text,

    val candidates: List<Candidate> = emptyList(),
    val candidatesLoading: Boolean = false,

    /** Raw romanized keys held in the uncommitted buffer (romanized mode only). */
    val romanBuffer: String = "",
    /** Devanagari rendering of [romanBuffer]; this is what sits in the composing region. */
    val composingPreview: String = "",

    val suggestionsVisible: Boolean = true,
    val toolbarVisible: Boolean = true,
    val voiceInputAvailable: Boolean = false,
    val numberRow: Boolean = false,
    val devanagariNumerals: Boolean = false,
    val autoTransliterate: Boolean = true,
    val autoCorrect: Boolean = false,
    val longPressSymbols: Boolean = true,
    val cursorDragEnabled: Boolean = true,
    val swipeDeleteEnabled: Boolean = true,
    val glideTypingEnabled: Boolean = true,
    val glideTrailEnabled: Boolean = true,
    val cursorGlideSpeed: Float = 1f,
    val feedback: FeedbackConfig = FeedbackConfig.Off,

    val oneHanded: OneHandedSide = OneHandedSide.OFF,
    val oneHandedWidthFraction: Float = 0.78f,
    val keyboardHeightScale: Float = 1f,
    val keyRoundnessScale: Float = 1f,

    val clipboardEntries: List<ClipboardEntry> = emptyList(),
    val clipboardEnabled: Boolean = true,
    val recentClipboardChip: ClipboardEntry? = null,
    val emojiRecents: List<String> = emptyList(),
    val emojiQuery: String = "",
    val emojiSearchActive: Boolean = false,
    val emojiCategory: EmojiCategory = EmojiCategory.SMILEYS,

    val write: WriteToolsState = WriteToolsState(),
    val voice: VoiceTypingState = VoiceTypingState(),
    val handwriting: HandwritingState = HandwritingState(),
    val textEditingSelecting: Boolean = false,
    val undo: UndoSnapshot? = null,

    /** Full settings snapshot, forwarded so the keyboard window can theme itself. */
    val theme: SettingsSnapshot = SettingsSnapshot.Default,
) {
    /** Password fields: literal input only, no suggestions, clipboard, or voice input. Incognito persistence opt-out is tracked separately by [EditorDescriptor.noPersonalizedLearning]. */
    val isSecure: Boolean get() = editor.sensitive

    /** Driven by the user setting and by the editor's privacy flags. */
    val suggestionsEnabled: Boolean get() = suggestionsVisible && !editor.sensitive

    val actionLabelRes: Int get() = editor.actionLabelRes

    val customActionLabel: String? get() = editor.customActionLabel
}

/**
 * Hot-lane callbacks from the pointer state machine.
 *
 * Implemented by `KeyboardController`; every callback is invoked on the main
 * thread from inside pointer dispatch, so implementations must stay
 * allocation-light and must not suspend.
 */
interface ImeKeySink {
    /**
     * Finger down on [key].
     *
     * Keys that must feel instantaneous act here: character keys, comma/period
     * and Backspace (which also auto-repeats through repeated calls). Keys that
     * need the user to be able to slide away act on release instead.
     */
    fun onKeyPressed(key: KeyDef)

    /** Finger up on [key] (may differ from the pressed key when sliding). */
    fun onKeyReleased(key: KeyDef)

    /** Finger up on [key] with normalized QWERTY letter-grid coordinates `(tapX, tapY)` in `[0..1]`, or `Float.NaN` when unavailable. */
    fun onKeyReleased(key: KeyDef, tapX: Float, tapY: Float) = onKeyReleased(key)

    /** Long-press fired for [key]; [option] is the chosen popup character, if any. */
    fun onKeyLongPressed(key: KeyDef, option: String?)

    /** Finger slid onto a different key while held (slide-to-select feedback). */
    fun onKeySlid(key: KeyDef)

    /** Horizontal glide on the space bar: [characters] caret steps. */
    fun onCursorDrag(characters: Int)

    /** Swipe-to-delete: [words] word clusters consumed. */
    fun onSwipeDelete(words: Int)

    /** User pressed `?123` and slid past touch slop to temporarily open the symbols layer. */
    fun onSymbolsSlideStarted() = Unit

    /** User finished a temporary `?123` press-and-slide gesture; return to the letter layer. */
    fun onSymbolsSlideEnded() = Unit

    /** Completed multi-key glide path ready for offline spatial decoding. */
    fun onGlidePathCommitted(path: GlidePath) = Unit

    /** Gesture finished (used to settle preview state). */
    fun onGestureFinished()
}

/**
 * Everything the keyboard surface can ask of the IME.
 *
 * [KeyboardController] implements this on the main thread. The settings app's
 * typing sandbox implements the same interface with a local, throwaway buffer so
 * the identical renderer runs with no `InputConnection` and stores nothing.
 */
interface KeyboardActionSink : ImeKeySink {

    fun onOpenSettings()

    /** Opens the settings activity directly to Voice Settings. */
    fun onOpenVoiceSettings() = onOpenSettings()

    fun onHideKeyboard()

    /** Opens or closes an auxiliary panel. Passing the open panel closes it. */
    fun onPanelRequested(panel: ImePanel)

    fun onEmojiQueryChanged(query: String)

    fun onEmojiSearchActiveChanged(active: Boolean) = Unit

    fun onEmojiBackspaceRequested() = Unit

    fun onEmojiCategoryChanged(category: EmojiCategory)

    fun onEmojiSelected(emoji: String)

    fun onCandidateSelected(candidate: Candidate)

    fun onCandidateRemoved(candidate: Candidate) = Unit

    fun onClipboardEntrySelected(entry: ClipboardEntry)

    fun onClipboardEntryRemoved(entry: ClipboardEntry)

    fun onClipboardEntryPinned(entry: ClipboardEntry)

    fun onClipboardCleared()

    fun onClearEmojiRecents()

    fun onOneHandedChanged(side: OneHandedSide)

    fun onKeyboardHeightRequested(scale: Float)

    /** Cycles the script: Romanized -> Devanagari -> English. */
    fun onCycleModeRequested()

    /** Switches to a specific script from the layout sheet. */
    fun onModeSelected(mode: KeyboardMode)

    /** Opens the system input-method picker. */
    fun onSwitchInputMethod()

    /** Starts built-in Shrota Swara voice typing (or falls back to system voice IME). */
    fun onVoiceInputRequested()

    /** Stops recording and commits the transcribed text. */
    fun onVoiceStopRequested() = Unit

    /** Cancels voice typing (or an active model download) and returns to the key grid. */
    fun onVoiceCancelRequested() = Unit

    /** Closes the voice panel and returns to the key grid without cancelling an active model download. */
    fun onVoiceClosePanelRequested() = Unit

    /** Starts or restarts listening from inside the voice panel. */
    fun onVoiceRestartRequested() = Unit

    /** Deletes the last committed word/character from inside the voice panel. */
    fun onVoiceBackspaceRequested() = Unit

    /** Inserts a quick punctuation symbol or newline (`।`, `,`, `?`, `\n`) without closing voice mode. */
    fun onVoicePunctuationRequested(symbol: String) = Unit

    /** Requests RECORD_AUDIO permission from inside the voice panel. */
    fun onVoicePermissionRequested() = Unit

    /** Opens Android App Details settings to recover from permanently denied microphone permission. */
    fun onVoiceOpenAppSettingsRequested() = Unit

    /** Downloads the Shrota Swara Nepali voice model (~30 MB) on demand. */
    fun onVoiceDownloadRequested() = Unit

    /** Replaces a queued Wi-Fi-only model download with a one-time mobile-data download. */
    fun onVoiceUseMobileDataRequested() = Unit

    /** Toggles post-ASR English-keep restoration on/off from inside the voice panel. */
    fun onVoiceKeepEnglishToggled() = Unit

    /** Reverts (or re-applies) the last voice English-keep restoration in the editor. */
    fun onVoiceRevertEnglishRequested() = Unit

    /** Hands off to an enabled system voice IME subtype as a fallback. */
    fun onVoiceSystemFallbackRequested() = Unit

    /** Runs a writing tool on the selection, or on the whole field when nothing is selected. */
    fun onWriteToolRequested(tool: WriteTool) = Unit

    /** Replaces the text the tool read with its result. */
    fun onWriteApply() = Unit

    /** Reverts the last swipe-delete or writing-tool replacement. */
    fun onUndoRequested() = Unit

    /** Reports completed handwriting canvas strokes for offline Devanagari recognition. */
    fun onHandwritingStrokesChanged(strokes: List<InkStroke>) = Unit

    /** Removes the last stroke drawn on the handwriting canvas. */
    fun onHandwritingUndoRequested() = Unit

    /** Clears all strokes on the handwriting canvas. */
    fun onHandwritingClearRequested() = Unit

    /** Commits top handwriting candidate (if any) and inserts a space. */
    fun onHandwritingSpaceRequested() = Unit

    /** Deletes one grapheme cluster from the editor while in handwriting mode. */
    fun onHandwritingBackspaceRequested() = Unit

    /** Closes the handwriting panel and returns to the key grid. */
    fun onHandwritingCloseRequested() = Unit

    /** Toggles sticky selection mode inside the text editing panel. */
    fun onTextEditToggleSelect() = Unit

    /** Moves the caret (or extends selection when Select is active) in [direction]. */
    fun onTextEditMove(direction: CursorDirection) = Unit

    /** Moves the caret (or extends selection) to the start or end of the current line. */
    fun onTextEditLineBoundary(toStart: Boolean) = Unit

    /** Selects all text in the active editor. */
    fun onTextEditSelectAll() = Unit

    /** Cuts the active selection in non-sensitive fields. */
    fun onTextEditCut() = Unit

    /** Copies the active selection in non-sensitive fields. */
    fun onTextEditCopy() = Unit

    /** Pastes from the system clipboard in non-sensitive fields. */
    fun onTextEditPaste() = Unit

    /** Deletes the active selection or one grapheme cluster before the caret. */
    fun onTextEditBackspace() = Unit
}
