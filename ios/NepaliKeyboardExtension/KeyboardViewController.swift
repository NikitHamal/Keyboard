import SwiftUI
import UIKit
import NepaliKeyboardTLM

private final class ProxyDocumentSink: TextDocumentSink {
    private let provider: () -> UITextDocumentProxy

    init(_ provider: @escaping () -> UITextDocumentProxy) {
        self.provider = provider
    }

    var documentContextBeforeInput: String? {
        provider().documentContextBeforeInput
    }

    func insertText(_ text: String) {
        provider().insertText(text)
    }

    func deleteBackward() {
        provider().deleteBackward()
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

        self.init(
            keyboardType: kbType,
            returnKeyType: retType,
            autocapitalizationType: autoCap,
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
    @Published var isRomanizedNepali: Bool = true
    @Published var isTemporaryEnglish: Bool = false
    @Published var isSecureTextEntry: Bool = false
    @Published var returnKeyDescriptor: ReturnKeyDescriptor = .default
    @Published var chips: [CandidateChip] = []
    @Published var engineReady: Bool = false
    @Published var showGlobeKey: Bool = true
    @Published var theme: KeyboardTheme = .system
    @Published var joinPadayog: Bool = true
    @Published var isSettingsOpen: Bool = false

    private let composer = RomanComposer()
    private let ergonomics = InputErgonomicsController()
    private let inference = TlmInferenceActor()
    private let preferences: KeyboardPreferences
    private var activeTask: Task<Void, Never>?
    private var ignoreNextTextChange = false

    private weak var controller: KeyboardViewController?
    private lazy var proxySink = ProxyDocumentSink { [weak self] in
        guard let ctrl = self?.controller else {
            fatalError("KeyboardViewController deallocated")
        }
        return ctrl.textDocumentProxy
    }

    init(controller: KeyboardViewController, preferences: KeyboardPreferences = KeyboardPreferences()) {
        self.controller = controller
        self.preferences = preferences
        self.theme = preferences.theme
        self.joinPadayog = preferences.joinPadayog
        self.composer.joinPadayog = preferences.joinPadayog
        self.composer.isRomanizedNepali = true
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

    func toggleSettings() {
        if !isSettingsOpen && composer.isComposing && controller != nil {
            commitCurrent(trailing: "")
        }
        isSettingsOpen.toggle()
    }

    func closeSettings() {
        isSettingsOpen = false
    }

    func reloadPreferences() {
        preferences.reload()
        if theme != preferences.theme {
            theme = preferences.theme
        }
        if joinPadayog != preferences.joinPadayog {
            joinPadayog = preferences.joinPadayog
            composer.joinPadayog = preferences.joinPadayog
        }
    }

    private func loadEngineInBackground() {
        let bundle = Bundle(for: KeyboardViewController.self)
        let dirURL: URL? = {
            if let tlmDir = bundle.url(forResource: "tlm", withExtension: nil) {
                return tlmDir
            }
            return bundle.resourceURL
        }()
        guard let url = dirURL else { return }

        Task.detached(priority: .userInitiated) { [inference] in
            do {
                _ = try await inference.load(from: url, usePrefixes: true)
                await MainActor.run { [weak self] in
                    self?.engineReady = true
                }
            } catch {
                // Keep keyboard responsive even if model assets fail to load.
            }
        }
    }

    func commitCompositionIfNeeded() {
        if composer.isComposing {
            commitCurrent(trailing: "")
        }
    }

    func attachGlobeKeyTarget(to button: UIButton) {
        controller?.attachGlobeTarget(to: button)
    }

    func handleViewWillAppear(profile: InputFieldProfile) {
        cancelAndResetComposition()
        ergonomics.applyProfile(profile, isFocusTransition: true)
        syncFromErgonomics(preserveCapsLock: false)
    }

    func handleExternalTextChange(profile: InputFieldProfile) {
        let profileChanged = ergonomics.applyProfile(profile, isFocusTransition: false)
        if profileChanged {
            ignoreNextTextChange = false
            cancelAndResetComposition()
            syncFromErgonomics(preserveCapsLock: false)
            return
        }

        if ignoreNextTextChange {
            ignoreNextTextChange = false
            return
        }

        guard let proxy = controller?.textDocumentProxy else { return }
        ergonomics.resetSpaceTracking()
        if composer.isComposing {
            let before = proxy.documentContextBeforeInput ?? ""
            if !before.hasSuffix(composer.displayedText) {
                cancelAndResetComposition()
            }
        }
        if !isRomanizedNepali {
            refreshEnglishAutoCapShift(preserveCapsLock: true)
        }
    }

    func handleKey(_ action: KeyAction) {
        guard controller != nil else { return }
        switch action {
        case .character(let ch):
            ergonomics.resetSpaceTracking()
            handleCharacter(ch)
        case .shift:
            ergonomics.resetSpaceTracking()
            switch shift {
            case .lower: shift = .shifted
            case .shifted: shift = .capsLock
            case .capsLock: shift = .lower
            }
        case .backspace:
            ergonomics.resetSpaceTracking()
            handleBackspace()
        case .switchPage(let target):
            ergonomics.resetSpaceTracking()
            if composer.isComposing {
                commitCurrent(trailing: "")
            }
            page = target
        case .toggleLanguage:
            ergonomics.resetSpaceTracking()
            if composer.isComposing {
                commitCurrent(trailing: "")
            }
            ergonomics.toggleLanguage()
            syncFromErgonomics(preserveCapsLock: false)
            page = .qwerty
        case .nextKeyboard:
            ergonomics.resetSpaceTracking()
            commitCompositionIfNeeded()
            controller?.advanceToNextInputMode()
        case .space:
            handleSpace()
        case .returnKey:
            ergonomics.resetSpaceTracking()
            commitCurrent(trailing: "\n")
            if !isRomanizedNepali {
                refreshEnglishAutoCapShift(preserveCapsLock: true)
            }
        }
    }

    func selectChip(_ chip: CandidateChip) {
        guard !isSecureTextEntry else { return }
        ergonomics.resetSpaceTracking()
        activeTask?.cancel()
        ignoreNextTextChange = true
        composer.commitChip(chip, appendSpace: true, in: proxySink)
        chips = []
        if shift == .shifted { shift = .lower }
    }

    private func handleSpace() {
        if isRomanizedNepali {
            ergonomics.resetSpaceTracking()
            commitCurrent(trailing: " ")
            return
        }
        if composer.isComposing {
            commitCurrent(trailing: "")
        }
        ignoreNextTextChange = true
        _ = ergonomics.handleEnglishSpace(in: proxySink)
        refreshEnglishAutoCapShift(preserveCapsLock: true)
    }

    private func handleCharacter(_ ch: String) {
        let isAsciiLetter = ch.unicodeScalars.count == 1 && {
            let v = ch.unicodeScalars.first!.value
            return (v >= 0x41 && v <= 0x5A) || (v >= 0x61 && v <= 0x7A)
        }()

        if isRomanizedNepali && !isSecureTextEntry && page == .qwerty && isAsciiLetter {
            ignoreNextTextChange = true
            composer.typeRomanLetter(ch, into: proxySink)
            chips = composer.chips
            if shift == .shifted { shift = .lower }
            scheduleSuggestion()
        } else {
            if composer.isComposing {
                commitCurrent(trailing: ch)
            } else {
                ignoreNextTextChange = true
                proxySink.insertText(ch)
            }
            if isRomanizedNepali {
                if shift == .shifted { shift = .lower }
            } else {
                refreshEnglishAutoCapShift(preserveCapsLock: true)
            }
        }
    }

    private func handleBackspace() {
        ignoreNextTextChange = true
        let needsRefresh = composer.handleBackspace(in: proxySink)
        chips = isSecureTextEntry ? [] : composer.chips
        if needsRefresh && !isSecureTextEntry {
            scheduleSuggestion()
        } else {
            activeTask?.cancel()
        }
        if !isRomanizedNepali {
            refreshEnglishAutoCapShift(preserveCapsLock: true)
        }
    }

    private func commitCurrent(trailing: String) {
        activeTask?.cancel()
        ignoreNextTextChange = true
        composer.commitPrimary(trailing: trailing, in: proxySink)
        chips = []
    }

    private func cancelAndResetComposition() {
        activeTask?.cancel()
        composer.resetState()
        chips = []
    }

    private func syncFromErgonomics(preserveCapsLock: Bool) {
        isRomanizedNepali = ergonomics.isRomanizedNepali
        isTemporaryEnglish = ergonomics.isTemporaryEnglish
        isSecureTextEntry = ergonomics.fieldProfile.isSecureTextEntry
        returnKeyDescriptor = ergonomics.returnKeyDescriptor
        composer.isRomanizedNepali = isRomanizedNepali
        if isSecureTextEntry {
            cancelAndResetComposition()
        }
        if isRomanizedNepali {
            if !preserveCapsLock || shift == .shifted {
                shift = .lower
            }
        } else {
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

    private func scheduleSuggestion() {
        guard !isSecureTextEntry, isRomanizedNepali else {
            chips = []
            return
        }
        let roman = composer.romanBuffer
        guard !roman.isEmpty else {
            chips = []
            return
        }
        let left = composer.leftContext(from: proxySink)
        let generation = inference.beginKeystrokeGeneration()
        activeTask?.cancel()
        activeTask = Task { [weak self, inference] in
            do {
                guard let suggestion = try await inference.suggest(
                    left: left,
                    roman: roman,
                    generation: generation,
                    limit: 6,
                    byakaran: true
                ) else { return }
                let keepsLatin = await inference.keepsLatin(roman)
                guard !Task.isCancelled else { return }
                await MainActor.run {
                    guard let self = self, !self.isSecureTextEntry, self.isRomanizedNepali else { return }
                    self.ignoreNextTextChange = true
                    self.composer.applySuggestion(suggestion, keepsLatin: keepsLatin, forBuffer: roman, in: self.proxySink)
                    self.chips = self.composer.chips
                }
            } catch is TlmStaleError {
                // Superseded by a newer keystroke.
            } catch is CancellationError {
                // Cancelled.
            } catch {
                // Ignore transient errors to keep typing responsive.
            }
        }
    }
}

public final class KeyboardViewController: UIInputViewController {
    private var viewModel: KeyboardExtensionViewModel!
    private var hostingController: UIHostingController<KeyboardRootView>?

    public override func viewDidLoad() {
        super.viewDidLoad()
        viewModel = KeyboardExtensionViewModel(controller: self)
        viewModel.showGlobeKey = needsInputModeSwitchKey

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
        viewModel?.showGlobeKey = needsInputModeSwitchKey
        viewModel?.reloadPreferences()
        viewModel?.handleViewWillAppear(profile: InputFieldProfile(traits: textDocumentProxy))
    }

    public override func textDidChange(_ textInput: UITextInput?) {
        super.textDidChange(textInput)
        viewModel?.showGlobeKey = needsInputModeSwitchKey
        viewModel?.reloadPreferences()
        viewModel?.handleExternalTextChange(profile: InputFieldProfile(traits: textDocumentProxy))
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
