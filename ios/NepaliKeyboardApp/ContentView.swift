import SwiftUI

struct ContentView: View {
    @EnvironmentObject private var preferences: KeyboardPreferences
    @State private var sandboxText: String = ""

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 20) {
                    privacyBanner
                    setupGuideCard
                    themePickerCard
                    typingSandboxCard
                }
                .padding(16)
            }
            .navigationTitle("Nepali Keyboard")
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
                Text("Runs entirely on-device with Allow Full Access turned OFF. Zero network requests or telemetry.")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 14))
    }

    private var setupGuideCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Enable in 3 Steps")
                .font(.headline)
            setupRow(number: "1", title: "Open Keyboard Settings", detail: "Go to Settings → General → Keyboard → Keyboards.")
            setupRow(number: "2", title: "Add Nepali Keyboard", detail: "Tap Add New Keyboard… and choose Nepali Keyboard. Leave Full Access OFF.")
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

    private var themePickerCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Theme & Grammar")
                .font(.headline)
            LazyVGrid(columns: [GridItem(.flexible()), GridItem(.flexible())], spacing: 10) {
                ForEach(KeyboardTheme.allCases) { theme in
                    Button {
                        preferences.theme = theme
                    } label: {
                        HStack {
                            Text(theme.displayName)
                                .font(.subheadline.weight(.medium))
                            Spacer()
                            if preferences.theme == theme {
                                Image(systemName: "checkmark.circle.fill")
                                    .foregroundStyle(.teal)
                            }
                        }
                        .padding(12)
                        .background(
                            RoundedRectangle(cornerRadius: 10)
                                .fill(Color(.tertiarySystemBackground))
                                .overlay(
                                    RoundedRectangle(cornerRadius: 10)
                                        .stroke(preferences.theme == theme ? Color.teal : Color.clear, lineWidth: 2)
                                )
                        )
                    }
                    .buttonStyle(.plain)
                }
            }

            Toggle("Join Padayog postpositions (ghar ko → घरको)", isOn: $preferences.joinPadayog)
                .font(.subheadline)
        }
        .padding(14)
        .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 14))
    }

    private var typingSandboxCard: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text("Typing Sandbox")
                    .font(.headline)
                Spacer()
                if !sandboxText.isEmpty {
                    Button("Clear") { sandboxText = "" }
                        .font(.caption)
                }
            }
            Text("Try typing: namaste, ma ghar jaanchhu, hami janchhau, sansar")
                .font(.caption)
                .foregroundStyle(.secondary)
            TextEditor(text: $sandboxText)
                .frame(minHeight: 110)
                .padding(8)
                .background(Color(.systemBackground), in: RoundedRectangle(cornerRadius: 10))
                .overlay(
                    RoundedRectangle(cornerRadius: 10)
                        .stroke(Color(.separator), lineWidth: 1)
                )
        }
        .padding(14)
        .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 14))
    }
}
