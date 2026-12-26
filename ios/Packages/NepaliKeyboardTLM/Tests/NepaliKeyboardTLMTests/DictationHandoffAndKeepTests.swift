import XCTest
@testable import NepaliKeyboardTLM

final class DictationHandoffAndKeepTests: XCTestCase {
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

    private final class StubNeural: TlmNeuralProtocol {
        var stale: (() -> Bool)?
        func encode(word: String, lang: String) throws -> Any { word }
        func score(enc: Any, cands: [String]) throws -> [Float] {
            Array(repeating: -0.5, count: cands.count)
        }
        func beam(enc: Any, k: Int) throws -> [(String, Float)] { [] }
    }

    func testHyphenatedKeepCompoundsAndNepaliReduplications() throws {
        let lexText = """
        राम\t1000
        घर\t1000
        सानो\t1000
        आज\t1000
        भोलि\t1000
        ए\t1000
        सेवा\t1000
        """
        let direct: [String: [String]] = [
            "ram": ["राम"],
            "ghar": ["घर"],
            "sano": ["सानो"],
            "aaja": ["आज"],
            "bholi": ["भोलि"],
            "e": ["ए"],
            "sewa": ["सेवा"],
        ]
        let baseHyphen = ["gen-z", "wi-fi", "t-shirt", "pre-payment", "check-in", "e-commerce", "x-ray"]
        let engine = HybridEngine(
            neural: StubNeural(),
            lexicon: TlmLexicon(text: lexText),
            direct: direct,
            keep: Set(baseHyphen + ["wifi"]),
            suffixes: [],
            join: [],
            keepTiers: ["chat": Set(["e-sewa", "esewa"])],
            chatKeepEnabled: true
        )

        for tok in baseHyphen + ["e-sewa", "Gen-Z", "E-Sewa", "Wi-Fi", "T-Shirt", "X-Ray"] {
            XCTAssertTrue(engine.keepsLatin(tok), "Expected \(tok) to stay Latin when chatKeepEnabled=true")
            XCTAssertEqual(try engine.transliterate(tok), tok)
        }

        let reduplications: [(String, String)] = [
            ("ram-ram", "राम-राम"),
            ("ghar-ghar", "घर-घर"),
            ("sano-sano", "सानो-सानो"),
            ("aaja-bholi", "आज-भोलि"),
        ]
        for (rom, dev) in reduplications {
            XCTAssertFalse(engine.keepsLatin(rom), "Expected Nepali reduplication \(rom) not to stay Latin")
            XCTAssertEqual(try engine.transliterate(rom), dev)
        }

        // Leading, trailing, and double hyphens remain separate punctuation tokens
        XCTAssertEqual(try engine.transliterate("-ghar"), "-घर")
        XCTAssertEqual(try engine.transliterate("ghar-"), "घर-")
        XCTAssertEqual(try engine.transliterate("ghar--ghar"), "घर--घर")

        // Hyphen-stripped fallback matches wifi / esewa even without hyphenated config entries
        let strippedEngine = HybridEngine(
            neural: StubNeural(),
            lexicon: TlmLexicon(text: lexText),
            direct: direct,
            keep: Set(["wifi"]),
            suffixes: [],
            join: [],
            keepTiers: ["chat": Set(["esewa"])],
            chatKeepEnabled: true
        )
        XCTAssertTrue(strippedEngine.keepsLatin("wi-fi"))
        XCTAssertTrue(strippedEngine.keepsLatin("Wi-Fi"))
        XCTAssertTrue(strippedEngine.keepsLatin("e-sewa"))
        XCTAssertEqual(try strippedEngine.transliterate("Wi-Fi E-Sewa"), "Wi-Fi E-Sewa")

        // Disabling chatKeepEnabled respects active keep tier for e-sewa while base compounds stay Latin
        engine.chatKeepEnabled = false
        for tok in baseHyphen {
            XCTAssertTrue(engine.keepsLatin(tok), "Expected base compound \(tok) to stay Latin when chatKeepEnabled=false")
            XCTAssertEqual(try engine.transliterate(tok), tok)
        }
        XCTAssertFalse(engine.keepsLatin("e-sewa"))
        XCTAssertEqual(try engine.transliterate("e-sewa"), "ए-सेवा")
    }
}
