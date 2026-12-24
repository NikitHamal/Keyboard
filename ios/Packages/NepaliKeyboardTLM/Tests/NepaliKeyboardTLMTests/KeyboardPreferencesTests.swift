import Foundation
import XCTest
@testable import NepaliKeyboardTLM

final class KeyboardPreferencesTests: XCTestCase {
    private var suiteName: String!
    private var isolatedDefaults: UserDefaults!

    override func setUp() {
        super.setUp()
        suiteName = "np.com.nepalikeyboard.tests.\(UUID().uuidString)"
        isolatedDefaults = UserDefaults(suiteName: suiteName)!
        isolatedDefaults.removePersistentDomain(forName: suiteName)
    }

    override func tearDown() {
        if let suiteName {
            isolatedDefaults?.removePersistentDomain(forName: suiteName)
        }
        isolatedDefaults = nil
        suiteName = nil
        super.tearDown()
    }

    func testDefaultsWhenStoreIsEmpty() {
        let prefs = KeyboardPreferences(defaults: isolatedDefaults)
        XCTAssertEqual(prefs.theme, .system)
        XCTAssertTrue(prefs.joinPadayog)
        XCTAssertTrue(prefs.chatKeepEnabled)
        XCTAssertTrue(prefs.hapticsEnabled)
    }

    func testWriteAndReadBackAllFourSettingsAcrossRestart() {
        let writer = KeyboardPreferences(defaults: isolatedDefaults)
        writer.theme = .parchment
        writer.joinPadayog = false
        writer.chatKeepEnabled = false
        writer.hapticsEnabled = false

        // Simulate a fresh extension process reading from the same persistent store.
        let reader = KeyboardPreferences(defaults: isolatedDefaults)
        XCTAssertEqual(reader.theme, .parchment)
        XCTAssertFalse(reader.joinPadayog)
        XCTAssertFalse(reader.chatKeepEnabled)
        XCTAssertFalse(reader.hapticsEnabled)

        // Toggle back to verify both boolean states persist cleanly.
        reader.theme = .dark
        reader.joinPadayog = true
        reader.chatKeepEnabled = true
        reader.hapticsEnabled = true

        let secondReader = KeyboardPreferences(defaults: isolatedDefaults)
        XCTAssertEqual(secondReader.theme, .dark)
        XCTAssertTrue(secondReader.joinPadayog)
        XCTAssertTrue(secondReader.chatKeepEnabled)
        XCTAssertTrue(secondReader.hapticsEnabled)
    }

    func testReloadReflectsUpdatedStoreValuesForAllFourSettings() {
        let prefs = KeyboardPreferences(defaults: isolatedDefaults)
        XCTAssertEqual(prefs.theme, .system)
        XCTAssertTrue(prefs.joinPadayog)
        XCTAssertTrue(prefs.chatKeepEnabled)
        XCTAssertTrue(prefs.hapticsEnabled)

        isolatedDefaults.set(KeyboardTheme.light.rawValue, forKey: KeyboardPreferences.themeKey)
        isolatedDefaults.set(false, forKey: KeyboardPreferences.padayogKey)
        isolatedDefaults.set(false, forKey: KeyboardPreferences.chatKeepKey)
        isolatedDefaults.set(false, forKey: KeyboardPreferences.hapticsKey)

        prefs.reload()

        XCTAssertEqual(prefs.theme, .light)
        XCTAssertFalse(prefs.joinPadayog)
        XCTAssertFalse(prefs.chatKeepEnabled)
        XCTAssertFalse(prefs.hapticsEnabled)
    }

    func testResolvedDefaultsUsesStandardWhenFullAccessIsOff() {
        let resolved = KeyboardPreferences.resolvedDefaults(hasFullAccess: false)
        XCTAssertTrue(resolved === UserDefaults.standard)

        let shared = KeyboardPreferences.sharedDefaults(hasFullAccess: false)
        XCTAssertTrue(shared === UserDefaults.standard)
    }

    func testInvalidStoredThemeFallsBackToSystem() {
        isolatedDefaults.set("nonexistent_theme", forKey: KeyboardPreferences.themeKey)
        let prefs = KeyboardPreferences(defaults: isolatedDefaults)
        XCTAssertEqual(prefs.theme, .system)
    }

    func testRecentEmojisPersistDeduplicateCapAndReload() {
        let writer = KeyboardPreferences(defaults: isolatedDefaults)
        XCTAssertTrue(writer.recentEmojis.isEmpty)

        writer.recordRecentEmoji("😀")
        writer.recordRecentEmoji("🙏")
        writer.recordRecentEmoji("😀")
        XCTAssertEqual(writer.recentEmojis, ["😀", "🙏"])

        let reader = KeyboardPreferences(defaults: isolatedDefaults)
        XCTAssertEqual(reader.recentEmojis, ["😀", "🙏"])

        for index in 0..<40 {
            writer.recordRecentEmoji("e\(index)")
        }
        XCTAssertEqual(writer.recentEmojis.count, KeyboardPreferences.maxRecentEmojis)
        XCTAssertEqual(writer.recentEmojis.first, "e39")

        reader.reload()
        XCTAssertEqual(reader.recentEmojis.count, KeyboardPreferences.maxRecentEmojis)
        XCTAssertEqual(reader.recentEmojis.first, "e39")
    }
}
