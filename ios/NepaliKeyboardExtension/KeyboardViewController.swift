import SwiftUI
import UIKit
import NepaliKeyboardTLM

private final class ProxyDocumentSink: TextDocumentSink {
    private let provider: () -> UITextDocumentProxy?

    init(_ provider: @escaping () -> UITextDocumentProxy?) {
        self.provider = provider
    }

    var documentContextBeforeInput: String? {
        provider()?.documentContextBeforeInput
    }

    var documentContextAfterInput: String? {
        provider()?.documentContextAfterInput
    }

    var selectedText: String? {
        provider()?.selectedText
    }

    func insertText(_ text: String) {
        provider()?.insertText(text)
    }

    func deleteBackward() {
        provider()?.deleteBackward()
    }

    func adjustTextPosition(byCharacterOffset offset: Int) {
        provider()?.adjustTextPosition(byCharacterOffset: offset)
    }
}

fileprivate final class TaskBox: @unchecked Sendable {
    private let lock = NSLock()
    private var task: Task<Void, Never>?

    func replace(with newTask: Task<Void, Never>?) {
        lock.lock()
        let old = task
        task = newTask
        lock.unlock()
        old?.cancel()
    }

    func cancel() {
        replace(with: nil)
    }
}

private actor EnglishTextCheckerEngine {
    private let checker = UITextChecker()
    private let language: String

    init(language: String) {
        self.language = language
    }

    func predict(for word: String) -> EnglishPredictionResult {
        let lookupWord = word.lowercased(with: Locale(identifier: "en_US_POSIX"))
        let nsRange = NSRange(location: 0, length: (lookupWord as NSString).length)
        guard nsRange.length > 0 else { return .empty }

        let completions = checker.completions(
            forPartialWordRange: nsRange,
            in: lookupWord,
            language: language
        ) ?? []

        let misspelledRange = checker.rangeOfMisspelledWord(
            in: lookupWord,
            range: nsRange,
            startingAt: 0,
            wrap: false,
            language: language
        )
        let isMisspelled = misspelledRange.location != NSNotFound
        let guesses: [String]
        if isMisspelled {
            guesses = checker.guesses(
                forWordRange: misspelledRange,
                in: lookupWord,
                language: language
            ) ?? []
        } else {
            guesses = []
        }

        return EnglishPredictionResult(
            completions: completions,
            guesses: guesses,
            isMisspelled: isMisspelled
        )
    }
}

@MainActor
private final class KeyboardHaptics {
    private let impactGenerator: UIImpactFeedbackGenerator
    private let selectionGenerator: UISelectionFeedbackGenerator
    var isEnabled: Bool {
        didSet {
            if isEnabled && !oldValue {
                impactGenerator.prepare()
                selectionGenerator.prepare()
            }
        }
    }

    init(isEnabled: Bool = true) {
        self.isEnabled = isEnabled
        self.impactGenerator = UIImpactFeedbackGenerator(style: .light)
        self.selectionGenerator = UISelectionFeedbackGenerator()
        if isEnabled {
            self.impactGenerator.prepare()
            self.selectionGenerator.prepare()
        }
    }

    func prepare() {
        guard isEnabled else { return }
        impactGenerator.prepare()
        selectionGenerator.prepare()
    }

    func keyPressed() {
        guard isEnabled else { return }
        impactGenerator.impactOccurred()
        impactGenerator.prepare()
    }

    func trackpadActivated() {
        guard isEnabled else { return }
        impactGenerator.impactOccurred(intensity: 1.0)
        impactGenerator.prepare()
    }

    func alternateTrayActivated() {
        guard isEnabled else { return }
        impactGenerator.impactOccurred(intensity: 0.9)
        impactGenerator.prepare()
        selectionGenerator.prepare()
    }

    func alternateSelectionChanged() {
        guard isEnabled else { return }
        selectionGenerator.selectionChanged()
        selectionGenerator.prepare()
    }
}

private extension InputFieldProfile {
    init(traits: UITextInputTraits) {
        let kbType: InputKeyboardType = {
            switch traits.keyboardType ?? .default {
            case .default: return .default
            case .asciiCapable: return .asciiCapable
            case .numbersAndPunctuation: return .numbersAndPunctuation
            case .URL: return .URL
            case .numberPad: return .numberPad
            case .phonePad: return .phonePad
            case .namePhonePad: return .namePhonePad
            case .emailAddress: return .emailAddress
            case .decimalPad: return .decimalPad
            case .twitter: return .twitter
            case .webSearch: return .webSearch
            case .asciiCapableNumberPad: return .asciiCapableNumberPad
            @unknown default: return .default
            }
        }()

        let retType: InputReturnKeyType = {
            switch traits.returnKeyType ?? .default {
            case .default: return .default
            case .go: return .go
            case .google: return .google
            case .join: return .join
            case .next: return .next
            case .route: return .route
            case .search: return .search
            case .send: return .send
            case .yahoo: return .yahoo
            case .done: return .done
            case .emergencyCall: return .emergencyCall
            case .continue: return .continue
            @unknown default: return .default
            }
        }()

        let autoCap: InputAutocapitalizationType = {
            switch traits.autocapitalizationType ?? .sentences {
            case .none: return .none
            case .words: return .words
            case .sentences: return .sentences
            case .allCharacters: return .allCharacters
            @unknown default: return .sentences
            }
        }()

        let autoCorr: InputAutocorrectionType = {
            switch traits.autocorrectionType ?? .default {
            case .default: return .default
            case .no: return .no
            case .yes: return .yes
            @unknown default: return .default
            }
        }()

        self.init(
            keyboardType: kbType,
            returnKeyType: retType,
            autocapitalizationType: autoCap,
            autocorrectionType: autoCorr,
            isSecureTextEntry: traits.isSecureTextEntry ?? false
        )
    }
}

private extension ShiftState {
    var asAutoCapShift: AutoCapitalizationShift {
        switch self {
        case .lower: return .lower
        case .shifted: return .shifted
        case .capsLock: return .capsLock
        }
    }

    init(_ autoCap: AutoCapitalizationShift) {
        switch autoCap {
        case .lower: self = .lower
        case .shifted: self = .shifted
        case .capsLock: self = .capsLock
        }
    }
}

@MainActor
final class KeyboardExtensionViewModel: ObservableObject {
    @Published var page: KeyboardPage = .qwerty
    @Published var shift: ShiftState = .lower
    @Published var languageMode: InputLanguageMode = .romanizedNepali
    @Published var defaultLanguageMode: InputLanguageMode = .romanizedNepali
    @Published var isTemporaryEnglish: Bool = false
    @Published var isSecureTextEntry: Bool = false {
        didSet {
            guard isSecureTextEntry != oldValue else { return }
            if isSecureTextEntry {
                clearUndoAndCommitRevert()
                cancelClipboardRefresh()
                if showPasteChip {
                    showPasteChip = false
                }
            } else {
                refreshClipboardState()
            }
        }
    }
    @Published var keyboardType: InputKeyboardType = .default
    @Published var returnKeyDescriptor: ReturnKeyDescriptor = .default
    @Published var chips: [CandidateChip] = [] {
        didSet {
            guard oldValue.isEmpty != chips.isEmpty else { return }
            if !chips.isEmpty {
                cancelClipboardRefresh()
                if showPasteChip {
                    showPasteChip = false
                }
            } else {
                recomputePasteChipFromCache()
            }
        }
    }
    @Published var engineState: EngineLoadState = .loading
    @Published var showGlobeKey: Bool = true
    @Published var theme: KeyboardTheme = .system
    @Published var joinPadayog: Bool = true
    @Published var chatKeepEnabled: Bool = true
    @Published var hapticsEnabled: Bool = true
    @Published var devanagariNumerals: Bool = false
    @Published var autoCorrectionEnabled: Bool = true
    @Published var pendingAutoCorrectRevert: EnglishAutoCorrectRevertRecord? = nil {
        didSet {
            refreshClipboardState()
        }
    }
    @Published var swipeDeleteEnabled: Bool = true
    @Published var undoSnapshot: UndoSnapshot? = nil
    @Published var isSettingsOpen: Bool = false
    @Published var isTrackpadMode: Bool = false
    @Published var transientCancelToken: UInt64 = 0
    @Published var recentEmojis: [String] = []
    @Published var selectedEmojiCategory: EmojiCategory = .smileys
    @Published var hasFullAccess: Bool = false {
        didSet {
            guard hasFullAccess != oldValue else { return }
            if hasFullAccess {
                refreshClipboardState()
            } else {
                cancelClipboardRefresh()
                if showPasteChip {
                    showPasteChip = false
                }
            }
        }
    }
    @Published var pendingDictationTranscript: DictationPendingTranscript? = nil
    @Published var showDictationSetupHint: Bool = false
    @Published var showPasteChip: Bool = false
    @Published var showClipboardSetupHint: Bool = false
    @Published var hasSelectedText: Bool = false

    var isRomanizedNepali: Bool {
        languageMode == .romanizedNepali
    }

    var isTraditionalDevanagari: Bool {
        languageMode == .traditionalDevanagari
    }

    private let composer = RomanComposer()
    private let ergonomics: InputErgonomicsController
    private let inference: TlmInferenceActor
    private let englishChecker: EnglishTextCheckerEngine
    private let syncEnglishChecker = UITextChecker()
    private let englishLanguage: String
    private let preferences: KeyboardPreferences
    private let personalDictionary: PersonalDictionaryStore
    private lazy var dictationStore = DictationHandoffStore()
    private let haptics: KeyboardHaptics
    private var supplementaryLexicon: SupplementaryLexiconIndex = .empty
    private var textReplacementUndo = TextReplacementUndoTracker()
    private var trackpadStepper = TrackpadCursorStepper(pointsPerCharacter: 10.0)
    private var swipeDeleteStepper = SwipeDeleteStepper(pointsPerWord: 28.0)
    private var undoSession = SwipeDeleteUndoSession()
    private var clipboardGate = ClipboardChipGate()
    private let activeTask: TaskBox
    private let loadTask: TaskBox
    private let lexiconTask = TaskBox()
    private let backspaceRepeatTask = TaskBox()
    private let editingRepeatTask = TaskBox()
    private let clipboardRefreshTask = TaskBox()
    private let nextWordTask = TaskBox()
    private let retroTask = TaskBox()
    private let glideTask = TaskBox()

    private struct AutoCommitRecord: Sendable {
        let word: String
        let roman: String
        let leftWords: [String]
        let explicitUserPick: Bool
    }

    private var romanTapPoints: [SpatialPoint] = []
    private var lastAutoCommit: AutoCommitRecord? = nil
    private var loadGeneration: UInt64 = 0
    private var englishGeneration: UInt64 = 0
    private var clipboardRefreshGeneration: UInt64 = 0
    private var activeEnglishWord: String? = nil
    private var lastEnglishPrediction: (word: String, result: EnglishPredictionResult)? = nil
    private var autoCorrectState = EnglishAutoCorrectState()
    private var activeEnglishShortcutToken: String? = nil
    private var activeEnglishShortcutExpansion: String? = nil
    private let lifecycle = KeyboardLifecycleCoordinator()
    private var didBackspaceRepeat = false

    private var allowsPersonalizationAndLexicon: Bool {
        !isSecureTextEntry && ergonomics.fieldProfile.allowsEnglishPredictions
    }
    private var ignoreNextTextChange: Bool {
        get { lifecycle.ignoreNextTextChange }
        set {
            if newValue {
                lifecycle.markSelfTriggeredTextChange()
            } else {
                lifecycle.clearSelfTriggeredTextChange()
            }
        }
    }

    private weak var controller: KeyboardViewController?
    private lazy var proxySink = ProxyDocumentSink { [weak self] in
        self?.controller?.textDocumentProxy
    }

    fileprivate init(
        controller: KeyboardViewController,
        preferences: KeyboardPreferences? = nil,
        activeTask: TaskBox = TaskBox(),
        loadTask: TaskBox = TaskBox()
    ) {
        let resolvedPreferences = preferences ?? KeyboardPreferences(hasFullAccess: controller.hasFullAccess)
        let resolvedErgonomics = InputErgonomicsController(preferredLanguageMode: resolvedPreferences.defaultLanguageMode)
        let resolvedEnglishLanguage = EnglishWordPredictor.resolveEnglishLanguage(
            preferredLanguages: Locale.preferredLanguages,
            availableLanguages: UITextChecker.availableLanguages
        )
        self.controller = controller
        self.preferences = resolvedPreferences
        self.personalDictionary = PersonalDictionaryStore(hasFullAccess: controller.hasFullAccess)
        self.ergonomics = resolvedErgonomics
        self.englishLanguage = resolvedEnglishLanguage
        self.englishChecker = EnglishTextCheckerEngine(language: resolvedEnglishLanguage)
        self.haptics = KeyboardHaptics(isEnabled: resolvedPreferences.hapticsEnabled)
        self.activeTask = activeTask
        self.loadTask = loadTask
        self.inference = TlmInferenceActor(chatKeepEnabled: resolvedPreferences.chatKeepEnabled)
        self.theme = resolvedPreferences.theme
        self.joinPadayog = resolvedPreferences.joinPadayog
        self.chatKeepEnabled = resolvedPreferences.chatKeepEnabled
        self.hapticsEnabled = resolvedPreferences.hapticsEnabled
        self.devanagariNumerals = resolvedPreferences.devanagariNumerals
        self.autoCorrectionEnabled = resolvedPreferences.autoCorrectionEnabled
        self.defaultLanguageMode = resolvedPreferences.defaultLanguageMode
        self.swipeDeleteEnabled = resolvedPreferences.swipeDeleteEnabled
        self.languageMode = resolvedErgonomics.languageMode
        self.page = resolvedErgonomics.activePage
        self.recentEmojis = resolvedPreferences.recentEmojis
        self.composer.joinPadayog = resolvedPreferences.joinPadayog
        self.composer.isRomanizedNepali = resolvedErgonomics.isRomanizedNepali
        loadEngineInBackground()
    }

    deinit {
        activeTask.cancel()
        loadTask.cancel()
        lexiconTask.cancel()
        backspaceRepeatTask.cancel()
        editingRepeatTask.cancel()
        clipboardRefreshTask.cancel()
        nextWordTask.cancel()
        retroTask.cancel()
        glideTask.cancel()
        personalDictionary.flushSync()
    }

    func indexSupplementaryLexicon(entries: [SupplementaryLexiconEntry]) {
        let task = Task.detached(priority: .utility) { [weak self] in
            let index = SupplementaryLexiconIndex(entries: entries)
            guard !Task.isCancelled else { return }
            await MainActor.run {
                guard let self = self, !Task.isCancelled else { return }
                self.setSupplementaryLexicon(index)
            }
        }
        lexiconTask.replace(with: task)
    }

    func setSupplementaryLexicon(_ index: SupplementaryLexiconIndex) {
        guard supplementaryLexicon != index else { return }
        supplementaryLexicon = index
        guard allowsPersonalizationAndLexicon else { return }
        if languageMode == .romanizedNepali && composer.isComposing {
            scheduleSuggestion()
        } else if languageMode == .english {
            scheduleEnglishPrediction()
        }
    }

    func retryLoadEngine() {
        loadTask.cancel()
        loadEngineInBackground()
    }

    func setTheme(_ newTheme: KeyboardTheme) {
        guard theme != newTheme else { return }
        theme = newTheme
        preferences.theme = newTheme
    }

    func setJoinPadayog(_ enabled: Bool) {
        guard joinPadayog != enabled else { return }
        joinPadayog = enabled
        composer.joinPadayog = enabled
        preferences.joinPadayog = enabled
    }

    func setChatKeepEnabled(_ enabled: Bool) {
        guard chatKeepEnabled != enabled else { return }
        chatKeepEnabled = enabled
        preferences.chatKeepEnabled = enabled
        Task { [inference] in
            await inference.setChatKeepEnabled(enabled)
        }
    }

    func setHapticsEnabled(_ enabled: Bool) {
        guard hapticsEnabled != enabled else { return }
        hapticsEnabled = enabled
        haptics.isEnabled = enabled
        preferences.hapticsEnabled = enabled
    }

    func setDevanagariNumerals(_ enabled: Bool) {
        guard devanagariNumerals != enabled else { return }
        devanagariNumerals = enabled
        preferences.devanagariNumerals = enabled
    }

    func setAutoCorrectionEnabled(_ enabled: Bool) {
        guard autoCorrectionEnabled != enabled else { return }
        autoCorrectionEnabled = enabled
        preferences.autoCorrectionEnabled = enabled
        if !enabled {
            clearAutoCorrectRevert(clearSuppression: true)
        }
        if languageMode == .english && ergonomics.fieldProfile.allowsEnglishPredictions {
            scheduleEnglishPrediction()
        }
    }

    func undoLastAutoCorrection() {
        guard controller != nil, languageMode == .english, !isSecureTextEntry else {
            clearAutoCorrectRevert(clearSuppression: true)
            return
        }
        ergonomics.resetSpaceTracking()
        ergonomics.resetShiftTracking()
        haptics.keyPressed()
        ignoreNextTextChange = true
        let reverted = autoCorrectState.revert(in: proxySink)
        pendingAutoCorrectRevert = autoCorrectState.pendingRevert
        if reverted != nil {
            refreshEnglishAutoCapShift(preserveCapsLock: true)
            if ergonomics.fieldProfile.allowsEnglishPredictions {
                scheduleEnglishPrediction()
            } else {
                clearEnglishPredictions()
            }
        }
    }

    func setSwipeDeleteEnabled(_ enabled: Bool) {
        guard swipeDeleteEnabled != enabled else { return }
        swipeDeleteEnabled = enabled
        preferences.swipeDeleteEnabled = enabled
    }

    func setDefaultLanguageMode(_ mode: InputLanguageMode) {
        guard defaultLanguageMode != mode else { return }
        defaultLanguageMode = mode
        preferences.defaultLanguageMode = mode
        clearAutoCorrectRevert(clearSuppression: true)
        clearUndoAndCommitRevert()
        if composer.isComposing && controller != nil {
            commitCurrent(trailing: "")
        } else {
            clearEnglishPredictions()
        }
        composer.clearLastCommitSnapshot()
        ergonomics.setPreferredLanguageMode(mode)
        syncFromErgonomics(preserveCapsLock: false)
    }

    func toggleSettings() {
        if !isSettingsOpen && composer.isComposing && controller != nil {
            commitCurrent(trailing: "")
        }
        isSettingsOpen.toggle()
    }

    func closeSettings() {
        isSettingsOpen = false
    }

    func updateShowGlobeKey(_ newValue: Bool) {
        if lifecycle.updateShowGlobeKey(newValue), showGlobeKey != newValue {
            showGlobeKey = newValue
        }
    }

    func updateHasFullAccess(_ newValue: Bool) {
        if lifecycle.updateHasFullAccess(newValue), hasFullAccess != newValue {
            hasFullAccess = newValue
        }
    }

    func refreshPendingDictation(hasFullAccess explicitFullAccess: Bool? = nil) {
        let effectiveFullAccess = explicitFullAccess ?? hasFullAccess
        guard effectiveFullAccess else {
            if pendingDictationTranscript != nil {
                pendingDictationTranscript = nil
            }
            return
        }
        dictationStore.recordFullAccessVerified()
        let pending = dictationStore.pendingTranscript()
        if pendingDictationTranscript != pending {
            pendingDictationTranscript = pending
        }
        if pending != nil && showDictationSetupHint {
            showDictationSetupHint = false
        }
    }

    func handleMicrophoneTap() {
        haptics.keyPressed()
        if isSettingsOpen {
            isSettingsOpen = false
        }
        showClipboardSetupHint = false
        guard hasFullAccess else {
            showDictationSetupHint = true
            return
        }
        if composer.isComposing && controller != nil {
            commitCurrent(trailing: "")
        }
        showDictationSetupHint = false
        dictationStore.recordFullAccessVerified()
        dictationStore.markDictationRequested()
        guard let controller else {
            showDictationSetupHint = true
            return
        }
        controller.openHostApp(url: DictationHandoffStore.dictateURL) { [weak self] launched in
            guard let self else { return }
            if !launched {
                self.showClipboardSetupHint = false
                self.showDictationSetupHint = true
            }
        }
    }

    func insertPendingDictation() {
        haptics.keyPressed()
        let consumed: DictationPendingTranscript?
        if hasFullAccess {
            consumed = dictationStore.consumePendingTranscript() ?? pendingDictationTranscript
        } else {
            consumed = pendingDictationTranscript
        }
        pendingDictationTranscript = nil
        showDictationSetupHint = false
        guard let payload = consumed else { return }
        clearAutoCorrectRevert(clearSuppression: true)
        if composer.isComposing && controller != nil {
            commitCurrent(trailing: "")
        }
        clearUndoAndCommitRevert()
        ignoreNextTextChange = true
        proxySink.insertText(payload.text)
    }

    func dismissPendingDictation() {
        if hasFullAccess {
            dictationStore.clearPendingTranscript()
        }
        pendingDictationTranscript = nil
    }

    func dismissDictationSetupHint() {
        showDictationSetupHint = false
    }

    func dismissClipboardSetupHint() {
        showClipboardSetupHint = false
    }

    func showClipboardFullAccessHint() {
        guard !isSecureTextEntry, !hasFullAccess else { return }
        haptics.keyPressed()
        showDictationSetupHint = false
        showClipboardSetupHint = true
    }

    func refreshClipboardState() {
        scheduleClipboardRefresh(markObservedAsHandled: false)
    }

    private func cancelClipboardRefresh() {
        clipboardRefreshGeneration &+= 1
        clipboardRefreshTask.cancel()
    }

    private func recomputePasteChipFromCache() {
        let shouldShow = clipboardGate.shouldShowChipFromCache(
            hasFullAccess: hasFullAccess,
            isSecureTextEntry: isSecureTextEntry,
            hasActiveChips: !chips.isEmpty || pendingAutoCorrectRevert != nil || undoSnapshot != nil
        )
        if showPasteChip != shouldShow {
            showPasteChip = shouldShow
        }
    }

    private func scheduleClipboardRefresh(markObservedAsHandled: Bool) {
        if markObservedAsHandled {
            guard hasFullAccess, !isSecureTextEntry else {
                cancelClipboardRefresh()
                if showPasteChip {
                    showPasteChip = false
                }
                return
            }
        } else {
            guard hasFullAccess, !isSecureTextEntry, chips.isEmpty, pendingAutoCorrectRevert == nil, undoSnapshot == nil else {
                cancelClipboardRefresh()
                if showPasteChip {
                    showPasteChip = false
                }
                return
            }
        }

        clipboardRefreshGeneration &+= 1
        let generation = clipboardRefreshGeneration
        let gateSnapshot = clipboardGate

        let task = Task.detached(priority: .utility) { [weak self] in
            guard !Task.isCancelled else { return }
            let pasteboard = UIPasteboard.general
            let changeCount = pasteboard.changeCount
            let queriedHasStrings: Bool?
            if !markObservedAsHandled && gateSnapshot.needsHasStringsQuery(for: changeCount) {
                guard !Task.isCancelled else { return }
                queriedHasStrings = pasteboard.hasStrings
            } else {
                queriedHasStrings = nil
            }
            guard !Task.isCancelled else { return }
            await MainActor.run {
                guard let self = self,
                      self.clipboardRefreshGeneration == generation,
                      !Task.isCancelled else { return }
                if markObservedAsHandled {
                    self.clipboardGate.markHandled(changeCount: changeCount)
                    if self.showPasteChip {
                        self.showPasteChip = false
                    }
                    return
                }
                if let hasStrings = queriedHasStrings {
                    self.clipboardGate.recordSnapshot(changeCount: changeCount, hasStrings: hasStrings)
                }
                self.recomputePasteChipFromCache()
            }
        }
        clipboardRefreshTask.replace(with: task)
    }

    func refreshSelectionState() {
        let selected = !(proxySink.selectedText?.isEmpty ?? true)
        if hasSelectedText != selected {
            hasSelectedText = selected
        }
    }

    enum EditingRepeatAction {
        case moveLeft
        case moveRight
        case backspace
        case forwardDelete
    }

    func beginEditingRepeat(_ action: EditingRepeatAction) {
        guard controller != nil else { return }
        stopEditingRepeat()
        haptics.keyPressed()
        executeEditingRepeatAction(action)

        let repeatTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 400_000_000)
            var tick = 0
            while !Task.isCancelled {
                guard let self = self, self.controller != nil else { return }
                self.executeEditingRepeatAction(action)
                tick += 1
                let intervalMs = max(45, 100 - tick * 5)
                try? await Task.sleep(nanoseconds: UInt64(intervalMs) * 1_000_000)
            }
        }
        editingRepeatTask.replace(with: repeatTask)
    }

    func endEditingRepeat() {
        stopEditingRepeat()
    }

    func performEditingTap(_ action: EditingRepeatAction) {
        guard controller != nil else { return }
        haptics.keyPressed()
        executeEditingRepeatAction(action)
    }

    func moveWordLeft() {
        guard controller != nil else { return }
        haptics.keyPressed()
        flushCompositionForEditing()
        ignoreNextTextChange = true
        _ = TextEditingEngine.moveWordLeft(composer: composer, in: proxySink)
        refreshSelectionState()
    }

    func moveWordRight() {
        guard controller != nil else { return }
        haptics.keyPressed()
        flushCompositionForEditing()
        ignoreNextTextChange = true
        _ = TextEditingEngine.moveWordRight(composer: composer, in: proxySink)
        refreshSelectionState()
    }

    func moveToLineStart() {
        guard controller != nil else { return }
        haptics.keyPressed()
        flushCompositionForEditing()
        ignoreNextTextChange = true
        _ = TextEditingEngine.moveToLineStart(composer: composer, in: proxySink)
        refreshSelectionState()
    }

    func moveToLineEnd() {
        guard controller != nil else { return }
        haptics.keyPressed()
        flushCompositionForEditing()
        ignoreNextTextChange = true
        _ = TextEditingEngine.moveToLineEnd(composer: composer, in: proxySink)
        refreshSelectionState()
    }

    func copySelection() {
        guard controller != nil, !isSecureTextEntry else { return }
        guard hasFullAccess else {
            showClipboardFullAccessHint()
            return
        }
        flushCompositionForEditing()
        guard let copied = TextEditingEngine.copySelectedText(
            composer: composer,
            in: proxySink,
            hasFullAccess: hasFullAccess,
            isSecureTextEntry: isSecureTextEntry
        ) else { return }
        haptics.keyPressed()
        UIPasteboard.general.string = copied
        showClipboardSetupHint = false
        refreshSelectionState()
        refreshClipboardState()
    }

    func cutSelection() {
        guard controller != nil, !isSecureTextEntry else { return }
        guard hasFullAccess else {
            showClipboardFullAccessHint()
            return
        }
        flushCompositionForEditing()
        ignoreNextTextChange = true
        guard let cut = TextEditingEngine.cutSelectedText(
            composer: composer,
            in: proxySink,
            hasFullAccess: hasFullAccess,
            isSecureTextEntry: isSecureTextEntry
        ) else {
            ignoreNextTextChange = false
            return
        }
        haptics.keyPressed()
        UIPasteboard.general.string = cut
        showClipboardSetupHint = false
        refreshSelectionState()
        refreshClipboardState()
    }

    func handlePastedText(_ text: String) {
        guard controller != nil, !isSecureTextEntry else { return }
        guard hasFullAccess else {
            showClipboardFullAccessHint()
            return
        }
        flushCompositionForEditing()
        ignoreNextTextChange = true
        let inserted = TextEditingEngine.pasteText(
            text,
            composer: composer,
            in: proxySink,
            hasFullAccess: hasFullAccess,
            isSecureTextEntry: isSecureTextEntry
        )
        if !inserted {
            ignoreNextTextChange = false
        } else {
            haptics.keyPressed()
        }
        if let cachedChangeCount = clipboardGate.cachedChangeCount {
            clipboardGate.markHandled(changeCount: cachedChangeCount)
        }
        if showPasteChip {
            showPasteChip = false
        }
        showClipboardSetupHint = false
        refreshSelectionState()
        scheduleClipboardRefresh(markObservedAsHandled: true)
        if inserted && !isRomanizedNepali {
            refreshEnglishAutoCapShift(preserveCapsLock: true)
        }
    }

    private func flushCompositionForEditing() {
        textReplacementUndo.clear()
        ergonomics.resetSpaceTracking()
        clearAutoCorrectRevert(clearSuppression: true)
        clearUndo()
        if composer.isComposing {
            commitCurrent(trailing: "")
        } else {
            clearEnglishPredictions()
            _ = inference.beginKeystrokeGeneration()
        }
        composer.resetState()
    }

    private func executeEditingRepeatAction(_ action: EditingRepeatAction) {
        flushCompositionForEditing()
        ignoreNextTextChange = true
        switch action {
        case .moveLeft:
            _ = TextEditingEngine.moveLeft(composer: composer, in: proxySink)
        case .moveRight:
            _ = TextEditingEngine.moveRight(composer: composer, in: proxySink)
        case .backspace:
            _ = TextEditingEngine.deleteBackward(composer: composer, in: proxySink)
        case .forwardDelete:
            _ = TextEditingEngine.deleteForward(composer: composer, in: proxySink)
        }
        refreshSelectionState()
    }

    private func stopEditingRepeat() {
        editingRepeatTask.cancel()
    }

    func reloadPreferences(hasFullAccess: Bool? = nil) {
        let effectiveFullAccess = hasFullAccess ?? controller?.hasFullAccess ?? false
        preferences.reload(hasFullAccess: effectiveFullAccess)
        personalDictionary.reload(hasFullAccess: effectiveFullAccess)
        if theme != preferences.theme {
            theme = preferences.theme
        }
        if joinPadayog != preferences.joinPadayog {
            joinPadayog = preferences.joinPadayog
            composer.joinPadayog = preferences.joinPadayog
        }
        if chatKeepEnabled != preferences.chatKeepEnabled {
            chatKeepEnabled = preferences.chatKeepEnabled
            let enabled = preferences.chatKeepEnabled
            Task { [inference] in
                await inference.setChatKeepEnabled(enabled)
            }
        }
        if hapticsEnabled != preferences.hapticsEnabled {
            hapticsEnabled = preferences.hapticsEnabled
            haptics.isEnabled = preferences.hapticsEnabled
        }
        if devanagariNumerals != preferences.devanagariNumerals {
            devanagariNumerals = preferences.devanagariNumerals
        }
        if autoCorrectionEnabled != preferences.autoCorrectionEnabled {
            autoCorrectionEnabled = preferences.autoCorrectionEnabled
            if !autoCorrectionEnabled {
                clearAutoCorrectRevert(clearSuppression: true)
            }
        }
        if defaultLanguageMode != preferences.defaultLanguageMode {
            defaultLanguageMode = preferences.defaultLanguageMode
            ergonomics.setPreferredLanguageMode(preferences.defaultLanguageMode)
            syncFromErgonomics(preserveCapsLock: true)
        }
        if swipeDeleteEnabled != preferences.swipeDeleteEnabled {
            swipeDeleteEnabled = preferences.swipeDeleteEnabled
        }
        if recentEmojis != preferences.recentEmojis {
            recentEmojis = preferences.recentEmojis
        }
    }

    private func loadEngineInBackground() {
        loadGeneration &+= 1
        let generation = loadGeneration
        engineState = .loading

        let bundle = Bundle(for: KeyboardViewController.self)
        let dirURL: URL? = {
            if let tlmDir = bundle.url(forResource: "tlm", withExtension: nil) {
                return tlmDir
            }
            return bundle.resourceURL
        }()
        guard let url = dirURL else {
            engineState = .failed("Model assets unavailable")
            return
        }

        let cacheURL = Self.lexiconCacheFileURL(hasFullAccess: controller?.hasFullAccess ?? false)
        let bundleVersion = (bundle.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String) ?? "1.0"
        let bundleBuild = (bundle.object(forInfoDictionaryKey: "CFBundleVersion") as? String) ?? "1"
        let bundleStamp = "\(bundleVersion):\(bundleBuild)"
        let task = Task.detached(priority: .userInitiated) { [weak self, inference] in
            do {
                _ = try await inference.load(
                    from: url,
                    usePrefixes: true,
                    lexiconCacheURL: cacheURL,
                    bundleStamp: bundleStamp
                )
                guard !Task.isCancelled else { return }
                await MainActor.run {
                    guard let self = self, self.loadGeneration == generation, !Task.isCancelled else { return }
                    self.engineState = .ready
                    if self.composer.isComposing {
                        self.scheduleSuggestion()
                    }
                }
            } catch is CancellationError {
                // Cancelled by retry or controller teardown.
            } catch {
                guard !Task.isCancelled else { return }
                let message = Self.conciseErrorMessage(error)
                await MainActor.run {
                    guard let self = self, self.loadGeneration == generation, !Task.isCancelled else { return }
                    self.engineState = .failed(message)
                }
            }
        }
        loadTask.replace(with: task)
    }

    private nonisolated static func lexiconCacheFileURL(hasFullAccess: Bool) -> URL? {
        let fm = FileManager.default
        if hasFullAccess,
           let groupURL = fm.containerURL(forSecurityApplicationGroupIdentifier: KeyboardPreferences.appGroupIdentifier) {
            return groupURL
                .appendingPathComponent("Library", isDirectory: true)
                .appendingPathComponent("Caches", isDirectory: true)
                .appendingPathComponent("tlm", isDirectory: true)
                .appendingPathComponent(TlmLexiconCache.cacheFileName)
        }
        if let cachesURL = fm.urls(for: .cachesDirectory, in: .userDomainMask).first {
            return cachesURL
                .appendingPathComponent("tlm", isDirectory: true)
                .appendingPathComponent(TlmLexiconCache.cacheFileName)
        }
        return nil
    }

    private nonisolated static func conciseErrorMessage(_ error: Error) -> String {
        if let loaderError = error as? TlmLoaderError {
            return loaderError.description
        }
        let desc = error.localizedDescription.trimmingCharacters(in: .whitespacesAndNewlines)
        return desc.isEmpty ? "Nepali engine failed to load" : desc
    }

    func commitCompositionIfNeeded() {
        if composer.isComposing {
            commitCurrent(trailing: "")
        }
    }

    func attachGlobeKeyTarget(to button: UIButton) {
        controller?.attachGlobeTarget(to: button)
    }

    func prepareHaptics() {
        haptics.prepare()
    }

    func triggerKeyPressHaptic() {
        haptics.keyPressed()
    }

    func triggerAlternateTrayHaptic() {
        haptics.alternateTrayActivated()
    }

    func triggerAlternateSelectionHaptic() {
        haptics.alternateSelectionChanged()
    }

    func handleInputModeList(from view: UIView, with event: UIEvent) {
        guard let controller = controller else { return }
        if composer.isComposing {
            commitCurrent(trailing: "")
        }
        clearUndoAndCommitRevert()
        controller.handleInputModeList(from: view, with: event)
    }

    func beginBackspacePress() {
        guard controller != nil else { return }
        stopBackspaceRepeat(refreshSuggestion: false)
        didBackspaceRepeat = false
        clearUndo()
        haptics.keyPressed()
        handleBackspace()

        let repeatTask = Task { [weak self] in
            // Initial hold delay before repeat starts (~400ms).
            try? await Task.sleep(nanoseconds: 400_000_000)
            var tick = 0
            while !Task.isCancelled {
                guard let self = self, self.controller != nil else { return }
                self.didBackspaceRepeat = true
                self.performBackspaceRepeatTick()
                tick += 1
                // Smoothly accelerate from 100ms down to 45ms per tick.
                let intervalMs = max(45, 100 - tick * 5)
                try? await Task.sleep(nanoseconds: UInt64(intervalMs) * 1_000_000)
            }
        }
        backspaceRepeatTask.replace(with: repeatTask)
    }

    func endBackspacePress() {
        stopBackspaceRepeat(refreshSuggestion: didBackspaceRepeat)
        didBackspaceRepeat = false
    }

    func performBackspaceTap() {
        guard controller != nil else { return }
        stopBackspaceRepeat(refreshSuggestion: false)
        didBackspaceRepeat = false
        clearUndo()
        handleBackspace()
    }

    func beginBackspaceRepeat() {
        guard controller != nil else { return }
        stopBackspaceRepeat(refreshSuggestion: false)
        clearUndoAndCommitRevert()
        didBackspaceRepeat = true
        performBackspaceRepeatTick()

        let repeatTask = Task { [weak self] in
            var tick = 0
            while !Task.isCancelled {
                // Smoothly accelerate from 100ms down to 45ms per tick.
                let intervalMs = max(45, 100 - tick * 5)
                try? await Task.sleep(nanoseconds: UInt64(intervalMs) * 1_000_000)
                guard !Task.isCancelled, let self = self, self.controller != nil else { return }
                self.performBackspaceRepeatTick()
                tick += 1
            }
        }
        backspaceRepeatTask.replace(with: repeatTask)
    }

    func endBackspaceRepeat() {
        stopBackspaceRepeat(refreshSuggestion: didBackspaceRepeat)
        didBackspaceRepeat = false
    }

    func beginSwipeDelete() {
        guard controller != nil, swipeDeleteEnabled else { return }
        stopBackspaceRepeat(refreshSuggestion: false)
        didBackspaceRepeat = false
        swipeDeleteStepper.reset()
        ergonomics.resetSpaceTracking()
        ergonomics.resetShiftTracking()
        haptics.trackpadActivated()
        performSwipeDeleteWordStep()
    }

    func updateSwipeDeleteDrag(deltaX: CGFloat) {
        guard controller != nil, swipeDeleteEnabled else { return }
        let steps = swipeDeleteStepper.consume(deltaX: Double(deltaX))
        guard steps > 0 else { return }
        for _ in 0..<steps {
            performSwipeDeleteWordStep()
        }
    }

    func endSwipeDelete() {
        swipeDeleteStepper.reset()
        undoSession.finishGesture()
        let nextSnapshot = isSecureTextEntry ? nil : undoSession.snapshot
        if undoSnapshot != nextSnapshot {
            undoSnapshot = nextSnapshot
        }
        refreshSelectionState()
        refreshClipboardState()
        if languageMode == .english {
            refreshEnglishAutoCapShift(preserveCapsLock: true)
        }
    }

    func performUndo() {
        guard controller != nil, !isSecureTextEntry else {
            clearUndoAndCommitRevert()
            return
        }
        guard let active = undoSession.consumeSnapshot(isSecureTextEntry: isSecureTextEntry) else {
            clearUndo()
            return
        }
        undoSnapshot = nil
        ergonomics.resetSpaceTracking()
        ergonomics.resetShiftTracking()
        activeTask.cancel()
        englishGeneration &+= 1
        activeEnglishWord = nil
        ignoreNextTextChange = true
        let restored = TextEditingEngine.applyUndo(
            active,
            composer: composer,
            in: proxySink,
            isSecureTextEntry: isSecureTextEntry
        )
        if restored {
            haptics.keyPressed()
            chips = isSecureTextEntry ? [] : composer.chips
            if languageMode == .english {
                refreshEnglishAutoCapShift(preserveCapsLock: true)
                if ergonomics.fieldProfile.allowsEnglishPredictions {
                    scheduleEnglishPrediction()
                }
            }
        }
        refreshSelectionState()
        refreshClipboardState()
    }

    func beginTrackpadMode() {
        guard controller != nil else { return }
        textReplacementUndo.clear()
        ergonomics.resetSpaceTracking()
        ergonomics.resetShiftTracking()
        clearAutoCorrectRevert(clearSuppression: true)
        clearUndo()
        if composer.isComposing {
            commitCurrent(trailing: "")
        } else {
            clearEnglishPredictions()
            _ = inference.beginKeystrokeGeneration()
        }
        composer.clearLastCommitSnapshot()
        trackpadStepper.reset()
        isTrackpadMode = true
        haptics.trackpadActivated()
    }

    func updateTrackpadDrag(deltaX: CGFloat) {
        guard controller != nil, isTrackpadMode else { return }
        let offset = trackpadStepper.consume(deltaX: Double(deltaX))
        guard offset != 0 else { return }
        clearUndoAndCommitRevert()
        ignoreNextTextChange = true
        composer.moveCursor(byCharacterOffset: offset, in: proxySink)
        chips = composer.chips
    }

    func endTrackpadMode() {
        trackpadStepper.reset()
        if isTrackpadMode {
            isTrackpadMode = false
        }
    }

    func cancelTransientInteractions() {
        stopBackspaceRepeat(refreshSuggestion: false)
        stopEditingRepeat()
        didBackspaceRepeat = false
        swipeDeleteStepper.reset()
        clearUndoAndCommitRevert()
        endTrackpadMode()
        isSettingsOpen = false
        transientCancelToken &+= 1
    }

    func handleViewWillAppear(
        showGlobeKey newShowGlobeKey: Bool,
        hasFullAccess newHasFullAccess: Bool,
        profile: InputFieldProfile
    ) {
        stopEditingRepeat()
        showClipboardSetupHint = false
        lifecycle.handleViewWillAppear(
            showGlobeKey: newShowGlobeKey,
            hasFullAccess: newHasFullAccess,
            profile: profile,
            ergonomics: ergonomics,
            refreshPreferences: { fullAccess in
                if showGlobeKey != lifecycle.showGlobeKey {
                    showGlobeKey = lifecycle.showGlobeKey
                }
                if hasFullAccess != lifecycle.hasFullAccess {
                    hasFullAccess = lifecycle.hasFullAccess
                }
                reloadPreferences(hasFullAccess: fullAccess)
            },
            refreshPendingDictation: {
                refreshPendingDictation()
            }
        )
        cancelAndResetComposition()
        isSettingsOpen = false
        syncFromErgonomics(preserveCapsLock: false)
        refreshSelectionState()
        refreshClipboardState()
    }

    func handleExternalTextChange(
        showGlobeKey newShowGlobeKey: Bool,
        hasFullAccess newHasFullAccess: Bool,
        profile: InputFieldProfile
    ) {
        let action = lifecycle.handleTextDidChange(
            showGlobeKey: newShowGlobeKey,
            hasFullAccess: newHasFullAccess,
            profile: profile,
            ergonomics: ergonomics,
            refreshPreferences: { fullAccess in
                if hasFullAccess != fullAccess {
                    hasFullAccess = fullAccess
                }
                reloadPreferences(hasFullAccess: fullAccess)
            },
            refreshPendingDictation: {
                refreshPendingDictation(hasFullAccess: newHasFullAccess)
            }
        )
        if action.showGlobeKeyChanged && showGlobeKey != newShowGlobeKey {
            showGlobeKey = newShowGlobeKey
        }
        if action.hasFullAccessChanged && hasFullAccess != newHasFullAccess {
            hasFullAccess = newHasFullAccess
        }
        if action.profileChanged {
            stopEditingRepeat()
            showClipboardSetupHint = false
            cancelAndResetComposition()
            isSettingsOpen = false
            syncFromErgonomics(preserveCapsLock: false)
            refreshSelectionState()
            refreshClipboardState()
            return
        }
        guard action.shouldReconcileExternalText else {
            refreshSelectionState()
            return
        }

        guard let proxy = controller?.textDocumentProxy else { return }
        textReplacementUndo.clear()
        ergonomics.resetSpaceTracking()
        ergonomics.resetShiftTracking()
        clearAutoCorrectRevert(clearSuppression: true)
        clearUndoAndCommitRevert()
        if composer.isComposing {
            let before = proxy.documentContextBeforeInput ?? ""
            if !before.hasSuffix(composer.displayedText) {
                cancelAndResetComposition()
            }
        } else {
            composer.resetState()
        }
        if languageMode == .english {
            refreshEnglishAutoCapShift(preserveCapsLock: true)
            refreshEnglishPredictionsForExternalChange(contextBeforeInput: proxy.documentContextBeforeInput)
        } else if !composer.isComposing {
            chips = isSecureTextEntry ? [] : currentUtilityChips()
        }
        refreshSelectionState()
        refreshClipboardState()
    }

    func handleKey(_ action: KeyAction, tapPoint: SpatialPoint? = nil) {
        guard controller != nil else { return }
        if case .backspace = action {
            // Preserve pending Text Replacement undo for immediate Backspace tap.
        } else {
            textReplacementUndo.clear()
        }
        switch action {
        case .character(let ch):
            ergonomics.resetSpaceTracking()
            ergonomics.resetShiftTracking()
            handleCharacter(ch, tapPoint: tapPoint)
        case .shift:
            let nextShift = ergonomics.handleShiftTap(currentShift: shift.asAutoCapShift)
            shift = ShiftState(nextShift)
        case .backspace:
            handleBackspace()
        case .switchPage(let target):
            stopEditingRepeat()
            showClipboardSetupHint = false
            clearAutoCorrectRevert(clearSuppression: true)
            clearUndo()
            if composer.isComposing {
                commitCurrent(trailing: "")
            }
            ergonomics.switchPage(target)
            page = ergonomics.activePage
        case .toggleEmoji:
            toggleEmojiPage()
        case .toggleTextEditing:
            toggleTextEditingPage()
        case .insertEmoji(let emoji):
            insertEmoji(emoji)
        case .toggleLanguage:
            ergonomics.resetSpaceTracking()
            clearAutoCorrectRevert(clearSuppression: true)
            clearUndo()
            if composer.isComposing {
                commitCurrent(trailing: "")
            } else {
                clearEnglishPredictions()
            }
            composer.resetState()
            ergonomics.toggleLanguage()
            syncFromErgonomics(preserveCapsLock: false)
        case .nextKeyboard:
            ergonomics.resetSpaceTracking()
            ergonomics.resetShiftTracking()
            clearAutoCorrectRevert(clearSuppression: true)
            commitCompositionIfNeeded()
            clearUndoAndCommitRevert()
            controller?.advanceToNextInputMode()
        case .space:
            handleSpace()
        case .returnKey:
            ergonomics.resetSpaceTracking()
            ergonomics.resetShiftTracking()
            clearUndo()
            if !composer.isComposing {
                composer.clearLastCommitSnapshot()
            }
            if languageMode == .english {
                clearAutoCorrectRevert(clearSuppression: false)
                if let applied = applyEnglishAutoCorrectionIfNeeded(
                    trailingDelimiter: "\n",
                    insertDelimiterWithReplacement: true
                ) {
                    clearEnglishPredictions()
                    autoCorrectState.recordAutoCorrection(
                        originalWord: applied.originalWord,
                        replacementWord: applied.replacementWord,
                        trailingDelimiter: "\n"
                    )
                    pendingAutoCorrectRevert = autoCorrectState.pendingRevert
                } else {
                    autoCorrectState.clearSuppression()
                    clearEnglishPredictions()
                    ignoreNextTextChange = true
                    proxySink.insertText("\n")
                }
                refreshEnglishAutoCapShift(preserveCapsLock: true)
            } else {
                commitCurrent(trailing: "\n")
            }
        }
    }

    func selectChip(_ chip: CandidateChip) {
        guard !isSecureTextEntry else { return }
        textReplacementUndo.clear()
        clearUndo()
        if chip.isUtility {
            ergonomics.resetSpaceTracking()
            ergonomics.resetShiftTracking()
            activeTask.cancel()
            englishGeneration &+= 1
            activeEnglishWord = nil
            ignoreNextTextChange = true
            composer.commitUtilityChip(chip, appendSpace: true, in: proxySink)
            chips = []
            if languageMode == .english {
                if proxySink.documentContextBeforeInput != nil {
                    refreshEnglishAutoCapShift(preserveCapsLock: true)
                } else if shift == .shifted {
                    shift = .lower
                }
            } else if shift == .shifted {
                shift = .lower
            }
            return
        }
        switch languageMode {
        case .traditionalDevanagari:
            return
        case .english:
            clearAutoCorrectRevert(clearSuppression: true)
            composer.clearLastCommitSnapshot()
            guard ergonomics.fieldProfile.allowsEnglishPredictions else {
                clearEnglishPredictions()
                return
            }
            ergonomics.resetSpaceTracking()
            ergonomics.resetShiftTracking()
            let expectedWord = activeEnglishWord
            let shortcutToken = activeEnglishShortcutToken
            let shortcutExpansion = activeEnglishShortcutExpansion
            let isShortcutTap = shortcutToken != nil && shortcutExpansion == chip.text
            clearEnglishPredictions()
            ignoreNextTextChange = true
            if isShortcutTap, let token = shortcutToken {
                _ = EnglishWordPredictor.replaceTrailingToken(
                    token,
                    with: chip.text,
                    appendSpace: true,
                    in: proxySink
                )
            } else {
                _ = EnglishWordPredictor.replaceActiveWord(
                    with: chip.text,
                    expectedWord: expectedWord,
                    appendSpace: true,
                    in: proxySink
                )
                if allowsPersonalizationAndLexicon {
                    personalDictionary.recordWord(chip.text)
                }
            }
            if proxySink.documentContextBeforeInput != nil {
                refreshEnglishAutoCapShift(preserveCapsLock: true)
            } else if shift == .shifted {
                shift = .lower
            }
            return
        case .romanizedNepali:
            ergonomics.resetSpaceTracking()
            ergonomics.resetShiftTracking()
            activeTask.cancel()
            nextWordTask.cancel()
            let roman = composer.romanBuffer
            let leftBefore = composer.isComposing
                ? composer.leftContext(from: proxySink)
                : (proxySink.documentContextBeforeInput ?? "")
            let prevRecord = lastAutoCommit
            let wasShortcut = composer.activeShortcutExpansion == chip.text
            romanTapPoints.removeAll()
            ignoreNextTextChange = true
            composer.commitChip(chip, appendSpace: true, in: proxySink)
            chips = []
            if !chip.isPrediction && allowsPersonalizationAndLexicon && !wasShortcut && !roman.isEmpty {
                if chip.isLiteral {
                    personalDictionary.recordLatinSelection(roman)
                } else {
                    personalDictionary.demoteLatinSelection(roman)
                    personalDictionary.recordRomanPick(roman: roman, word: chip.text)
                    personalDictionary.recordWord(chip.text, roman: roman)
                }
            }
            // Explicit user chip tap MUST NEVER be overwritten by future retrospective re-ranking.
            lastAutoCommit = AutoCommitRecord(
                word: chip.text,
                roman: roman,
                leftWords: ContextualReranker.extractLeftWords(leftBefore, maxWords: 4),
                explicitUserPick: true
            )
            if let prev = prevRecord, !prev.explicitUserPick, !prev.word.isEmpty, !prev.roman.isEmpty, !chip.text.isEmpty {
                scheduleRetrospectiveRerank(prev: prev, nextWord: chip.text, trailingAfterNext: " ")
            }
            if shift == .shifted { shift = .lower }
            scheduleNextWordPredictions()
        }
    }

    func selectEmojiCategory(_ category: EmojiCategory) {
        guard selectedEmojiCategory != category else { return }
        selectedEmojiCategory = category
        haptics.keyPressed()
    }

    private func toggleEmojiPage() {
        stopEditingRepeat()
        showClipboardSetupHint = false
        clearUndo()
        ergonomics.resetSpaceTracking()
        clearAutoCorrectRevert(clearSuppression: true)
        if composer.isComposing {
            commitCurrent(trailing: "")
        }
        isSettingsOpen = false
        haptics.keyPressed()
        if page == .emoji {
            ergonomics.switchPage(ergonomics.languageMode.lettersPage)
            page = ergonomics.activePage
        } else {
            if selectedEmojiCategory == .recent && recentEmojis.isEmpty {
                selectedEmojiCategory = .smileys
            }
            ergonomics.switchPage(.emoji)
            page = ergonomics.activePage
        }
    }

    private func toggleTextEditingPage() {
        stopEditingRepeat()
        showClipboardSetupHint = false
        flushCompositionForEditing()
        isSettingsOpen = false
        haptics.keyPressed()
        if page == .textEditing {
            ergonomics.switchPage(ergonomics.languageMode.lettersPage)
            page = ergonomics.activePage
        } else {
            ergonomics.switchPage(.textEditing)
            page = ergonomics.activePage
            refreshSelectionState()
            refreshClipboardState()
        }
    }

    private func insertEmoji(_ emoji: String) {
        guard !emoji.isEmpty else { return }
        ergonomics.resetSpaceTracking()
        ergonomics.resetShiftTracking()
        clearAutoCorrectRevert(clearSuppression: true)
        if composer.isComposing {
            commitCurrent(trailing: "")
        }
        clearUndoAndCommitRevert()
        ignoreNextTextChange = true
        proxySink.insertText(emoji)
        haptics.keyPressed()
        if !isSecureTextEntry {
            preferences.recordRecentEmoji(emoji)
            recentEmojis = preferences.recentEmojis
        }
    }

    private func handleSpace() {
        textReplacementUndo.clear()
        clearUndo()
        let wasComposing = composer.isComposing
        if wasComposing {
            if allowsPersonalizationAndLexicon, composer.activeShortcutExpansion != nil {
                let result = commitCurrent(trailing: " ")
                ergonomics.resetSpaceTracking()
                if result.wasShortcutExpansion {
                    textReplacementUndo.recordExpansion(
                        originalShortcut: result.romanBuffer,
                        expandedText: result.committedText,
                        trailing: " "
                    )
                }
                if shift == .shifted { shift = .lower }
                return
            }
            commitCurrent(trailing: "")
        } else {
            composer.clearLastCommitSnapshot()
            if languageMode == .english {
                clearAutoCorrectRevert(clearSuppression: false)
                let contextBefore = proxySink.documentContextBeforeInput
                if allowsPersonalizationAndLexicon {
                    let shortcutMatch: (shortcut: String, expansion: String)? = {
                        if let matched = supplementaryLexicon.matchingShortcutBeforeCursor(in: contextBefore) {
                            return matched
                        }
                        if contextBefore == nil,
                           let token = activeEnglishShortcutToken,
                           let expansion = activeEnglishShortcutExpansion {
                            return (shortcut: token, expansion: expansion)
                        }
                        return nil
                    }()
                    if let match = shortcutMatch {
                        clearEnglishPredictions()
                        ergonomics.resetSpaceTracking()
                        ignoreNextTextChange = true
                        if EnglishWordPredictor.replaceTrailingToken(
                            match.shortcut,
                            with: match.expansion,
                            appendSpace: true,
                            in: proxySink
                        ) {
                            textReplacementUndo.recordExpansion(
                                originalShortcut: match.shortcut,
                                expandedText: match.expansion,
                                trailing: " "
                            )
                            autoCorrectState.clearSuppression()
                            refreshEnglishAutoCapShift(preserveCapsLock: true)
                            return
                        }
                    }
                }
                let applied = applyEnglishAutoCorrectionIfNeeded(
                    trailingDelimiter: " ",
                    insertDelimiterWithReplacement: false
                )
                if allowsPersonalizationAndLexicon,
                   let committedWord = applied?.replacementWord ?? activeEnglishWord ?? EnglishWordPredictor.activeWord(beforeInput: contextBefore) {
                    personalDictionary.recordWord(committedWord)
                }
                clearEnglishPredictions()
                ignoreNextTextChange = true
                let didInsertPeriod = ergonomics.handleSpace(in: proxySink)
                page = ergonomics.activePage
                if let applied, !didInsertPeriod {
                    autoCorrectState.recordAutoCorrection(
                        originalWord: applied.originalWord,
                        replacementWord: applied.replacementWord,
                        trailingDelimiter: " "
                    )
                    pendingAutoCorrectRevert = autoCorrectState.pendingRevert
                } else {
                    autoCorrectState.clearSuppression()
                }
                refreshEnglishAutoCapShift(preserveCapsLock: true)
                return
            }
        }
        ignoreNextTextChange = true
        let insertedPeriod = ergonomics.handleSpace(in: proxySink)
        if wasComposing && !insertedPeriod {
            composer.appendTrailingToLastCommit(" ")
        } else if insertedPeriod {
            composer.clearLastCommitSnapshot()
        }
        chips = []
        page = ergonomics.activePage
        switch languageMode {
        case .romanizedNepali:
            if shift == .shifted { shift = .lower }
            if !insertedPeriod {
                scheduleNextWordPredictions()
            } else {
                lastAutoCommit = nil
            }
        case .traditionalDevanagari:
            if shift == .shifted { shift = .lower }
        case .english:
            refreshEnglishAutoCapShift(preserveCapsLock: true)
        }
    }

    private func handleCharacter(_ ch: String, tapPoint: SpatialPoint? = nil) {
        textReplacementUndo.clear()
        clearUndo()
        nextWordTask.cancel()
        let isAsciiLetter = ch.unicodeScalars.count == 1 && {
            let v = ch.unicodeScalars.first!.value
            return (v >= 0x41 && v <= 0x5A) || (v >= 0x61 && v <= 0x7A)
        }()

        if languageMode == .romanizedNepali && !isSecureTextEntry && page == .qwerty && isAsciiLetter {
            ignoreNextTextChange = true
            composer.typeRomanLetter(ch, into: proxySink)
            if let tapPoint, romanTapPoints.count + 1 == composer.romanBuffer.count {
                romanTapPoints.append(tapPoint)
            } else {
                romanTapPoints.removeAll()
            }
            chips = UtilityEngine.mergeUtilityChips(base: composer.chips, utilities: currentUtilityChips())
            if shift == .shifted { shift = .lower }
            scheduleSuggestion()
        } else if languageMode == .english && !composer.isComposing {
            clearAutoCorrectRevert(clearSuppression: false)
            if EnglishWordPredictor.isAutoCorrectBoundaryPunctuation(ch) {
                if let applied = applyEnglishAutoCorrectionIfNeeded(
                    trailingDelimiter: ch,
                    insertDelimiterWithReplacement: true
                ) {
                    clearEnglishPredictions()
                    autoCorrectState.recordAutoCorrection(
                        originalWord: applied.originalWord,
                        replacementWord: applied.replacementWord,
                        trailingDelimiter: ch
                    )
                    pendingAutoCorrectRevert = autoCorrectState.pendingRevert
                    refreshEnglishAutoCapShift(preserveCapsLock: true)
                    return
                }
                autoCorrectState.clearSuppression()
                ignoreNextTextChange = true
                proxySink.insertText(ch)
                refreshEnglishAutoCapShift(preserveCapsLock: true)
                clearEnglishPredictions()
                return
            }

            ignoreNextTextChange = true
            proxySink.insertText(ch)
            refreshEnglishAutoCapShift(preserveCapsLock: true)
            let isNonWhitespace = !ch.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            if ergonomics.fieldProfile.allowsEnglishPredictions
                && (EnglishWordPredictor.isWordCharacter(ch)
                    || (allowsPersonalizationAndLexicon && supplementaryLexicon.shortcutCount > 0 && isNonWhitespace)) {
                autoCorrectState.clearSuppressionIfWordChanged(
                    activeWord: EnglishWordPredictor.activeWord(beforeInput: proxySink.documentContextBeforeInput)
                )
                scheduleEnglishPrediction()
            } else {
                autoCorrectState.clearSuppression()
                clearEnglishPredictions()
                if !isSecureTextEntry {
                    chips = currentUtilityChips()
                }
            }
        } else {
            if composer.isComposing {
                commitCurrent(trailing: ch)
            } else {
                composer.clearLastCommitSnapshot()
                ignoreNextTextChange = true
                proxySink.insertText(ch)
            }
            switch languageMode {
            case .romanizedNepali, .traditionalDevanagari:
                if shift == .shifted { shift = .lower }
                chips = isSecureTextEntry ? [] : currentUtilityChips()
            case .english:
                refreshEnglishAutoCapShift(preserveCapsLock: true)
                let isNonWhitespace = !ch.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                if ergonomics.fieldProfile.allowsEnglishPredictions
                    && (EnglishWordPredictor.isWordCharacter(ch)
                        || (allowsPersonalizationAndLexicon && supplementaryLexicon.shortcutCount > 0 && isNonWhitespace)) {
                    scheduleEnglishPrediction()
                } else {
                    clearEnglishPredictions()
                    if !isSecureTextEntry {
                        chips = currentUtilityChips()
                    }
                }
            }
        }
    }

    private func handleBackspace() {
        ergonomics.resetSpaceTracking()
        ergonomics.resetShiftTracking()
        if textReplacementUndo.undoIfApplicable(in: proxySink) != nil {
            ignoreNextTextChange = true
            clearEnglishPredictions()
            composer.resetState()
            chips = []
            if languageMode == .english {
                refreshEnglishAutoCapShift(preserveCapsLock: true)
            }
            return
        }
        switch languageMode {
        case .traditionalDevanagari:
            ignoreNextTextChange = true
            proxySink.deleteBackward()
            chips = isSecureTextEntry ? [] : currentUtilityChips()
        case .english:
            if autoCorrectState.pendingRevert != nil {
                ignoreNextTextChange = true
                let reverted = autoCorrectState.revert(in: proxySink)
                pendingAutoCorrectRevert = autoCorrectState.pendingRevert
                if reverted != nil {
                    refreshEnglishAutoCapShift(preserveCapsLock: true)
                    if ergonomics.fieldProfile.allowsEnglishPredictions {
                        scheduleEnglishPrediction()
                    } else {
                        clearEnglishPredictions()
                    }
                    return
                }
            }
            ignoreNextTextChange = true
            proxySink.deleteBackward()
            autoCorrectState.clearSuppressionIfWordChanged(
                activeWord: EnglishWordPredictor.activeWord(beforeInput: proxySink.documentContextBeforeInput)
            )
            refreshEnglishAutoCapShift(preserveCapsLock: true)
            if ergonomics.fieldProfile.allowsEnglishPredictions {
                scheduleEnglishPrediction()
            } else {
                clearEnglishPredictions()
                if !isSecureTextEntry {
                    chips = currentUtilityChips()
                }
            }
        case .romanizedNepali:
            nextWordTask.cancel()
            retroTask.cancel()
            let wasComposing = composer.isComposing
            ignoreNextTextChange = true
            let needsRefresh = composer.handleBackspace(in: proxySink, allowReopen: !isSecureTextEntry)
            if wasComposing {
                if !romanTapPoints.isEmpty {
                    romanTapPoints.removeLast()
                }
                if romanTapPoints.count != composer.romanBuffer.count {
                    romanTapPoints.removeAll()
                }
            } else {
                romanTapPoints.removeAll()
                lastAutoCommit = nil
            }
            chips = isSecureTextEntry
                ? []
                : UtilityEngine.mergeUtilityChips(base: composer.chips, utilities: currentUtilityChips())
            if needsRefresh && !isSecureTextEntry {
                scheduleSuggestion()
            } else {
                activeTask.cancel()
                _ = inference.beginKeystrokeGeneration()
            }
        }
    }

    private func performBackspaceRepeatTick() {
        activeTask.cancel()
        englishGeneration &+= 1
        activeEnglishWord = nil
        lastEnglishPrediction = nil
        clearAutoCorrectRevert(clearSuppression: true)
        _ = inference.beginKeystrokeGeneration()
        composer.clearLastCommitSnapshot()
        ignoreNextTextChange = true
        _ = composer.handleBackspace(in: proxySink, allowReopen: false)
        chips = isSecureTextEntry ? [] : composer.chips
    }

    private func performSwipeDeleteWordStep() {
        activeTask.cancel()
        englishGeneration &+= 1
        activeEnglishWord = nil
        _ = inference.beginKeystrokeGeneration()
        ignoreNextTextChange = true
        let deleted = TextEditingEngine.deleteWordBackward(composer: composer, in: proxySink)
        chips = []
        if !deleted.isEmpty {
            haptics.alternateSelectionChanged()
            undoSession.recordSwipeDeleted(deleted, isSecureTextEntry: isSecureTextEntry)
            let nextSnapshot = isSecureTextEntry ? nil : undoSession.snapshot
            if undoSnapshot != nextSnapshot {
                undoSnapshot = nextSnapshot
            }
        } else if isSecureTextEntry {
            clearUndo()
        }
        refreshSelectionState()
        refreshClipboardState()
    }

    private func clearUndo() {
        undoSession.clear()
        if undoSnapshot != nil {
            undoSnapshot = nil
            refreshClipboardState()
        }
    }

    private func clearUndoAndCommitRevert() {
        composer.clearLastCommitSnapshot()
        clearUndo()
    }

    private func stopBackspaceRepeat(refreshSuggestion: Bool) {
        backspaceRepeatTask.cancel()
        if refreshSuggestion && !isSecureTextEntry {
            if languageMode == .romanizedNepali {
                if composer.isComposing {
                    scheduleSuggestion()
                } else {
                    chips = currentUtilityChips()
                }
            } else if languageMode == .english {
                if ergonomics.fieldProfile.allowsEnglishPredictions {
                    scheduleEnglishPrediction()
                } else {
                    chips = currentUtilityChips()
                }
            } else if languageMode == .traditionalDevanagari {
                chips = currentUtilityChips()
            }
        }
        if languageMode == .english {
            refreshEnglishAutoCapShift(preserveCapsLock: true)
        }
    }

    @discardableResult
    private func commitCurrent(trailing: String) -> RomanCommitResult {
        activeTask.cancel()
        nextWordTask.cancel()
        englishGeneration &+= 1
        activeEnglishWord = nil
        activeEnglishShortcutToken = nil
        activeEnglishShortcutExpansion = nil
        let leftBefore = composer.isComposing ? composer.leftContext(from: proxySink) : ""
        let prevRecord = lastAutoCommit
        romanTapPoints.removeAll()
        ignoreNextTextChange = true
        let result = composer.commitPrimary(trailing: trailing, in: proxySink)
        chips = []
        if allowsPersonalizationAndLexicon && !result.wasShortcutExpansion && !result.committedText.isEmpty {
            personalDictionary.recordWord(result.committedText, roman: result.romanBuffer)
        }
        if isRomanizedNepali && !isSecureTextEntry && !result.committedText.isEmpty {
            let currentLeftWords = ContextualReranker.extractLeftWords(leftBefore, maxWords: 4)
            let isWordCommit = !result.wasShortcutExpansion && !result.wasLiteral
            lastAutoCommit = isWordCommit
                ? AutoCommitRecord(
                    word: result.committedText,
                    roman: result.romanBuffer,
                    leftWords: currentLeftWords,
                    explicitUserPick: false
                )
                : nil
            if let prev = prevRecord, !prev.explicitUserPick, !prev.word.isEmpty, !prev.roman.isEmpty {
                scheduleRetrospectiveRerank(prev: prev, nextWord: result.committedText, trailingAfterNext: trailing)
            }
        } else {
            lastAutoCommit = nil
        }
        return result
    }

    private func cancelAndResetComposition() {
        activeTask.cancel()
        nextWordTask.cancel()
        retroTask.cancel()
        glideTask.cancel()
        romanTapPoints.removeAll()
        lastAutoCommit = nil
        englishGeneration &+= 1
        activeEnglishWord = nil
        lastEnglishPrediction = nil
        clearAutoCorrectRevert(clearSuppression: true)
        activeEnglishShortcutToken = nil
        activeEnglishShortcutExpansion = nil
        textReplacementUndo.clear()
        composer.resetState()
        clearUndo()
        chips = []
    }

    private func syncFromErgonomics(preserveCapsLock: Bool) {
        languageMode = ergonomics.languageMode
        isTemporaryEnglish = ergonomics.isTemporaryEnglish
        isSecureTextEntry = ergonomics.fieldProfile.isSecureTextEntry
        keyboardType = ergonomics.fieldProfile.keyboardType
        returnKeyDescriptor = ergonomics.returnKeyDescriptor
        page = ergonomics.activePage
        composer.isRomanizedNepali = ergonomics.isRomanizedNepali
        if isSecureTextEntry
            || languageMode != .romanizedNepali {
            composer.resetState()
        }
        if isSecureTextEntry
            || languageMode == .traditionalDevanagari
            || (languageMode == .english && !ergonomics.fieldProfile.allowsEnglishPredictions) {
            cancelAndResetComposition()
        }
        switch languageMode {
        case .romanizedNepali, .traditionalDevanagari:
            if !preserveCapsLock || shift == .shifted {
                shift = .lower
            }
        case .english:
            refreshEnglishAutoCapShift(preserveCapsLock: preserveCapsLock)
        }
    }

    private func refreshEnglishAutoCapShift(preserveCapsLock: Bool) {
        let context = controller?.textDocumentProxy.documentContextBeforeInput
        let recommended = ergonomics.recommendedShift(
            contextBeforeInput: context,
            currentShift: shift.asAutoCapShift,
            preserveCapsLock: preserveCapsLock
        )
        shift = ShiftState(recommended)
    }

    private func clearAutoCorrectRevert(clearSuppression: Bool) {
        if clearSuppression {
            autoCorrectState.clearAll()
        } else {
            autoCorrectState.clearRevert()
        }
        if pendingAutoCorrectRevert != nil {
            pendingAutoCorrectRevert = nil
        }
    }

    private func checkEnglishSpellingSync(for word: String) -> EnglishPredictionResult {
        let lookupWord = word.lowercased(with: Locale(identifier: "en_US_POSIX"))
        let nsRange = NSRange(location: 0, length: (lookupWord as NSString).length)
        guard nsRange.length > 0 else { return .empty }

        let misspelledRange = syncEnglishChecker.rangeOfMisspelledWord(
            in: lookupWord,
            range: nsRange,
            startingAt: 0,
            wrap: false,
            language: englishLanguage
        )
        let isMisspelled = misspelledRange.location != NSNotFound
        let guesses: [String]
        if isMisspelled {
            guesses = syncEnglishChecker.guesses(
                forWordRange: misspelledRange,
                in: lookupWord,
                language: englishLanguage
            ) ?? []
        } else {
            guesses = []
        }
        return EnglishPredictionResult(
            completions: [],
            guesses: guesses,
            isMisspelled: isMisspelled
        )
    }

    private func applyEnglishAutoCorrectionIfNeeded(
        trailingDelimiter: String,
        insertDelimiterWithReplacement: Bool
    ) -> (originalWord: String, replacementWord: String)? {
        guard languageMode == .english,
              ergonomics.fieldProfile.allowsEnglishAutoCorrection(preferenceEnabled: autoCorrectionEnabled) else {
            return nil
        }
        guard let currentWord = EnglishWordPredictor.activeWord(beforeInput: proxySink.documentContextBeforeInput) else {
            return nil
        }
        guard !autoCorrectState.isSuppressed(word: currentWord) else {
            return nil
        }
        if allowsPersonalizationAndLexicon,
           supplementaryLexicon.isKnownVocabulary(currentWord) || personalDictionary.isKnownWord(currentWord) {
            return nil
        }

        let prediction: EnglishPredictionResult
        if let cached = lastEnglishPrediction, cached.word == currentWord {
            prediction = cached.result
        } else {
            prediction = checkEnglishSpellingSync(for: currentWord)
        }

        guard let correction = EnglishWordPredictor.primaryAutoCorrection(
            for: currentWord,
            guesses: prediction.guesses,
            isMisspelled: prediction.isMisspelled,
            autoCorrectionEnabled: autoCorrectionEnabled
        ) else {
            return nil
        }

        ignoreNextTextChange = true
        let replaced = EnglishWordPredictor.replaceActiveWord(
            with: correction,
            expectedWord: currentWord,
            trailingText: insertDelimiterWithReplacement ? trailingDelimiter : "",
            in: proxySink
        )
        guard replaced else { return nil }
        return (originalWord: currentWord, replacementWord: correction)
    }

    private func clearEnglishPredictions() {
        activeTask.cancel()
        englishGeneration &+= 1
        activeEnglishWord = nil
        lastEnglishPrediction = nil
        activeEnglishShortcutToken = nil
        activeEnglishShortcutExpansion = nil
        if languageMode != .romanizedNepali {
            chips = []
        }
    }

    private func refreshEnglishPredictionsForExternalChange(contextBeforeInput context: String?) {
        guard ergonomics.fieldProfile.allowsEnglishPredictions else {
            clearEnglishPredictions()
            return
        }
        let word = EnglishWordPredictor.activeWord(beforeInput: context)
        if word != activeEnglishWord {
            clearEnglishPredictions()
        }
        if word != nil {
            scheduleEnglishPrediction()
        }
    }

    private func scheduleEnglishPrediction() {
        guard controller != nil else { return }
        guard languageMode == .english, ergonomics.fieldProfile.allowsEnglishPredictions else {
            clearEnglishPredictions()
            return
        }
        let contextBefore = proxySink.documentContextBeforeInput
        let lexicon = allowsPersonalizationAndLexicon ? supplementaryLexicon : .empty
        guard let word = EnglishWordPredictor.activeWord(beforeInput: contextBefore) else {
            if allowsPersonalizationAndLexicon,
               let shortcutMatch = lexicon.matchingShortcutBeforeCursor(in: contextBefore) {
                activeTask.cancel()
                englishGeneration &+= 1
                activeEnglishWord = nil
                activeEnglishShortcutToken = shortcutMatch.shortcut
                activeEnglishShortcutExpansion = shortcutMatch.expansion
                let shortcutChips = EnglishWordPredictor.buildChips(
                    for: shortcutMatch.shortcut,
                    completions: [],
                    guesses: [],
                    maxChips: EnglishWordPredictor.defaultMaxChips,
                    shortcutExpansion: shortcutMatch.expansion
                )
                let utilities = isSecureTextEntry ? [] : currentUtilityChips()
                chips = UtilityEngine.mergeUtilityChips(base: shortcutChips, utilities: utilities)
            } else {
                clearEnglishPredictions()
                if !isSecureTextEntry {
                    chips = currentUtilityChips()
                }
            }
            return
        }
        activeEnglishWord = word
        let matchedShortcutExpansion = allowsPersonalizationAndLexicon ? lexicon.shortcutExpansion(for: word) : nil
        activeEnglishShortcutToken = matchedShortcutExpansion != nil ? word : nil
        activeEnglishShortcutExpansion = matchedShortcutExpansion
        englishGeneration &+= 1
        let generation = englishGeneration
        let allowPersonal = allowsPersonalizationAndLexicon
        let store = personalDictionary
        let isSuppressed = autoCorrectState.isSuppressed(word: word)
        let autoCorrEnabled = autoCorrectionEnabled
        let task = Task(priority: .userInitiated) { [weak self, englishChecker] in
            let result = await englishChecker.predict(for: word)
            guard !Task.isCancelled else { return }
            let effectiveMisspelled = result.isMisspelled && !isSuppressed
            let newChips: [CandidateChip]
            if allowPersonal {
                newChips = store.rankEnglishCandidates(
                    for: word,
                    completions: result.completions,
                    guesses: result.guesses,
                    isMisspelled: effectiveMisspelled,
                    autoCorrectionEnabled: autoCorrEnabled,
                    lexicon: lexicon,
                    maxChips: EnglishWordPredictor.defaultMaxChips
                )
            } else {
                newChips = EnglishWordPredictor.buildChips(
                    for: word,
                    completions: result.completions,
                    guesses: result.guesses,
                    isMisspelled: effectiveMisspelled,
                    autoCorrectionEnabled: autoCorrEnabled,
                    maxChips: EnglishWordPredictor.defaultMaxChips
                )
            }
            guard !Task.isCancelled else { return }
            await MainActor.run {
                guard let self = self,
                      self.controller != nil,
                      self.languageMode == .english,
                      self.ergonomics.fieldProfile.allowsEnglishPredictions,
                      self.englishGeneration == generation,
                      !Task.isCancelled else { return }
                let currentWord = EnglishWordPredictor.activeWord(beforeInput: self.proxySink.documentContextBeforeInput)
                guard currentWord == word else { return }
                self.activeEnglishWord = word
                self.lastEnglishPrediction = (word: word, result: result)
                self.activeEnglishShortcutToken = matchedShortcutExpansion != nil ? word : nil
                self.activeEnglishShortcutExpansion = matchedShortcutExpansion
                let utilities = self.isSecureTextEntry ? [] : self.currentUtilityChips()
                self.chips = UtilityEngine.mergeUtilityChips(base: newChips, utilities: utilities)
            }
        }
        activeTask.replace(with: task)
    }

    private func currentUtilityChips() -> [CandidateChip] {
        guard controller != nil, !isSecureTextEntry else { return [] }
        let devanagariDigits: Bool
        let buffer: String
        let left: String
        switch languageMode {
        case .romanizedNepali:
            devanagariDigits = devanagariNumerals
            if composer.isComposing {
                buffer = composer.romanBuffer
                left = composer.leftContext(from: proxySink)
            } else {
                buffer = ""
                left = proxySink.documentContextBeforeInput ?? ""
            }
        case .english:
            devanagariDigits = false
            buffer = ""
            left = proxySink.documentContextBeforeInput ?? ""
        case .traditionalDevanagari:
            devanagariDigits = devanagariNumerals
            buffer = ""
            left = proxySink.documentContextBeforeInput ?? ""
        }
        return UtilityEngine.match(
            buffer: buffer,
            leftContext: left,
            devanagariDigits: devanagariDigits
        )
    }

    private func scheduleSuggestion() {
        guard controller != nil else { return }
        guard !isSecureTextEntry, isRomanizedNepali else {
            chips = []
            return
        }
        let roman = composer.romanBuffer
        guard !roman.isEmpty else {
            chips = currentUtilityChips()
            return
        }
        let left = composer.leftContext(from: proxySink)
        let tapsSnapshot: [SpatialPoint]? = (romanTapPoints.count == roman.count && !romanTapPoints.isEmpty)
            ? romanTapPoints
            : nil
        let generation = inference.beginKeystrokeGeneration()
        let allowPersonal = allowsPersonalizationAndLexicon
        let lexicon = allowPersonal ? supplementaryLexicon : .empty
        let store = personalDictionary
        let task = Task { [weak self, inference] in
            do {
                let rawSuggestion = try await inference.suggest(
                    left: left,
                    roman: roman,
                    generation: generation,
                    limit: 6,
                    byakaran: true,
                    taps: tapsSnapshot
                )
                let baseKeepsLatin = await inference.keepsLatin(roman)
                let finalSuggestion: TlmSuggestion
                let finalKeepsLatin: Bool
                let finalShortcut: String?
                if allowPersonal {
                    let boosted = store.applyBoosts(
                        to: rawSuggestion ?? TlmSuggestion(words: [], joins: []),
                        forRoman: roman,
                        baseKeepsLatin: baseKeepsLatin,
                        lexicon: lexicon,
                        limit: 6
                    )
                    if rawSuggestion == nil && boosted.shortcutExpansion == nil && boosted.suggestion.words.isEmpty {
                        return
                    }
                    finalSuggestion = boosted.suggestion
                    finalKeepsLatin = boosted.keepsLatin
                    finalShortcut = boosted.shortcutExpansion
                } else {
                    guard let rawSuggestion else { return }
                    finalSuggestion = rawSuggestion
                    finalKeepsLatin = baseKeepsLatin
                    finalShortcut = nil
                }
                guard !Task.isCancelled else { return }
                await MainActor.run {
                    guard let self = self,
                          self.controller != nil,
                          !self.isSecureTextEntry,
                          self.isRomanizedNepali,
                          !Task.isCancelled else { return }
                    self.ignoreNextTextChange = true
                    self.composer.applySuggestion(
                        finalSuggestion,
                        keepsLatin: finalKeepsLatin,
                        shortcutExpansion: finalShortcut,
                        forBuffer: roman,
                        in: self.proxySink
                    )
                    self.chips = UtilityEngine.mergeUtilityChips(
                        base: self.composer.chips,
                        utilities: self.currentUtilityChips()
                    )
                }
            } catch is TlmStaleError {
                // Superseded by a newer keystroke.
            } catch is CancellationError {
                // Cancelled.
            } catch {
                // Ignore transient errors to keep typing responsive.
            }
        }
        activeTask.replace(with: task)
    }

    // MARK: - Phase 4: Next-Word Predictions, Retrospective Disambiguation & Glide Typing

    private func scheduleNextWordPredictions() {
        guard controller != nil,
              !isSecureTextEntry,
              isRomanizedNepali,
              !composer.isComposing,
              engineState == .ready else {
            return
        }
        let before = proxySink.documentContextBeforeInput ?? ""
        guard before.hasSuffix(" ") else { return }
        let leftWords = ContextualReranker.extractLeftWords(before, maxWords: 4)
        guard !leftWords.isEmpty else { return }

        let task = Task(priority: .userInitiated) { [weak self, inference] in
            let predicted = await inference.predictNext(leftWords: leftWords, limit: 3)
            guard !Task.isCancelled, !predicted.isEmpty else { return }
            await MainActor.run {
                guard let self = self,
                      self.controller != nil,
                      !self.isSecureTextEntry,
                      self.isRomanizedNepali,
                      !self.composer.isComposing,
                      !Task.isCancelled else { return }
                let predChips = predicted.map { word in
                    CandidateChip(
                        text: word,
                        isLiteral: false,
                        isPrimaryPick: false,
                        joinPrev: false,
                        isPrediction: true
                    )
                }
                self.chips = UtilityEngine.mergeUtilityChips(
                    base: predChips,
                    utilities: self.currentUtilityChips()
                )
            }
        }
        nextWordTask.replace(with: task)
    }

    private func scheduleRetrospectiveRerank(
        prev: AutoCommitRecord,
        nextWord: String,
        trailingAfterNext: String
    ) {
        guard !prev.explicitUserPick,
              !prev.word.isEmpty,
              !prev.roman.isEmpty,
              !nextWord.isEmpty,
              !isSecureTextEntry,
              isRomanizedNepali else {
            return
        }
        let task = Task(priority: .userInitiated) { [weak self, inference] in
            guard let replacement = try? await inference.rerankPreviousWord(
                prevCommitted: prev.word,
                prevRoman: prev.roman,
                prevLeftWords: prev.leftWords,
                nextWord: nextWord
            ),
            replacement != prev.word,
            !Task.isCancelled else { return }
            await MainActor.run {
                guard let self = self,
                      self.controller != nil,
                      !self.isSecureTextEntry,
                      self.isRomanizedNepali,
                      !self.composer.isComposing,
                      !Task.isCancelled else { return }
                let candidates = [
                    " " + nextWord + trailingAfterNext + " ",
                    " " + nextWord + trailingAfterNext,
                    " " + nextWord + " ",
                    " " + nextWord,
                ]
                for tail in candidates {
                    if self.composer.replacePreviousWord(
                        oldWord: prev.word,
                        newWord: replacement,
                        trailingText: tail,
                        in: self.proxySink
                    ) {
                        self.ignoreNextTextChange = true
                        break
                    }
                }
            }
        }
        retroTask.replace(with: task)
    }

    func handleGlidePath(_ normalizedPoints: [SpatialPoint]) {
        guard controller != nil,
              isRomanizedNepali,
              !isSecureTextEntry,
              page == .qwerty,
              normalizedPoints.count >= 2 else {
            return
        }
        activeTask.cancel()
        nextWordTask.cancel()
        textReplacementUndo.clear()
        clearUndo()
        romanTapPoints.removeAll()
        if composer.isComposing {
            commitCurrent(trailing: " ")
        }
        let before = proxySink.documentContextBeforeInput ?? ""
        let leftWords = ContextualReranker.extractLeftWords(before, maxWords: 4)
        let prevRecord = lastAutoCommit
        let task = Task(priority: .userInitiated) { [weak self, inference] in
            let candidates = await inference.glideSuggest(
                path: normalizedPoints,
                leftWords: leftWords,
                limit: 6,
                normalized: true
            )
            guard !Task.isCancelled, let top = candidates.first, !top.isEmpty else { return }
            await MainActor.run {
                guard let self = self,
                      self.controller != nil,
                      !self.isSecureTextEntry,
                      self.isRomanizedNepali,
                      !self.composer.isComposing,
                      !Task.isCancelled else { return }
                self.haptics.keyPressed()
                self.ignoreNextTextChange = true
                self.composer.commitGlideWord(
                    top,
                    alternatives: candidates,
                    appendSpace: true,
                    in: self.proxySink
                )
                self.lastAutoCommit = AutoCommitRecord(
                    word: top,
                    roman: "",
                    leftWords: leftWords,
                    explicitUserPick: false
                )
                if let prev = prevRecord, !prev.explicitUserPick, !prev.word.isEmpty, !prev.roman.isEmpty {
                    self.scheduleRetrospectiveRerank(prev: prev, nextWord: top, trailingAfterNext: " ")
                }
                if self.shift == .shifted { self.shift = .lower }
                self.scheduleNextWordPredictions()
            }
        }
        glideTask.replace(with: task)
    }
}

public final class KeyboardViewController: UIInputViewController {
    private var viewModel: KeyboardExtensionViewModel!
    private var hostingController: UIHostingController<KeyboardRootView>?
    private let activeTaskBox = TaskBox()
    private let loadTaskBox = TaskBox()

    deinit {
        activeTaskBox.cancel()
        loadTaskBox.cancel()
    }

    public override func viewDidLoad() {
        super.viewDidLoad()
        viewModel = KeyboardExtensionViewModel(controller: self, activeTask: activeTaskBox, loadTask: loadTaskBox)
        viewModel.updateShowGlobeKey(needsInputModeSwitchKey)
        viewModel.updateHasFullAccess(hasFullAccess)
        viewModel.refreshPendingDictation()
        viewModel.refreshSelectionState()
        viewModel.refreshClipboardState()
        refreshSupplementaryLexicon()

        let rootView = KeyboardRootView(viewModel: viewModel)
        let host = UIHostingController(rootView: rootView)
        host.view.translatesAutoresizingMaskIntoConstraints = false
        host.view.backgroundColor = .clear

        addChild(host)
        view.addSubview(host.view)
        NSLayoutConstraint.activate([
            host.view.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            host.view.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            host.view.topAnchor.constraint(equalTo: view.topAnchor),
            host.view.bottomAnchor.constraint(equalTo: view.bottomAnchor),
        ])
        host.didMove(toParent: self)
        hostingController = host
    }

    public override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        viewModel?.handleViewWillAppear(
            showGlobeKey: needsInputModeSwitchKey,
            hasFullAccess: hasFullAccess,
            profile: InputFieldProfile(traits: textDocumentProxy)
        )
        viewModel?.prepareHaptics()
        refreshSupplementaryLexicon()
    }

    private func refreshSupplementaryLexicon() {
        // Offline UILexicon lookup works without Full Access and includes iOS Text Replacement
        // shortcuts plus Contact names. Indexing runs off the main thread.
        requestSupplementaryLexicon { [weak self] lexicon in
            let entries = lexicon.entries.map {
                SupplementaryLexiconEntry(userInput: $0.userInput, documentText: $0.documentText)
            }
            Task { @MainActor [weak self] in
                self?.viewModel?.indexSupplementaryLexicon(entries: entries)
            }
        }
    }

    public override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        viewModel?.cancelTransientInteractions()
    }

    public override func textDidChange(_ textInput: UITextInput?) {
        super.textDidChange(textInput)
        viewModel?.handleExternalTextChange(
            showGlobeKey: needsInputModeSwitchKey,
            hasFullAccess: hasFullAccess,
            profile: InputFieldProfile(traits: textDocumentProxy)
        )
    }

    func openHostApp(url: URL, completion: @escaping @MainActor (Bool) -> Void) {
        var responder: UIResponder? = self
        while let current = responder {
            if let application = current as? UIApplication {
                application.open(url, options: [:]) { success in
                    Task { @MainActor in
                        completion(success)
                    }
                }
                return
            }
            responder = current.next
        }
        if let context = extensionContext {
            context.open(url) { success in
                Task { @MainActor in
                    completion(success)
                }
            }
            return
        }
        completion(false)
    }

    func attachGlobeTarget(to button: UIButton) {
        button.removeTarget(self, action: #selector(handleGlobeKeyTouch(_:forEvent:)), for: .allTouchEvents)
        button.addTarget(self, action: #selector(handleGlobeKeyTouch(_:forEvent:)), for: .allTouchEvents)
    }

    @objc private func handleGlobeKeyTouch(_ sender: UIView, forEvent event: UIEvent) {
        if let touch = event.allTouches?.first, touch.phase == .began {
            viewModel?.commitCompositionIfNeeded()
        }
        handleInputModeList(from: sender, with: event)
    }
}
