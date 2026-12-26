import AVFoundation
import NepaliKeyboardTLM
import Speech
import SwiftUI
import UIKit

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
    @Published var audioLevel: Float = 0

    private let handoffStore: DictationHandoffStore
    private let preferences: KeyboardPreferences
    private let postprocessor: DictationEnglishKeepPostprocessor
    private let audioEngine = AVAudioEngine()
    private var recognitionRequest: SFSpeechAudioBufferRecognitionRequest?
    private var recognitionTask: SFSpeechRecognitionTask?
    private var speechRecognizer: SFSpeechRecognizer?

    init(
        handoffStore: DictationHandoffStore = DictationHandoffStore(),
        preferences: KeyboardPreferences = KeyboardPreferences()
    ) {
        self.handoffStore = handoffStore
        self.preferences = preferences
        self.postprocessor = DictationEnglishKeepPostprocessor.loadFromBundle(
            bundle: .main,
            includeChatKeep: preferences.chatKeepEnabled
        )
    }

    func startDictation() {
        stopAudioAndRecognition()
        rawTranscript = ""
        displayTranscript = ""
        englishKeepCount = 0
        audioLevel = 0
        phase = .requestingPermission

        Task {
            let speechGranted = await requestSpeechAuthorization()
            guard speechGranted else {
                handoffStore.updateSessionState(.error)
                phase = .permissionDenied("Allow Speech Recognition in iOS Settings to dictate in Nepali.")
                return
            }

            let micGranted = await requestMicrophonePermission()
            guard micGranted else {
                handoffStore.updateSessionState(.error)
                phase = .permissionDenied("Allow Microphone access in iOS Settings to start voice dictation.")
                return
            }

            beginRecognitionSession()
        }
    }

    func stopListening() {
        stopAudioAndRecognition()
        if phase == .listening {
            phase = .idle
        }
    }

    @discardableResult
    func saveForKeyboardInsertion() -> Bool {
        stopAudioAndRecognition()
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

    func cancelSession() {
        stopAudioAndRecognition()
        handoffStore.clearPendingTranscript()
        phase = .idle
    }

    private func beginRecognitionSession() {
        let nepaliRecognizer = SFSpeechRecognizer(locale: Locale(identifier: "ne-NP"))
        let recognizer = (nepaliRecognizer?.isAvailable == true) ? nepaliRecognizer : SFSpeechRecognizer()
        guard let recognizer, recognizer.isAvailable else {
            handoffStore.updateSessionState(.error)
            phase = .error("Nepali speech recognition is currently unavailable on this device.")
            return
        }
        self.speechRecognizer = recognizer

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
        inputNode.installTap(onBus: 0, bufferSize: 1024, format: recordingFormat) { [weak self, weak request] buffer, _ in
            request?.append(buffer)
            let level = Self.computeNormalizedLevel(buffer: buffer)
            Task { @MainActor [weak self] in
                self?.audioLevel = level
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
        let trimmed = rawTranscript.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            displayTranscript = ""
            englishKeepCount = 0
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
        audioLevel = 0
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
    @StateObject private var controller = DictationSessionController()
    @State private var didCopyTranscript: Bool = false
    let autoStart: Bool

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

                actionControls

                Spacer(minLength: 4)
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
            if autoStart {
                controller.startDictation()
            }
        }
        .onDisappear {
            controller.stopListening()
        }
        .onChange(of: controller.phase) { phase in
            if phase != .saved {
                didCopyTranscript = false
            }
        }
    }

    private var statusHeader: some View {
        HStack(spacing: 12) {
            ZStack {
                Circle()
                    .fill(statusTint.opacity(0.16))
                    .frame(width: 48, height: 48)
                    .scaleEffect(controller.phase == .listening ? CGFloat(1.0 + controller.audioLevel * 0.25) : 1.0)
                    .animation(.easeOut(duration: 0.12), value: controller.audioLevel)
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
                Label("Ready to insert! Return to your app and tap Insert on the keyboard banner, or copy the transcript below.", systemImage: "checkmark.circle.fill")
                    .font(.footnote.weight(.medium))
                    .foregroundStyle(.teal)
                    .multilineTextAlignment(.center)
                Button {
                    let text = controller.displayTranscript.trimmingCharacters(in: .whitespacesAndNewlines)
                    if !text.isEmpty {
                        UIPasteboard.general.string = text
                        didCopyTranscript = true
                    }
                } label: {
                    Label(
                        didCopyTranscript ? "Copied to Clipboard" : "Copy Transcript",
                        systemImage: didCopyTranscript ? "checkmark" : "doc.on.doc"
                    )
                    .frame(maxWidth: .infinity)
                }
                .buttonStyle(.bordered)
                .tint(.teal)
                HStack(spacing: 12) {
                    Button {
                        didCopyTranscript = false
                        controller.startDictation()
                    } label: {
                        Label("Dictate Again", systemImage: "mic.fill")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.bordered)

                    Button("Done") {
                        dismiss()
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(.teal)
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

                HStack(spacing: 12) {
                    Button {
                        if controller.phase == .listening {
                            controller.stopListening()
                        } else {
                            controller.startDictation()
                        }
                    } label: {
                        Label(
                            controller.phase == .listening ? "Stop" : "Speak",
                            systemImage: controller.phase == .listening ? "stop.fill" : "mic.fill"
                        )
                        .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(controller.phase == .listening ? .red : .teal)

                    Button {
                        _ = controller.saveForKeyboardInsertion()
                    } label: {
                        Label("Send to Keyboard", systemImage: "arrow.uturn.left.circle.fill")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(.teal)
                    .disabled(controller.displayTranscript.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
            }
        }
    }

    private var statusTint: Color {
        switch controller.phase {
        case .listening: return .red
        case .saved: return .teal
        case .permissionDenied, .error: return .orange
        default: return .teal
        }
    }

    private var statusIcon: String {
        switch controller.phase {
        case .listening: return "waveform"
        case .saved: return "checkmark.circle.fill"
        case .permissionDenied, .error: return "exclamationmark.triangle.fill"
        default: return "mic.fill"
        }
    }

    private var statusTitle: String {
        switch controller.phase {
        case .idle: return "Ready to Dictate"
        case .requestingPermission: return "Checking Permissions…"
        case .listening: return "Listening (नेपाली)…"
        case .saved: return "Transcript Saved for Keyboard"
        case .permissionDenied: return "Permission Needed"
        case .error: return "Dictation Error"
        }
    }

    private var statusSubtitle: String {
        switch controller.phase {
        case .listening:
            return controller.isOnDeviceRecognition
                ? "On-device Nepali recognition active."
                : "Speak naturally in Nepali or Nepanglish."
        case .saved:
            return "Switch back to your app to insert. Cleared automatically after use."
        default:
            return "Audio stays private and transcripts expire automatically after insertion."
        }
    }
}
