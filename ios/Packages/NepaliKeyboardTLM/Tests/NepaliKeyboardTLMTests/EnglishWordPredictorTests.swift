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
                XCTAssertTrue(profile.allowsEnglishAutoCorrection(preferenceEnabled: true))
                XCTAssertFalse(profile.allowsEnglishAutoCorrection(preferenceEnabled: false))
            }
        }

        // Gating auto-correction on both preference and field traits
        XCTAssertFalse(secureProfile.allowsEnglishAutoCorrection(preferenceEnabled: true))
        XCTAssertFalse(noAutoCorrProfile.allowsEnglishAutoCorrection(preferenceEnabled: true))
        for kbType in suppressedTypes {
            let profile = InputFieldProfile(keyboardType: kbType, autocorrectionType: .yes)
            XCTAssertFalse(profile.allowsEnglishAutoCorrection(preferenceEnabled: true), "\(kbType) should suppress English auto-correction")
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
        // Valid prefix completion scenario: "tomor" -> literal + completions, none marked primary
        let completionChips = EnglishWordPredictor.buildChips(
            for: "tomor",
            completions: ["tomor", "tomorrow", "tomorrows", "tomorrow's", "tomorow", "extra"],
            guesses: ["tumor", "tremor"],
            isMisspelled: false,
            autoCorrectionEnabled: true,
            maxChips: 5
        )
        XCTAssertEqual(completionChips.count, 5)
        XCTAssertEqual(completionChips.map(\.text), ["tomor", "tomorrow", "tomorrows", "tomorrow's", "tomorow"])
        XCTAssertTrue(completionChips[0].isLiteral)
        XCTAssertTrue(completionChips.allSatisfy { !$0.isPrimaryPick })
        XCTAssertTrue(completionChips.allSatisfy { !$0.joinPrev })

        // Valid word ("in") with completions: never highlighted as primary
        let validWordChips = EnglishWordPredictor.buildChips(
            for: "in",
            completions: ["into", "inside"],
            guesses: [],
            isMisspelled: false,
            autoCorrectionEnabled: true,
            maxChips: 5
        )
        XCTAssertEqual(validWordChips.map(\.text), ["in", "into", "inside"])
        XCTAssertTrue(validWordChips.allSatisfy { !$0.isPrimaryPick })

        // Misspelled word with auto-correction enabled: top spelling guess is primary (even when completions exist)
        let typoChips = EnglishWordPredictor.buildChips(
            for: "teh",
            completions: ["tehee"],
            guesses: ["the", "tea"],
            isMisspelled: true,
            autoCorrectionEnabled: true,
            maxChips: 5
        )
        XCTAssertEqual(typoChips.map(\.text), ["teh", "the", "tea", "tehee"])
        XCTAssertTrue(typoChips[0].isLiteral)
        XCTAssertFalse(typoChips[0].isPrimaryPick)
        XCTAssertTrue(typoChips[1].isPrimaryPick)
        XCTAssertFalse(typoChips[2].isPrimaryPick)
        XCTAssertFalse(typoChips[3].isPrimaryPick)

        // Spelling correction scenario: "Definately" -> capitalized primary guess
        let spellingChips = EnglishWordPredictor.buildChips(
            for: "Definately",
            completions: [],
            guesses: ["definitely", "definable", "DEFINITELY"],
            isMisspelled: true,
            autoCorrectionEnabled: true,
            maxChips: 5
        )
        XCTAssertEqual(spellingChips.map(\.text), ["Definately", "Definitely", "Definable"])
        XCTAssertTrue(spellingChips[0].isLiteral)
        XCTAssertFalse(spellingChips[0].isPrimaryPick)
        XCTAssertTrue(spellingChips[1].isPrimaryPick)
        XCTAssertFalse(spellingChips[2].isPrimaryPick)

        // Misspelled word when auto-correction is disabled: chips remain manually tappable with no primary highlight
        let disabledAutoCorrectChips = EnglishWordPredictor.buildChips(
            for: "dont",
            completions: [],
            guesses: ["don't"],
            isMisspelled: true,
            autoCorrectionEnabled: false,
            maxChips: 5
        )
        XCTAssertEqual(disabledAutoCorrectChips.map(\.text), ["dont", "don't"])
        XCTAssertTrue(disabledAutoCorrectChips.allSatisfy { !$0.isPrimaryPick })

        // All-caps prefix completion
        let upperChips = EnglishWordPredictor.buildChips(
            for: "TOMOR",
            completions: ["tomorrow"],
            guesses: [],
            isMisspelled: false,
            autoCorrectionEnabled: true,
            maxChips: 5
        )
        XCTAssertEqual(upperChips.map(\.text), ["TOMOR", "TOMORROW"])
        XCTAssertTrue(upperChips.allSatisfy { !$0.isPrimaryPick })

        // No candidates -> literal chip only, not highlighted as auto-correctable
        let literalOnly = EnglishWordPredictor.buildChips(
            for: "xyz",
            completions: [],
            guesses: [],
            isMisspelled: true,
            autoCorrectionEnabled: true
        )
        XCTAssertEqual(literalOnly.count, 1)
        XCTAssertEqual(literalOnly[0].text, "xyz")
        XCTAssertTrue(literalOnly[0].isLiteral)
        XCTAssertFalse(literalOnly[0].isPrimaryPick)
    }

    func testPrimaryAutoCorrectionAndBoundaryPunctuation() {
        XCTAssertEqual(
            EnglishWordPredictor.primaryAutoCorrection(
                for: "teh",
                guesses: ["the", "tea"],
                isMisspelled: true,
                autoCorrectionEnabled: true
            ),
            "the"
        )
        XCTAssertEqual(
            EnglishWordPredictor.primaryAutoCorrection(
                for: "Dont",
                guesses: ["don't"],
                isMisspelled: true,
                autoCorrectionEnabled: true
            ),
            "Don't"
        )
        XCTAssertEqual(
            EnglishWordPredictor.primaryAutoCorrection(
                for: "DONT",
                guesses: ["don't"],
                isMisspelled: true,
                autoCorrectionEnabled: true
            ),
            "DON'T"
        )
        // Valid word or disabled auto-correction returns nil
        XCTAssertNil(
            EnglishWordPredictor.primaryAutoCorrection(
                for: "in",
                guesses: ["inn"],
                isMisspelled: false,
                autoCorrectionEnabled: true
            )
        )
        XCTAssertNil(
            EnglishWordPredictor.primaryAutoCorrection(
                for: "teh",
                guesses: ["the"],
                isMisspelled: true,
                autoCorrectionEnabled: false
            )
        )
        // Identical lowercased guess is skipped
        XCTAssertNil(
            EnglishWordPredictor.primaryAutoCorrection(
                for: "iPhone",
                guesses: ["iphone"],
                isMisspelled: true,
                autoCorrectionEnabled: true
            )
        )

        for punct in [".", ",", "?", "!", ":", ";", ")", "]", "}", "\""] {
            XCTAssertTrue(EnglishWordPredictor.isAutoCorrectBoundaryPunctuation(punct), "\(punct) should trigger boundary autocorrect")
        }
        for nonPunct in ["a", "Z", "'", "\u{2019}", " ", "-", "5", "\n", "..", ""] {
            XCTAssertFalse(EnglishWordPredictor.isAutoCorrectBoundaryPunctuation(nonPunct), "\(nonPunct) should not be boundary punctuation")
        }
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

    func testReplaceActiveWordWithPunctuationAndReturnDelimiters() {
        let punctSink = EnglishMockDocumentSink("I dont")
        XCTAssertTrue(EnglishWordPredictor.replaceActiveWord(with: "don't", trailingText: ".", in: punctSink))
        XCTAssertEqual(punctSink.text, "I don't.")

        let returnSink = EnglishMockDocumentSink("This is teh")
        XCTAssertTrue(EnglishWordPredictor.replaceActiveWord(with: "the", trailingText: "\n", in: returnSink))
        XCTAssertEqual(returnSink.text, "This is the\n")
    }

    // MARK: - Auto-correct revert state machine and suppression

    func testAutoCorrectRevertRestoresOriginalWordAndSuppressesRecorrection() {
        let sink = EnglishMockDocumentSink("I teh")
        var state = EnglishAutoCorrectState()

        // Space auto-correction: "teh" -> "the "
        XCTAssertTrue(EnglishWordPredictor.replaceActiveWord(with: "the", trailingText: " ", in: sink))
        XCTAssertEqual(sink.text, "I the ")
        state.recordAutoCorrection(originalWord: "teh", replacementWord: "the", trailingDelimiter: " ")
        XCTAssertEqual(
            state.pendingRevert,
            EnglishAutoCorrectRevertRecord(originalWord: "teh", replacementWord: "the", trailingDelimiter: " ")
        )

        // Immediate Backspace or Undo chip reverts "the " back to "teh" at the word boundary
        let reverted = state.revert(in: sink)
        XCTAssertEqual(reverted?.originalWord, "teh")
        XCTAssertEqual(sink.text, "I teh")
        XCTAssertEqual(sink.cursorOffset, sink.text.count)
        XCTAssertNil(state.pendingRevert)
        XCTAssertTrue(state.isSuppressed(word: "teh"))
        XCTAssertTrue(state.isSuppressed(word: "Teh"))
        XCTAssertFalse(state.isSuppressed(word: "other"))

        // Second revert is a no-op
        XCTAssertNil(state.revert(in: sink))
        XCTAssertEqual(sink.text, "I teh")

        // Editing to a different word clears suppression
        state.clearSuppressionIfWordChanged(activeWord: "teh")
        XCTAssertTrue(state.isSuppressed(word: "teh"))
        state.clearSuppressionIfWordChanged(activeWord: "tehr")
        XCTAssertFalse(state.isSuppressed(word: "teh"))
    }

    func testAutoCorrectRevertWorksForPunctuationReturnAndNilContext() {
        // Punctuation revert
        let punctSink = EnglishMockDocumentSink("I dont")
        var state = EnglishAutoCorrectState()
        XCTAssertTrue(EnglishWordPredictor.replaceActiveWord(with: "don't", trailingText: "?", in: punctSink))
        XCTAssertEqual(punctSink.text, "I don't?")
        state.recordAutoCorrection(originalWord: "dont", replacementWord: "don't", trailingDelimiter: "?")
        XCTAssertNotNil(state.revert(in: punctSink))
        XCTAssertEqual(punctSink.text, "I dont")
        XCTAssertTrue(state.isSuppressed(word: "dont"))

        // Return revert
        let returnSink = EnglishMockDocumentSink("Hello teh")
        XCTAssertTrue(EnglishWordPredictor.replaceActiveWord(with: "the", trailingText: "\n", in: returnSink))
        XCTAssertEqual(returnSink.text, "Hello the\n")
        state.recordAutoCorrection(originalWord: "teh", replacementWord: "the", trailingDelimiter: "\n")
        XCTAssertNotNil(state.revert(in: returnSink))
        XCTAssertEqual(returnSink.text, "Hello teh")

        // Suffix mismatch does not corrupt document and clears pendingRevert
        let mismatchSink = EnglishMockDocumentSink("Something else ")
        state.recordAutoCorrection(originalWord: "teh", replacementWord: "the", trailingDelimiter: " ")
        XCTAssertNil(state.revert(in: mismatchSink))
        XCTAssertEqual(mismatchSink.text, "Something else ")
        XCTAssertNil(state.pendingRevert)

        // Nil context fallback
        let nilContextSink = EnglishMockDocumentSink("I the ")
        nilContextSink.returnNilContext = true
        state.recordAutoCorrection(originalWord: "teh", replacementWord: "the", trailingDelimiter: " ")
        XCTAssertNotNil(state.revert(in: nilContextSink))
        XCTAssertEqual(nilContextSink.text, "I teh")
    }

    func testAutoCorrectStateClearsOnExplicitInvalidation() {
        var state = EnglishAutoCorrectState()
        state.recordAutoCorrection(originalWord: "teh", replacementWord: "the", trailingDelimiter: " ")
        state.clearRevert()
        XCTAssertNil(state.pendingRevert)

        let sink = EnglishMockDocumentSink("I the ")
        state.recordAutoCorrection(originalWord: "teh", replacementWord: "the", trailingDelimiter: " ")
        _ = state.revert(in: sink)
        XCTAssertTrue(state.isSuppressed(word: "teh"))
        state.clearAll()
        XCTAssertNil(state.pendingRevert)
        XCTAssertFalse(state.isSuppressed(word: "teh"))
    }

    func testDoubleSpacePeriodPreservedAfterEnglishAutoCorrection() {
        let ergonomics = InputErgonomicsController(preferredLanguageMode: .english)
        ergonomics.applyProfile(InputFieldProfile(autocapitalizationType: .sentences), isFocusTransition: true)
        let sink = EnglishMockDocumentSink("This is teh")

        // First Space: replace active word without trailing space, then let ergonomics handle Space
        XCTAssertTrue(EnglishWordPredictor.replaceActiveWord(with: "the", trailingText: "", in: sink))
        XCTAssertFalse(ergonomics.handleSpace(in: sink, now: 1.00))
        XCTAssertEqual(sink.text, "This is the ")

        // Second Space within 500 ms converts trailing space to ". " and shifts next character
        XCTAssertTrue(ergonomics.handleSpace(in: sink, now: 1.30))
        XCTAssertEqual(sink.text, "This is the. ")
        XCTAssertEqual(ergonomics.recommendedShift(contextBeforeInput: sink.documentContextBeforeInput), .shifted)
    }
}
