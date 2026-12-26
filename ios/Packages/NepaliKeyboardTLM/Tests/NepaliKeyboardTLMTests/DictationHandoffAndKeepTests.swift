import Foundation
import XCTest
@testable import NepaliKeyboardTLM

final class DictationHandoffAndKeepTests: XCTestCase {
    private static func iosDirectoryURL() -> URL {
        // #filePath = <repo>/ios/Packages/NepaliKeyboardTLM/Tests/NepaliKeyboardTLMTests/DictationHandoffAndKeepTests.swift
        URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent() // NepaliKeyboardTLMTests
            .deletingLastPathComponent() // Tests
            .deletingLastPathComponent() // NepaliKeyboardTLM
            .deletingLastPathComponent() // Packages
            .deletingLastPathComponent() // ios
    }

    func testKeyboardExtensionInfoPlistEnablesRequestsOpenAccess() throws {
        let infoPlistURL = Self.iosDirectoryURL()
            .appendingPathComponent("NepaliKeyboardExtension/Info.plist")
        let data = try Data(contentsOf: infoPlistURL)
        let plist = try XCTUnwrap(
            PropertyListSerialization.propertyList(from: data, options: [], format: nil) as? [String: Any]
        )
        let nsExtension = try XCTUnwrap(plist["NSExtension"] as? [String: Any])
        let attributes = try XCTUnwrap(nsExtension["NSExtensionAttributes"] as? [String: Any])
        XCTAssertEqual(attributes["RequestsOpenAccess"] as? Bool, true)

        let suiteName = "np.com.nepalikeyboard.test.roundtrip.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defer { defaults.removePersistentDomain(forName: suiteName) }

        let store = DictationHandoffStore(defaults: defaults)
        let saved = store.saveFinalTranscript(
            text: "नमस्ते, आज मौसम राम्रो छ",
            originalDevanagariText: "नमस्ते, आज मौसम राम्रो छ",
            englishKeepCount: 0,
            ttl: 120
        )
        XCTAssertNotNil(saved)
        XCTAssertEqual(store.pendingTranscript()?.text, "नमस्ते, आज मौसम राम्रो छ")
        XCTAssertEqual(store.consumePendingTranscript()?.text, "नमस्ते, आज मौसम राम्रो छ")
        XCTAssertNil(store.pendingTranscript())
    }

    func testEnglishKeepPostprocessorRestoresConfigAndCuratedTerms() throws {
        let json = """
        {
          "keep": ["answer", "electron", "florisboard", "maths", "model", "paper"],
          "keep_tiers": {
            "chat": ["cringe", "lowkey"]
          }
        }
        """
        let config = DictationEnglishKeepPostprocessor.parseConfig(data: Data(json.utf8))
        let withChat = DictationEnglishKeepPostprocessor.fromConfig(config, includeChatKeep: true)

        XCTAssertEqual(withChat.apply("वाइफाइको पासवर्ड").text, "WiFiको password")
        XCTAssertEqual(withChat.apply("इसेवामा पैसा पठाऊ।").text, "eSewaमा पैसा पठाऊ।")
        XCTAssertEqual(withChat.apply("आन्सर").text, "answer")
        XCTAssertEqual(withChat.apply("क्रिन्ज").text, "cringe")
        XCTAssertEqual(withChat.apply("इलेक्ट्रोन").text, "electron")
        XCTAssertEqual(withChat.apply("फ्लोरिसबोर्ड").text, "florisboard")
        XCTAssertEqual(withChat.apply("लोकी").text, "lowkey")
        XCTAssertEqual(withChat.apply("म्याथ्स").text, "maths")
        XCTAssertEqual(withChat.apply("मोडेल").text, "model")
        XCTAssertEqual(withChat.apply("पेपर").text, "paper")

        // Disabling chat keep excludes keep_tiers.chat terms.
        let withoutChat = DictationEnglishKeepPostprocessor.fromConfig(config, includeChatKeep: false)
        XCTAssertEqual(withoutChat.apply("क्रिन्ज").text, "क्रिन्ज")
        XCTAssertEqual(withoutChat.apply("लोकी").text, "लोकी")
        XCTAssertEqual(withoutChat.apply("इलेक्ट्रोन").text, "electron")

        // Protected native Nepali words have zero false positives.
        let control = "हामीले नियमको पालन गर्नुपर्छ र नेपाल सुन्दर देश हो।"
        let controlResult = withChat.apply(control)
        XCTAssertFalse(controlResult.hasReplacements)
        XCTAssertEqual(controlResult.text, control)
    }

    func testDictationHandoffStoreConsumesAndWipesOnInsertOrExpiry() {
        let suiteName = "np.com.nepalikeyboard.test.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName)!
        defer { defaults.removePersistentDomain(forName: suiteName) }

        var clock = Date(timeIntervalSince1970: 1_700_000_000)
        let store = DictationHandoffStore(defaults: defaults, now: { clock })

        XCTAssertTrue(DictationHandoffStore.isDictationURL(DictationHandoffStore.dictateURL))
        XCTAssertFalse(DictationHandoffStore.isDictationURL(URL(string: "https://example.com")!))

        store.markDictationRequested(sessionID: "sess-1")
        XCTAssertEqual(store.sessionState, .requested)

        let saved = store.saveFinalTranscript(
            text: "मेरो WiFi चलिरहेको छ",
            originalDevanagariText: "मेरो वाइफाइ चलिरहेको छ",
            englishKeepCount: 1,
            ttl: 60
        )
        XCTAssertNotNil(saved)
        XCTAssertEqual(store.sessionState, .ready)
        XCTAssertEqual(store.pendingTranscript()?.text, "मेरो WiFi चलिरहेको छ")

        // Consume wipes immediately.
        let consumed = store.consumePendingTranscript()
        XCTAssertEqual(consumed?.text, "मेरो WiFi चलिरहेको छ")
        XCTAssertNil(store.pendingTranscript())
        XCTAssertEqual(store.sessionState, .idle)

        // Expired transcripts are automatically purged.
        _ = store.saveFinalTranscript(text: "नमस्ते", ttl: 30)
        XCTAssertNotNil(store.pendingTranscript())
        clock = clock.addingTimeInterval(31)
        XCTAssertNil(store.pendingTranscript())
        XCTAssertEqual(store.sessionState, .idle)
    }
}
