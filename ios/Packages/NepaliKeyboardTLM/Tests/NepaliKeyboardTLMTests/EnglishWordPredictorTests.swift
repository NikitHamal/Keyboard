import Foundation
import XCTest
@testable import NepaliKeyboardTLM

private final class EnglishMockDocumentSink: TextDocumentSink {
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

final class EnglishWordPredictorTests: XCTestCase {
    // MARK: - InputFieldProfile prediction gating

    func testFieldProfileSuppressesPredictionsInSensitiveAndTechnicalFields() {
        // Suppressed keyboard types: URL, email, numeric pads
        let suppressedTypes: [InputKeyboardType] = [
            .URL,
            .emailAddress,
            .numberPad,
            .phonePad,
            .decimalPad,
            .asciiCapableNumberPad,
        ]
        for kbType in suppressedTypes {
            let profile = InputFieldProfile(keyboardType: kbType, autocorrectionType: .yes)
            XCTAssertFalse(profile.allowsEnglishPredictions, "\(kbType) should suppress English predictions")
        }

        // Secure password field suppresses predictions even with default keyboardType
        let secureProfile = InputFieldProfile(
            keyboardType: .default,
            autocorrectionType: .yes,
            isSecureTextEntry: true
        )
        XCTAssertFalse(secureProfile.allowsEnglishPredictions)

        // Explicit autocorrectionType == .no suppresses predictions in standard fields
        let noAutoCorrProfile = InputFieldProfile(
            keyboardType: .default,
            autocorrectionType: .no,
            isSecureTextEntry: false
        )
        XCTAssertFalse(noAutoCorrProfile.allowsEnglishPredictions)

        // Standard and ASCII-capable fields allow predictions when autocorrection is .default or .yes
        for kbType in [InputKeyboardType.default, .asciiCapable, .twitter, .webSearch, .numbersAndPunctuation, .namePhonePad] {
            for autoCorr in [InputAutocorrectionType.default, .yes] {
                let profile = InputFieldProfile(keyboardType: kbType, autocorrectionType: autoCorr)
                XCTAssertTrue(profile.allowsEnglishPredictions, "\(kbType) with \(autoCorr) should allow English predictions")
            }
        }
    }

    // MARK: - Active English word extraction

    func testActiveWordExtraction() {
        XCTAssertNil(EnglishWordPredictor.activeWord(beforeInput: nil))
        XCTAssertNil(EnglishWordPredictor.activeWord(beforeInput: ""))
        XCTAssertNil(EnglishWordPredictor.activeWord(beforeInput: "   "))
        XCTAssertNil(EnglishWordPredictor.activeWord(beforeInput: "hello "))
        XCTAssertNil(EnglishWordPredictor.activeWord(beforeInput: "hello."))
        XCTAssertNil(EnglishWordPredictor.activeWord(beforeInput: "hello,"))
        XCTAssertNil(EnglishWordPredictor.activeWord(beforeInput: "hello\n"))
        XCTAssertNil(EnglishWordPredictor.activeWord(beforeInput: "'"))
        XCTAssertNil(EnglishWordPredictor.activeWord(beforeInput: "12345"))
        XCTAssertNil(EnglishWordPredictor.activeWord(beforeInput: "abc123"))
        XCTAssertNil(EnglishWordPredictor.activeWord(beforeInput: "123abc"))
        XCTAssertNil(EnglishWordPredictor.activeWord(beforeInput: "नमस्तेtomor"))

        XCTAssertEqual(EnglishWordPredictor.activeWord(beforeInput: "tomor"), "tomor")
        XCTAssertEqual(EnglishWordPredictor.activeWord(beforeInput: "See you tomor"), "tomor")
        XCTAssertEqual(EnglishWordPredictor.activeWord(beforeInput: "नमस्ते tomor"), "tomor")
        XCTAssertEqual(EnglishWordPredictor.activeWord(beforeInput: "(tomor"), "tomor")
        XCTAssertEqual(EnglishWordPredictor.activeWord(beforeInput: "'hello"), "hello")
        XCTAssertEqual(EnglishWordPredictor.activeWord(beforeInput: "don't"), "don't")
        XCTAssertEqual(EnglishWordPredictor.activeWord(beforeInput: "I don'"), "don'")
        XCTAssertEqual(EnglishWordPredictor.activeWord(beforeInput: "it\u{2019}s"), "it\u{2019}s")
        XCTAssertEqual(EnglishWordPredictor.activeWord(beforeInput: "a"), "a")
        XCTAssertEqual(EnglishWordPredictor.activeWord(beforeInput: "DEFINATELY"), "DEFINATELY")

        // Pathologically long token is ignored
        let tooLong = String(repeating: "a", count: EnglishWordPredictor.maxWordLength + 1)
        XCTAssertNil(EnglishWordPredictor.activeWord(beforeInput: tooLong))
    }

    func testIsWordCharacter() {
        XCTAssertTrue(EnglishWordPredictor.isWordCharacter("a"))
        XCTAssertTrue(EnglishWordPredictor.isWordCharacter("Z"))
        XCTAssertTrue(EnglishWordPredictor.isWordCharacter("'"))
        XCTAssertTrue(EnglishWordPredictor.isWordCharacter("\u{2019}"))
        XCTAssertFalse(EnglishWordPredictor.isWordCharacter(" "))
        XCTAssertFalse(EnglishWordPredictor.isWordCharacter("."))
        XCTAssertFalse(EnglishWordPredictor.isWordCharacter(","))
        XCTAssertFalse(EnglishWordPredictor.isWordCharacter("5"))
        XCTAssertFalse(EnglishWordPredictor.isWordCharacter("क"))
        XCTAssertFalse(EnglishWordPredictor.isWordCharacter("ab"))
        XCTAssertFalse(EnglishWordPredictor.isWordCharacter(""))
    }

    // MARK: - Case pattern preservation

    func testCaseStyleAndPreservation() {
        // Lowercase
        XCTAssertEqual(EnglishWordPredictor.caseStyle(for: "tomor"), .lowercase)
        XCTAssertEqual(EnglishWordPredictor.applyCasePattern(from: "tomor", to: "Tomorrow"), "tomorrow")
        XCTAssertEqual(EnglishWordPredictor.applyCasePattern(from: "definately", to: "definitely"), "definitely")

        // Capitalized (including single uppercase letter at sentence start)
        XCTAssertEqual(EnglishWordPredictor.caseStyle(for: "T"), .capitalized)
        XCTAssertEqual(EnglishWordPredictor.applyCasePattern(from: "T", to: "tomorrow"), "Tomorrow")
        XCTAssertEqual(EnglishWordPredictor.caseStyle(for: "Tomor"), .capitalized)
        XCTAssertEqual(EnglishWordPredictor.applyCasePattern(from: "Tomor", to: "tomorrow"), "Tomorrow")
        XCTAssertEqual(EnglishWordPredictor.applyCasePattern(from: "Definately", to: "definitely"), "Definitely")

        // All uppercase (2+ ASCII letters all uppercase)
        XCTAssertEqual(EnglishWordPredictor.caseStyle(for: "TO"), .uppercase)
        XCTAssertEqual(EnglishWordPredictor.caseStyle(for: "TOMOR"), .uppercase)
        XCTAssertEqual(EnglishWordPredictor.applyCasePattern(from: "TOMOR", to: "tomorrow"), "TOMORROW")
        XCTAssertEqual(EnglishWordPredictor.applyCasePattern(from: "DONT", to: "don't"), "DON'T")
    }

    // MARK: - Chip ranking, deduplication, and cap

    func testBuildChipsForCompletionsAndSpellingGuesses() {
        // Completion scenario: "tomor" -> literal + completions, capped at 5
        let completionChips = EnglishWordPredictor.buildChips(
            for: "tomor",
            completions: ["tomor", "tomorrow", "tomorrows", "tomorrow's", "tomorow", "extra"],
            guesses: ["tumor", "tremor"],
            maxChips: 5
        )
        XCTAssertEqual(completionChips.count, 5)
        XCTAssertEqual(completionChips.map(\.text), ["tomor", "tomorrow", "tomorrows", "tomorrow's", "tomorow"])
        XCTAssertTrue(completionChips[0].isLiteral)
        XCTAssertFalse(completionChips[0].isPrimaryPick)
        XCTAssertFalse(completionChips[1].isLiteral)
        XCTAssertTrue(completionChips[1].isPrimaryPick)
        XCTAssertTrue(completionChips.allSatisfy { !$0.joinPrev })

        // Spelling correction scenario: "Definately" -> capitalized guesses
        let spellingChips = EnglishWordPredictor.buildChips(
            for: "Definately",
            completions: [],
            guesses: ["definitely", "definable", "DEFINITELY"],
            maxChips: 5
        )
        XCTAssertEqual(spellingChips.map(\.text), ["Definately", "Definitely", "Definable"])
        XCTAssertTrue(spellingChips[0].isLiteral)
        XCTAssertFalse(spellingChips[0].isPrimaryPick)
        XCTAssertTrue(spellingChips[1].isPrimaryPick)

        // All-caps prefix
        let upperChips = EnglishWordPredictor.buildChips(
            for: "TOMOR",
            completions: ["tomorrow"],
            guesses: [],
            maxChips: 5
        )
        XCTAssertEqual(upperChips.map(\.text), ["TOMOR", "TOMORROW"])

        // No candidates -> literal chip is primary
        let literalOnly = EnglishWordPredictor.buildChips(for: "xyz", completions: [], guesses: [])
        XCTAssertEqual(literalOnly.count, 1)
        XCTAssertEqual(literalOnly[0].text, "xyz")
        XCTAssertTrue(literalOnly[0].isLiteral)
        XCTAssertTrue(literalOnly[0].isPrimaryPick)
    }

    // MARK: - Locale resolution

    func testResolveEnglishLanguage() {
        XCTAssertEqual(
            EnglishWordPredictor.resolveEnglishLanguage(
                preferredLanguages: ["ne-NP", "en-GB", "en-US"],
                availableLanguages: ["en_US", "en_GB", "fr_FR"]
            ),
            "en_GB"
        )
        XCTAssertEqual(
            EnglishWordPredictor.resolveEnglishLanguage(
                preferredLanguages: ["ne-NP", "fr-FR"],
                availableLanguages: ["en_US", "fr_FR"]
            ),
            "en_US"
        )
        XCTAssertEqual(
            EnglishWordPredictor.resolveEnglishLanguage(
                preferredLanguages: ["ne-NP"],
                availableLanguages: ["en_AU", "fr_FR"]
            ),
            "en_AU"
        )
        XCTAssertEqual(
            EnglishWordPredictor.resolveEnglishLanguage(
                preferredLanguages: ["ne-NP"],
                availableLanguages: []
            ),
            "en_US"
        )
    }

    // MARK: - Proxy replacement edge cases

    func testReplaceActiveWordReplacesPartialWordCleanly() {
        let sink = EnglishMockDocumentSink("See you tomor")
        let replaced = EnglishWordPredictor.replaceActiveWord(with: "tomorrow", appendSpace: true, in: sink)
        XCTAssertTrue(replaced)
        XCTAssertEqual(sink.text, "See you tomorrow ")
        XCTAssertEqual(sink.cursorOffset, sink.text.count)
    }

    func testReplaceActiveWordReplacesMisspelledWordInMiddleOfText() {
        let sink = EnglishMockDocumentSink("I definately agree", cursorOffset: "I definately".count)
        let replaced = EnglishWordPredictor.replaceActiveWord(with: "definitely", appendSpace: true, in: sink)
        XCTAssertTrue(replaced)
        XCTAssertEqual(sink.text, "I definitely  agree")
        XCTAssertEqual(sink.cursorOffset, "I definitely ".count)
    }

    func testReplaceActiveWordPreservesLeadingQuoteAndPunctuation() {
        let sink = EnglishMockDocumentSink("She said 'tomor")
        let replaced = EnglishWordPredictor.replaceActiveWord(with: "tomorrow", appendSpace: true, in: sink)
        XCTAssertTrue(replaced)
        XCTAssertEqual(sink.text, "She said 'tomorrow ")
    }

    func testReplaceActiveWordWithContraction() {
        let sink = EnglishMockDocumentSink("I don'")
        let replaced = EnglishWordPredictor.replaceActiveWord(with: "don't", appendSpace: true, in: sink)
        XCTAssertTrue(replaced)
        XCTAssertEqual(sink.text, "I don't ")
    }

    func testReplaceActiveWordLiteralChipAppendsSpaceWithoutDuplication() {
        let sink = EnglishMockDocumentSink("hello")
        let replaced = EnglishWordPredictor.replaceActiveWord(with: "hello", appendSpace: true, in: sink)
        XCTAssertTrue(replaced)
        XCTAssertEqual(sink.text, "hello ")
    }

    func testReplaceActiveWordReturnsFalseWhenNoActiveWordBeforeCursor() {
        let sink = EnglishMockDocumentSink("hello ")
        let replaced = EnglishWordPredictor.replaceActiveWord(with: "tomorrow", appendSpace: true, in: sink)
        XCTAssertFalse(replaced)
        XCTAssertEqual(sink.text, "hello ")
    }

    func testReplaceActiveWordNilContextFallbackUsesExpectedWord() {
        let sink = EnglishMockDocumentSink("See you tomor")
        sink.returnNilContext = true
        let replaced = EnglishWordPredictor.replaceActiveWord(
            with: "tomorrow",
            expectedWord: "tomor",
            appendSpace: true,
            in: sink
        )
        XCTAssertTrue(replaced)
        XCTAssertEqual(sink.text, "See you tomorrow ")
    }
}
