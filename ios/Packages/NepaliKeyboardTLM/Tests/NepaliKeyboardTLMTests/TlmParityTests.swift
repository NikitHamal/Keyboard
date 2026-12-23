import Foundation
import XCTest
@testable import NepaliKeyboardTLM

private final class MockTextDocumentProxy: TextDocumentSink {
    var text: String = ""
    var cursorIndex: Int = 0
    var cursorOffsets: [Int] = []

    var documentContextBeforeInput: String? {
        String(text.prefix(cursorIndex))
    }

    func insertText(_ newText: String) {
        let idx = text.index(text.startIndex, offsetBy: cursorIndex)
        text.insert(contentsOf: newText, at: idx)
        cursorIndex += newText.count
    }

    func deleteBackward() {
        guard cursorIndex > 0 else { return }
        let idx = text.index(text.startIndex, offsetBy: cursorIndex - 1)
        text.remove(at: idx)
        cursorIndex -= 1
    }

    func adjustTextPosition(byCharacterOffset offset: Int) {
        cursorOffsets.append(offset)
        cursorIndex = max(0, min(text.count, cursorIndex + offset))
    }
}

final class TlmParityTests: XCTestCase {
    private static func repoRootURL() -> URL {
        // #filePath = <repo>/ios/Packages/NepaliKeyboardTLM/Tests/NepaliKeyboardTLMTests/TlmParityTests.swift
        URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent() // NepaliKeyboardTLMTests
            .deletingLastPathComponent() // Tests
            .deletingLastPathComponent() // NepaliKeyboardTLM
            .deletingLastPathComponent() // Packages
            .deletingLastPathComponent() // ios
            .deletingLastPathComponent() // repo root
    }

    private static func assetsDirURL() -> URL {
        repoRootURL().appendingPathComponent("app/src/main/assets/tlm", isDirectory: true)
    }

    private static func fixturesDirURL() -> URL {
        URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .appendingPathComponent("Fixtures", isDirectory: true)
    }

    func testRuntimeCheckAndPrefixFallback() throws {
        let dir = Self.assetsDirURL()
        let loadResult = try TlmLoader.load(from: dir)
        let engine = loadResult.engine
        XCTAssertNotNil(engine.prefixes, "Prefix table should load cleanly: \(loadResult.notes)")
        XCTAssertEqual(engine.prefixes?.count, 4326)

        // Fingerprint & checksum validation
        var prefixBytes = try Data(contentsOf: dir.appendingPathComponent("prefixes.bin"))
        XCTAssertThrowsError(try TlmPrefixTable(data: prefixBytes, fingerprint: engine.modelFingerprint + 1))
        prefixBytes[prefixBytes.count - 1] ^= 1
        XCTAssertThrowsError(try TlmPrefixTable(data: prefixBytes, fingerprint: engine.modelFingerprint))

        // Padayog & text boundary checks (mirrors RuntimeCheck.kt)
        XCTAssertEqual(try engine.transliterate("ghar ko"), "घरको")
        XCTAssertEqual(try engine.suggest(left: "घर ", roman: "ko").joins.first, true)

        for sep in ["\n", "\r", "\r\n", "\t", "  ", "\u{00A0}", "\u{2028}"] {
            let source = "ghar\(sep)ko"
            let segments = try engine.analyze(source)
            XCTAssertEqual(segments.map(\.src).joined(), source)
            XCTAssertEqual(segments.map(\.out).joined(), "घर\(sep)को")
            let sugg = try engine.suggest(left: "घर\(sep)", roman: "ko")
            XCTAssertTrue(sugg.joins.allSatisfy { !$0 }, "Separator \(sep.debugDescription) must not join")
        }

        let literal = "HtTpS://abc.io/123 WWW.abc.org @नेपाली42 #नेपाली123 me+1@abc.com"
        XCTAssertEqual(try engine.transliterate("'ghar' \(literal)"), "'घर' \(literal)")
        XCTAssertEqual(try engine.transliterate("ghar ."), "घर ।")
        XCTAssertEqual(try engine.transliterate("ghar\n."), "घर\n.")

        // Diacritics without *SPACEBAR hacks: chandrabindu (ँ), anusvara (ं), halanta (्)
        XCTAssertEqual(try engine.transliterate("ma ghar jaanchhu"), "म घर जान्छु")
        XCTAssertTrue(try engine.transliterate("hami janchhau").unicodeScalars.contains("ँ"))
        XCTAssertTrue(try engine.transliterate("sansar").unicodeScalars.contains("ं"))
        XCTAssertTrue(try engine.transliterate("namaste").unicodeScalars.contains("्"))

        // Corrupt prefix table must fall back to live inference with identical outputs
        let corruptData = prefixBytes
        let liveResult = try TlmLoader.load(readData: { name in
            if name == "prefixes.bin" { return corruptData }
            return try Data(contentsOf: dir.appendingPathComponent(name), options: .mappedIfSafe)
        })
        let live = liveResult.engine
        XCTAssertNil(live.prefixes)

        let words = ["ghar", "pani", "sanga", "nepal", "ma", "ko", "aauchhu", "yeha", "kathmandubata", "vayena"]
        let lefts = ["म ", "", "घर ", "हामी ", "तातो ", "तपाईं "]
        for word in words {
            for left in lefts {
                let actual = try engine.suggest(left: left, roman: word)
                let expected = try live.suggest(left: left, roman: word)
                XCTAssertEqual(actual.words, expected.words, "Words mismatch for '\(left)\(word)'")
                XCTAssertEqual(actual.joins, expected.joins, "Joins mismatch for '\(left)\(word)'")
            }
        }

        // Cancellation via stale callback must abort cleanly and leave no corrupt state
        let unseen = "prabidhiharu"
        XCTAssertNil(engine.prefixes?.lookup(key: unseen, sent: true))
        var checks = 0
        XCTAssertThrowsError(try engine.suggest(left: "मेरो ", roman: unseen, stale: {
            checks += 1
            return checks >= 2
        })) { err in
            XCTAssertTrue(err is TlmStaleError)
        }
        let retried = try engine.suggest(left: "मेरो ", roman: unseen)
        let reference = try live.suggest(left: "मेरो ", roman: unseen)
        XCTAssertFalse(retried.words.isEmpty)
        XCTAssertEqual(retried.words, reference.words)
        XCTAssertEqual(retried.joins, reference.joins)
    }

    func testByakaran47SentenceReplayParityWithKotlin() throws {
        let dir = Self.assetsDirURL()
        let engine = try TlmLoader.load(from: dir).engine

        let sentencesURL = Self.fixturesDirURL().appendingPathComponent("byakaran_sentences.json")
        let expectedURL = Self.fixturesDirURL().appendingPathComponent("byakaran_replay_expected.tsv")
        let sentencesJSON = try JSONSerialization.jsonObject(with: Data(contentsOf: sentencesURL)) as! [String: Any]
        let sentences = sentencesJSON["ne_sentences"] as! [[String: Any]]
        XCTAssertEqual(sentences.count, 47)

        let expectedLines = try String(contentsOf: expectedURL, encoding: .utf8)
            .split(separator: "\n", omittingEmptySubsequences: true)
            .map(String.init)
        XCTAssertEqual(expectedLines.count, 887)

        let wordRegex = try NSRegularExpression(pattern: "[A-Za-z]+(?:'[A-Za-z]+)*")
        var actualLines: [String] = []
        actualLines.reserveCapacity(887)
        var timesUs: [Int] = []
        timesUs.reserveCapacity(887)

        for sentenceObj in sentences {
            let romanSentence = sentenceObj["roman"] as! String
            let ns = romanSentence as NSString
            let matches = wordRegex.matches(in: romanSentence, range: NSRange(location: 0, length: ns.length))
            var left = ""
            for m in matches {
                let roman = ns.substring(with: m.range)
                for j in 1...roman.count {
                    let prefix = String(roman.prefix(j))
                    let t0 = DispatchTime.now().uptimeNanoseconds
                    let s = try engine.suggest(left: left, roman: prefix, deep: false)
                    let dtUs = Int((DispatchTime.now().uptimeNanoseconds - t0) / 1000)
                    timesUs.append(dtUs)

                    let wordsStr = "[\(s.words.joined(separator: ", "))]"
                    let joinsStr = "[\(s.joins.map { $0 ? "true" : "false" }.joined(separator: ", "))]"
                    actualLines.append("\(left)\t\(prefix)\t\(wordsStr)\t\(joinsStr)")

                    if j == roman.count {
                        let literal = engine.keepsLatin(roman)
                        if !literal && s.joins.first == true && left.hasSuffix(" ") {
                            left.removeLast()
                        }
                        left += (literal ? roman : (s.words.first ?? roman)) + " "
                    }
                }
            }
        }

        XCTAssertEqual(actualLines.count, 887)
        var mismatches: [String] = []
        for idx in 0..<min(actualLines.count, expectedLines.count) {
            if actualLines[idx] != expectedLines[idx] {
                mismatches.append("Line \(idx + 1):\n  expected: \(expectedLines[idx])\n  actual:   \(actualLines[idx])")
                if mismatches.count >= 10 { break }
            }
        }
        XCTAssertTrue(mismatches.isEmpty, "Found mismatches against Kotlin TlmEngine.kt:\n\(mismatches.joined(separator: "\n"))")

        let sortedTimes = timesUs.sorted()
        let meanUs = timesUs.reduce(0, +) / max(1, timesUs.count)
        let p50Us = sortedTimes[sortedTimes.count / 2]
        let p95Us = sortedTimes[sortedTimes.count * 95 / 100]
        print("Swift Byakaran replay: sentences=47 n=\(timesUs.count) mean=\(meanUs)us p50=\(p50Us)us p95=\(p95Us)us")
    }

    func testInferenceActorCancellationAndConcurrency() async throws {
        let actor = TlmInferenceActor()
        let notes = try await actor.load(from: Self.assetsDirURL())
        XCTAssertTrue(notes.isEmpty)

        let gen1 = actor.beginKeystrokeGeneration()
        let gen2 = actor.beginKeystrokeGeneration()

        // gen1 is already stale because gen2 arrived
        do {
            _ = try await actor.suggest(left: "", roman: "prabidhiharu", generation: gen1)
            XCTFail("Stale generation should throw TlmStaleError")
        } catch is TlmStaleError {
            // expected
        }

        let res = try await actor.suggest(left: "म ", roman: "ghar", generation: gen2)
        XCTAssertEqual(res?.words.first, "घर")
    }

    func testRomanComposerBackspaceAndLiteralFirstStrip() {
        let proxy = MockTextDocumentProxy()
        let composer = RomanComposer()

        composer.typeRomanLetter("n", into: proxy)
        composer.typeRomanLetter("a", into: proxy)
        composer.typeRomanLetter("m", into: proxy)
        composer.applySuggestion(
            TlmSuggestion(words: ["नम", "नाम"], joins: [false, false]),
            keepsLatin: false,
            forBuffer: "nam",
            in: proxy
        )
        XCTAssertEqual(proxy.text, "नम")
        XCTAssertEqual(composer.chips.first?.text, "nam")
        XCTAssertEqual(composer.chips.first?.isLiteral, true)
        XCTAssertEqual(composer.chips[1].text, "नम")
        XCTAssertEqual(composer.chips[1].isPrimaryPick, true)

        // Backspace edits one Roman letter cleanly without leaving stale Devanagari behind
        XCTAssertTrue(composer.handleBackspace(in: proxy))
        XCTAssertEqual(composer.romanBuffer, "na")
        XCTAssertEqual(proxy.text, "na")

        composer.applySuggestion(
            TlmSuggestion(words: ["न", "ना"], joins: [false, false]),
            keepsLatin: false,
            forBuffer: "na",
            in: proxy
        )
        XCTAssertEqual(proxy.text, "न")

        // Space commits once without double-committing
        composer.commitPrimary(trailing: " ", in: proxy)
        XCTAssertEqual(proxy.text, "न ")
        XCTAssertFalse(composer.isComposing)

        // Padayog join deletes exactly one space before joining
        composer.typeRomanLetter("k", into: proxy)
        composer.typeRomanLetter("o", into: proxy)
        composer.applySuggestion(
            TlmSuggestion(words: ["को"], joins: [true]),
            keepsLatin: false,
            forBuffer: "ko",
            in: proxy
        )
        composer.commitPrimary(trailing: " ", in: proxy)
        XCTAssertEqual(proxy.text, "नको ")
    }

    func testEnglishContractionsPossessivesAndCurlyApostrophesStayLatin() throws {
        let engine = try TlmLoader.load(from: Self.assetsDirURL()).engine
        let keepCases = [
            "can't", "wasn't", "i'm", "won't", "isn't", "there's",
            "girl's", "reader's", "y'alllll",
            "doesn\u{2019}t", "it\u{2019}s",
            "I'm", "Can't", "IT\u{2019}S",
        ]
        for tok in keepCases {
            XCTAssertTrue(engine.keepsLatin(tok), "Expected \(tok) to stay Latin")
            XCTAssertEqual(try engine.transliterate(tok), tok)
        }
        XCTAssertEqual(try engine.transliterate("doesn\u{2019}t ghar ma it\u{2019}s"), "doesn\u{2019}t घरमा it\u{2019}s")
        XCTAssertEqual(try engine.transliterate("'ghar'"), "'घर'")
        XCTAssertEqual(try engine.transliterate("\u{2018}ghar\u{2019}"), "\u{2018}घर\u{2019}")
    }

    func testNormRomanAndRkeyCollapseThreePlusLetterRuns() {
        let normCases: [(String, String)] = [
            ("merooo", "mero"),
            ("thyooo", "thyo"),
            ("parneeeee", "parne"),
            ("ayoooo", "ayo"),
            ("lathiii", "lathi"),
            ("haruuu", "haru"),
            ("dhanyabaadddd", "dhanyabaad"),
            ("paraaaaa", "para"),
            ("hellooo", "hello"),
            ("phool", "phool"),
            ("geet", "geet"),
            ("shree", "shree"),
            ("paraa", "paraa"),
            ("1000", "1000"),
            ("...", "..."),
        ]
        for (inp, want) in normCases {
            XCTAssertEqual(normRoman(inp), want, "normRoman(\(inp))")
        }

        let rkeyCases: [(String, String)] = [
            ("merooo", TlmKeys.dkey("मेरो")),
            ("thyooo", TlmKeys.dkey("थ्यो")),
            ("parneeeee", TlmKeys.dkey("पर्ने")),
            ("ayoooo", TlmKeys.dkey("आयो")),
            ("lathiii", TlmKeys.dkey("लाठी")),
            ("haruuu", TlmKeys.dkey("हरू")),
            ("dhanyabaadddd", TlmKeys.dkey("धन्यवाद")),
            ("phool", TlmKeys.dkey("फूल")),
            ("geet", TlmKeys.dkey("गीत")),
            ("shree", TlmKeys.dkey("श्री")),
            ("paraa", TlmKeys.dkey("पारा")),
        ]
        for (inp, want) in rkeyCases {
            XCTAssertEqual(TlmKeys.rkey(inp), want, "TlmKeys.rkey(\(inp))")
        }
    }

    func testTextDocumentSinkCursorMovementAndComposerCommit() {
        let proxy = MockTextDocumentProxy()
        let composer = RomanComposer()

        // Type English + active Nepali composition
        proxy.insertText("hi ")
        composer.typeRomanLetter("g", into: proxy)
        composer.typeRomanLetter("h", into: proxy)
        composer.typeRomanLetter("a", into: proxy)
        composer.typeRomanLetter("r", into: proxy)
        composer.applySuggestion(
            TlmSuggestion(words: ["घर"], joins: [false]),
            keepsLatin: false,
            forBuffer: "ghar",
            in: proxy
        )
        XCTAssertTrue(composer.isComposing)
        XCTAssertEqual(proxy.text, "hi घर")

        // Moving cursor commits active composition cleanly without trailing space, then adjusts cursor
        composer.moveCursor(byCharacterOffset: -2, in: proxy)
        XCTAssertFalse(composer.isComposing)
        XCTAssertTrue(composer.chips.isEmpty)
        XCTAssertEqual(proxy.text, "hi घर")
        XCTAssertEqual(proxy.cursorOffsets, [-2])
        XCTAssertEqual(proxy.documentContextBeforeInput, "hi ")

        // Move right by 1 character across Devanagari
        composer.moveCursor(byCharacterOffset: 1, in: proxy)
        XCTAssertEqual(proxy.cursorOffsets, [-2, 1])
        XCTAssertEqual(proxy.documentContextBeforeInput, "hi घ")

        // Zero-offset move commits active composition without issuing a no-op proxy adjustment
        composer.typeRomanLetter("a", into: proxy)
        XCTAssertTrue(composer.isComposing)
        composer.moveCursor(byCharacterOffset: 0, in: proxy)
        XCTAssertFalse(composer.isComposing)
        XCTAssertEqual(proxy.cursorOffsets, [-2, 1])
    }

    func testRomanComposerRepeatedBackspaceThroughCompositionAndPriorText() {
        let proxy = MockTextDocumentProxy()
        let composer = RomanComposer()

        // Commit an initial word
        composer.typeRomanLetter("g", into: proxy)
        composer.typeRomanLetter("h", into: proxy)
        composer.typeRomanLetter("a", into: proxy)
        composer.typeRomanLetter("r", into: proxy)
        composer.applySuggestion(
            TlmSuggestion(words: ["घर"], joins: [false]),
            keepsLatin: false,
            forBuffer: "ghar",
            in: proxy
        )
        composer.commitPrimary(trailing: " ", in: proxy)
        XCTAssertEqual(proxy.text, "घर ")

        // Start a second composition
        composer.typeRomanLetter("n", into: proxy)
        composer.typeRomanLetter("a", into: proxy)
        composer.typeRomanLetter("m", into: proxy)
        composer.applySuggestion(
            TlmSuggestion(words: ["नम"], joins: [false]),
            keepsLatin: false,
            forBuffer: "nam",
            in: proxy
        )
        XCTAssertEqual(proxy.text, "घर नम")

        // Repeated backspace ticks without intermediate suggestions clear composition cleanly
        XCTAssertTrue(composer.handleBackspace(in: proxy))
        XCTAssertEqual(proxy.text, "घर na")
        XCTAssertTrue(composer.handleBackspace(in: proxy))
        XCTAssertEqual(proxy.text, "घर n")
        XCTAssertFalse(composer.handleBackspace(in: proxy))
        XCTAssertFalse(composer.isComposing)
        XCTAssertEqual(proxy.text, "घर ")

        // Subsequent repeat ticks delete committed characters cleanly
        XCTAssertFalse(composer.handleBackspace(in: proxy))
        XCTAssertEqual(proxy.text, "घर")
        XCTAssertFalse(composer.handleBackspace(in: proxy))
        XCTAssertEqual(proxy.text, "घ")
    }

    func testTrackpadCursorStepperQuantizationAndReset() {
        var stepper = TrackpadCursorStepper(pointsPerCharacter: 10.0)

        // Sub-threshold deltas accumulate until crossing 10pt
        XCTAssertEqual(stepper.consume(deltaX: 4.0), 0)
        XCTAssertEqual(stepper.consume(deltaX: 4.0), 0)
        XCTAssertEqual(stepper.consume(deltaX: 4.0), 1)

        // Residual is 2.0; +8.0 more crosses next threshold
        XCTAssertEqual(stepper.consume(deltaX: 8.0), 1)

        // Fast drag produces multi-character jump
        XCTAssertEqual(stepper.consume(deltaX: 25.0), 2)

        // Reverse direction consumes residual (5.0) before stepping left
        XCTAssertEqual(stepper.consume(deltaX: -15.0), -1)
        XCTAssertEqual(stepper.consume(deltaX: -12.0), -1)

        // Reset clears residual (-2.0)
        stepper.reset()
        XCTAssertEqual(stepper.consume(deltaX: -9.0), 0)
        XCTAssertEqual(stepper.consume(deltaX: -1.0), -1)
    }

    func testChatKeepTierDefaultAndToggle() async throws {
        let dir = Self.assetsDirURL()
        let engine = try TlmLoader.load(from: dir).engine
        XCTAssertTrue(engine.chatKeepEnabled, "chatKeepEnabled should default to true")

        let chatTokens = ["bro", "lol", "esewa", "lowk", "coz", "idc", "omfg"]
        for tok in chatTokens {
            XCTAssertTrue(engine.keepsLatin(tok), "Expected chat token '\(tok)' to remain Latin by default")
            XCTAssertEqual(try engine.transliterate(tok), tok)
        }
        XCTAssertEqual(try engine.transliterate("bro ghar ma lol"), "bro घरमा lol")

        // Disabling chatKeepEnabled transliterates chat slang while keeping base keep tokens Latin
        engine.chatKeepEnabled = false
        for tok in chatTokens {
            XCTAssertFalse(engine.keepsLatin(tok), "Expected chat token '\(tok)' to transliterate when chatKeepEnabled is false")
            XCTAssertNotEqual(try engine.transliterate(tok), tok)
        }
        XCTAssertTrue(engine.keepsLatin("pdf"))
        XCTAssertTrue(engine.keepsLatin("can't"))

        // Re-enabling restores Latin keep behavior
        engine.chatKeepEnabled = true
        for tok in chatTokens {
            XCTAssertTrue(engine.keepsLatin(tok))
        }

        // Loading with chatKeepEnabled: false starts disabled
        let disabledEngine = try TlmLoader.load(from: dir, chatKeepEnabled: false).engine
        XCTAssertFalse(disabledEngine.chatKeepEnabled)
        XCTAssertFalse(disabledEngine.keepsLatin("bro"))
        XCTAssertFalse(disabledEngine.keepsLatin("esewa"))
        XCTAssertTrue(disabledEngine.keepsLatin("github"))

        // Actor-level toggle updates keepsLatin dynamically
        let actor = TlmInferenceActor(chatKeepEnabled: true)
        _ = try await actor.load(from: dir)
        let keptBefore = await actor.keepsLatin("lowk")
        XCTAssertTrue(keptBefore)
        await actor.setChatKeepEnabled(false)
        let keptAfterDisable = await actor.keepsLatin("lowk")
        XCTAssertFalse(keptAfterDisable)
        await actor.setChatKeepEnabled(true)
        let keptAfterEnable = await actor.keepsLatin("lowk")
        XCTAssertTrue(keptAfterEnable)

        // Verify newly synced direct_ne.tsv entries from transliterationlm@7607c7a8
        let directCases: [(String, String)] = [
            ("bhanichey", "भनिछे"),
            ("gardiyo", "गरिदियो"),
            ("garye", "गरें"),
            ("garyeu", "गर्यौ"),
            ("teini", "त्यही नि"),
            ("thieyo", "थियो"),
            ("tiyoo", "थियो"),
        ]
        for (roman, expected) in directCases {
            XCTAssertEqual(try engine.transliterate(roman), expected, "Unexpected transliteration for '\(roman)'")
        }
    }
}
