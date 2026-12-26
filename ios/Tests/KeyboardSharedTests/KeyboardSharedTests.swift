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
}
