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

    func testAllSevenPreferencesAndRecentEmojisSurviveFalseToTrueAndTrueToFalseTransitions() {
        let groupSuiteName = "np.com.nepalikeyboard.tests.migration.group.\(UUID().uuidString)"
        let groupDefaults = UserDefaults(suiteName: groupSuiteName)!
        groupDefaults.removePersistentDomain(forName: groupSuiteName)
        defer { groupDefaults.removePersistentDomain(forName: groupSuiteName) }

        let standardDefaults = isolatedDefaults!
        let resolver: (Bool) -> UserDefaults = { hasFullAccess in
            hasFullAccess ? groupDefaults : standardDefaults
        }

        // Start with Full Access disabled and customize all seven preferences + recent emojis.
        let prefs = KeyboardPreferences(
            hasFullAccess: false,
            localDefaults: standardDefaults,
            defaultsResolver: resolver
        )
        prefs.theme = .parchment
        prefs.joinPadayog = false
        prefs.chatKeepEnabled = false
        prefs.hapticsEnabled = false
        prefs.devanagariNumerals = true
        prefs.defaultLanguageMode = .traditionalDevanagari
        prefs.recordRecentEmoji("🙏")
        prefs.recordRecentEmoji("🇳🇵")
        prefs.recordRecentEmoji("❤️")

        // App Group store must remain untouched while Full Access is false.
        XCTAssertNil(groupDefaults.object(forKey: KeyboardPreferences.themeKey))
        XCTAssertNil(groupDefaults.object(forKey: KeyboardPreferences.recentEmojisKey))

        // Transition false -> true via reload: all seven preferences + recent emojis migrate.
        prefs.reload(hasFullAccess: true)
        XCTAssertTrue(prefs.activeDefaults === groupDefaults)
        XCTAssertEqual(prefs.theme, .parchment)
        XCTAssertFalse(prefs.joinPadayog)
        XCTAssertFalse(prefs.chatKeepEnabled)
        XCTAssertFalse(prefs.hapticsEnabled)
        XCTAssertTrue(prefs.devanagariNumerals)
        XCTAssertEqual(prefs.defaultLanguageMode, .traditionalDevanagari)
        XCTAssertEqual(prefs.recentEmojis, ["❤️", "🇳🇵", "🙏"])

        // Simulated extension restart with Full Access enabled reads migrated values from App Group.
        let restartedWithFullAccess = KeyboardPreferences(
            hasFullAccess: true,
            localDefaults: standardDefaults,
            defaultsResolver: resolver
        )
        XCTAssertEqual(restartedWithFullAccess.theme, .parchment)
        XCTAssertFalse(restartedWithFullAccess.joinPadayog)
        XCTAssertFalse(restartedWithFullAccess.chatKeepEnabled)
        XCTAssertFalse(restartedWithFullAccess.hapticsEnabled)
        XCTAssertTrue(restartedWithFullAccess.devanagariNumerals)
        XCTAssertEqual(restartedWithFullAccess.defaultLanguageMode, .traditionalDevanagari)
        XCTAssertEqual(restartedWithFullAccess.recentEmojis, ["❤️", "🇳🇵", "🙏"])

        // Mutate all seven preferences while Full Access is enabled (must mirror to standardDefaults).
        restartedWithFullAccess.theme = .dark
        restartedWithFullAccess.joinPadayog = true
        restartedWithFullAccess.chatKeepEnabled = true
        restartedWithFullAccess.hapticsEnabled = true
        restartedWithFullAccess.devanagariNumerals = false
        restartedWithFullAccess.defaultLanguageMode = .english
        restartedWithFullAccess.recordRecentEmoji("🔥")

        // Transition true -> false via reload: mirrored values survive revocation.
        restartedWithFullAccess.reload(hasFullAccess: false)
        XCTAssertTrue(restartedWithFullAccess.activeDefaults === standardDefaults)
        XCTAssertEqual(restartedWithFullAccess.theme, .dark)
        XCTAssertTrue(restartedWithFullAccess.joinPadayog)
        XCTAssertTrue(restartedWithFullAccess.chatKeepEnabled)
        XCTAssertTrue(restartedWithFullAccess.hapticsEnabled)
        XCTAssertFalse(restartedWithFullAccess.devanagariNumerals)
        XCTAssertEqual(restartedWithFullAccess.defaultLanguageMode, .english)
        XCTAssertEqual(restartedWithFullAccess.recentEmojis, ["🔥", "❤️", "🇳🇵", "🙏"])

        // Simulated extension restart with Full Access disabled reads mirrored values from standardDefaults.
        let restartedWithoutFullAccess = KeyboardPreferences(
            hasFullAccess: false,
            localDefaults: standardDefaults,
            defaultsResolver: resolver
        )
        XCTAssertEqual(restartedWithoutFullAccess.theme, .dark)
        XCTAssertTrue(restartedWithoutFullAccess.joinPadayog)
        XCTAssertTrue(restartedWithoutFullAccess.chatKeepEnabled)
        XCTAssertTrue(restartedWithoutFullAccess.hapticsEnabled)
        XCTAssertFalse(restartedWithoutFullAccess.devanagariNumerals)
        XCTAssertEqual(restartedWithoutFullAccess.defaultLanguageMode, .english)
        XCTAssertEqual(restartedWithoutFullAccess.recentEmojis, ["🔥", "❤️", "🇳🇵", "🙏"])
    }

    func testInitializationMigratesLocalPreferencesAndMergesRecentEmojisOnFullAccessEnable() {
        let groupSuiteName = "np.com.nepalikeyboard.tests.initmigration.group.\(UUID().uuidString)"
        let groupDefaults = UserDefaults(suiteName: groupSuiteName)!
        groupDefaults.removePersistentDomain(forName: groupSuiteName)
        defer { groupDefaults.removePersistentDomain(forName: groupSuiteName) }

        let standardDefaults = isolatedDefaults!
        let resolver: (Bool) -> UserDefaults = { hasFullAccess in
            hasFullAccess ? groupDefaults : standardDefaults
        }

        // Pre-populate groupDefaults with some recent emojis and localDefaults with user choices.
        let groupEmojis = (1...20).map { "G\($0)" }
        groupDefaults.set(groupEmojis, forKey: KeyboardPreferences.recentEmojisKey)

        let localPrefs = KeyboardPreferences(
            hasFullAccess: false,
            localDefaults: standardDefaults,
            defaultsResolver: resolver
        )
        localPrefs.theme = .light
        localPrefs.joinPadayog = false
        localPrefs.chatKeepEnabled = false
        localPrefs.hapticsEnabled = false
        localPrefs.devanagariNumerals = true
        localPrefs.defaultLanguageMode = .english
        // Include overlapping and new emojis exceeding maxRecentEmojis when combined.
        for idx in (1...18).reversed() {
            localPrefs.recordRecentEmoji("L\(idx)")
        }
        localPrefs.recordRecentEmoji("G1")

        // Simulate extension restarting directly with hasFullAccess == true.
        let fullAccessPrefs = KeyboardPreferences(
            hasFullAccess: true,
            localDefaults: standardDefaults,
            defaultsResolver: resolver
        )
        XCTAssertEqual(fullAccessPrefs.theme, .light)
        XCTAssertFalse(fullAccessPrefs.joinPadayog)
        XCTAssertFalse(fullAccessPrefs.chatKeepEnabled)
        XCTAssertFalse(fullAccessPrefs.hapticsEnabled)
        XCTAssertTrue(fullAccessPrefs.devanagariNumerals)
        XCTAssertEqual(fullAccessPrefs.defaultLanguageMode, .english)

        // Merged recent emojis deduplicate "G1", keep local recents first, preserve group items, and cap at maxRecentEmojis.
        XCTAssertEqual(fullAccessPrefs.recentEmojis.count, KeyboardPreferences.maxRecentEmojis)
        XCTAssertEqual(fullAccessPrefs.recentEmojis.first, "G1")
        XCTAssertEqual(Set(fullAccessPrefs.recentEmojis).count, KeyboardPreferences.maxRecentEmojis)
        XCTAssertTrue(fullAccessPrefs.recentEmojis.contains("L1"))
        XCTAssertTrue(fullAccessPrefs.recentEmojis.contains("L18"))
        XCTAssertTrue(fullAccessPrefs.recentEmojis.contains("G2"))

        // Subsequent edit while Full Access is off, followed by re-enabling Full Access, preserves the local edit.
        fullAccessPrefs.reload(hasFullAccess: false)
        fullAccessPrefs.theme = .parchment
        fullAccessPrefs.devanagariNumerals = false

        let reenabledPrefs = KeyboardPreferences(
            hasFullAccess: true,
            localDefaults: standardDefaults,
            defaultsResolver: resolver
        )
        XCTAssertEqual(reenabledPrefs.theme, .parchment)
        XCTAssertFalse(reenabledPrefs.devanagariNumerals)
    }

    func testSwipeDeleteEnabledDefaultsToTruePersistsAndReloads() {
        let writer = KeyboardPreferences(defaults: isolatedDefaults)
        XCTAssertTrue(writer.swipeDeleteEnabled)

        writer.swipeDeleteEnabled = false
        XCTAssertEqual(isolatedDefaults.object(forKey: KeyboardPreferences.swipeDeleteKey) as? Bool, false)

        let reader = KeyboardPreferences(defaults: isolatedDefaults)
        XCTAssertFalse(reader.swipeDeleteEnabled)

        isolatedDefaults.set(true, forKey: KeyboardPreferences.swipeDeleteKey)
        reader.reload()
        XCTAssertTrue(reader.swipeDeleteEnabled)
    }
}
