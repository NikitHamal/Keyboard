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

    func insertText(_ text: String) {
        provider()?.insertText(text)
    }

    func deleteBackward() {
        provider()?.deleteBackward()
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

@MainActor
final class KeyboardExtensionViewModel: ObservableObject {
    @Published var page: KeyboardPage = .qwerty
    @Published var shift: ShiftState = .lower
    @Published var isRomanizedNepali: Bool = true
    @Published var chips: [CandidateChip] = []
    @Published var engineState: EngineLoadState = .loading
    @Published var showGlobeKey: Bool = true
    @Published var theme: KeyboardTheme = .system

    private let composer = RomanComposer()
    private let inference = TlmInferenceActor()
    private let preferences = KeyboardPreferences()
    private let activeTask: TaskBox
    private let loadTask: TaskBox
    private var loadGeneration: UInt64 = 0
    private var ignoreNextTextChange = false

    private weak var controller: KeyboardViewController?
    private lazy var proxySink = ProxyDocumentSink { [weak self] in
        self?.controller?.textDocumentProxy
    }

    fileprivate init(controller: KeyboardViewController, activeTask: TaskBox = TaskBox(), loadTask: TaskBox = TaskBox()) {
        self.controller = controller
        self.activeTask = activeTask
        self.loadTask = loadTask
        self.theme = preferences.theme
        self.composer.joinPadayog = preferences.joinPadayog
        self.composer.isRomanizedNepali = true
        loadEngineInBackground()
    }

    deinit {
        activeTask.cancel()
        loadTask.cancel()
    }

    func retryLoadEngine() {
        loadTask.cancel()
        loadEngineInBackground()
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

        let task = Task.detached(priority: .userInitiated) { [weak self, inference] in
            do {
                _ = try await inference.load(from: url, usePrefixes: true)
                guard !Task.isCancelled else { return }
                await MainActor.run {
                    guard let self = self, self.loadGeneration == generation, !Task.isCancelled else { return }
                    self.engineState = .ready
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

    private nonisolated static func conciseErrorMessage(_ error: Error) -> String {
        if let loaderError = error as? TlmLoaderError {
            return loaderError.description
        }
        let desc = error.localizedDescription.trimmingCharacters(in: .whitespacesAndNewlines)
        return desc.isEmpty ? "Nepali engine failed to load" : desc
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
        activeTask.cancel()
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
            activeTask.cancel()
        }
    }

    private func commitCurrent(trailing: String) {
        activeTask.cancel()
        ignoreNextTextChange = true
        composer.commitPrimary(trailing: trailing, in: proxySink)
        chips = []
    }

    private func cancelAndResetComposition() {
        activeTask.cancel()
        composer.resetState()
        chips = []
    }

    private func scheduleSuggestion() {
        guard controller != nil else { return }
        let roman = composer.romanBuffer
        guard !roman.isEmpty else {
            chips = []
            return
        }
        let left = composer.leftContext(from: proxySink)
        let generation = inference.beginKeystrokeGeneration()
        let task = Task { [weak self, inference] in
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
                    guard let self = self, self.controller != nil, !Task.isCancelled else { return }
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
        activeTask.replace(with: task)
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

    public override func textDidChange(_ textInput: UITextInput?) {
        super.textDidChange(textInput)
        viewModel?.showGlobeKey = needsInputModeSwitchKey
        viewModel?.handleExternalTextChange()
    }
}
