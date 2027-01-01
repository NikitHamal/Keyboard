import Foundation
import XCTest
@testable import NepaliKeyboardTLM

private final class LexiconMockDocumentSink: TextDocumentSink {
    var text: String
    var cursorOffset: Int
    var returnNilContext: Bool = false

    init(_ initial: String = "", cursorOffset: Int? = nil) {
        self.text = initial
        self.cursorOffset = cursorOffset ?? initial.count
    }

    var documentContextBeforeInput: String? {
        if returnNilContext { return nil }
        let idx = text.index(text.startIndex, offsetBy: cursorOffset)
        return String(text[..<idx])
    }

    func insertText(_ newText: String) {
        let idx = text.index(text.startIndex, offsetBy: cursorOffset)
        text.insert(contentsOf: newText, at: idx)
        cursorOffset += newText.count
    }

    func deleteBackward() {
        guard cursorOffset > 0 else { return }
        let endIdx = text.index(text.startIndex, offsetBy: cursorOffset)
        let startIdx = text.index(before: endIdx)
        text.removeSubrange(startIdx..<endIdx)
        cursorOffset -= 1
    }

    func adjustTextPosition(byCharacterOffset offset: Int) {
        cursorOffset = max(0, min(text.count, cursorOffset + offset))
    }
}

final class SupplementaryLexiconAndPersonalDictionaryTests: XCTestCase {
    private var tempDir: URL!

    override func setUp() {
        super.setUp()
        tempDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("NepaliKeyboardPersonalDictTests-\(UUID().uuidString)", isDirectory: true)
        try? FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
    }

    override func tearDown() {
        if let tempDir {
            try? FileManager.default.removeItem(at: tempDir)
        }
        tempDir = nil
        super.tearDown()
    }

    private func tempFileURL(_ name: String = "personal_dictionary.json") -> URL {
        tempDir.appendingPathComponent(name)
    }

    // MARK: - SupplementaryLexiconIndex

    func testIndexSeparatesShortcutsFromContactVocabulary() {
        let index = SupplementaryLexiconIndex(entries: [
            SupplementaryLexiconEntry(userInput: "omw", documentText: "On my way!"),
            SupplementaryLexiconEntry(userInput: "@@", documentText: "nikit@example.com"),
            SupplementaryLexiconEntry(userInput: "Aarav", documentText: "Aarav"),
            SupplementaryLexiconEntry(userInput: "Sita", documentText: "Sita"),
            SupplementaryLexiconEntry(userInput: "  ", documentText: "ignored"),
            SupplementaryLexiconEntry(userInput: "ignored", documentText: ""),
        ])

        XCTAssertFalse(index.isEmpty)
        XCTAssertEqual(index.shortcutCount, 2)
        XCTAssertEqual(index.vocabularyCount, 2)

        // Exact and case-insensitive shortcut lookups preserve documentText casing
        XCTAssertEqual(index.shortcutExpansion(for: "omw"), "On my way!")
        XCTAssertEqual(index.shortcutExpansion(for: "OMW"), "On my way!")
        XCTAssertEqual(index.shortcutExpansion(for: "@@"), "nikit@example.com")
        XCTAssertNil(index.shortcutExpansion(for: "Aarav"))

        // Contact names are in vocabulary, not shortcuts
        XCTAssertTrue(index.isKnownVocabulary("Aarav"))
        XCTAssertTrue(index.isKnownVocabulary("aarav"))
        XCTAssertEqual(index.exactVocabularyMatch(for: "aarav"), "Aarav")
        XCTAssertFalse(index.isKnownVocabulary("omw"))

        // Prefix completions preserve Contact capitalization
        XCTAssertEqual(index.vocabularyCompletions(forPrefix: "aar"), ["Aarav"])
        XCTAssertEqual(index.vocabularyCompletions(forPrefix: "Si"), ["Sita"])
    }

    func testIndexEnforcesMaxEntriesCap() {
        let entries = (0..<25).map { idx in
            SupplementaryLexiconEntry(userInput: "k\(idx)", documentText: "value\(idx)")
        }
        let index = SupplementaryLexiconIndex(entries: entries, maxEntries: 10)
        XCTAssertEqual(index.shortcutCount, 10)
    }

    func testMatchingShortcutBeforeCursorHandlesWordsAndSymbols() {
        let index = SupplementaryLexiconIndex(entries: [
            SupplementaryLexiconEntry(userInput: "omw", documentText: "On my way!"),
            SupplementaryLexiconEntry(userInput: "@@", documentText: "user@example.com"),
        ])

        let wordMatch = index.matchingShortcutBeforeCursor(in: "Hey omw")
        XCTAssertEqual(wordMatch?.shortcut, "omw")
        XCTAssertEqual(wordMatch?.expansion, "On my way!")

        let symbolMatch = index.matchingShortcutBeforeCursor(in: "Email me at @@")
        XCTAssertEqual(symbolMatch?.shortcut, "@@")
        XCTAssertEqual(symbolMatch?.expansion, "user@example.com")

        XCTAssertNil(index.matchingShortcutBeforeCursor(in: "Hey omw "))
        XCTAssertNil(index.matchingShortcutBeforeCursor(in: nil))
    }

    // MARK: - RomanComposer Shortcut Expansion & Undo

    func testRomanComposerSurfacesShortcutAsTopCandidateAndExpandsOnSpace() {
        let sink = LexiconMockDocumentSink()
        let composer = RomanComposer()
        let lexicon = SupplementaryLexiconIndex(entries: [
            SupplementaryLexiconEntry(userInput: "omw", documentText: "On my way!"),
        ])
        let store = PersonalDictionaryStore(fileURL: tempFileURL())

        for ch in ["o", "m", "w"] {
            composer.typeRomanLetter(ch, into: sink)
        }
        XCTAssertEqual(sink.text, "omw")

        let boosted = store.applyBoosts(
            to: TlmSuggestion(words: ["ओम्व"], joins: [false]),
            forRoman: "omw",
            baseKeepsLatin: false,
            lexicon: lexicon
        )
        XCTAssertEqual(boosted.shortcutExpansion, "On my way!")

        composer.applySuggestion(
            boosted.suggestion,
            keepsLatin: boosted.keepsLatin,
            shortcutExpansion: boosted.shortcutExpansion,
            forBuffer: "omw",
            in: sink
        )

        // Field keeps literal shortcut until Space or chip tap; strip highlights expansion as top candidate
        XCTAssertEqual(sink.text, "omw")
        let chips = composer.chips
        XCTAssertEqual(chips.count, 3)
        XCTAssertEqual(chips[0].text, "omw")
        XCTAssertTrue(chips[0].isLiteral)
        XCTAssertFalse(chips[0].isPrimaryPick)
        XCTAssertEqual(chips[1].text, "On my way!")
        XCTAssertFalse(chips[1].isLiteral)
        XCTAssertTrue(chips[1].isPrimaryPick)

        // Space expands shortcut cleanly and arms one-tap Backspace undo
        let result = composer.commitPrimary(trailing: " ", in: sink)
        XCTAssertTrue(result.wasShortcutExpansion)
        XCTAssertEqual(result.romanBuffer, "omw")
        XCTAssertEqual(result.committedText, "On my way!")
        XCTAssertEqual(sink.text, "On my way! ")

        var undoTracker = TextReplacementUndoTracker()
        undoTracker.recordExpansion(
            originalShortcut: result.romanBuffer,
            expandedText: result.committedText,
            trailing: " "
        )

        // Immediate Backspace restores the original literal shortcut
        let restored = undoTracker.undoIfApplicable(in: sink)
        XCTAssertEqual(restored, "omw")
        XCTAssertEqual(sink.text, "omw")
        XCTAssertFalse(undoTracker.hasPendingUndo)

        // A second Backspace does not undo again
        XCTAssertNil(undoTracker.undoIfApplicable(in: sink))
    }

    func testRomanComposerExpandsShortcutOnChipTap() {
        let sink = LexiconMockDocumentSink("Hey ")
        let composer = RomanComposer()
        for ch in ["o", "m", "w"] {
            composer.typeRomanLetter(ch, into: sink)
        }
        composer.applySuggestion(
            TlmSuggestion(words: ["ओम्व"], joins: [false]),
            keepsLatin: false,
            shortcutExpansion: "On my way!",
            forBuffer: "omw",
            in: sink
        )

        let expansionChip = composer.chips[1]
        XCTAssertEqual(expansionChip.text, "On my way!")
        composer.commitChip(expansionChip, appendSpace: true, in: sink)
        XCTAssertEqual(sink.text, "Hey On my way! ")
        XCTAssertFalse(composer.isComposing)
    }

    // MARK: - English Mode Shortcut Expansion, Contact Names & Undo

    func testEnglishModeShortcutExpansionAndOneTapBackspaceUndo() {
        let lexicon = SupplementaryLexiconIndex(entries: [
            SupplementaryLexiconEntry(userInput: "omw", documentText: "On my way!"),
        ])
        let store = PersonalDictionaryStore(fileURL: tempFileURL())

        let chips = store.rankEnglishCandidates(
            for: "omw",
            completions: ["omw"],
            guesses: ["owe", "own"],
            lexicon: lexicon
        )
        XCTAssertEqual(chips[0].text, "omw")
        XCTAssertTrue(chips[0].isLiteral)
        XCTAssertEqual(chips[1].text, "On my way!")
        XCTAssertTrue(chips[1].isPrimaryPick)

        let sink = LexiconMockDocumentSink("Hey omw")
        let replaced = EnglishWordPredictor.replaceTrailingToken(
            "omw",
            with: "On my way!",
            appendSpace: true,
            in: sink
        )
        XCTAssertTrue(replaced)
        XCTAssertEqual(sink.text, "Hey On my way! ")

        var undoTracker = TextReplacementUndoTracker()
        undoTracker.recordExpansion(originalShortcut: "omw", expandedText: "On my way!", trailing: " ")

        let restored = undoTracker.undoIfApplicable(in: sink)
        XCTAssertEqual(restored, "omw")
        XCTAssertEqual(sink.text, "Hey omw")
    }

    func testTextReplacementUndoDoesNotCorruptTextAfterCursorMove() {
        let sink = LexiconMockDocumentSink("Hey On my way! ")
        var undoTracker = TextReplacementUndoTracker()
        undoTracker.recordExpansion(originalShortcut: "omw", expandedText: "On my way!", trailing: " ")

        // Simulate user moving cursor away or host app mutating text
        sink.insertText("soon")
        XCTAssertNil(undoTracker.undoIfApplicable(in: sink))
        XCTAssertEqual(sink.text, "Hey On my way! soon")
    }

    func testContactNamePreservedInEnglishAndRomanizedNepaliModes() {
        let lexicon = SupplementaryLexiconIndex(entries: [
            SupplementaryLexiconEntry(userInput: "Aarav", documentText: "Aarav"),
        ])
        let store = PersonalDictionaryStore(fileURL: tempFileURL())

        // English mode: Contact name suppresses false spelling guesses and preserves proper capitalization
        let englishChips = store.rankEnglishCandidates(
            for: "aarav",
            completions: [],
            guesses: ["arab", "araby"],
            lexicon: lexicon
        )
        XCTAssertEqual(englishChips.map(\.text), ["aarav", "Aarav"])
        XCTAssertFalse(englishChips.map(\.text).contains("arab"))

        // Prefix completion surfaces Contact name with original casing
        let prefixChips = store.rankEnglishCandidates(
            for: "aar",
            completions: ["aardvark"],
            guesses: [],
            lexicon: lexicon
        )
        XCTAssertEqual(prefixChips[1].text, "Aarav")

        // Romanized Nepali mode: Contact name avoids unwanted Devanagari transliteration while keeping alternatives
        let romanBoosted = store.applyBoosts(
            to: TlmSuggestion(words: ["आरभ", "आरव"], joins: [false, false]),
            forRoman: "aarav",
            baseKeepsLatin: false,
            lexicon: lexicon
        )
        XCTAssertEqual(romanBoosted.suggestion.words.first, "Aarav")
        XCTAssertTrue(romanBoosted.suggestion.words.contains("आरभ"))
        XCTAssertFalse(romanBoosted.keepsLatin)
    }

    // MARK: - PersonalDictionaryStore Persistence, Sync, Learning & Eviction

    func testPersonalDictionaryCRUDAndPersistenceAcrossReload() {
        let url = tempFileURL()
        let hostAppStore = PersonalDictionaryStore(fileURL: url)
        XCTAssertTrue(hostAppStore.addPersonalWord("मेरोएप", roman: "meroapp"))
        XCTAssertTrue(hostAppStore.addPersonalWord("Kathmandu", roman: ""))
        hostAppStore.flushSync()

        // Simulate keyboard extension reopening and reading from the same App Group store
        let extensionStore = PersonalDictionaryStore(fileURL: url)
        XCTAssertEqual(extensionStore.personalWordsList().count, 2)
        XCTAssertTrue(extensionStore.isPersonalWord("मेरोएप"))

        // Romanized trigger surfaces user-added word as primary suggestion
        let boosted = extensionStore.applyBoosts(
            to: TlmSuggestion(words: ["मेरोअप्प"], joins: [false]),
            forRoman: "meroapp",
            baseKeepsLatin: false
        )
        XCTAssertEqual(boosted.suggestion.words.first, "मेरोएप")

        // Update and delete persist cleanly
        XCTAssertTrue(hostAppStore.updatePersonalWord(oldWord: "मेरोएप", newWord: "मेरोएप्स", roman: "meroapps"))
        hostAppStore.removePersonalWord("Kathmandu")
        hostAppStore.flushSync()

        extensionStore.reload()
        XCTAssertEqual(extensionStore.personalWordsList().map(\.word), ["मेरोएप्स"])
        XCTAssertEqual(extensionStore.personalWordsList().first?.roman, "meroapps")
    }

    func testStorageURLSwitchesBetweenAppGroupAndLocalSandboxByFullAccess() {
        let groupURL = tempFileURL("group_dict.json")
        let localURL = tempFileURL("local_dict.json")
        var resolvedFlags: [Bool] = []

        let store = PersonalDictionaryStore(
            hasFullAccess: false,
            storageURLResolver: { fullAccess in
                resolvedFlags.append(fullAccess)
                return fullAccess ? groupURL : localURL
            },
            debounceInterval: 0
        )

        XCTAssertEqual(resolvedFlags, [false])
        XCTAssertEqual(store.currentStorageURL, localURL)
        store.addPersonalWord("स्थानीय", roman: "sthaniya")
        store.flushSync()

        // Write a different entry into the App Group file (simulating host app)
        let hostStore = PersonalDictionaryStore(fileURL: groupURL)
        hostStore.addPersonalWord("समूह", roman: "samuha")
        hostStore.flushSync()

        // Enabling Full Access switches container and loads host app entries
        store.reload(hasFullAccess: true)
        XCTAssertEqual(resolvedFlags, [false, true])
        XCTAssertEqual(store.currentStorageURL, groupURL)
        XCTAssertTrue(store.isPersonalWord("समूह"))
        XCTAssertFalse(store.isPersonalWord("स्थानीय"))

        // Disabling Full Access falls back to local sandbox
        store.reload(hasFullAccess: false)
        XCTAssertEqual(store.currentStorageURL, localURL)
        XCTAssertTrue(store.isPersonalWord("स्थानीय"))
    }

    func testAdaptiveLearningRomanOverridesKeptLatinAndClearLearned() {
        var now: TimeInterval = 1_000
        let url = tempFileURL()
        let store = PersonalDictionaryStore(fileURL: url, debounceInterval: 0, now: {
            now += 1
            return now
        })

        // Picking a Devanagari candidate boosts it on future sessions
        XCTAssertTrue(store.recordRomanPick(roman: "ghar", word: "घार"))
        store.recordWord("घार", roman: "ghar")
        store.flushSync()

        let reloaded = PersonalDictionaryStore(fileURL: url)
        XCTAssertEqual(reloaded.preferredRomanOverride(for: "ghar"), "घार")
        let boosted = reloaded.applyBoosts(
            to: TlmSuggestion(words: ["घर", "घार"], joins: [false, false]),
            forRoman: "ghar",
            baseKeepsLatin: false
        )
        XCTAssertEqual(boosted.suggestion.words.first, "घार")

        // Keeping a Latin word promotes after repeated literal taps
        reloaded.recordLatinSelection("meetup")
        XCTAssertFalse(reloaded.keepsLatin("meetup"))
        reloaded.recordLatinSelection("meetup")
        XCTAssertTrue(reloaded.keepsLatin("meetup"))

        let latinBoosted = reloaded.applyBoosts(
            to: TlmSuggestion(words: ["मिटअप"], joins: [false]),
            forRoman: "meetup",
            baseKeepsLatin: false
        )
        XCTAssertTrue(latinBoosted.keepsLatin)

        // English learned words boost completion ranking
        reloaded.recordWord("Kathmandu")
        reloaded.recordWord("Kathmandu")
        let englishChips = reloaded.rankEnglishCandidates(
            for: "kath",
            completions: ["kathed", "kathmandu"],
            guesses: []
        )
        XCTAssertEqual(englishChips[1].text, "kathmandu")

        // Add a personal word, then clear learned data: personal word survives, all boosts reset
        reloaded.addPersonalWord("कस्टम", roman: "kastam")
        reloaded.clearLearnedWords()
        XCTAssertTrue(reloaded.isPersonalWord("कस्टम"))
        XCTAssertNil(reloaded.preferredRomanOverride(for: "ghar"))
        XCTAssertFalse(reloaded.keepsLatin("meetup"))
        XCTAssertEqual(reloaded.learnedWordCount, 0)
        XCTAssertEqual(reloaded.personalBoost(for: "घार"), 0)
    }

    func testLRUEvictionBoundsLearnedWordsAndRomanOverrides() {
        var now: TimeInterval = 100
        let store = PersonalDictionaryStore(
            fileURL: tempFileURL(),
            debounceInterval: 0,
            maxLearnedWords: 10,
            maxRomanOverrideKeys: 8,
            now: {
                now += 1
                return now
            }
        )

        for i in 0..<25 {
            store.recordWord("word\(i)")
            store.recordRomanPick(roman: "rom\(i)", word: "शब्द\(i)")
        }

        XCTAssertLessThanOrEqual(store.learnedWordCount, 10)
        XCTAssertLessThanOrEqual(store.romanOverrideKeyCount, 8)
    }

    func testSecureFieldProfileDisablesPredictionsAndPersonalizationGate() {
        let secure = InputFieldProfile(isSecureTextEntry: true)
        XCTAssertTrue(secure.isSecureTextEntry)
        XCTAssertFalse(secure.allowsEnglishPredictions)

        let noAutoCorr = InputFieldProfile(autocorrectionType: .no, isSecureTextEntry: false)
        XCTAssertFalse(noAutoCorr.allowsEnglishPredictions)
    }
}
