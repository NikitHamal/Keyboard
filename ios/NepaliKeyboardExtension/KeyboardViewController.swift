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

    func adjustTextPosition(byCharacterOffset offset: Int) {
        provider().adjustTextPosition(byCharacterOffset: offset)
    }
}

@MainActor
private final class KeyboardHaptics {
    private let impactGenerator: UIImpactFeedbackGenerator

    init() {
        self.impactGenerator = UIImpactFeedbackGenerator(style: .light)
        self.impactGenerator.prepare()
    }

    func prepare() {
        impactGenerator.prepare()
    }

    func keyPressed() {
        impactGenerator.impactOccurred()
        impactGenerator.prepare()
    }

    func trackpadActivated() {
        impactGenerator.impactOccurred(intensity: 1.0)
        impactGenerator.prepare()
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
    @Published var theme: KeyboardTheme = .system
    @Published var isTrackpadMode: Bool = false

    private let composer = RomanComposer()
    private let inference = TlmInferenceActor()
    private let preferences = KeyboardPreferences()
    private let haptics = KeyboardHaptics()
    private var trackpadStepper = TrackpadCursorStepper(pointsPerCharacter: 10.0)
    private var activeTask: Task<Void, Never>?
    private var backspaceRepeatTask: Task<Void, Never>?
    private var didBackspaceRepeat = false
    private var ignoreNextTextChange = false

    private weak var controller: KeyboardViewController?
    private lazy var proxySink = ProxyDocumentSink { [weak self] in
        guard let ctrl = self?.controller else {
            fatalError("KeyboardViewController deallocated")
        }
        return ctrl.textDocumentProxy
    }

    init(controller: KeyboardViewController) {
        self.controller = controller
        self.theme = preferences.theme
        self.composer.joinPadayog = preferences.joinPadayog
        self.composer.isRomanizedNepali = true
        loadEngineInBackground()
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

    func prepareHaptics() {
        haptics.prepare()
    }

    func triggerKeyPressHaptic() {
        haptics.keyPressed()
    }

    func handleInputModeList(from view: UIView, with event: UIEvent) {
        guard let controller = controller else { return }
        if composer.isComposing {
            commitCurrent(trailing: "")
        }
        controller.handleInputModeList(from: view, with: event)
    }

    func beginBackspacePress() {
        guard controller != nil else { return }
        stopBackspaceRepeat(refreshSuggestion: false)
        didBackspaceRepeat = false
        haptics.keyPressed()
        handleBackspace()

        backspaceRepeatTask = Task { [weak self] in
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
    }

    func endBackspacePress() {
        stopBackspaceRepeat(refreshSuggestion: didBackspaceRepeat)
        didBackspaceRepeat = false
    }

    func beginTrackpadMode() {
        guard controller != nil else { return }
        if composer.isComposing {
            commitCurrent(trailing: "")
        } else {
            activeTask?.cancel()
            _ = inference.beginKeystrokeGeneration()
        }
        trackpadStepper.reset()
        isTrackpadMode = true
        haptics.trackpadActivated()
    }

    func updateTrackpadDrag(deltaX: CGFloat) {
        guard controller != nil, isTrackpadMode else { return }
        let offset = trackpadStepper.consume(deltaX: Double(deltaX))
        guard offset != 0 else { return }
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
        didBackspaceRepeat = false
        endTrackpadMode()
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
            if composer.isComposing {
                commitCurrent(trailing: "")
            }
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
            _ = inference.beginKeystrokeGeneration()
        }
    }

    private func performBackspaceRepeatTick() {
        activeTask?.cancel()
        _ = inference.beginKeystrokeGeneration()
        ignoreNextTextChange = true
        _ = composer.handleBackspace(in: proxySink)
        chips = composer.chips
    }

    private func stopBackspaceRepeat(refreshSuggestion: Bool) {
        backspaceRepeatTask?.cancel()
        backspaceRepeatTask = nil
        if refreshSuggestion && composer.isComposing {
            scheduleSuggestion()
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
        viewModel?.prepareHaptics()
    }

    public override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        viewModel?.cancelTransientInteractions()
    }

    public override func textDidChange(_ textInput: UITextInput?) {
        super.textDidChange(textInput)
        viewModel?.showGlobeKey = needsInputModeSwitchKey
        viewModel?.handleExternalTextChange()
    }
}
