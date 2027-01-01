import CoreGraphics
import Foundation
import SwiftUI
import XCTest
import KeyboardShared
import NepaliKeyboardTLM

final class KeyboardSharedTests: XCTestCase {
    private func allKeys(in rows: [KeyboardRowDef]) -> [KeyboardKeyDef] {
        rows.flatMap(\.keys)
    }

    func testQwertyTopRowDigitAlternatesAndDevanagariToggle() {
        let asciiDigits = ["1", "2", "3", "4", "5", "6", "7", "8", "9", "0"]
        let devDigits = ["१", "२", "३", "४", "५", "६", "७", "८", "९", "०"]

        let nepaliAsciiRows = KeyboardLayoutCatalog.rows(
            page: .qwerty,
            shift: .lower,
            isRomanizedNepali: true,
            showGlobeKey: true,
            devanagariNumerals: false
        )
        let topAscii = nepaliAsciiRows[0].keys
        XCTAssertEqual(topAscii.count, 10)
        for (index, key) in topAscii.enumerated() {
            XCTAssertEqual(key.alternates, [asciiDigits[index], devDigits[index]])
        }

        let nepaliDevRows = KeyboardLayoutCatalog.rows(
            page: .qwerty,
            shift: .shifted,
            isRomanizedNepali: true,
            showGlobeKey: true,
            devanagariNumerals: true
        )
        let topDev = nepaliDevRows[0].keys
        XCTAssertEqual(topDev.count, 10)
        for (index, key) in topDev.enumerated() {
            XCTAssertEqual(key.alternates, [devDigits[index], asciiDigits[index]])
        }

        let englishRows = KeyboardLayoutCatalog.rows(
            page: .qwerty,
            shift: .lower,
            isRomanizedNepali: false,
            showGlobeKey: true,
            devanagariNumerals: true
        )
        let topEnglish = englishRows[0].keys
        for (index, key) in topEnglish.enumerated() {
            XCTAssertEqual(key.alternates, [asciiDigits[index]])
        }
    }

    func testBottomRowPunctuationAlternates() {
        let nepaliRows = KeyboardLayoutCatalog.rows(
            page: .qwerty,
            shift: .lower,
            isRomanizedNepali: true,
            showGlobeKey: true
        )
        let nepaliBottom = nepaliRows[3].keys
        let dandaKey = nepaliBottom.first { $0.id == "period" }
        XCTAssertEqual(dandaKey?.label, "।")
        XCTAssertEqual(dandaKey?.alternates, [".", "॥", "?", "!", "…"])

        let commaKey = nepaliBottom.first { $0.id == "comma" }
        XCTAssertEqual(commaKey?.label, ",")
        XCTAssertEqual(commaKey?.alternates, [";", ":", "।", "…"])

        let englishRows = KeyboardLayoutCatalog.rows(
            page: .qwerty,
            shift: .lower,
            isRomanizedNepali: false,
            showGlobeKey: false
        )
        let englishBottom = englishRows[3].keys
        let periodKey = englishBottom.first { $0.id == "period" }
        XCTAssertEqual(periodKey?.label, ".")
        XCTAssertEqual(periodKey?.alternates, ["?", "!", "…", "।"])
    }

    func testNumbersRowsSwitchBetweenAsciiAndDevanagariDigitsAndExposeCurrencyAlternates() {
        let asciiDigits = ["1", "2", "3", "4", "5", "6", "7", "8", "9", "0"]
        let devDigits = ["१", "२", "३", "४", "५", "६", "७", "८", "९", "०"]

        let asciiNumRows = KeyboardLayoutCatalog.rows(
            page: .numbers,
            shift: .lower,
            isRomanizedNepali: true,
            showGlobeKey: true,
            devanagariNumerals: false
        )
        XCTAssertEqual(asciiNumRows[0].keys.map(\.label), asciiDigits)
        for (index, key) in asciiNumRows[0].keys.enumerated() {
            XCTAssertEqual(key.alternates, [devDigits[index]])
        }

        let devNumRows = KeyboardLayoutCatalog.rows(
            page: .numbers,
            shift: .lower,
            isRomanizedNepali: true,
            showGlobeKey: true,
            devanagariNumerals: true
        )
        XCTAssertEqual(devNumRows[0].keys.map(\.label), devDigits)
        for (index, key) in devNumRows[0].keys.enumerated() {
            XCTAssertEqual(key.alternates, [asciiDigits[index]])
        }

        let englishNumRows = KeyboardLayoutCatalog.rows(
            page: .numbers,
            shift: .lower,
            isRomanizedNepali: false,
            showGlobeKey: true,
            devanagariNumerals: true
        )
        XCTAssertEqual(englishNumRows[0].keys.map(\.label), asciiDigits)

        let dollarKey = allKeys(in: asciiNumRows).first { $0.label == "$" }
        XCTAssertNotNil(dollarKey)
        XCTAssertEqual(dollarKey?.alternates, ["रू", "₹", "€", "£", "¥", "¢"])
    }

    func testSymbolsRowsIncludeNepaliSymbolsAndSpokenLabels() {
        let rows = KeyboardLayoutCatalog.rows(
            page: .symbols,
            shift: .lower,
            isRomanizedNepali: true,
            showGlobeKey: true
        )
        let labels = Set(allKeys(in: rows).map(\.label))
        let requiredSymbols = ["रू", "₹", "॥", "<", ">"]
        for symbol in requiredSymbols {
            XCTAssertTrue(labels.contains(symbol), "Expected symbolsRows to contain \(symbol)")
            let spoken = KeyboardLayoutCatalog.spokenLabel(for: symbol)
            XCTAssertFalse(spoken.isEmpty, "Expected non-empty spoken label for \(symbol)")
            XCTAssertNotEqual(spoken, symbol, "Expected descriptive spoken label for \(symbol)")
        }

        for digit in ["०", "१", "२", "३", "४", "५", "६", "७", "८", "९"] {
            let spoken = KeyboardLayoutCatalog.spokenLabel(for: digit)
            XCTAssertFalse(spoken.isEmpty)
            XCTAssertNotEqual(spoken, digit)
        }
        XCTAssertEqual(KeyboardLayoutCatalog.spokenLabel(for: "…"), "Ellipsis")
    }

    func testAlternateTrayGeometryClampsInsideContainerAndMapsSelection() {
        let containerWidth: CGFloat = 312

        // Left edge key ("q")
        let leftTray = AlternateTrayGeometry(
            keyMinX: 0,
            keyWidth: 27,
            containerWidth: containerWidth,
            cellCount: 2,
            idealCellWidth: 42
        )
        XCTAssertGreaterThanOrEqual(leftTray.trayMinX, 0)
        XCTAssertLessThanOrEqual(leftTray.trayMinX + leftTray.trayWidth, containerWidth)
        XCTAssertEqual(leftTray.selectedIndex(forLocalX: leftTray.localOffsetX + 10), 0)
        XCTAssertEqual(leftTray.selectedIndex(forLocalX: leftTray.localOffsetX + leftTray.trayWidth - 10), 1)

        // Right edge key ("p")
        let rightTray = AlternateTrayGeometry(
            keyMinX: 285,
            keyWidth: 27,
            containerWidth: containerWidth,
            cellCount: 2,
            idealCellWidth: 42
        )
        XCTAssertGreaterThanOrEqual(rightTray.trayMinX, 0)
        XCTAssertLessThanOrEqual(rightTray.trayMinX + rightTray.trayWidth, containerWidth + 0.001)

        // Right-side punctuation key ("।") with 5 alternates
        let dandaTray = AlternateTrayGeometry(
            keyMinX: 215,
            keyWidth: 28,
            containerWidth: containerWidth,
            cellCount: 5,
            idealCellWidth: 42
        )
        XCTAssertGreaterThanOrEqual(dandaTray.trayMinX, 0)
        XCTAssertLessThanOrEqual(dandaTray.trayMinX + dandaTray.trayWidth, containerWidth + 0.001)
        XCTAssertEqual(dandaTray.selectedIndex(forLocalX: -1000), 0)
        XCTAssertEqual(dandaTray.selectedIndex(forLocalX: 1000), 4)

        // Narrow container with 6 currency alternates on "$"
        let narrowTray = AlternateTrayGeometry(
            keyMinX: 60,
            keyWidth: 24,
            containerWidth: 240,
            cellCount: 6,
            idealCellWidth: 42
        )
        XCTAssertGreaterThanOrEqual(narrowTray.trayMinX, 0)
        XCTAssertLessThanOrEqual(narrowTray.trayMinX + narrowTray.trayWidth, 240 + 0.001)
    }

    func testKeyboardPreferencesPersistsAndReloadsDevanagariNumerals() {
        let suiteName = "np.com.nepalikeyboard.tests.\(UUID().uuidString)"
        guard let defaults = UserDefaults(suiteName: suiteName) else {
            XCTFail("Failed to create isolated UserDefaults suite")
            return
        }
        defer {
            defaults.removePersistentDomain(forName: suiteName)
        }

        let first = KeyboardPreferences(defaults: defaults)
        XCTAssertFalse(first.devanagariNumerals, "devanagariNumerals should default to false")

        first.devanagariNumerals = true
        XCTAssertTrue(defaults.bool(forKey: KeyboardPreferences.devanagariNumeralsKey))

        let second = KeyboardPreferences(defaults: defaults)
        XCTAssertTrue(second.devanagariNumerals, "Second instance should read persisted true value")

        first.devanagariNumerals = false
        second.reload()
        XCTAssertFalse(second.devanagariNumerals, "reload() should sync updated value from defaults")
    }

    func testTraditionalDevanagariUnshiftedAndShiftedRowsWithHalantaAndAlternates() {
        let unshifted = KeyboardLayoutCatalog.rows(
            page: .devanagari,
            shift: .lower,
            languageMode: .traditionalDevanagari,
            showGlobeKey: true
        )
        XCTAssertEqual(unshifted.count, 4)
        XCTAssertEqual(unshifted[0].keys.map(\.label), ["त्र", "ध", "भ", "च", "त", "थ", "ग", "ष", "य", "उ"])
        XCTAssertEqual(unshifted[1].keys.map(\.label), ["ब", "क", "म", "ा", "न", "ज", "व", "प", "ि"])
        XCTAssertTrue(unshifted[1].hasHalfKeyInset)
        XCTAssertEqual(
            unshifted[2].keys.dropFirst().dropLast().map(\.label),
            ["श", "ह", "अ", "ख", "द", "ल", "ः"]
        )

        // Every Devanagari character key exposes its shifted or related alternate for long-press trays
        for row in unshifted.prefix(3) {
            for key in row.keys where !key.isFunction {
                XCTAssertFalse(key.alternates.isEmpty, "Expected alternates for Devanagari key \(key.label)")
            }
        }
        XCTAssertEqual(unshifted[0].keys[0].alternates.first, "त्त")
        XCTAssertEqual(unshifted[1].keys[1].alternates.first, "ङ्क")
        XCTAssertEqual(unshifted[2].keys[7].alternates.first, "्")

        // Shifted and CapsLock layers expose shifted Nepali Traditional characters, vowels, and halanta
        for activeShift in [ShiftState.shifted, .capsLock] {
            let shifted = KeyboardLayoutCatalog.rows(
                page: .devanagari,
                shift: activeShift,
                languageMode: .traditionalDevanagari,
                showGlobeKey: true
            )
            XCTAssertEqual(shifted[0].keys.map(\.label), ["त्त", "ड्ढ", "ऐ", "द्व", "ट्ट", "ठ्ठ", "ऊ", "क्ष", "इ", "ए"])
            XCTAssertEqual(shifted[1].keys.map(\.label), ["आ", "ङ्क", "ङ्ग", "ँ", "द्द", "झ", "ो", "फ", "ी"])
            XCTAssertEqual(
                shifted[2].keys.dropFirst().dropLast().map(\.label),
                ["क्क", "ह्य", "ऋ", "ॐ", "ौ", "द्य", "्"]
            )
            XCTAssertTrue(shifted[2].keys.first?.isActive == true)
            XCTAssertEqual(shifted[2].keys[7].label, "्")
            XCTAssertEqual(KeyboardLayoutCatalog.spokenLabel(for: "्"), "Devanagari halanta")
        }
    }

    func testThreeStateBottomRowLabelsAndDevanagariPageReturn() {
        let romanRows = KeyboardLayoutCatalog.rows(
            page: .qwerty,
            shift: .lower,
            languageMode: .romanizedNepali,
            showGlobeKey: true
        )
        XCTAssertEqual(romanRows[3].keys.first { $0.id == "lang" }?.label, "ने")
        XCTAssertEqual(romanRows[3].keys.first { $0.id == "space" }?.label, "नेपाली")
        XCTAssertEqual(romanRows[3].keys.first { $0.id == "period" }?.label, "।")

        let tradRows = KeyboardLayoutCatalog.rows(
            page: .devanagari,
            shift: .lower,
            languageMode: .traditionalDevanagari,
            showGlobeKey: true
        )
        let tradLang = tradRows[3].keys.first { $0.id == "lang" }
        XCTAssertEqual(tradLang?.label, "क")
        XCTAssertEqual(tradLang?.isActive, true)
        XCTAssertEqual(tradRows[3].keys.first { $0.id == "space" }?.label, "नेपाली (परम्परागत)")
        XCTAssertEqual(tradRows[3].keys.first { $0.id == "period" }?.label, "।")

        let engRows = KeyboardLayoutCatalog.rows(
            page: .qwerty,
            shift: .lower,
            languageMode: .english,
            showGlobeKey: true
        )
        XCTAssertEqual(engRows[3].keys.first { $0.id == "lang" }?.label, "EN")
        XCTAssertEqual(engRows[3].keys.first { $0.id == "space" }?.label, "English")
        XCTAssertEqual(engRows[3].keys.first { $0.id == "period" }?.label, ".")

        // Returning to letters from numbers/symbols restores .devanagari in Traditional mode and respects Devanagari numerals
        let devDigits = ["१", "२", "३", "४", "५", "६", "७", "८", "९", "०"]
        let tradNumRows = KeyboardLayoutCatalog.rows(
            page: .numbers,
            shift: .lower,
            languageMode: .traditionalDevanagari,
            showGlobeKey: true,
            devanagariNumerals: true
        )
        XCTAssertEqual(tradNumRows[0].keys.map(\.label), devDigits)
        XCTAssertEqual(tradNumRows[3].keys.first?.action, .switchPage(.devanagari))

        let tradSymRows = KeyboardLayoutCatalog.rows(
            page: .symbols,
            shift: .lower,
            languageMode: .traditionalDevanagari,
            showGlobeKey: true
        )
        XCTAssertEqual(tradSymRows[3].keys.first?.action, .switchPage(.devanagari))
    }

    func testKeyboardThemePaletteExposesCanonicalPressedTokens() {
        for theme in KeyboardTheme.allCases {
            for scheme in [ColorScheme.light, ColorScheme.dark] {
                let palette = theme.palette(for: scheme)
                XCTAssertNotEqual(palette.keyFacePressed, palette.keyFace, "Pressed letter key should differ from idle key for \(theme) (\(scheme))")
                XCTAssertNotEqual(palette.actionKeyFacePressed, palette.actionKeyFace, "Pressed action key should differ from idle action key for \(theme) (\(scheme))")
            }
        }
    }

    func testTextEditingPageReturnsNoKeyGridRows() {
        let rows = KeyboardLayoutCatalog.rows(
            page: .textEditing,
            shift: .lower,
            isRomanizedNepali: true,
            showGlobeKey: true
        )
        XCTAssertTrue(rows.isEmpty, "textEditing page should render TextEditingPanelView instead of key grid rows")
    }

    func testAlternateKeysExposeCornerHintAndVoiceOverHintWhileNonAlternateKeysOmitThem() {
        let pagesToCheck: [(KeyboardPage, InputLanguageMode)] = [
            (.qwerty, .romanizedNepali),
            (.qwerty, .english),
            (.devanagari, .traditionalDevanagari),
            (.numbers, .traditionalDevanagari),
            (.symbols, .traditionalDevanagari),
        ]

        for (page, mode) in pagesToCheck {
            let rows = KeyboardLayoutCatalog.rows(
                page: page,
                shift: .lower,
                languageMode: mode,
                showGlobeKey: true
            )
            for key in allKeys(in: rows) {
                if key.alternates.isEmpty {
                    XCTAssertNil(key.hintLabel, "Expected nil hintLabel for \(key.id) on \(page)")
                    XCTAssertNil(key.accessibilityHint, "Expected nil accessibilityHint for \(key.id) on \(page)")
                } else {
                    XCTAssertEqual(key.hintLabel, key.alternates.first, "Expected corner hint to match first alternate for \(key.id) on \(page)")
                    XCTAssertNotNil(key.accessibilityHint, "Expected VoiceOver accessibilityHint for \(key.id) on \(page)")
                }
            }
        }
    }

    func testReturnKeyAccessibilityLabelAndModeLettersButtonLabel() {
        let defaultRows = KeyboardLayoutCatalog.rows(
            page: .qwerty,
            shift: .lower,
            languageMode: .romanizedNepali,
            showGlobeKey: true,
            returnKey: .default
        )
        let defaultReturn = allKeys(in: defaultRows).first { $0.id == "return" }
        XCTAssertEqual(defaultReturn?.label, "↵")
        XCTAssertEqual(defaultReturn?.accessibilityLabel, "Return")

        let searchRows = KeyboardLayoutCatalog.rows(
            page: .qwerty,
            shift: .lower,
            languageMode: .romanizedNepali,
            showGlobeKey: true,
            returnKey: InputReturnKeyType.search.descriptor
        )
        let searchReturn = allKeys(in: searchRows).first { $0.id == "return" }
        XCTAssertEqual(searchReturn?.label, "Search")
        XCTAssertEqual(searchReturn?.accessibilityLabel, "Search")

        for page in [KeyboardPage.numbers, .symbols] {
            let tradRows = KeyboardLayoutCatalog.rows(
                page: page,
                shift: .lower,
                languageMode: .traditionalDevanagari,
                showGlobeKey: true
            )
            XCTAssertEqual(tradRows[3].keys.first?.label, "कखग")

            let romanRows = KeyboardLayoutCatalog.rows(
                page: page,
                shift: .lower,
                languageMode: .romanizedNepali,
                showGlobeKey: true
            )
            XCTAssertEqual(romanRows[3].keys.first?.label, "ABC")

            let engRows = KeyboardLayoutCatalog.rows(
                page: page,
                shift: .lower,
                languageMode: .english,
                showGlobeKey: true
            )
            XCTAssertEqual(engRows[3].keys.first?.label, "ABC")
        }
    }
}
