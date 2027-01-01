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

    func testDictationHandoffStoreTracksVerifiedFullAccessMarker() {
        let suiteName = "np.com.nepalikeyboard.test.fullaccess.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName)!
        defer { defaults.removePersistentDomain(forName: suiteName) }

        let extensionStore = DictationHandoffStore(defaults: defaults)
        let hostAppStore = DictationHandoffStore(defaults: defaults)

        XCTAssertFalse(extensionStore.isFullAccessVerified)
        XCTAssertFalse(hostAppStore.isFullAccessVerified)

        extensionStore.recordFullAccessVerified()
        XCTAssertTrue(extensionStore.isFullAccessVerified)
        XCTAssertTrue(hostAppStore.isFullAccessVerified)

        // Clearing pending transcripts must not wipe the verified Full Access marker.
        _ = hostAppStore.saveFinalTranscript(text: "नमस्ते", ttl: 60)
        extensionStore.clearPendingTranscript()
        XCTAssertTrue(hostAppStore.isFullAccessVerified)

        extensionStore.clearFullAccessVerified()
        XCTAssertFalse(hostAppStore.isFullAccessVerified)
    }

    func testKeepStemSuffixSplittingAndInformalSuffixes() throws {
        final class SpyNeural: TlmNeuralProtocol {
            var stale: (() -> Bool)?
            var scoredTargets: [String] = []
            func encode(word: String, lang: String) throws -> Any { word }
            func score(enc: Any, cands: [String]) throws -> [Float] {
                scoredTargets.append(contentsOf: cands)
                return [Float](repeating: -0.5, count: cands.count)
            }
            func beam(enc: Any, k: Int) throws -> [(String, Float)] { [] }
        }

        let lexText = [
            "झ्याम्\t3",
            "भए\t2000",
            "भएपछि\t2059",
            "आये\t21",
            "आएपछि\t288",
            "साथी\t1236",
            "घर\t4836",
            "दर्जामा\t28",
            "दराजमा\t6",
            "क्लास\t100",
            "बैंक\t200",
            "रुम\t12",
            "एप\t83",
            "बाइक\t50",
            "सेयर\t93",
            "कर्म\t1568",
            "घरमा\t1600",
        ].joined(separator: "\n")
        let lex = TlmLexicon(text: lexText)
        let direct: [String: [String]] = [
            "bhaye": ["भए"],
            "class": ["क्लास"],
            "bank": ["बैंक"],
            "room": ["रुम"],
            "app": ["एप"],
            "bike": ["बाइक"],
            "share": ["सेयर"],
            "gharma": ["घरमा"],
        ]
        let keep: Set<String> = ["exam", "intern", "salary", "server", "account", "broker", "facebook", "youtube", "ai", "hr", "dm"]
        let keepTiers: [String: Set<String>] = ["chat": ["esewa", "daraz"]]
        let suffixes: [(String, String)] = [
            ("ma", "मा"), ("ko", "को"), ("le", "ले"), ("mai", "मै"), ("pachi", "पछि"),
            ("vanda", "भन्दा"), ("snga", "सँग"), ("bta", "बाट"),
            ("hru", "हरू"), ("hrule", "हरूले"), ("hrulai", "हरूलाई"), ("hruko", "हरूको"), ("hruma", "हरूमा"), ("hrubata", "हरूबाट"),
        ]
        let spy = SpyNeural()
        let engine = HybridEngine(
            neural: spy,
            lexicon: lex,
            direct: direct,
            keep: keep,
            suffixes: suffixes,
            join: ["मा", "को", "ले", "मै", "हरू"],
            keepTiers: keepTiers,
            chatKeepEnabled: true
        )

        for (rom, want) in [
            ("examko", "examको"), ("internma", "internमा"), ("salaryko", "salaryको"),
            ("serverma", "serverमा"), ("accountma", "accountमा"), ("brokerle", "brokerले"),
            ("facebookma", "facebookमा"), ("youtubema", "youtubeमा"), ("esewama", "esewaमा"),
            ("darazma", "darazमा"),
        ] {
            XCTAssertEqual(try engine.transliterate(rom), want, "Mismatch for \(rom)")
        }
        XCTAssertFalse(
            spy.scoredTargets.contains(where: { tgt in tgt.unicodeScalars.contains { $0.value >= 97 && $0.value <= 122 } }),
            "Neural target scorer must be bypassed for hybrid Latin+Devanagari candidates"
        )

        for (rom, want) in [
            ("classma", "क्लासमा"), ("bankma", "बैंकमा"), ("roomma", "रुममा"),
            ("appma", "एपमा"), ("bikeko", "बाइकको"), ("shareko", "सेयरको"),
        ] {
            let cands = try engine.candidates(rom, n: 12)
            XCTAssertTrue(cands.contains(want), "Expected \(want) in candidates for \(rom), got \(cands)")
        }

        engine.chatKeepEnabled = false
        XCTAssertNil(engine.keepStemSplit("esewama"))
        XCTAssertNil(engine.keepStemSplit("darazma"))
        XCTAssertEqual(try engine.transliterate("facebookma"), "facebookमा")
        engine.chatKeepEnabled = true
        XCTAssertEqual(try engine.transliterate("esewama"), "esewaमा")
        XCTAssertEqual(try engine.transliterate("darazma"), "darazमा")

        for (rom, want) in [
            ("jhyammai", "झ्याम्मै"), ("bhayepachi", "भएपछि"), ("ayepachi", "आएपछि"),
            ("sathihru", "साथीहरू"), ("sathihrule", "साथीहरूले"), ("sathihrulai", "साथीहरूलाई"),
            ("sathihruko", "साथीहरूको"), ("sathihruma", "साथीहरूमा"), ("sathihrubata", "साथीहरूबाट"),
            ("gharvanda", "घरभन्दा"), ("sathisnga", "साथीसँग"), ("gharbta", "घरबाट"),
        ] {
            let cands = try engine.candidates(rom, n: 12)
            XCTAssertTrue(cands.contains(want), "Expected \(want) in candidates for \(rom), got \(cands)")
        }

        for neg in ["drama", "comma", "cinema", "karma", "gharma", "aile", "hrma", "dmma"] {
            XCTAssertNil(engine.keepStemSplit(neg), "Negative probe \(neg) must not split")
        }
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
