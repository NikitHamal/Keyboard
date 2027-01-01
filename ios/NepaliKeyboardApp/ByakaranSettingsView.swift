import NepaliKeyboardTLM
import SwiftUI

struct ByakaranSettingsView: View {
    @StateObject private var preferences = KeyboardPreferences(hasFullAccess: true)
    @State private var isReady = ByakaranModelStore.isReady()
    @State private var downloadedSizeBytes = ByakaranModelStore.downloadedSizeBytes()
    @State private var isDownloading = false
    @State private var progressDownloaded: Int64 = 0
    @State private var progressTotal: Int64 = ByakaranModelStore.totalBundleSizeBytes
    @State private var errorMessage: String?
    @State private var downloadTask: Task<Void, Never>?
    @State private var showDeleteConfirm = false

    var body: some View {
        Form {
            Section {
                VStack(alignment: .leading, spacing: 10) {
                    HStack(spacing: 10) {
                        Image(systemName: isReady ? "checkmark.seal.fill" : "text.badge.checkmark")
                            .font(.title2)
                            .foregroundStyle(.teal)
                        VStack(alignment: .leading, spacing: 2) {
                            Text("Byakaran v0.1 Grammar Model")
                                .font(.headline)
                            Text("\(formatMb(ByakaranModelStore.totalBundleSizeBytes)) · 100% offline on this device")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }

                    if isDownloading {
                        let frac = progressTotal > 0 ? min(1.0, Double(progressDownloaded) / Double(progressTotal)) : 0.0
                        ProgressView(value: frac)
                            .tint(.teal)
                        Text("Downloading Byakaran v0.1… \(formatMb(progressDownloaded)) / \(formatMb(progressTotal))")
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                        Button(role: .cancel) {
                            cancelDownload()
                        } label: {
                            Text("Cancel Download")
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.bordered)
                    } else if isReady {
                        Text("Downloaded and ready (\(formatMb(downloadedSizeBytes)) on disk).")
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                        Button(role: .destructive) {
                            showDeleteConfirm = true
                        } label: {
                            Label("Delete Byakaran v0.1", systemImage: "trash")
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.bordered)
                    } else {
                        Text("Not downloaded yet. Download once over the network; all Nepali grammar and spelling corrections run 100% offline afterwards.")
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                        Button {
                            startDownload()
                        } label: {
                            Label("Download Byakaran v0.1 (~28 MB)", systemImage: "arrow.down.circle.fill")
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(.teal)
                    }

                    if let errorMessage {
                        Text(errorMessage)
                            .font(.footnote)
                            .foregroundStyle(.red)
                    }
                }
                .padding(.vertical, 4)
            } header: {
                Text("On-Demand Model")
            }

            Section {
                Toggle(isOn: $preferences.byakaranEnabled) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("Use Byakaran v0.1")
                        Text("Enable neural Nepali grammar & spelling correction when downloaded.")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
                .tint(.teal)

                Picker("Correction Precision", selection: $preferences.byakaranPreset) {
                    ForEach(ByakaranPreset.allCases) { preset in
                        Text(preset.displayName).tag(preset)
                    }
                }

                Text(preferences.byakaranPreset.summary)
                    .font(.caption)
                    .foregroundStyle(.secondary)
            } header: {
                Text("Grammar Preferences")
            }
        }
        .navigationTitle("Byakaran v0.1")
        .navigationBarTitleDisplayMode(.inline)
        .onAppear {
            refreshStatus()
        }
        .onDisappear {
            downloadTask?.cancel()
            downloadTask = nil
        }
        .confirmationDialog(
            "Delete Byakaran v0.1?",
            isPresented: $showDeleteConfirm,
            titleVisibility: .visible
        ) {
            Button("Delete Model", role: .destructive) {
                ByakaranModelStore.deleteDownloadedModel()
                refreshStatus()
            }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("Removes the downloaded Byakaran v0.1 grammar model from this device to free storage. You can download it again later.")
        }
    }

    private func refreshStatus() {
        isReady = ByakaranModelStore.isReady()
        downloadedSizeBytes = ByakaranModelStore.downloadedSizeBytes()
    }

    private func startDownload() {
        errorMessage = nil
        isDownloading = true
        progressDownloaded = 0
        progressTotal = ByakaranModelStore.totalBundleSizeBytes
        downloadTask?.cancel()
        downloadTask = Task {
            do {
                try await ByakaranModelStore.downloadBundle { done, total in
                    Task { @MainActor in
                        progressDownloaded = done
                        progressTotal = total
                    }
                }
                await MainActor.run {
                    isDownloading = false
                    refreshStatus()
                }
            } catch is CancellationError {
                await MainActor.run {
                    isDownloading = false
                    refreshStatus()
                }
            } catch {
                await MainActor.run {
                    isDownloading = false
                    errorMessage = error.localizedDescription
                    refreshStatus()
                }
            }
        }
    }

    private func cancelDownload() {
        downloadTask?.cancel()
        downloadTask = nil
        isDownloading = false
        refreshStatus()
    }

    private func formatMb(_ bytes: Int64) -> String {
        let mb = Double(bytes) / (1024.0 * 1024.0)
        return String(format: "%.1f MB", mb)
    }
}
