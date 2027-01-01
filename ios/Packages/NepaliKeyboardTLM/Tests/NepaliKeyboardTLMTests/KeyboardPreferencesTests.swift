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
        XCTAssertTrue(prefs.autoCorrectionEnabled)
    }

    func testWriteAndReadBackAllFourSettingsAcrossRestart() {
        let writer = KeyboardPreferences(defaults: isolatedDefaults)
        writer.theme = .parchment
        writer.joinPadayog = false
        writer.chatKeepEnabled = false
        writer.hapticsEnabled = false
        writer.autoCorrectionEnabled = false

        // Simulate a fresh extension process reading from the same persistent store.
        let reader = KeyboardPreferences(defaults: isolatedDefaults)
        XCTAssertEqual(reader.theme, .parchment)
        XCTAssertFalse(reader.joinPadayog)
        XCTAssertFalse(reader.chatKeepEnabled)
        XCTAssertFalse(reader.hapticsEnabled)
        XCTAssertFalse(reader.autoCorrectionEnabled)

        // Toggle back to verify both boolean states persist cleanly.
        reader.theme = .dark
        reader.joinPadayog = true
        reader.chatKeepEnabled = true
        reader.hapticsEnabled = true
        reader.autoCorrectionEnabled = true

        let secondReader = KeyboardPreferences(defaults: isolatedDefaults)
        XCTAssertEqual(secondReader.theme, .dark)
        XCTAssertTrue(secondReader.joinPadayog)
        XCTAssertTrue(secondReader.chatKeepEnabled)
        XCTAssertTrue(secondReader.hapticsEnabled)
        XCTAssertTrue(secondReader.autoCorrectionEnabled)
    }

    func testReloadReflectsUpdatedStoreValuesForAllFourSettings() {
        let prefs = KeyboardPreferences(defaults: isolatedDefaults)
        XCTAssertEqual(prefs.theme, .system)
        XCTAssertTrue(prefs.joinPadayog)
        XCTAssertTrue(prefs.chatKeepEnabled)
        XCTAssertTrue(prefs.hapticsEnabled)
        XCTAssertTrue(prefs.autoCorrectionEnabled)

        isolatedDefaults.set(KeyboardTheme.light.rawValue, forKey: KeyboardPreferences.themeKey)
        isolatedDefaults.set(false, forKey: KeyboardPreferences.padayogKey)
        isolatedDefaults.set(false, forKey: KeyboardPreferences.chatKeepKey)
        isolatedDefaults.set(false, forKey: KeyboardPreferences.hapticsKey)
        isolatedDefaults.set(false, forKey: KeyboardPreferences.autoCorrectionKey)

        prefs.reload()

        XCTAssertEqual(prefs.theme, .light)
        XCTAssertFalse(prefs.joinPadayog)
        XCTAssertFalse(prefs.chatKeepEnabled)
        XCTAssertFalse(prefs.hapticsEnabled)
        XCTAssertFalse(prefs.autoCorrectionEnabled)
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

    func testDefaultLanguageModePersistsReloadsAndFallsBack() {
        let writer = KeyboardPreferences(defaults: isolatedDefaults)
        XCTAssertEqual(writer.defaultLanguageMode, .romanizedNepali)

        writer.defaultLanguageMode = .traditionalDevanagari
        XCTAssertEqual(
            isolatedDefaults.string(forKey: KeyboardPreferences.defaultLanguageModeKey),
            InputLanguageMode.traditionalDevanagari.rawValue
        )

        let reader = KeyboardPreferences(defaults: isolatedDefaults)
        XCTAssertEqual(reader.defaultLanguageMode, .traditionalDevanagari)

        isolatedDefaults.set(InputLanguageMode.english.rawValue, forKey: KeyboardPreferences.defaultLanguageModeKey)
        reader.reload()
        XCTAssertEqual(reader.defaultLanguageMode, .english)

        isolatedDefaults.set("invalid_mode", forKey: KeyboardPreferences.defaultLanguageModeKey)
        reader.reload()
        XCTAssertEqual(reader.defaultLanguageMode, .romanizedNepali)
    }

    func testReloadReusesCachedDefaultsWhenHasFullAccessIsUnchanged() {
        let groupSuiteName = "np.com.nepalikeyboard.tests.group.\(UUID().uuidString)"
        let groupDefaults = UserDefaults(suiteName: groupSuiteName)!
        groupDefaults.removePersistentDomain(forName: groupSuiteName)
        defer { groupDefaults.removePersistentDomain(forName: groupSuiteName) }

        let standardDefaults = isolatedDefaults!
        var resolveCount = 0
        let prefs = KeyboardPreferences(hasFullAccess: false) { hasFullAccess in
            resolveCount += 1
            return hasFullAccess ? groupDefaults : standardDefaults
        }

        XCTAssertEqual(resolveCount, 1)
        XCTAssertTrue(prefs.activeDefaults === isolatedDefaults)

        // Repeated reloads with the same hasFullAccess flag must reuse the cached UserDefaults.
        isolatedDefaults.set(KeyboardTheme.parchment.rawValue, forKey: KeyboardPreferences.themeKey)
        for _ in 0..<10 {
            prefs.reload(hasFullAccess: false)
        }
        XCTAssertEqual(resolveCount, 1)
        XCTAssertTrue(prefs.activeDefaults === isolatedDefaults)
        XCTAssertEqual(prefs.theme, .parchment)

        // Switching hasFullAccess re-resolves once and switches to the App Group store.
        groupDefaults.set(KeyboardTheme.dark.rawValue, forKey: KeyboardPreferences.themeKey)
        groupDefaults.set(false, forKey: KeyboardPreferences.autoCorrectionKey)
        prefs.reload(hasFullAccess: true)
        XCTAssertEqual(resolveCount, 2)
        XCTAssertTrue(prefs.activeDefaults === groupDefaults)
        XCTAssertEqual(prefs.theme, .dark)
        XCTAssertFalse(prefs.autoCorrectionEnabled)

        // Repeated reloads with hasFullAccess == true reuse the cached App Group store.
        for _ in 0..<10 {
            prefs.reload(hasFullAccess: true)
        }
        XCTAssertEqual(resolveCount, 2)
        XCTAssertTrue(prefs.activeDefaults === groupDefaults)

        // Switching back to hasFullAccess == false re-resolves once.
        prefs.reload(hasFullAccess: false)
        XCTAssertEqual(resolveCount, 3)
        XCTAssertTrue(prefs.activeDefaults === isolatedDefaults)
        XCTAssertEqual(prefs.theme, .parchment)
        XCTAssertTrue(prefs.autoCorrectionEnabled)
    }

    func testExplicitDefaultsInjectionIgnoresFullAccessReloads() {
        let prefs = KeyboardPreferences(defaults: isolatedDefaults)
        prefs.reload(hasFullAccess: true)
        XCTAssertTrue(prefs.activeDefaults === isolatedDefaults)
        prefs.reload(hasFullAccess: false)
        XCTAssertTrue(prefs.activeDefaults === isolatedDefaults)
    }

    func testReloadWithDefaultResolverReusesCachedInstance() {
        let prefs = KeyboardPreferences(hasFullAccess: true)
        let initialDefaults = prefs.activeDefaults
        for _ in 0..<5 {
            prefs.reload(hasFullAccess: true)
        }
        XCTAssertTrue(prefs.activeDefaults === initialDefaults)
    }
}
