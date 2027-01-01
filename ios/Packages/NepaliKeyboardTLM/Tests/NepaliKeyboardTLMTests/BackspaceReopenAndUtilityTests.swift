import Foundation
import XCTest
@testable import NepaliKeyboardTLM

/// Scalar-based mock of `UITextDocumentProxy` implementing `TextDocumentSink`
/// with optional nil-context, host truncation, and active selection simulation.
private final class ReopenMockDocumentSink: TextDocumentSink {
    var text: String = ""
    var simulateNilContext: Bool = false
    var truncatedContextScalarLimit: Int? = nil
    var simulatedSelectedText: String? = nil

    var documentContextBeforeInput: String? {
        if simulateNilContext { return nil }
        if let limit = truncatedContextScalarLimit, text.unicodeScalars.count > limit {
            let view = text.unicodeScalars
            let start = view.index(view.endIndex, offsetBy: -limit)
            return String(view[start..<view.endIndex])
        }
        return text
    }

    var selectedText: String? {
        simulatedSelectedText
    }

    func insertText(_ newText: String) {
        text.append(newText)
    }

    func deleteBackward() {
        if let sel = simulatedSelectedText, !sel.isEmpty {
            simulatedSelectedText = nil
            return
        }
        var scalars = text.unicodeScalars
        guard !scalars.isEmpty else { return }
        scalars.removeLast()
        text = String(scalars)
    }
}

final class BackspaceReopenAndUtilityTests: XCTestCase {

    // MARK: - 1. Backspace Reopen in RomanComposer

    func testBackspaceAfterSpaceReopensRomanizedWordAndEditsOneRomanLetter() {
        let sink = ReopenMockDocumentSink()
        let composer = RomanComposer()

        for ch in ["n", "e", "p", "a", "l"] {
            composer.typeRomanLetter(ch, into: sink)
        }
        composer.applySuggestion(
            TlmSuggestion(words: ["नेपाल", "नेपल"], joins: [false, false]),
            keepsLatin: false,
            forBuffer: "nepal",
            in: sink
        )
        XCTAssertEqual(sink.text, "नेपाल")

        // Simulate KeyboardViewController.handleSpace(): commitPrimary(trailing: "") then insert " "
        composer.commitPrimary(trailing: "", in: sink)
        sink.insertText(" ")
        XCTAssertEqual(sink.text, "नेपाल ")
        XCTAssertFalse(composer.isComposing)

        // First Backspace: deletes trailing space, reopens "nepal" with displayedText "नेपाल"
        let reopened = composer.handleBackspace(in: sink)
        XCTAssertTrue(reopened)
        XCTAssertTrue(composer.isComposing)
        XCTAssertEqual(sink.text, "नेपाल")
        XCTAssertEqual(composer.romanBuffer, "nepal")
        XCTAssertEqual(composer.displayedText, "नेपाल")
        XCTAssertEqual(composer.chips.map(\.text), ["nepal", "नेपाल"])

        // Second Backspace: deletes one Roman letter ('l'), replacing Devanagari preview with "nepa"
        let needsRefresh = composer.handleBackspace(in: sink)
        XCTAssertTrue(needsRefresh)
        XCTAssertEqual(composer.romanBuffer, "nepa")
        XCTAssertEqual(composer.displayedText, "nepa")
        XCTAssertEqual(sink.text, "nepa")

        // Applying a fresh suggestion updates the field in place
        composer.applySuggestion(
            TlmSuggestion(words: ["नेपा"], joins: [false]),
            keepsLatin: false,
            forBuffer: "nepa",
            in: sink
        )
        XCTAssertEqual(sink.text, "नेपा")
    }

    func testBackspaceAfterChipTapReopensOriginalRomanBuffer() {
        let sink = ReopenMockDocumentSink()
        let composer = RomanComposer()

        for ch in ["n", "a", "m", "a", "s", "t", "e"] {
            composer.typeRomanLetter(ch, into: sink)
        }
        composer.applySuggestion(
            TlmSuggestion(words: ["नमस्ते", "नमश्ते"], joins: [false, false]),
            keepsLatin: false,
            forBuffer: "namaste",
            in: sink
        )
        let altChip = composer.chips.first { $0.text == "नमश्ते" }!
        composer.commitChip(altChip, appendSpace: true, in: sink)
        XCTAssertEqual(sink.text, "नमश्ते ")
        XCTAssertFalse(composer.isComposing)

        // Tapping Backspace reverts the commit, restoring "namaste" and the original suggestion chips
        XCTAssertFalse(composer.handleBackspace(in: sink))
        XCTAssertEqual(sink.text, "नमस्ते")
        XCTAssertEqual(composer.romanBuffer, "namaste")
        XCTAssertEqual(composer.displayedText, "नमस्ते")
        XCTAssertEqual(composer.chips.map(\.text), ["namaste", "नमस्ते", "नमश्ते"])
    }

    func testBackspaceAfterLiteralKeepLatinCommitReopensAsLiteralPrimary() {
        let sink = ReopenMockDocumentSink()
        let composer = RomanComposer()

        for ch in ["o", "k"] {
            composer.typeRomanLetter(ch, into: sink)
        }
        composer.applySuggestion(
            TlmSuggestion(words: ["ओके"], joins: [false]),
            keepsLatin: true,
            forBuffer: "ok",
            in: sink
        )
        composer.commitPrimary(trailing: " ", in: sink)
        XCTAssertEqual(sink.text, "ok ")

        XCTAssertFalse(composer.handleBackspace(in: sink))
        XCTAssertEqual(composer.romanBuffer, "ok")
        XCTAssertEqual(composer.displayedText, "ok")
        XCTAssertTrue(composer.keepsLatinCurrent)
        XCTAssertTrue(composer.chips[0].isLiteral)
        XCTAssertTrue(composer.chips[0].isPrimaryPick)
    }

    func testContinuousBackspaceRepeatDisablesReopen() {
        let sink = ReopenMockDocumentSink()
        let composer = RomanComposer()

        for ch in ["g", "h", "a", "r"] {
            composer.typeRomanLetter(ch, into: sink)
        }
        composer.applySuggestion(
            TlmSuggestion(words: ["घर"], joins: [false]),
            keepsLatin: false,
            forBuffer: "ghar",
            in: sink
        )
        composer.commitPrimary(trailing: " ", in: sink)
        XCTAssertEqual(sink.text, "घर ")

        // Hold-to-delete passes allowReopen: false
        XCTAssertFalse(composer.handleBackspace(in: sink, allowReopen: false))
        XCTAssertFalse(composer.isComposing)
        XCTAssertEqual(sink.text, "घर")

        // Next repeat tick deletes raw Devanagari scalar without reopening
        XCTAssertFalse(composer.handleBackspace(in: sink, allowReopen: false))
        XCTAssertFalse(composer.isComposing)
        XCTAssertEqual(sink.text, "घ")
    }

    func testPadayogCommitReopensJoinedSuffixCleanly() {
        let sink = ReopenMockDocumentSink()
        let composer = RomanComposer()
        composer.joinPadayog = true

        // Commit "नेपाल "
        for ch in ["n", "e", "p", "a", "l"] {
            composer.typeRomanLetter(ch, into: sink)
        }
        composer.applySuggestion(
            TlmSuggestion(words: ["नेपाल"], joins: [false]),
            keepsLatin: false,
            forBuffer: "nepal",
            in: sink
        )
        composer.commitPrimary(trailing: " ", in: sink)
        XCTAssertEqual(sink.text, "नेपाल ")

        // Type "ma" and commit with Padayog join -> "नेपालमा "
        for ch in ["m", "a"] {
            composer.typeRomanLetter(ch, into: sink)
        }
        composer.applySuggestion(
            TlmSuggestion(words: ["मा"], joins: [true]),
            keepsLatin: false,
            forBuffer: "ma",
            in: sink
        )
        composer.commitPrimary(trailing: " ", in: sink)
        XCTAssertEqual(sink.text, "नेपालमा ")

        // Tap Backspace once: reverts Padayog join, restoring space and reopening "मा" ("ma")
        XCTAssertFalse(composer.handleBackspace(in: sink))
        XCTAssertEqual(sink.text, "नेपाल मा")
        XCTAssertEqual(composer.romanBuffer, "ma")
        XCTAssertEqual(composer.displayedText, "मा")
        XCTAssertEqual(composer.leftContext(from: sink), "नेपाल ")

        // Tap Backspace again: deletes 'a', leaving "नेपाल m"
        XCTAssertTrue(composer.handleBackspace(in: sink))
        XCTAssertEqual(composer.romanBuffer, "m")
        XCTAssertEqual(sink.text, "नेपाल m")

        // Tap Backspace again: clears "m", leaving "नेपाल "
        XCTAssertFalse(composer.handleBackspace(in: sink))
        XCTAssertFalse(composer.isComposing)
        XCTAssertEqual(sink.text, "नेपाल ")
    }

    func testResetStateAndCursorMoveClearCommitHistory() {
        let sink = ReopenMockDocumentSink()
        let composer = RomanComposer()

        for ch in ["n", "e", "p", "a", "l"] {
            composer.typeRomanLetter(ch, into: sink)
        }
        composer.applySuggestion(
            TlmSuggestion(words: ["नेपाल"], joins: [false]),
            keepsLatin: false,
            forBuffer: "nepal",
            in: sink
        )
        composer.commitPrimary(trailing: " ", in: sink)
        XCTAssertEqual(sink.text, "नेपाल ")

        // External caret change / script switch / secure-field entry calls resetState()
        composer.resetState()
        XCTAssertFalse(composer.handleBackspace(in: sink))
        XCTAssertFalse(composer.isComposing)
        XCTAssertEqual(sink.text, "नेपाल")
    }

    func testNilTruncatedAndSelectedContextFallbackSafelyOnBackspace() {
        // 1. Nil documentContextBeforeInput -> plain deleteBackward, no crash/corruption
        let nilSink = ReopenMockDocumentSink()
        let composer1 = RomanComposer()
        for ch in ["k", "a"] { composer1.typeRomanLetter(ch, into: nilSink) }
        composer1.applySuggestion(TlmSuggestion(words: ["क"], joins: [false]), keepsLatin: false, forBuffer: "ka", in: nilSink)
        composer1.commitPrimary(trailing: " ", in: nilSink)
        nilSink.simulateNilContext = true
        XCTAssertFalse(composer1.handleBackspace(in: nilSink))
        XCTAssertFalse(composer1.isComposing)
        XCTAssertEqual(nilSink.text, "क")

        // 2. Truncated context too short to contain the committed word -> no false reopen
        let truncSink = ReopenMockDocumentSink()
        let composer2 = RomanComposer()
        for ch in ["n", "e", "p", "a", "l"] { composer2.typeRomanLetter(ch, into: truncSink) }
        composer2.applySuggestion(TlmSuggestion(words: ["नेपाल"], joins: [false]), keepsLatin: false, forBuffer: "nepal", in: truncSink)
        composer2.commitPrimary(trailing: " ", in: truncSink)
        truncSink.truncatedContextScalarLimit = 2
        XCTAssertFalse(composer2.handleBackspace(in: truncSink))
        XCTAssertFalse(composer2.isComposing)
        XCTAssertEqual(truncSink.text, "नेपाल")

        // 3. Active text selection -> deletes selection without reopening
        let selSink = ReopenMockDocumentSink()
        let composer3 = RomanComposer()
        for ch in ["k", "a"] { composer3.typeRomanLetter(ch, into: selSink) }
        composer3.applySuggestion(TlmSuggestion(words: ["क"], joins: [false]), keepsLatin: false, forBuffer: "ka", in: selSink)
        composer3.commitPrimary(trailing: " ", in: selSink)
        selSink.simulatedSelectedText = " "
        XCTAssertFalse(composer3.handleBackspace(in: selSink))
        XCTAssertFalse(composer3.isComposing)
    }

    func testRecentCommitsStackRespectsLIFOAndSixteenEntryCap() {
        let sink = ReopenMockDocumentSink()
        let composer = RomanComposer()

        // Commit 18 words -> oldest 2 evicted, newest 16 retained
        for i in 1...18 {
            let word = "w\(i)"
            composer.typeRomanLetter("a", into: sink)
            composer.applySuggestion(TlmSuggestion(words: [word], joins: [false]), keepsLatin: false, forBuffer: "a", in: sink)
            composer.commitPrimary(trailing: " ", in: sink)
        }
        // Reopen w18 via immediate commit revert (saved suggestion restored -> no async refresh),
        // delete it completely, then reopen w17 via recentCommits stack
        XCTAssertFalse(composer.handleBackspace(in: sink))
        XCTAssertTrue(composer.isComposing)
        XCTAssertEqual(composer.displayedText, "w18")
        XCTAssertFalse(composer.handleBackspace(in: sink)) // deletes 'a' -> clears w18
        XCTAssertTrue(sink.text.hasSuffix("w17 "))

        XCTAssertTrue(composer.handleBackspace(in: sink))
        XCTAssertEqual(composer.displayedText, "w17")
    }

    // MARK: - 2. Bikram Sambat Calendar

    func testBikramSambatConvertsKnownAnchorsAndLeapYears() {
        // Epoch anchor: BS 2000-01-01 == AD 1943-04-14
        XCTAssertEqual(
            BikramSambatCalendar.fromGregorian(year: 1943, month: 4, day: 14),
            BikramSambatCalendar.BsDate(year: 2000, month: 1, day: 1)
        )
        // Leap year 2020 (BS 2077-01-01 == AD 2020-04-13)
        XCTAssertEqual(
            BikramSambatCalendar.fromGregorian(year: 2020, month: 4, day: 13),
            BikramSambatCalendar.BsDate(year: 2077, month: 1, day: 1)
        )
        // Day before BS 2077-01-01 is Chaitra 30, 2076
        XCTAssertEqual(
            BikramSambatCalendar.fromGregorian(year: 2020, month: 4, day: 12),
            BikramSambatCalendar.BsDate(year: 2076, month: 12, day: 30)
        )
        // Leap year 2024 (BS 2081-01-01 == AD 2024-04-13)
        XCTAssertEqual(
            BikramSambatCalendar.fromGregorian(year: 2024, month: 4, day: 13),
            BikramSambatCalendar.BsDate(year: 2081, month: 1, day: 1)
        )
        // Leap day AD 2024-02-29 -> Falgun 17, 2080 BS
        XCTAssertEqual(
            BikramSambatCalendar.fromGregorian(year: 2024, month: 2, day: 29),
            BikramSambatCalendar.BsDate(year: 2080, month: 11, day: 17)
        )
        // BS 2082-01-01 == AD 2025-04-14
        XCTAssertEqual(
            BikramSambatCalendar.fromGregorian(year: 2025, month: 4, day: 14),
            BikramSambatCalendar.BsDate(year: 2082, month: 1, day: 1)
        )
        // BS 2083-01-01 == AD 2026-04-14
        XCTAssertEqual(
            BikramSambatCalendar.fromGregorian(year: 2026, month: 4, day: 14),
            BikramSambatCalendar.BsDate(year: 2083, month: 1, day: 1)
        )
        // Leap year 2028 (BS 2085-01-01 == AD 2028-04-13)
        XCTAssertEqual(
            BikramSambatCalendar.fromGregorian(year: 2028, month: 4, day: 13),
            BikramSambatCalendar.BsDate(year: 2085, month: 1, day: 1)
        )
    }

    func testBikramSambatHandlesMonthBoundariesAndOutOfRangeDates() {
        // BS 2083 Ashadh (month 3) has 32 days
        XCTAssertEqual(BikramSambatCalendar.daysInMonth(year: 2083, month: 3), 32)
        XCTAssertEqual(
            BikramSambatCalendar.fromGregorian(year: 2026, month: 6, day: 15),
            BikramSambatCalendar.BsDate(year: 2083, month: 3, day: 1)
        )
        XCTAssertEqual(
            BikramSambatCalendar.fromGregorian(year: 2026, month: 7, day: 16),
            BikramSambatCalendar.BsDate(year: 2083, month: 3, day: 32)
        )
        XCTAssertEqual(
            BikramSambatCalendar.fromGregorian(year: 2026, month: 7, day: 17),
            BikramSambatCalendar.BsDate(year: 2083, month: 4, day: 1)
        )
        // Upper boundary: last day of BS 2090 (Chaitra 30, 2090 == AD 2034-04-13)
        XCTAssertEqual(
            BikramSambatCalendar.fromGregorian(year: 2034, month: 4, day: 13),
            BikramSambatCalendar.BsDate(year: 2090, month: 12, day: 30)
        )
        // Out of range returns nil
        XCTAssertNil(BikramSambatCalendar.fromGregorian(year: 1943, month: 4, day: 13))
        XCTAssertNil(BikramSambatCalendar.fromGregorian(year: 2034, month: 4, day: 14))
        XCTAssertNil(BikramSambatCalendar.fromGregorian(year: 2040, month: 1, day: 1))
        XCTAssertEqual(BikramSambatCalendar.daysInMonth(year: 1999, month: 1), 0)
        XCTAssertEqual(BikramSambatCalendar.daysInMonth(year: 2091, month: 1), 0)
    }

    // MARK: - 3. Nepali Number Words (Cheque Formatting)

    func testNepaliNumberWordsFormatsLakhCroreArabAndPaisa() {
        XCTAssertEqual(NepaliNumberWords.formatEnglishCheque(rupees: 5_000), "Five Thousand Rupees Only")
        XCTAssertEqual(NepaliNumberWords.formatNepaliCheque(rupees: 5_000), "पाँच हजार रुपैयाँ मात्र")

        XCTAssertEqual(
            NepaliNumberWords.formatEnglishCheque(rupees: 125_000),
            "One Lakh Twenty Five Thousand Rupees Only"
        )
        XCTAssertEqual(
            NepaliNumberWords.formatNepaliCheque(rupees: 125_000),
            "एक लाख पच्चीस हजार रुपैयाँ मात्र"
        )

        XCTAssertEqual(
            NepaliNumberWords.formatEnglishCheque(rupees: 1_02_03_405),
            "One Crore Two Lakh Three Thousand Four Hundred Five Rupees Only"
        )
        XCTAssertEqual(
            NepaliNumberWords.formatNepaliCheque(rupees: 1_02_03_405),
            "एक करोड दुई लाख तीन हजार चार सय पाँच रुपैयाँ मात्र"
        )

        XCTAssertEqual(
            NepaliNumberWords.formatEnglishCheque(rupees: 2_00_00_00_000),
            "Two Arab Rupees Only"
        )
        XCTAssertEqual(
            NepaliNumberWords.formatNepaliCheque(rupees: 2_00_00_00_000),
            "दुई अर्ब रुपैयाँ मात्र"
        )

        XCTAssertEqual(NepaliNumberWords.formatEnglishCheque(rupees: 1), "One Rupee Only")
        XCTAssertEqual(NepaliNumberWords.formatEnglishCheque(rupees: 0), "Zero Rupees Only")
        XCTAssertEqual(NepaliNumberWords.formatNepaliCheque(rupees: 0), "शून्य रुपैयाँ मात्र")

        XCTAssertEqual(
            NepaliNumberWords.formatEnglishCheque(rupees: 5_000, paisa: 50),
            "Five Thousand Rupees and Fifty Paisa Only"
        )
        XCTAssertEqual(
            NepaliNumberWords.formatNepaliCheque(rupees: 5_000, paisa: 50),
            "पाँच हजार रुपैयाँ पचास पैसा मात्र"
        )
        XCTAssertEqual(
            NepaliNumberWords.formatEnglishCheque(rupees: 0, paisa: 75),
            "Seventy Five Paisa Only"
        )

        // Bounds
        XCTAssertNil(NepaliNumberWords.formatEnglishCheque(rupees: -1))
        XCTAssertNil(NepaliNumberWords.formatEnglishCheque(rupees: NepaliNumberWords.maxRupees + 1))
        XCTAssertNil(NepaliNumberWords.formatEnglishCheque(rupees: 10, paisa: 100))
    }

    // MARK: - 4. Nepali Land Converter (Hilly & Terai)

    func testLandUnitMathMatchesOfficialSurveyConstants() {
        let ropani = NepaliLandConverter.convert(amount: 1.0, unit: .ropani)
        XCTAssertNotNil(ropani)
        XCTAssertEqual(ropani?.formatSqFt(devanagariDigits: false), "5,476 sq ft")
        XCTAssertEqual(ropani?.formatSqM(devanagariDigits: false), "508.74 sq m")

        let fourAana = NepaliLandConverter.convert(amount: 4.0, unit: .aana)
        XCTAssertEqual(fourAana?.formatSqFt(devanagariDigits: false), "1,369 sq ft")
        XCTAssertEqual(fourAana?.formatSqFt(devanagariDigits: true), "१,३६९ sq ft")
        XCTAssertEqual(fourAana?.formatSqM(devanagariDigits: false), "127.18 sq m")

        let fiveAana = NepaliLandConverter.convert(amount: 5.0, unit: .aana)
        XCTAssertEqual(fiveAana?.formatSqFt(devanagariDigits: false), "1,711.25 sq ft")
        XCTAssertEqual(fiveAana?.formatSqM(devanagariDigits: false), "158.98 sq m")

        let onePaisa = NepaliLandConverter.convert(amount: 1.0, unit: .paisa)
        XCTAssertEqual(onePaisa?.formatSqFt(devanagariDigits: false), "85.56 sq ft")

        let oneDaam = NepaliLandConverter.convert(amount: 1.0, unit: .daam)
        XCTAssertEqual(oneDaam?.formatSqFt(devanagariDigits: false), "21.39 sq ft")

        let oneBigha = NepaliLandConverter.convert(amount: 1.0, unit: .bigha)
        XCTAssertEqual(oneBigha?.formatSqFt(devanagariDigits: false), "72,900 sq ft")
        XCTAssertEqual(oneBigha?.formatSqM(devanagariDigits: false), "6,772.63 sq m")

        let twoKattha = NepaliLandConverter.convert(amount: 2.0, unit: .kattha)
        XCTAssertEqual(twoKattha?.formatSqFt(devanagariDigits: false), "7,290 sq ft")
        XCTAssertEqual(twoKattha?.formatSqM(devanagariDigits: false), "677.26 sq m")

        let oneDhur = NepaliLandConverter.convert(amount: 1.0, unit: .dhur)
        XCTAssertEqual(oneDhur?.formatSqFt(devanagariDigits: false), "182.25 sq ft")

        // Invalid inputs
        XCTAssertNil(NepaliLandConverter.convert(amount: 0.0, unit: .aana))
        XCTAssertNil(NepaliLandConverter.convert(amount: -2.0, unit: .ropani))
        XCTAssertNil(NepaliLandConverter.convert(amount: Double.nan, unit: .ropani))
        XCTAssertNil(NepaliLandConverter.convert(amount: 1_000_001.0, unit: .ropani))
    }

    // MARK: - 5. UtilityEngine Matching & Merging

    func testUtilityEngineDateCurrencyAndLandTriggers() {
        let fixedToday = { GregorianDate(year: 2026, month: 4, day: 14) } // BS 2083-01-01

        // Date triggers (Romanized + Devanagari + digit preference)
        let aajaAscii = UtilityEngine.match(buffer: "aaja", leftContext: "", devanagariDigits: false, todayProvider: fixedToday)
        XCTAssertEqual(aajaAscii.count, 1)
        XCTAssertTrue(aajaAscii[0].isUtility)
        XCTAssertEqual(aajaAscii[0].text, "2083 वैशाख 1")
        XCTAssertEqual(aajaAscii[0].replaceLeftScalars, 0)

        let bholi = UtilityEngine.match(buffer: "bholi", leftContext: "", devanagariDigits: false, todayProvider: fixedToday)
        XCTAssertEqual(bholi.first?.text, "2083 वैशाख 2")

        let hijo = UtilityEngine.match(buffer: "hijo", leftContext: "", devanagariDigits: false, todayProvider: fixedToday)
        XCTAssertEqual(hijo.first?.text, "2082 चैत 30")

        let devDate = UtilityEngine.match(buffer: "", leftContext: "नमस्ते आज", devanagariDigits: true, todayProvider: fixedToday)
        XCTAssertEqual(devDate.first?.text, "२०८३ वैशाख १")
        XCTAssertEqual(devDate.first?.replaceLeftScalars, "आज".unicodeScalars.count)

        // Currency triggers (rs, npr, रु + paisa + guards)
        let rs5000 = UtilityEngine.match(buffer: "", leftContext: "pay rs 5000", devanagariDigits: false)
        XCTAssertEqual(rs5000.count, 2)
        XCTAssertEqual(rs5000[0].text, "Five Thousand Rupees Only")
        XCTAssertEqual(rs5000[1].text, "पाँच हजार रुपैयाँ मात्र")
        XCTAssertEqual(rs5000[0].replaceLeftScalars, "rs 5000".unicodeScalars.count)

        let nprPaisa = UtilityEngine.match(buffer: "", leftContext: "npr 1,25,000.5", devanagariDigits: false)
        XCTAssertEqual(nprPaisa.first?.text, "One Lakh Twenty Five Thousand Rupees and Fifty Paisa Only")
        XCTAssertEqual(nprPaisa.first?.replaceLeftScalars, "npr 1,25,000.5".unicodeScalars.count)

        let ruDev = UtilityEngine.match(buffer: "", leftContext: "जम्मा रु. ५०००", devanagariDigits: true)
        XCTAssertEqual(ruDev.count, 2)
        XCTAssertEqual(ruDev[0].text, "पाँच हजार रुपैयाँ मात्र")
        XCTAssertEqual(ruDev[1].text, "Five Thousand Rupees Only")
        XCTAssertEqual(ruDev[0].replaceLeftScalars, "रु. ५०००".unicodeScalars.count)

        XCTAssertTrue(UtilityEngine.match(buffer: "", leftContext: "cars 5000", devanagariDigits: false).isEmpty)
        XCTAssertTrue(UtilityEngine.match(buffer: "", leftContext: "rs 5000 ", devanagariDigits: false).isEmpty)

        // Land triggers (composing + non-composing + word boundary)
        let fiveAana = UtilityEngine.match(buffer: "aana", leftContext: "malai 5 ", devanagariDigits: false)
        XCTAssertEqual(fiveAana.count, 2)
        XCTAssertEqual(fiveAana[0].text, "1,711.25 sq ft")
        XCTAssertEqual(fiveAana[1].text, "158.98 sq m")
        XCTAssertEqual(fiveAana[0].replaceLeftScalars, "5 ".unicodeScalars.count)

        let twoKattha = UtilityEngine.match(buffer: "", leftContext: "जग्गा २ कठ्ठा", devanagariDigits: true)
        XCTAssertEqual(twoKattha.count, 2)
        XCTAssertEqual(twoKattha[0].text, "७,२९० sq ft")
        XCTAssertEqual(twoKattha[1].text, "६७७.२६ sq m")
        XCTAssertEqual(twoKattha[0].replaceLeftScalars, "२ कठ्ठा".unicodeScalars.count)

        XCTAssertTrue(UtilityEngine.match(buffer: "aana", leftContext: "x5 ", devanagariDigits: false).isEmpty)
    }

    func testMergeUtilityChipsKeepsLiteralAndPrimaryFirst() {
        let base = [
            CandidateChip(text: "aaja", isLiteral: true, isPrimaryPick: false, joinPrev: false),
            CandidateChip(text: "आज", isLiteral: false, isPrimaryPick: true, joinPrev: false),
            CandidateChip(text: "आजा", isLiteral: false, isPrimaryPick: false, joinPrev: false),
        ]
        let utilities = UtilityEngine.match(
            buffer: "aaja",
            leftContext: "",
            devanagariDigits: false,
            todayProvider: { GregorianDate(year: 2026, month: 4, day: 14) }
        )
        let merged = UtilityEngine.mergeUtilityChips(base: base, utilities: utilities)
        XCTAssertEqual(merged.map(\.text), ["aaja", "आज", "2083 वैशाख 1", "आजा"])
        XCTAssertTrue(merged[2].isUtility)
    }

    // MARK: - 6. Utility Chip Replacement via RomanComposer.commitUtilityChip

    func testCommitUtilityChipReplacesComposingPreviewAndLeftScalars() {
        let sink = ReopenMockDocumentSink()
        let composer = RomanComposer()

        // Left context: "malai 5 "
        sink.insertText("malai 5 ")
        // Composing Romanized word: "aana" -> preview "आना"
        for ch in ["a", "a", "n", "a"] {
            composer.typeRomanLetter(ch, into: sink)
        }
        composer.applySuggestion(
            TlmSuggestion(words: ["आना"], joins: [false]),
            keepsLatin: false,
            forBuffer: "aana",
            in: sink
        )
        XCTAssertEqual(sink.text, "malai 5 आना")

        let chips = UtilityEngine.match(
            buffer: composer.romanBuffer,
            leftContext: composer.leftContext(from: sink),
            devanagariDigits: false
        )
        XCTAssertEqual(chips.count, 2)
        composer.commitUtilityChip(chips[0], appendSpace: true, in: sink)
        XCTAssertEqual(sink.text, "malai 1,711.25 sq ft ")
        XCTAssertFalse(composer.isComposing)

        // Backspace after utility chip should NOT reopen "aana"
        XCTAssertFalse(composer.handleBackspace(in: sink))
        XCTAssertFalse(composer.isComposing)
        XCTAssertEqual(sink.text, "malai 1,711.25 sq ft")
    }

    func testCommitUtilityChipReplacesNonComposingDevanagariAndCurrencySpans() {
        // Traditional Devanagari / non-composing land trigger
        let sink1 = ReopenMockDocumentSink()
        let composer1 = RomanComposer()
        sink1.insertText("जग्गा २ कठ्ठा")
        let landChips = UtilityEngine.match(buffer: "", leftContext: sink1.text, devanagariDigits: true)
        XCTAssertEqual(landChips.count, 2)
        composer1.commitUtilityChip(landChips[0], appendSpace: true, in: sink1)
        XCTAssertEqual(sink1.text, "जग्गा ७,२९० sq ft ")

        // English / Romanized numbers page currency trigger
        let sink2 = ReopenMockDocumentSink()
        let composer2 = RomanComposer()
        sink2.insertText("pay rs 5000")
        let rsChips = UtilityEngine.match(buffer: "", leftContext: sink2.text, devanagariDigits: false)
        XCTAssertEqual(rsChips.count, 2)
        composer2.commitUtilityChip(rsChips[0], appendSpace: true, in: sink2)
        XCTAssertEqual(sink2.text, "pay Five Thousand Rupees Only ")
    }
}
