import SwiftUI
import UIKit

struct ContentView: View {
    @Binding var isDictationPresented: Bool
    @Binding var autoStartDictation: Bool
    @Binding var dictationRequestID: UInt64
    @Environment(\.scenePhase) private var scenePhase
    @FocusState private var isSandboxFocused: Bool
    @State private var sandboxText: String = ""
    @State private var isKeyboardEnabled: Bool = false

    init(
        isDictationPresented: Binding<Bool> = .constant(false),
        autoStartDictation: Binding<Bool> = .constant(false),
        dictationRequestID: Binding<UInt64> = .constant(0)
    ) {
        self._isDictationPresented = isDictationPresented
        self._autoStartDictation = autoStartDictation
        self._dictationRequestID = dictationRequestID
    }

    var body: some View {
        NavigationStack {
            ScrollViewReader { scrollProxy in
                ScrollView {
                    VStack(alignment: .leading, spacing: 20) {
                        privacyBanner
                        voiceDictationCard
                        byakaranGrammarCard
                        personalDictionaryCard
                        setupGuideCard
                        keyboardSettingsCard(scrollProxy: scrollProxy)
                        typingSandboxCard
                            .id("typingSandbox")
                    }
                    .padding(16)
                }
                .scrollDismissesKeyboard(.interactively)
            }
            .navigationTitle("Nepali Keyboard")
            .sheet(isPresented: $isDictationPresented) {
                DictationView(
                    autoStart: autoStartDictation,
                    dictationRequestID: dictationRequestID
                )
            }
            .toolbar {
                ToolbarItemGroup(placement: .keyboard) {
                    Spacer()
                    Button("Done") {
                        isSandboxFocused = false
                    }
                    .font(.body.weight(.semibold))
                }
            }
        }
        .onAppear {
            refreshKeyboardStatus()
        }
        .onChange(of: scenePhase) { phase in
            if phase == .active {
                refreshKeyboardStatus()
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.willEnterForegroundNotification)) { _ in
            refreshKeyboardStatus()
        }
    }

    private func refreshKeyboardStatus() {
        let extensionBundleID = (Bundle.main.bundleIdentifier ?? "np.com.nepalikeyboard.ios") + ".keyboard"
        let activeModes = UITextInputMode.activeInputModes
        if let keyboards = UserDefaults.standard.stringArray(forKey: "AppleKeyboards") {
            isKeyboardEnabled = keyboards.contains { $0 == extensionBundleID || $0.hasPrefix(extensionBundleID) }
        } else {
            isKeyboardEnabled = activeModes.contains { mode in
                guard let lang = mode.primaryLanguage?.lowercased() else { return false }
                return lang == "ne-np" || lang == "ne" || lang.hasPrefix("ne-")
            }
        }
    }

    private var privacyBanner: some View {
        HStack(spacing: 12) {
            Image(systemName: "lock.shield.fill")
                .font(.title2)
                .foregroundStyle(.teal)
            VStack(alignment: .leading, spacing: 2) {
                Text("100% Offline & Private")
                    .font(.headline)
                Text("Typing works fully on-device without Full Access. Full Access is optional for one-tap voice dictation handoff—zero network requests or telemetry.")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 14))
    }

    private var voiceDictationCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 10) {
                Image(systemName: "mic.circle.fill")
                    .font(.title2)
                    .foregroundStyle(.teal)
                VStack(alignment: .leading, spacing: 2) {
                    Text("Nepali Voice Dictation")
                        .font(.headline)
                    Text("Dictate in Nepali or Nepanglish, then send to the keyboard with Full Access or copy to paste anywhere.")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }

            Button {
                autoStartDictation = true
                dictationRequestID &+= 1
                isDictationPresented = true
            } label: {
                Label("Start Voice Dictation", systemImage: "mic.fill")
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .tint(.teal)
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 14))
    }

    private var byakaranGrammarCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 8) {
                Image(systemName: "text.badge.checkmark")
                    .font(.subheadline)
                    .foregroundStyle(.teal)
                Text("Byakaran v0.1 Grammar")
                    .font(.headline)
                Spacer()
                Text("On-Demand")
                    .font(.caption.weight(.semibold))
                    .padding(.horizontal, 8)
                    .padding(.vertical, 3)
                    .foregroundStyle(.teal)
                    .background(Capsule().fill(Color.teal.opacity(0.15)))
            }

            Text("Download the optional on-device Nepali neural grammar & spelling model (~45 MB) and choose your correction precision preset.")
                .font(.footnote)
                .foregroundStyle(.secondary)

            NavigationLink {
                ByakaranSettingsView()
            } label: {
                Label("Manage Byakaran v0.1", systemImage: "slider.horizontal.3")
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.bordered)
            .tint(.teal)
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 14))
    }

    private var personalDictionaryCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 8) {
                Image(systemName: "text.book.closed.fill")
                    .font(.subheadline)
                    .foregroundStyle(.teal)
                Text("Personal Dictionary")
                    .font(.headline)
                Spacer()
                Text("Full Access Optional")
                    .font(.caption.weight(.semibold))
                    .padding(.horizontal, 8)
                    .padding(.vertical, 3)
                    .foregroundStyle(.teal)
                    .background(Capsule().fill(Color.teal.opacity(0.15)))
            }

            Text("Add custom Nepali or English words with optional Romanized shortcuts, or clear learned vocabulary. iOS Text Replacement and Contacts work offline without Full Access; Full Access syncs entries added here with the keyboard.")
                .font(.footnote)
                .foregroundStyle(.secondary)

            NavigationLink {
                PersonalDictionaryView()
            } label: {
                Label("Manage Personal Dictionary", systemImage: "book.pages")
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.bordered)
            .tint(.teal)
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 14))
    }

    private var setupGuideCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 8) {
                Text("Enable in 3 Steps")
                    .font(.headline)
                Spacer()
                keyboardStatusBadge
            }

            setupRow(number: "1", title: "Open Keyboard Settings", detail: "Go to Settings → General → Keyboard → Keyboards.")
            setupRow(number: "2", title: "Add Nepali Keyboard", detail: "Tap Add New Keyboard… and choose Nepali Keyboard. Allow Full Access is optional—only needed for one-tap voice dictation handoff.")
            setupRow(number: "3", title: "Switch with the Globe Key", detail: "Tap 🌐 in Messages, Notes, or the test box below to type Romanized Nepali.")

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
        .padding(14)
        .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 14))
    }

    private func keyboardSettingsCard(scrollProxy: ScrollViewProxy) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 8) {
                Image(systemName: "gearshape.fill")
                    .font(.subheadline)
                    .foregroundStyle(.teal)
                Text("Keyboard Settings")
                    .font(.headline)
                Spacer()
                Text("Full Access Optional")
                    .font(.caption.weight(.semibold))
                    .padding(.horizontal, 8)
                    .padding(.vertical, 3)
                    .foregroundStyle(.teal)
                    .background(Capsule().fill(Color.teal.opacity(0.15)))
            }

            Text("Theme, Padayog, Chat Slang, Numerals, and Haptic Feedback stay on-device—saved locally without Full Access, or synced with the app when Full Access is enabled.")
                .font(.footnote)
                .foregroundStyle(.secondary)

            Button {
                withAnimation {
                    scrollProxy.scrollTo("typingSandbox", anchor: .center)
                }
                isSandboxFocused = true
            } label: {
                Label("Open Keyboard & Gear Panel", systemImage: "keyboard")
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.bordered)
            .tint(.teal)
        }
        .padding(14)
        .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 14))
    }

    private var keyboardStatusBadge: some View {
        HStack(spacing: 4) {
            Image(systemName: isKeyboardEnabled ? "checkmark.circle.fill" : "exclamationmark.circle.fill")
                .font(.caption2)
            Text(isKeyboardEnabled ? "Enabled" : "Not Enabled")
                .font(.caption.weight(.semibold))
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 4)
        .foregroundStyle(isKeyboardEnabled ? Color.teal : Color.orange)
        .background(
            Capsule()
                .fill(isKeyboardEnabled ? Color.teal.opacity(0.15) : Color.orange.opacity(0.15))
        )
    }

    private func setupRow(number: String, title: String, detail: String) -> some View {
        HStack(alignment: .top, spacing: 10) {
            Text(number)
                .font(.caption.bold())
                .frame(width: 24, height: 24)
                .background(.teal.opacity(0.18), in: Circle())
                .foregroundStyle(.teal)
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(.subheadline.weight(.medium))
                Text(detail).font(.caption).foregroundStyle(.secondary)
            }
        }
    }

    private var typingSandboxCard: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 12) {
                Text("Typing Sandbox")
                    .font(.headline)
                Spacer()
                if !sandboxText.isEmpty {
                    Button("Clear") { sandboxText = "" }
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                }
                if isSandboxFocused {
                    Button("Done") { isSandboxFocused = false }
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(.teal)
                }
            }
            Text("Try typing: namaste, ma ghar jaanchhu, hami janchhau, sansar")
                .font(.caption)
                .foregroundStyle(.secondary)
            TextEditor(text: $sandboxText)
                .focused($isSandboxFocused)
                .frame(minHeight: 110)
                .padding(8)
                .background(Color(.systemBackground), in: RoundedRectangle(cornerRadius: 10))
                .overlay(
                    RoundedRectangle(cornerRadius: 10)
                        .stroke(isSandboxFocused ? Color.teal : Color(.separator), lineWidth: isSandboxFocused ? 2 : 1)
                )
            HStack(alignment: .center, spacing: 6) {
                Image(systemName: "gearshape")
                    .font(.caption)
                    .foregroundStyle(.teal)
                Text("Tap the gear icon on the keyboard strip to customize Theme, Padayog, Chat Slang & Haptics.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        }
        .padding(14)
        .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 14))
    }
}
