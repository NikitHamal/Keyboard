import AVFoundation
import NepaliKeyboardTLM
import Speech
import SwiftUI
import UIKit

@MainActor
final class DictationAudioMeterState: ObservableObject {
    @Published var audioLevel: Float = 0

    func reset() {
        if audioLevel != 0 {
            audioLevel = 0
        }
    }
}

@MainActor
final class DictationSessionController: ObservableObject {
    enum Phase: Equatable {
        case idle
        case requestingPermission
        case listening
        case saved
        case permissionDenied(String)
        case error(String)
    }

    @Published var phase: Phase = .idle
    @Published var rawTranscript: String = ""
    @Published var displayTranscript: String = ""
    @Published var englishKeepCount: Int = 0
    @Published var keepEnglishEnabled: Bool = true {
        didSet { reapplyPostprocessor() }
    }
    @Published var isOnDeviceRecognition: Bool = false
    let audioMeter = DictationAudioMeterState()
    @Published var activeRecognizerLocaleIdentifier: String? = nil
    @Published var isUsingFallbackLocale: Bool = false
    @Published var didCopyTranscript: Bool = false
    @Published var isFullAccessVerified: Bool = false

    private let handoffStore: DictationHandoffStore
    private let preferences: KeyboardPreferences
    private var postprocessor: DictationEnglishKeepPostprocessor
    private var loadedChatKeepEnabled: Bool
    private let audioEngine = AVAudioEngine()
    private var recognitionRequest: SFSpeechAudioBufferRecognitionRequest?
    private var recognitionTask: SFSpeechRecognitionTask?
    private var speechRecognizer: SFSpeechRecognizer?
    private var startTask: Task<Void, Never>?
    private var copyResetTask: Task<Void, Never>?

    var activeLocaleDisplayName: String {
        guard let identifier = activeRecognizerLocaleIdentifier else {
            return "device language"
        }
        return Locale.current.localizedString(forIdentifier: identifier) ?? identifier
    }

    init(
        handoffStore: DictationHandoffStore = DictationHandoffStore(),
        preferences: KeyboardPreferences = KeyboardPreferences(hasFullAccess: true)
    ) {
        self.handoffStore = handoffStore
        self.preferences = preferences
        self.isFullAccessVerified = handoffStore.isFullAccessVerified
        self.loadedChatKeepEnabled = preferences.chatKeepEnabled
        self.postprocessor = DictationEnglishKeepPostprocessor.loadFromBundle(
            bundle: .main,
            includeChatKeep: preferences.chatKeepEnabled
        )
    }

    func refreshFullAccessStatus() {
        let verified = handoffStore.isFullAccessVerified
        if isFullAccessVerified != verified {
            isFullAccessVerified = verified
        }
    }

    func startDictation() {
        startTask?.cancel()
        startTask = nil
        stopAudioAndRecognition()
        refreshFullAccessStatus()
        refreshChatKeepPreferenceIfNeeded()
        resetCopyFeedback()
        rawTranscript = ""
        displayTranscript = ""
        englishKeepCount = 0
        audioMeter.reset()
        activeRecognizerLocaleIdentifier = nil
        isUsingFallbackLocale = false
        phase = .requestingPermission

        startTask = Task { [weak self] in
            guard let self else { return }
            let speechGranted = await self.requestSpeechAuthorization()
            guard !Task.isCancelled else { return }
            guard speechGranted else {
                self.handoffStore.updateSessionState(.error)
                self.phase = .permissionDenied("Allow Speech Recognition in iOS Settings to dictate in Nepali.")
                return
            }

            let micGranted = await self.requestMicrophonePermission()
            guard !Task.isCancelled else { return }
            guard micGranted else {
                self.handoffStore.updateSessionState(.error)
                self.phase = .permissionDenied("Allow Microphone access in iOS Settings to start voice dictation.")
                return
            }

            self.beginRecognitionSession()
        }
    }

    func stopListening() {
        startTask?.cancel()
        startTask = nil
        stopAudioAndRecognition()
        if phase == .listening {
            phase = .idle
        }
    }

    @discardableResult
    func saveForKeyboardInsertion() -> Bool {
        startTask?.cancel()
        startTask = nil
        stopAudioAndRecognition()
        refreshFullAccessStatus()
        guard isFullAccessVerified else {
            handoffStore.clearPendingTranscript()
            phase = .idle
            return false
        }
        let finalText = displayTranscript.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !finalText.isEmpty else {
            handoffStore.clearPendingTranscript()
            phase = .idle
            return false
        }
        let rawText = rawTranscript.trimmingCharacters(in: .whitespacesAndNewlines)
        _ = handoffStore.saveFinalTranscript(
            text: finalText,
            originalDevanagariText: rawText.isEmpty ? finalText : rawText,
            englishKeepCount: englishKeepCount
        )
        phase = .saved
        return true
    }

    @discardableResult
    func copyTranscriptToPasteboard() -> Bool {
        let finalText = displayTranscript.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !finalText.isEmpty else { return false }
        UIPasteboard.general.string = finalText
        didCopyTranscript = true
        copyResetTask?.cancel()
        copyResetTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 1_500_000_000)
            guard !Task.isCancelled else { return }
            self?.didCopyTranscript = false
        }
        return true
    }

    func cancelSession() {
        startTask?.cancel()
        startTask = nil
        stopAudioAndRecognition()
        resetCopyFeedback()
        handoffStore.clearPendingTranscript()
        phase = .idle
    }

    private func beginRecognitionSession() {
        let nepaliRecognizer = SFSpeechRecognizer(locale: Locale(identifier: "ne-NP"))
        let recognizer: SFSpeechRecognizer?
        if let nepaliRecognizer, nepaliRecognizer.isAvailable {
            recognizer = nepaliRecognizer
        } else {
            recognizer = SFSpeechRecognizer()
        }
        guard let recognizer, recognizer.isAvailable else {
            handoffStore.updateSessionState(.error)
            phase = .error("Nepali speech recognition is currently unavailable on this device.")
            return
        }
        self.speechRecognizer = recognizer
        self.activeRecognizerLocaleIdentifier = recognizer.locale.identifier
        self.isUsingFallbackLocale = !Self.isNepaliLocale(recognizer.locale)

        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.record, mode: .measurement, options: .duckOthers)
            try session.setActive(true, options: .notifyOthersOnDeactivation)
        } catch {
            handoffStore.updateSessionState(.error)
            phase = .error("Could not configure audio recording session: \(error.localizedDescription)")
            return
        }

        let request = SFSpeechAudioBufferRecognitionRequest()
        request.shouldReportPartialResults = true
        if recognizer.supportsOnDeviceRecognition {
            request.requiresOnDeviceRecognition = true
            isOnDeviceRecognition = true
        } else {
            isOnDeviceRecognition = false
        }
        self.recognitionRequest = request

        let inputNode = audioEngine.inputNode
        let recordingFormat = inputNode.outputFormat(forBus: 0)
        inputNode.removeTap(onBus: 0)
        var levelGate = DictationAudioLevelGate()
        inputNode.installTap(onBus: 0, bufferSize: 1024, format: recordingFormat) { [weak self, weak request] buffer, _ in
            request?.append(buffer)
            let now = ProcessInfo.processInfo.systemUptime
            guard let level = levelGate.evaluateIfDue(at: now, computeLevel: {
                Self.computeNormalizedLevel(buffer: buffer)
            }) else {
                return
            }
            Task { @MainActor [weak self] in
                guard let self, self.phase == .listening else { return }
                self.audioMeter.audioLevel = level
            }
        }

        audioEngine.prepare()
        do {
            try audioEngine.start()
        } catch {
            stopAudioAndRecognition()
            handoffStore.updateSessionState(.error)
            phase = .error("Could not start microphone capture: \(error.localizedDescription)")
            return
        }

        handoffStore.updateSessionState(.recording)
        phase = .listening

        recognitionTask = recognizer.recognitionTask(with: request) { [weak self] result, error in
            Task { @MainActor [weak self] in
                guard let self else { return }
                if let result {
                    self.rawTranscript = result.bestTranscription.formattedString
                    self.reapplyPostprocessor()
                    if result.isFinal {
                        self.stopAudioAndRecognition()
                        if self.phase == .listening {
                            self.phase = .idle
                        }
                    }
                }
                if let error {
                    if self.phase == .listening {
                        self.stopAudioAndRecognition()
                        if self.displayTranscript.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                            self.handoffStore.updateSessionState(.error)
                            self.phase = .error(error.localizedDescription)
                        } else {
                            self.phase = .idle
                        }
                    }
                }
            }
        }
    }

    private func reapplyPostprocessor() {
        let previousText = displayTranscript
        let trimmed = rawTranscript.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            displayTranscript = ""
            englishKeepCount = 0
            if !previousText.isEmpty {
                resetCopyFeedback()
            }
            return
        }
        if keepEnglishEnabled {
            let result = postprocessor.apply(trimmed)
            displayTranscript = result.text
            englishKeepCount = result.replacementCount
        } else {
            displayTranscript = trimmed
            englishKeepCount = 0
        }
        if displayTranscript != previousText {
            resetCopyFeedback()
        }
    }

    private func refreshChatKeepPreferenceIfNeeded() {
        preferences.reload(hasFullAccess: true)
        if preferences.chatKeepEnabled != loadedChatKeepEnabled {
            loadedChatKeepEnabled = preferences.chatKeepEnabled
            postprocessor = DictationEnglishKeepPostprocessor.loadFromBundle(
                bundle: .main,
                includeChatKeep: preferences.chatKeepEnabled
            )
        }
    }

    private func resetCopyFeedback() {
        copyResetTask?.cancel()
        copyResetTask = nil
        if didCopyTranscript {
            didCopyTranscript = false
        }
    }

    private static func isNepaliLocale(_ locale: Locale) -> Bool {
        let normalized = locale.identifier
            .replacingOccurrences(of: "_", with: "-")
            .lowercased()
        return normalized == "ne" || normalized.hasPrefix("ne-")
    }

    private func stopAudioAndRecognition() {
        if audioEngine.isRunning {
            audioEngine.stop()
        }
        audioEngine.inputNode.removeTap(onBus: 0)
        recognitionRequest?.endAudio()
        recognitionRequest = nil
        recognitionTask?.cancel()
        recognitionTask = nil
        audioMeter.reset()
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }

    private func requestSpeechAuthorization() async -> Bool {
        let current = SFSpeechRecognizer.authorizationStatus()
        if current == .authorized { return true }
        if current == .denied || current == .restricted { return false }
        return await withCheckedContinuation { continuation in
            SFSpeechRecognizer.requestAuthorization { status in
                continuation.resume(returning: status == .authorized)
            }
        }
    }

    private func requestMicrophonePermission() async -> Bool {
        let session = AVAudioSession.sharedInstance()
        switch session.recordPermission {
        case .granted:
            return true
        case .denied:
            return false
        case .undetermined:
            return await withCheckedContinuation { continuation in
                session.requestRecordPermission { granted in
                    continuation.resume(returning: granted)
                }
            }
        @unknown default:
            return false
        }
    }

    private nonisolated static func computeNormalizedLevel(buffer: AVAudioPCMBuffer) -> Float {
        guard let channelData = buffer.floatChannelData?[0] else { return 0 }
        let frameCount = Int(buffer.frameLength)
        guard frameCount > 0 else { return 0 }
        var sumSquares: Float = 0
        for i in 0..<frameCount {
            let sample = channelData[i]
            sumSquares += sample * sample
        }
        let rms = sqrt(sumSquares / Float(frameCount))
        let db = 20 * log10(max(rms, 1e-6))
        return max(0, min(1, (db + 50) / 45))
    }
}

struct DictationView: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase
    @StateObject private var controller = DictationSessionController()
    @State private var handledRequestID: UInt64 = 0
    let autoStart: Bool
    let dictationRequestID: UInt64

    init(autoStart: Bool, dictationRequestID: UInt64 = 0) {
        self.autoStart = autoStart
        self.dictationRequestID = dictationRequestID
    }

    var body: some View {
        NavigationStack {
            VStack(spacing: 18) {
                statusHeader

                transcriptCard

                Toggle(isOn: $controller.keepEnglishEnabled) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("Keep English terms")
                            .font(.subheadline.weight(.medium))
                        Text("Restores WiFi, eSewa, QR, and tech words in Nepali speech.")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
                .tint(.teal)
                .padding(12)
                .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 12))

                Spacer(minLength: 4)

                actionControls
            }
            .padding(16)
            .navigationTitle("Nepali Voice Dictation")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") {
                        controller.cancelSession()
                        dismiss()
                    }
                }
            }
        }
        .onAppear {
            controller.refreshFullAccessStatus()
            if autoStart {
                handledRequestID = dictationRequestID
                controller.startDictation()
            }
        }
        .onChange(of: dictationRequestID) { newRequestID in
            guard newRequestID != 0, newRequestID != handledRequestID else { return }
            handledRequestID = newRequestID
            controller.startDictation()
        }
        .onChange(of: scenePhase) { phase in
            if phase == .active {
                controller.refreshFullAccessStatus()
            }
        }
        .onDisappear {
            controller.stopListening()
        }
    }

    private var statusHeader: some View {
        HStack(spacing: 12) {
            ZStack {
                DictationPulseRingView(
                    audioMeter: controller.audioMeter,
                    isListening: controller.phase == .listening,
                    tint: statusTint
                )
                Image(systemName: statusIcon)
                    .font(.title3.weight(.semibold))
                    .foregroundStyle(statusTint)
            }

            VStack(alignment: .leading, spacing: 3) {
                Text(statusTitle)
                    .font(.headline)
                Text(statusSubtitle)
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            Spacer()
        }
        .padding(12)
        .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 14))
    }

    private var transcriptCard: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text("Transcript")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.secondary)
                Spacer()
                if controller.isOnDeviceRecognition {
                    Label("On-Device", systemImage: "lock.shield")
                        .font(.caption2.weight(.semibold))
                        .foregroundStyle(.teal)
                }
            }

            ScrollView {
                Text(controller.displayTranscript.isEmpty ? "Tap the microphone and speak in Nepali…" : controller.displayTranscript)
                    .font(.body)
                    .foregroundStyle(controller.displayTranscript.isEmpty ? .secondary : .primary)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .textSelection(.enabled)
            }
            .frame(minHeight: 130, maxHeight: 220)
        }
        .padding(14)
        .background(Color(.systemBackground), in: RoundedRectangle(cornerRadius: 14))
        .overlay(
            RoundedRectangle(cornerRadius: 14)
                .stroke(controller.phase == .listening ? Color.teal : Color(.separator), lineWidth: 1)
        )
    }

    private var hasTranscript: Bool {
        !controller.displayTranscript.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    @ViewBuilder
    private func copyTranscriptButton(prominent: Bool = false) -> some View {
        let button = Button {
            _ = controller.copyTranscriptToPasteboard()
        } label: {
            Label(
                controller.didCopyTranscript ? "Copied" : "Copy Transcript",
                systemImage: controller.didCopyTranscript ? "checkmark" : "doc.on.doc"
            )
            .lineLimit(1)
            .minimumScaleFactor(0.85)
            .frame(maxWidth: .infinity)
        }
        .tint(.teal)
        .disabled(!hasTranscript)

        if prominent {
            button.buttonStyle(.borderedProminent)
        } else {
            button.buttonStyle(.bordered)
        }
    }

    private var openSettingsButton: some View {
        Button {
            if let url = URL(string: UIApplication.openSettingsURLString) {
                UIApplication.shared.open(url)
            }
        } label: {
            Label("Open iOS Settings", systemImage: "gear")
                .lineLimit(1)
                .minimumScaleFactor(0.85)
                .frame(maxWidth: .infinity)
        }
        .buttonStyle(.bordered)
        .tint(.teal)
    }

    @ViewBuilder
    private var actionControls: some View {
        switch controller.phase {
        case .permissionDenied(let message):
            VStack(spacing: 10) {
                Text(message)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                Button {
                    if let url = URL(string: UIApplication.openSettingsURLString) {
                        UIApplication.shared.open(url)
                    }
                } label: {
                    Label("Open iOS Settings", systemImage: "gear")
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                .tint(.teal)
            }

        case .saved:
            VStack(spacing: 10) {
                if controller.isFullAccessVerified {
                    Label("Ready to insert! Return to your app and tap Insert on the keyboard banner, or copy below.", systemImage: "checkmark.circle.fill")
                        .font(.footnote.weight(.medium))
                        .foregroundStyle(.teal)
                        .multilineTextAlignment(.center)

                    copyTranscriptButton(prominent: false)
                        .controlSize(.large)
                } else {
                    Text("Allow Full Access in iOS Settings → General → Keyboard → Keyboards → Nepali Keyboard for one-tap keyboard insertion, or copy your transcript below.")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.center)

                    copyTranscriptButton(prominent: true)
                        .controlSize(.large)

                    openSettingsButton
                        .controlSize(.large)
                }

                HStack(spacing: 12) {
                    Button {
                        controller.startDictation()
                    } label: {
                        Label("Dictate Again", systemImage: "mic.fill")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.bordered)
                    .controlSize(.large)

                    Button {
                        dismiss()
                    } label: {
                        Text("Done")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(.teal)
                    .controlSize(.large)
                }
            }

        default:
            VStack(spacing: 10) {
                if case .error(let message) = controller.phase {
                    Text(message)
                        .font(.caption)
                        .foregroundStyle(.red)
                        .multilineTextAlignment(.center)
                }

                if controller.phase == .listening {
                    Button {
                        controller.stopListening()
                    } label: {
                        Label("Stop", systemImage: "stop.fill")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(.red)
                    .controlSize(.large)

                    if controller.isFullAccessVerified {
                        HStack(spacing: 12) {
                            Button {
                                _ = controller.saveForKeyboardInsertion()
                            } label: {
                                Label("Send to Keyboard", systemImage: "arrow.uturn.left.circle.fill")
                                    .lineLimit(1)
                                    .minimumScaleFactor(0.8)
                                    .frame(maxWidth: .infinity)
                            }
                            .buttonStyle(.borderedProminent)
                            .tint(.teal)
                            .controlSize(.large)
                            .disabled(!hasTranscript)

                            copyTranscriptButton(prominent: false)
                                .controlSize(.large)
                        }
                    } else {
                        copyTranscriptButton(prominent: true)
                            .controlSize(.large)
                    }
                } else if hasTranscript {
                    if controller.isFullAccessVerified {
                        Text("Full Access enables one-tap Insert in your keyboard, or copy below anytime.")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .multilineTextAlignment(.center)

                        Button {
                            _ = controller.saveForKeyboardInsertion()
                        } label: {
                            Label("Send to Keyboard", systemImage: "arrow.uturn.left.circle.fill")
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(.teal)
                        .controlSize(.large)

                        HStack(spacing: 12) {
                            copyTranscriptButton(prominent: false)
                                .controlSize(.large)

                            Button {
                                controller.startDictation()
                            } label: {
                                Label("Dictate Again", systemImage: "mic.fill")
                                    .lineLimit(1)
                                    .minimumScaleFactor(0.85)
                                    .frame(maxWidth: .infinity)
                            }
                            .buttonStyle(.bordered)
                            .controlSize(.large)
                        }
                    } else {
                        Text("Allow Full Access in iOS Settings → General → Keyboard → Keyboards → Nepali Keyboard for one-tap keyboard insertion, or copy your transcript below.")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .multilineTextAlignment(.center)

                        copyTranscriptButton(prominent: true)
                            .controlSize(.large)

                        HStack(spacing: 12) {
                            openSettingsButton
                                .controlSize(.large)

                            Button {
                                controller.startDictation()
                            } label: {
                                Label("Dictate Again", systemImage: "mic.fill")
                                    .lineLimit(1)
                                    .minimumScaleFactor(0.85)
                                    .frame(maxWidth: .infinity)
                            }
                            .buttonStyle(.bordered)
                            .controlSize(.large)
                        }
                    }
                } else {
                    Button {
                        controller.startDictation()
                    } label: {
                        Label("Speak", systemImage: "mic.fill")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(.teal)
                    .controlSize(.large)
                    .disabled(controller.phase == .requestingPermission)
                }
            }
        }
    }

    private var statusTint: Color {
        switch controller.phase {
        case .listening:
            return controller.isUsingFallbackLocale ? .orange : .red
        case .saved:
            return .teal
        case .permissionDenied, .error:
            return .orange
        default:
            return (hasTranscript && controller.isUsingFallbackLocale) ? .orange : .teal
        }
    }

    private var statusIcon: String {
        switch controller.phase {
        case .listening:
            return "waveform"
        case .saved:
            return "checkmark.circle.fill"
        case .permissionDenied, .error:
            return "exclamationmark.triangle.fill"
        case .idle where hasTranscript:
            return controller.isUsingFallbackLocale ? "exclamationmark.triangle.fill" : "checkmark"
        default:
            return "mic.fill"
        }
    }

    private var statusTitle: String {
        switch controller.phase {
        case .idle:
            guard hasTranscript else { return "Ready to Dictate" }
            if controller.isUsingFallbackLocale {
                return "Transcript Ready (\(controller.activeLocaleDisplayName))"
            }
            return "Transcript Ready (नेपाली)"
        case .requestingPermission:
            return "Checking Permissions…"
        case .listening:
            if controller.isUsingFallbackLocale {
                return "Listening (\(controller.activeLocaleDisplayName))…"
            }
            return "Listening (नेपाली)…"
        case .saved:
            return controller.isFullAccessVerified
                ? "Transcript Saved for Keyboard"
                : "Full Access Required for Insert"
        case .permissionDenied:
            return "Permission Needed"
        case .error:
            return "Dictation Error"
        }
    }

    private var statusSubtitle: String {
        switch controller.phase {
        case .listening:
            if controller.isUsingFallbackLocale {
                return "Nepali (ne-NP) is unavailable on this device; using \(controller.activeLocaleDisplayName) fallback."
            }
            return controller.isOnDeviceRecognition
                ? "On-device Nepali recognition active."
                : "Speak naturally in Nepali or Nepanglish."
        case .idle where hasTranscript:
            if !controller.isFullAccessVerified {
                if controller.isUsingFallbackLocale {
                    return "Captured with \(controller.activeLocaleDisplayName) fallback (ne-NP unavailable). Copy below, or enable Full Access in Settings for keyboard insert."
                }
                return "Copy your transcript below, or enable Full Access in iOS Settings for one-tap keyboard insertion."
            }
            if controller.isUsingFallbackLocale {
                return "Nepali (ne-NP) was unavailable; captured with \(controller.activeLocaleDisplayName) fallback. Ready to insert or copy."
            }
            return controller.isOnDeviceRecognition
                ? "On-device Nepali recognition complete. Ready for keyboard insert or copy."
                : "Nepali recognition complete. Ready for keyboard insert or copy."
        case .saved:
            if !controller.isFullAccessVerified {
                return "Copy your transcript below, or enable Full Access in iOS Settings for one-tap keyboard insertion."
            }
            if controller.isUsingFallbackLocale {
                return "Captured with \(controller.activeLocaleDisplayName) fallback (ne-NP unavailable). Switch back to insert or copy below."
            }
            return "Switch back to your app to insert. Cleared automatically after use."
        default:
            return "Audio stays private and transcripts expire automatically after insertion."
        }
    }
}

private struct DictationPulseRingView: View {
    @ObservedObject var audioMeter: DictationAudioMeterState
    let isListening: Bool
    let tint: Color

    var body: some View {
        Circle()
            .fill(tint.opacity(0.16))
            .frame(width: 48, height: 48)
            .scaleEffect(isListening ? CGFloat(1.0 + audioMeter.audioLevel * 0.25) : 1.0)
            .animation(.easeOut(duration: 0.12), value: audioMeter.audioLevel)
    }
}
