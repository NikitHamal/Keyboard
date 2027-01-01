import NepaliKeyboardTLM
import SwiftUI

@MainActor
final class PersonalDictionaryViewModel: ObservableObject {
    @Published var personalWords: [PersonalWordEntry] = []
    @Published var learnedWords: [LearnedWordEntry] = []
    @Published var learnedWordCount: Int = 0
    @Published var keptLatinCount: Int = 0
    @Published var romanOverrideCount: Int = 0
    @Published var searchQuery: String = ""

    private let store: PersonalDictionaryStore

    init(store: PersonalDictionaryStore = PersonalDictionaryStore(hasFullAccess: true)) {
        self.store = store
        refreshFromStore()
    }

    var filteredPersonalWords: [PersonalWordEntry] {
        let query = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !query.isEmpty else { return personalWords }
        return personalWords.filter { entry in
            entry.word.lowercased().contains(query) || entry.roman.lowercased().contains(query)
        }
    }

    var filteredLearnedWords: [LearnedWordEntry] {
        let query = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !query.isEmpty else { return learnedWords }
        return learnedWords.filter { entry in
            entry.word.lowercased().contains(query)
        }
    }

    func reload() {
        store.reload(hasFullAccess: true)
        refreshFromStore()
    }

    func addWord(_ word: String, roman: String) {
        if store.addPersonalWord(word, roman: roman) {
            refreshFromStore()
        }
    }

    func updateWord(oldWord: String, newWord: String, roman: String) {
        if store.updatePersonalWord(oldWord: oldWord, newWord: newWord, roman: roman) {
            refreshFromStore()
        }
    }

    func deletePersonalWord(_ word: String) {
        store.removePersonalWord(word)
        refreshFromStore()
    }

    func clearLearnedWords() {
        store.clearLearnedWords()
        refreshFromStore()
    }

    func resetAll() {
        store.clearAll()
        refreshFromStore()
    }

    private func refreshFromStore() {
        personalWords = store.personalWordsList()
        learnedWords = store.learnedWordsList(limit: 100)
        learnedWordCount = store.learnedWordCount
        keptLatinCount = store.keptLatinWordCount
        romanOverrideCount = store.romanOverrideKeyCount
    }
}

struct PersonalDictionaryView: View {
    @StateObject private var viewModel = PersonalDictionaryViewModel()
    @Environment(\.scenePhase) private var scenePhase

    @State private var isAddSheetPresented: Bool = false
    @State private var editingEntry: PersonalWordEntry? = nil
    @State private var showClearLearnedConfirm: Bool = false
    @State private var showResetAllConfirm: Bool = false

    var body: some View {
        List {
            Section {
                syncInfoBanner
            }
            .listRowInsets(EdgeInsets(top: 8, leading: 12, bottom: 8, trailing: 12))
            .listRowBackground(Color.clear)

            Section {
                if viewModel.filteredPersonalWords.isEmpty {
                    VStack(alignment: .leading, spacing: 6) {
                        Text(viewModel.searchQuery.isEmpty ? "No personal words yet" : "No matching personal words")
                            .font(.subheadline.weight(.medium))
                        Text("Add custom Nepali or English words with an optional Romanized shortcut (for example, meroapp → मेरोएप).")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    .padding(.vertical, 6)
                } else {
                    ForEach(viewModel.filteredPersonalWords) { entry in
                        Button {
                            editingEntry = entry
                        } label: {
                            HStack(alignment: .center, spacing: 12) {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(entry.word)
                                        .font(.body.weight(.medium))
                                        .foregroundStyle(.primary)
                                    if !entry.roman.isEmpty {
                                        Text("Shortcut: \(entry.roman)")
                                            .font(.caption)
                                            .foregroundStyle(.teal)
                                    }
                                }
                                Spacer()
                                Image(systemName: "pencil")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                    }
                    .onDelete { offsets in
                        let items = viewModel.filteredPersonalWords
                        for index in offsets where index < items.count {
                            viewModel.deletePersonalWord(items[index].word)
                        }
                    }
                }
            } header: {
                HStack {
                    Text("Personal Words (\(viewModel.personalWords.count))")
                    Spacer()
                }
            }

            Section {
                HStack {
                    Label("Learned Words", systemImage: "sparkles")
                    Spacer()
                    Text("\(viewModel.learnedWordCount)")
                        .foregroundStyle(.secondary)
                }
                HStack {
                    Label("Romanized Pick Overrides", systemImage: "arrow.triangle.swap")
                    Spacer()
                    Text("\(viewModel.romanOverrideCount)")
                        .foregroundStyle(.secondary)
                }
                HStack {
                    Label("Kept English/Latin Words", systemImage: "textformat.abc")
                    Spacer()
                    Text("\(viewModel.keptLatinCount)")
                        .foregroundStyle(.secondary)
                }

                if !viewModel.filteredLearnedWords.isEmpty {
                    ForEach(viewModel.filteredLearnedWords.prefix(25)) { entry in
                        HStack {
                            Text(entry.word)
                                .font(.body)
                            Spacer()
                            Text("\(entry.hits)×")
                                .font(.caption.monospacedDigit())
                                .foregroundStyle(.secondary)
                        }
                    }
                }

                Button(role: .destructive) {
                    showClearLearnedConfirm = true
                } label: {
                    Label("Clear Learned Words & Boosts", systemImage: "trash")
                }
                .disabled(
                    viewModel.learnedWordCount == 0
                        && viewModel.romanOverrideCount == 0
                        && viewModel.keptLatinCount == 0
                )

                Button(role: .destructive) {
                    showResetAllConfirm = true
                } label: {
                    Label("Reset All Personal & Learned Data", systemImage: "arrow.counterclockwise")
                }
                .disabled(
                    viewModel.personalWords.isEmpty
                        && viewModel.learnedWordCount == 0
                        && viewModel.romanOverrideCount == 0
                        && viewModel.keptLatinCount == 0
                )
            } header: {
                Text("Adaptive Learning")
            } footer: {
                Text("All learning stays 100% offline on this device. Password and secure fields are never recorded.")
            }
        }
        .navigationTitle("Personal Dictionary")
        .navigationBarTitleDisplayMode(.inline)
        .searchable(text: $viewModel.searchQuery, prompt: "Search words or shortcuts")
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                Button {
                    isAddSheetPresented = true
                } label: {
                    Label("Add Word", systemImage: "plus")
                }
                .tint(.teal)
            }
        }
        .sheet(isPresented: $isAddSheetPresented) {
            PersonalWordEditorSheet(
                title: "Add Personal Word",
                initialWord: "",
                initialRoman: ""
            ) { word, roman in
                viewModel.addWord(word, roman: roman)
            }
        }
        .sheet(item: $editingEntry) { entry in
            PersonalWordEditorSheet(
                title: "Edit Personal Word",
                initialWord: entry.word,
                initialRoman: entry.roman
            ) { newWord, newRoman in
                viewModel.updateWord(oldWord: entry.word, newWord: newWord, roman: newRoman)
            }
        }
        .alert("Clear Learned Data?", isPresented: $showClearLearnedConfirm) {
            Button("Cancel", role: .cancel) {}
            Button("Clear Learned Data", role: .destructive) {
                viewModel.clearLearnedWords()
            }
        } message: {
            Text("This removes learned word counts, Romanized pick boosts, and kept Latin words while keeping your manually added personal words.")
        }
        .alert("Reset All Dictionary Data?", isPresented: $showResetAllConfirm) {
            Button("Cancel", role: .cancel) {}
            Button("Reset Everything", role: .destructive) {
                viewModel.resetAll()
            }
        } message: {
            Text("This removes all manually added personal words and all learned vocabulary data on this device.")
        }
        .onAppear {
            viewModel.reload()
        }
        .onChange(of: scenePhase) { phase in
            if phase == .active {
                viewModel.reload()
            }
        }
    }

    private var syncInfoBanner: some View {
        HStack(alignment: .top, spacing: 10) {
            Image(systemName: "arrow.triangle.2.circlepath.circle.fill")
                .font(.title3)
                .foregroundStyle(.teal)
            VStack(alignment: .leading, spacing: 3) {
                Text("Offline Sync · Full Access Optional")
                    .font(.subheadline.weight(.semibold))
                Text("iOS Text Replacement shortcuts, Contact names, and keyboard-local learning work offline without Full Access. Enable Full Access in iOS Settings to sync words added here with the keyboard extension.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        }
        .padding(12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 12))
    }
}

private struct PersonalWordEditorSheet: View {
    let title: String
    let onSave: (String, String) -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var word: String
    @State private var roman: String

    init(
        title: String,
        initialWord: String,
        initialRoman: String,
        onSave: @escaping (String, String) -> Void
    ) {
        self.title = title
        self.onSave = onSave
        self._word = State(initialValue: initialWord)
        self._roman = State(initialValue: initialRoman)
    }

    private var canSave: Bool {
        !word.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextField("Word (e.g., मेरोएप or Kathmandu)", text: $word)
                        .autocorrectionDisabled()
                    TextField("Optional Romanized shortcut (e.g., meroapp)", text: $roman)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                } footer: {
                    Text("When you type the Romanized shortcut in Nepali mode, this word appears as your top suggestion.")
                }
            }
            .navigationTitle(title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") {
                        dismiss()
                    }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") {
                        onSave(word, roman)
                        dismiss()
                    }
                    .font(.body.weight(.semibold))
                    .disabled(!canSave)
                }
            }
        }
    }
}
