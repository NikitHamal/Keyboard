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

@MainActor
final class KeyboardExtensionViewModel: ObservableObject {
    @Published var page: KeyboardPage = .qwerty
    @Published var shift: ShiftState = .lower
    @Published var isRomanizedNepali: Bool = true
    @Published var chips: [CandidateChip] = []
    @Published var engineReady: Bool = false
    @Published var showGlobeKey: Bool = true
    @Published var returnKeyType: KeyboardReturnKeyType = .default
    @Published var theme: KeyboardTheme = .system
    @Published var joinPadayog: Bool = true
    @Published var isSettingsOpen: Bool = false

    private let composer = RomanComposer()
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

    func syncInputTraits() {
        guard let controller else { return }
        let needsGlobe = controller.needsInputModeSwitchKey
        if showGlobeKey != needsGlobe {
            showGlobeKey = needsGlobe
        }
        let uiReturnKeyType = controller.textDocumentProxy.returnKeyType ?? .default
        let mappedReturnKey = KeyboardReturnKeyType(uiReturnKeyType: uiReturnKeyType)
        if returnKeyType != mappedReturnKey {
            returnKeyType = mappedReturnKey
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

    func handleExternalTextChange() {
        if ignoreNextTextChange {
            ignoreNextTextChange = false
            return
        }
        guard let proxy = controller?.textDocumentProxy else { return }
        if composer.isComposing {
            let before = proxy.documentContextBeforeInput ?? ""
            if !before.hasSuffix(composer.displayedText) {
                cancelAndResetComposition()
            }
        }
    }

    func handleKey(_ action: KeyAction) {
        guard controller != nil else { return }
        switch action {
        case .character(let ch):
            handleCharacter(ch)
        case .shift:
            switch shift {
            case .lower: shift = .shifted
            case .shifted: shift = .capsLock
            case .capsLock: shift = .lower
            }
        case .backspace:
            handleBackspace()
        case .switchPage(let target):
            if composer.isComposing {
                commitCurrent(trailing: "")
            }
            page = target
        case .toggleLanguage:
            if composer.isComposing {
                commitCurrent(trailing: "")
            }
            isRomanizedNepali.toggle()
            composer.isRomanizedNepali = isRomanizedNepali
            page = .qwerty
        case .nextKeyboard:
            commitCompositionIfNeeded()
            controller?.advanceToNextInputMode()
        case .space:
            commitCurrent(trailing: " ")
        case .returnKey:
            commitCurrent(trailing: "\n")
        }
    }

    func selectChip(_ chip: CandidateChip) {
        activeTask?.cancel()
        ignoreNextTextChange = true
        composer.commitChip(chip, appendSpace: true, in: proxySink)
        chips = []
        if shift == .shifted { shift = .lower }
    }

    private func handleCharacter(_ ch: String) {
        let isAsciiLetter = ch.unicodeScalars.count == 1 && {
            let v = ch.unicodeScalars.first!.value
            return (v >= 0x41 && v <= 0x5A) || (v >= 0x61 && v <= 0x7A)
        }()

        if isRomanizedNepali && page == .qwerty && isAsciiLetter {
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
            if shift == .shifted { shift = .lower }
        }
    }

    private func handleBackspace() {
        ignoreNextTextChange = true
        let needsRefresh = composer.handleBackspace(in: proxySink)
        chips = composer.chips
        if needsRefresh {
            scheduleSuggestion()
        } else {
            activeTask?.cancel()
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

    private func scheduleSuggestion() {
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
                    guard let self = self else { return }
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
        viewModel.syncInputTraits()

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
        viewModel?.syncInputTraits()
        viewModel?.reloadPreferences()
    }

    public override func textDidChange(_ textInput: UITextInput?) {
        super.textDidChange(textInput)
        viewModel?.syncInputTraits()
        viewModel?.reloadPreferences()
        viewModel?.handleExternalTextChange()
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

private extension KeyboardReturnKeyType {
    init(uiReturnKeyType: UIReturnKeyType) {
        switch uiReturnKeyType {
        case .go, .route:
            self = .go
        case .join:
            self = .join
        case .next:
            self = .next
        case .search, .google, .yahoo:
            self = .search
        case .send:
            self = .send
        case .done:
            self = .done
        case .continue:
            self = .continue
        case .default, .emergencyCall:
            self = .default
        @unknown default:
            self = .default
        }
    }
}
