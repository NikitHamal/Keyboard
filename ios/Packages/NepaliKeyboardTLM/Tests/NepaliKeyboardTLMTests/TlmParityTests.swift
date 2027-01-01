import Foundation
import XCTest
@testable import NepaliKeyboardTLM

private final class MockTextDocumentProxy: TextDocumentSink {
    private var isInternalMutation = false
    var text: String = "" {
        didSet {
            if !isInternalMutation {
                cursorIndex = text.count
            }
        }
    }
    var simulateNilContext: Bool = false
    var truncatedContextScalarLimit: Int? = nil
    var cursorIndex: Int = 0
    var cursorOffsets: [Int] = []

    var documentContextBeforeInput: String? {
        if simulateNilContext { return nil }
        let clamped = max(0, min(text.count, cursorIndex))
        let prefix = String(text.prefix(clamped))
        if let limit = truncatedContextScalarLimit, prefix.unicodeScalars.count > limit {
            let view = prefix.unicodeScalars
            let start = view.index(view.endIndex, offsetBy: -limit)
            return String(view[start..<view.endIndex])
        }
        return prefix
    }

    func insertText(_ newText: String) {
        let clamped = max(0, min(text.count, cursorIndex))
        let idx = text.index(text.startIndex, offsetBy: clamped)
        isInternalMutation = true
        text.insert(contentsOf: newText, at: idx)
        isInternalMutation = false
        cursorIndex = clamped + newText.count
    }

    func deleteBackward() {
        let clamped = max(0, min(text.count, cursorIndex))
        guard clamped > 0 else { return }
        let splitIdx = text.index(text.startIndex, offsetBy: clamped)
        var prefixScalars = String(text[..<splitIdx]).unicodeScalars
        guard !prefixScalars.isEmpty else { return }
        prefixScalars.removeLast()
        let newPrefix = String(prefixScalars)
        let suffix = String(text[splitIdx...])
        isInternalMutation = true
        text = newPrefix + suffix
        isInternalMutation = false
        cursorIndex = newPrefix.count
    }

    func adjustTextPosition(byCharacterOffset offset: Int) {
        cursorOffsets.append(offset)
        cursorIndex = max(0, min(text.count, cursorIndex + offset))
    }
}

private final class WeakOwnerProxySink: TextDocumentSink {
    private let provider: () -> TextDocumentSink?

    init(_ provider: @escaping () -> TextDocumentSink?) {
        self.provider = provider
    }

    var documentContextBeforeInput: String? {
        provider()?.documentContextBeforeInput
    }

    func insertText(_ text: String) {
        provider()?.insertText(text)
    }

    func deleteBackward() {
        provider()?.deleteBackward()
    }

    func adjustTextPosition(byCharacterOffset offset: Int) {
        provider()?.adjustTextPosition(byCharacterOffset: offset)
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

    private static func rawAssetsDirURL() -> URL {
        repoRootURL().appendingPathComponent("app/src/main/assets/tlm", isDirectory: true)
    }

    private static let stagedAssetsDir: URL = {
        let rawDir = rawAssetsDirURL()
        #if os(macOS)
        let fm = FileManager.default
        let tempDir = fm.temporaryDirectory
            .appendingPathComponent("nepali-keyboard-ios-tlm-\(ProcessInfo.processInfo.processIdentifier)", isDirectory: true)
        do {
            if fm.fileExists(atPath: tempDir.path) {
                try fm.removeItem(at: tempDir)
            }
            try fm.createDirectory(at: tempDir, withIntermediateDirectories: true)
            let items = try fm.contentsOfDirectory(at: rawDir, includingPropertiesForKeys: nil)
            for item in items where item.lastPathComponent != "lex_ne.tlx" {
                try fm.createSymbolicLink(
                    at: tempDir.appendingPathComponent(item.lastPathComponent),
                    withDestinationURL: item
                )
            }
            let scriptURL = repoRootURL().appendingPathComponent("ios/Scripts/pack_tlx2.py")
            let tsvURL = rawDir.appendingPathComponent("lex_ne.tsv")
            let tlxURL = tempDir.appendingPathComponent("lex_ne.tlx")

            let process = Process()
            process.executableURL = URL(fileURLWithPath: "/usr/bin/env")
            process.arguments = ["python3", scriptURL.path, tsvURL.path, tlxURL.path]
            try process.run()
            process.waitUntilExit()
            if process.terminationStatus == 0 && fm.fileExists(atPath: tlxURL.path) {
                return tempDir
            }
        } catch {
            // Fall back to raw assets directory; testMappedLexiconParityAndFallback will fail loudly if missing.
        }
        #endif
        return rawDir
    }()

    private static func assetsDirURL() -> URL {
        stagedAssetsDir
    }

    private static func fixturesDirURL() -> URL {
        URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .appendingPathComponent("Fixtures", isDirectory: true)
    }

    func testRuntimeCheckAndPrefixFallback() async throws {
        let dir = Self.assetsDirURL()
        let loadResult = try await TlmLoader.load(from: dir)
        let engine = loadResult.engine
        XCTAssertNotNil(engine.prefixes, "Prefix table should load cleanly: \(loadResult.notes)")
        XCTAssertEqual(engine.prefixes?.count, 4809)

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
        let liveResult = try await TlmLoader.load(readData: { name in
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

    func testByakaran47SentenceReplayParityWithKotlin() async throws {
        let dir = Self.assetsDirURL()
        let engine = try await TlmLoader.load(from: dir).engine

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

    func testRomanComposerDevanagariConjunctDeletion() {
        // 1. Conjunct with halant + matra: नमस्ते (स्ते)
        let proxy = MockTextDocumentProxy()
        proxy.text = "मेरो "
        let composer = RomanComposer()

        for ch in ["n", "a", "m", "a", "s", "t", "e"] {
            composer.typeRomanLetter(ch, into: proxy)
        }
        composer.applySuggestion(
            TlmSuggestion(words: ["नमस्ते", "नमस्त"], joins: [false, false]),
            keepsLatin: false,
            forBuffer: "namaste",
            in: proxy
        )
        XCTAssertEqual(proxy.text, "मेरो नमस्ते")

        // Backspace inside conjunct composition must leave zero orphaned base consonants
        XCTAssertTrue(composer.handleBackspace(in: proxy))
        XCTAssertEqual(proxy.text, "मेरो namast")

        composer.applySuggestion(
            TlmSuggestion(words: ["नमस्त"], joins: [false]),
            keepsLatin: false,
            forBuffer: "namast",
            in: proxy
        )
        XCTAssertEqual(proxy.text, "मेरो नमस्त")
        composer.commitPrimary(trailing: " ", in: proxy)
        XCTAssertEqual(proxy.text, "मेरो नमस्त ")

        // 2. Conjunct with halant + u-matra: जान्छु (न्छु)
        for ch in ["j", "a", "n", "c", "h", "h", "u"] {
            composer.typeRomanLetter(ch, into: proxy)
        }
        composer.applySuggestion(
            TlmSuggestion(words: ["जान्छु"], joins: [false]),
            keepsLatin: false,
            forBuffer: "janchhu",
            in: proxy
        )
        XCTAssertEqual(proxy.text, "मेरो नमस्त जान्छु")
        XCTAssertTrue(composer.handleBackspace(in: proxy))
        XCTAssertEqual(proxy.text, "मेरो नमस्त janchh")
        composer.commitPrimary(trailing: " ", in: proxy)
        XCTAssertEqual(proxy.text, "मेरो नमस्त janchh ")

        // 3. Anusvara: तपाईं
        for ch in ["t", "a", "p", "a", "i"] {
            composer.typeRomanLetter(ch, into: proxy)
        }
        composer.applySuggestion(
            TlmSuggestion(words: ["तपाईं"], joins: [false]),
            keepsLatin: false,
            forBuffer: "tapai",
            in: proxy
        )
        XCTAssertEqual(proxy.text, "मेरो नमस्त janchh तपाईं")
        XCTAssertTrue(composer.handleBackspace(in: proxy))
        XCTAssertEqual(proxy.text, "मेरो नमस्त janchh tapa")
        composer.commitPrimary(trailing: "", in: proxy)

        // 4. Nil context fallback deletes exact scalar count with zero leftover scalars
        let nilProxy = MockTextDocumentProxy()
        nilProxy.simulateNilContext = true
        let nilComposer = RomanComposer()
        for ch in ["n", "a", "m", "a", "s", "t", "e"] {
            nilComposer.typeRomanLetter(ch, into: nilProxy)
        }
        nilComposer.applySuggestion(
            TlmSuggestion(words: ["नमस्ते"], joins: [false]),
            keepsLatin: false,
            forBuffer: "namaste",
            in: nilProxy
        )
        XCTAssertEqual(nilProxy.text, "नमस्ते")
        XCTAssertTrue(nilComposer.handleBackspace(in: nilProxy))
        XCTAssertEqual(nilProxy.text, "namast")

        // 5. Truncated host-app context fallback deletes exact scalar count with zero leftover scalars
        let truncProxy = MockTextDocumentProxy()
        truncProxy.truncatedContextScalarLimit = 3
        let truncComposer = RomanComposer()
        for ch in ["j", "a", "n", "c", "h", "h", "u"] {
            truncComposer.typeRomanLetter(ch, into: truncProxy)
        }
        truncComposer.applySuggestion(
            TlmSuggestion(words: ["जान्छु"], joins: [false]),
            keepsLatin: false,
            forBuffer: "janchhu",
            in: truncProxy
        )
        XCTAssertEqual(truncProxy.text, "जान्छु")
        XCTAssertTrue(truncComposer.handleBackspace(in: truncProxy))
        XCTAssertEqual(truncProxy.text, "janchh")
    }

    func testMappedLexiconParityAndFallback() async throws {
        let dir = Self.assetsDirURL()
        let tsvData = try Data(contentsOf: dir.appendingPathComponent("lex_ne.tsv"), options: .mappedIfSafe)
        let tlxData = try Data(contentsOf: dir.appendingPathComponent("lex_ne.tlx"), options: .mappedIfSafe)
        var sourceCrc = TlmCRC32()
        sourceCrc.update(tsvData)

        let mapped = try MappedTlmLexicon(
            data: tlxData,
            expectedSourceSize: tsvData.count,
            expectedSourceCRC32: sourceCrc.value
        )
        let reference = TlmLexicon(text: String(decoding: tsvData, as: UTF8.self))

        // Frequency, full, nn, snap, and completion parity
        for word in ["नमस्ते", "जान्छु", "तपाईं", "नेपाल", "घर", "पानी", "पनि", "काठमाडौं", "असम्भवशब्द"] {
            XCTAssertEqual(mapped.frequency(of: word), reference.frequency(of: word), "freq mismatch for \(word)")
            let dk = TlmKeys.dkey(word)
            XCTAssertEqual(mapped.fullWords(for: dk, limit: 16), reference.fullWords(for: dk, limit: 16), "full mismatch for \(dk)")
            let nk = TlmKeys.nokey(dk)
            XCTAssertEqual(mapped.nnWords(for: nk, limit: 6), reference.nnWords(for: nk, limit: 6), "nn mismatch for \(nk)")
            let hk = TlmKeys.hdkey(word)
            XCTAssertEqual(mapped.snapWord(for: hk), reference.snapWord(for: hk), "snap mismatch for \(hk)")
        }
        for probe in ["n", "k", "m", "nm", "kt", "pr", "gr", "sm", "C", "b", "s", "t"] {
            XCTAssertEqual(mapped.completions(key: probe, n: 8), reference.completions(key: probe, n: 8), "completions mismatch for \(probe)")
        }

        // Validation rejections: bad magic, corrupt header CRC32, corrupt header body, truncated file
        var badMagic = tlxData
        badMagic[3] = UInt8(ascii: "1")
        XCTAssertThrowsError(try MappedTlmLexicon(data: badMagic))

        var badChecksum = tlxData
        badChecksum[MappedTlmLexicon.headerCrcOffset] ^= 0x01
        XCTAssertThrowsError(try MappedTlmLexicon(data: badChecksum))

        var badHeaderBody = tlxData
        badHeaderBody[0x10] ^= 0x01
        XCTAssertThrowsError(try MappedTlmLexicon(data: badHeaderBody))

        let truncated = tlxData.prefix(tlxData.count - 8)
        XCTAssertThrowsError(try MappedTlmLexicon(data: Data(truncated)))

        // Happy path in TlmLoader uses MappedTlmLexicon with valid prefixes.bin
        let happyResult = try await TlmLoader.load(from: dir)
        XCTAssertTrue(happyResult.engine.lexicon is MappedTlmLexicon)
        XCTAssertNotNil(happyResult.engine.prefixes)
        XCTAssertTrue(happyResult.notes.isEmpty)

        // Fast-path bundleStamp load must use MappedTlmLexicon without touching lex_ne.tsv
        let fastResult = try await TlmLoader.load(readData: { name in
            if name == "lex_ne.tsv" {
                XCTFail("lex_ne.tsv must not be read when TLX2 v2 is present and bundleStamp is set")
                throw TlmLoaderError.missingAsset(name)
            }
            return try Data(contentsOf: dir.appendingPathComponent(name), options: .mappedIfSafe)
        }, bundleStamp: "test-bundle-v2")
        XCTAssertTrue(fastResult.engine.lexicon is MappedTlmLexicon)
        XCTAssertNotNil(fastResult.engine.prefixes)
        XCTAssertTrue(fastResult.notes.isEmpty)

        // Corrupt lex_ne.tlx falls back cleanly to TSV while preserving prefixes.bin fingerprint
        let badChecksumCopy = badChecksum
        let corruptResult = try await TlmLoader.load(readData: { name in
            if name == "lex_ne.tlx" { return badChecksumCopy }
            return try Data(contentsOf: dir.appendingPathComponent(name), options: .mappedIfSafe)
        })
        XCTAssertTrue(corruptResult.engine.lexicon is TlmLexicon)
        XCTAssertNotNil(corruptResult.engine.prefixes)
        XCTAssertEqual(corruptResult.engine.modelFingerprint, happyResult.engine.modelFingerprint)
        XCTAssertTrue(corruptResult.notes.contains { $0.contains("Binary lexicon unavailable") })

        // Missing lex_ne.tlx falls back cleanly to TSV while preserving prefixes.bin fingerprint
        let missingResult = try await TlmLoader.load(readData: { name in
            if name == "lex_ne.tlx" { throw TlmLoaderError.missingAsset(name) }
            return try Data(contentsOf: dir.appendingPathComponent(name), options: .mappedIfSafe)
        })
        XCTAssertTrue(missingResult.engine.lexicon is TlmLexicon)
        XCTAssertNotNil(missingResult.engine.prefixes)
        XCTAssertEqual(missingResult.engine.modelFingerprint, happyResult.engine.modelFingerprint)

        for word in ["namaste", "kathmandu", "nepal", "ghar", "pani", "sanga", "prabidhiharu"] {
            let a = try happyResult.engine.suggest(left: "म ", roman: word)
            let b = try corruptResult.engine.suggest(left: "म ", roman: word)
            let c = try missingResult.engine.suggest(left: "म ", roman: word)
            let d = try fastResult.engine.suggest(left: "म ", roman: word)
            XCTAssertEqual(a, b)
            XCTAssertEqual(a, c)
            XCTAssertEqual(a, d)
        }
    }

    func testInferenceActorLoadFailureRecovery() async throws {
        let actor = TlmInferenceActor()
        let missingDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("nepali-keyboard-missing-\(UUID().uuidString)", isDirectory: true)

        var state: EngineLoadState = .loading
        do {
            _ = try await actor.load(from: missingDir)
            XCTFail("Expected load from missing directory to throw")
        } catch {
            state = .failed(String(describing: error))
        }

        let loadedAfterFailure = await actor.isLoaded
        let lastErr = await actor.lastLoadError
        XCTAssertFalse(loadedAfterFailure)
        XCTAssertNotNil(lastErr)
        if case .failed = state {
            // expected
        } else {
            XCTFail("Expected .failed state after load error")
        }

        // Suggestions return nil gracefully while unloaded
        let genWhileFailed = actor.beginKeystrokeGeneration()
        let nilSugg = try await actor.suggest(left: "", roman: "namaste", generation: genWhileFailed)
        XCTAssertNil(nilSugg)

        // Retry with valid asset directory transitions cleanly to .ready
        state = .loading
        let notes = try await actor.load(from: Self.assetsDirURL())
        state = .ready
        XCTAssertTrue(notes.isEmpty)
        XCTAssertEqual(state, .ready)
        let loadedAfterRetry = await actor.isLoaded
        let errAfterRetry = await actor.lastLoadError
        XCTAssertTrue(loadedAfterRetry)
        XCTAssertNil(errAfterRetry)

        let genAfterRetry = actor.beginKeystrokeGeneration()
        let sugg = try await actor.suggest(left: "म ", roman: "ghar", generation: genAfterRetry)
        XCTAssertEqual(sugg?.words.first, "घर")
    }

    func testWeakProxySinkTeardownSafety() async throws {
        var owner: MockTextDocumentProxy? = MockTextDocumentProxy()
        weak var weakOwner = owner
        let weakSink = WeakOwnerProxySink { weakOwner }
        let composer = RomanComposer()

        composer.typeRomanLetter("n", into: weakSink)
        composer.typeRomanLetter("a", into: weakSink)
        XCTAssertEqual(owner?.text, "na")

        // Deallocate owner while an inference task is in flight; calls must safely no-op without fatalError.
        let actor = TlmInferenceActor()
        _ = try await actor.load(from: Self.assetsDirURL())
        let gen = actor.beginKeystrokeGeneration()
        let task = Task {
            _ = try? await actor.suggest(left: "", roman: "prabidhiharu", generation: gen)
        }
        owner = nil
        task.cancel()
        await task.value

        XCTAssertNil(weakSink.documentContextBeforeInput)
        weakSink.insertText("ignored")
        weakSink.deleteBackward()
        composer.applySuggestion(
            TlmSuggestion(words: ["न"], joins: [false]),
            keepsLatin: false,
            forBuffer: "na",
            in: weakSink
        )
    }

    func testEnglishContractionsPossessivesAndCurlyApostrophesStayLatin() async throws {
        let engine = try await TlmLoader.load(from: Self.assetsDirURL()).engine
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

        // Subsequent repeat ticks delete committed characters cleanly without reopening
        XCTAssertFalse(composer.handleBackspace(in: proxy, allowReopen: false))
        XCTAssertEqual(proxy.text, "घर")
        XCTAssertFalse(composer.handleBackspace(in: proxy, allowReopen: false))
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
        let engine = try await TlmLoader.load(from: dir).engine
        XCTAssertTrue(engine.chatKeepEnabled, "chatKeepEnabled should default to true")

        let chatTokens = [
            "bro", "lol", "esewa", "lowk", "coz", "idc", "omfg",
            "scam", "tbh", "imo", "sus", "vat", "kinda", "dunno", "lets", "whats", "theyre",
        ]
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
        XCTAssertEqual(try engine.transliterate("vat"), "भात")
        for baseTok in ["pdf", "can't", "onlinekhabar", "imepay", "vianet", "nepse", "kyc", "fsu", "csit", "rsp", "t20"] {
            XCTAssertTrue(engine.keepsLatin(baseTok), "Expected base keep token '\(baseTok)' to stay Latin when chatKeepEnabled is false")
        }

        // Re-enabling restores Latin keep behavior
        engine.chatKeepEnabled = true
        for tok in chatTokens {
            XCTAssertTrue(engine.keepsLatin(tok))
        }

        // Loading with chatKeepEnabled: false starts disabled
        let disabledEngine = try await TlmLoader.load(from: dir, chatKeepEnabled: false).engine
        XCTAssertFalse(disabledEngine.chatKeepEnabled)
        XCTAssertFalse(disabledEngine.keepsLatin("bro"))
        XCTAssertFalse(disabledEngine.keepsLatin("esewa"))
        XCTAssertFalse(disabledEngine.keepsLatin("vat"))
        XCTAssertTrue(disabledEngine.keepsLatin("github"))
        XCTAssertTrue(disabledEngine.keepsLatin("onlinekhabar"))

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

        // Verify synced direct_ne.tsv entries (including Run 4 loksewa/newroad)
        let directCases: [(String, String)] = [
            ("bhanichey", "भनिछे"),
            ("gardiyo", "गरिदियो"),
            ("garye", "गरेँ"),
            ("garyeu", "गर्यौ"),
            ("teini", "त्यही नि"),
            ("thieyo", "थियो"),
            ("tiyoo", "थियो"),
            ("loksewa", "लोकसेवा"),
            ("newroad", "न्युरोड"),
        ]
        for (roman, expected) in directCases {
            XCTAssertEqual(try engine.transliterate(roman, byakaran: false), expected, "Unexpected transliteration for '\(roman)'")
        }
    }

    func testRun3GuardedAltRomanAndDigitSuffixes() {
        XCTAssertEqual(altRoman("batw"), "bata")
        XCTAssertEqual(altRoman("garerw"), "garera")
        XCTAssertEqual(altRoman("vayerw"), "bhayera")
        XCTAssertEqual(altRoman("vhanne"), "bhanne")
        XCTAssertEqual(altRoman("vhayo"), "bhayo")
        XCTAssertEqual(altRoman("van"), "van")
        XCTAssertEqual(altRoman("via"), "via")
        XCTAssertEqual(altRoman("vet"), "vet")
        XCTAssertEqual(altRoman("vip"), "vip")
        XCTAssertEqual(altRoman("new"), "new")
        XCTAssertEqual(altRoman("www"), "www")
        XCTAssertEqual(altRoman("btw"), "btw")
        XCTAssertEqual(altRoman("2tai"), "duitai")
        XCTAssertEqual(altRoman("2ta"), "duita")
        XCTAssertEqual(altRoman("4jana"), "charjana")
        XCTAssertEqual(altRoman("4k"), "4k")
        XCTAssertEqual(altRoman("mp3"), "mp3")
        XCTAssertEqual(altRoman("garnay"), "garne")
        XCTAssertEqual(altRoman("garay"), "gare")
        XCTAssertEqual(altRoman("mailay"), "maile")
        XCTAssertEqual(altRoman("lay"), "le")
        XCTAssertEqual(altRoman("lae"), "le")
        XCTAssertEqual(altRoman("prachandae"), "prachande")
        XCTAssertEqual(altRoman("ay"), "ay")
        XCTAssertEqual(altRoman("ae"), "ae")
        XCTAssertEqual(altRoman("aay"), "aay")
        XCTAssertEqual(TlmKeys.rkey("gyan"), TlmKeys.dkey("ज्ञान"))
        XCTAssertEqual(TlmKeys.rkey("bigyan"), TlmKeys.dkey("विज्ञान"))
        XCTAssertEqual(TlmKeys.rkey("phool"), TlmKeys.dkey("फूल"))
        XCTAssertEqual(TlmKeys.rkey("haroo"), TlmKeys.dkey("हरू"))
    }

    // MARK: - GGUF v3 weight loader tests

    private static func appendUInt32LE(_ value: UInt32, to data: inout Data) {
        var le = value.littleEndian
        withUnsafeBytes(of: &le) { data.append(contentsOf: $0) }
    }

    private static func appendUInt64LE(_ value: UInt64, to data: inout Data) {
        var le = value.littleEndian
        withUnsafeBytes(of: &le) { data.append(contentsOf: $0) }
    }

    private static func appendFloat32LE(_ value: Float, to data: inout Data) {
        appendUInt32LE(value.bitPattern, to: &data)
    }

    private static func appendGgufString(_ string: String, to data: inout Data) {
        let utf8 = Array(string.utf8)
        appendUInt64LE(UInt64(utf8.count), to: &data)
        data.append(contentsOf: utf8)
    }

    private static func floatData(_ values: [Float]) -> Data {
        var out = Data(capacity: values.count * 4)
        for v in values {
            appendFloat32LE(v, to: &out)
        }
        return out
    }

    private static func int8Data(_ values: [Int8]) -> Data {
        Data(values.map { UInt8(bitPattern: $0) })
    }

    private static func buildSyntheticGguf(
        version: UInt32 = 3,
        kvEntries: [(key: String, vtype: UInt32, payload: Data)] = [],
        tensors: [(name: String, ne: [UInt64], ggmlType: UInt32, offsetOverride: UInt64?, payload: Data)],
        alignment: Int = 32
    ) -> Data {
        var out = Data("GGUF".utf8)
        appendUInt32LE(version, to: &out)
        appendUInt64LE(UInt64(tensors.count), to: &out)
        appendUInt64LE(UInt64(kvEntries.count), to: &out)

        for kv in kvEntries {
            appendGgufString(kv.key, to: &out)
            appendUInt32LE(kv.vtype, to: &out)
            out.append(kv.payload)
        }

        var runningOffset: UInt64 = 0
        var tensorPayloads: [Data] = []
        tensorPayloads.reserveCapacity(tensors.count)
        let alignU64 = UInt64(max(1, alignment))

        for t in tensors {
            let off = t.offsetOverride ?? runningOffset
            appendGgufString(t.name, to: &out)
            appendUInt32LE(UInt32(t.ne.count), to: &out)
            for d in t.ne {
                appendUInt64LE(d, to: &out)
            }
            appendUInt32LE(t.ggmlType, to: &out)
            appendUInt64LE(off, to: &out)

            if t.offsetOverride == nil {
                var padded = t.payload
                let rem = padded.count % alignment
                if rem != 0 {
                    padded.append(Data(repeating: 0, count: alignment - rem))
                }
                tensorPayloads.append(padded)
                runningOffset += UInt64(padded.count)
                XCTAssertEqual(runningOffset % alignU64, 0)
            } else {
                tensorPayloads.append(t.payload)
            }
        }

        let headerRem = out.count % alignment
        if headerRem != 0 {
            out.append(Data(repeating: 0, count: alignment - headerRem))
        }
        for payload in tensorPayloads {
            out.append(payload)
        }
        return out
    }

    func testGgufV3AssetLoadingAndAliasing() throws {
        let dir = Self.assetsDirURL()

        let s2sWeights = try TlmWeights(contentsOf: dir.appendingPathComponent("s2s.q8_0.gguf"))
        let se = try s2sWeights.get("se.weight")
        XCTAssertEqual(se.kind, 0)
        XCTAssertEqual(se.dims, [29, 192])
        XCTAssertEqual(se.f?.count, 29 * 192)

        let qWeight = try s2sWeights.get("enc.0.att.q.weight")
        XCTAssertEqual(qWeight.kind, 1)
        XCTAssertEqual(qWeight.dims, [192, 192])
        XCTAssertNil(qWeight.f)
        XCTAssertGreaterThan(qWeight.qOffset, 0)
        XCTAssertLessThanOrEqual(qWeight.qOffset + qWeight.count, s2sWeights.data.count)
        XCTAssertGreaterThan(abs(qWeight.scale), 0)

        let ctxWeights = try TlmWeights(contentsOf: dir.appendingPathComponent("ctx.q8_0.gguf"))
        let emb = try ctxWeights.get("emb")
        let embWeight = try ctxWeights.get("emb.weight")
        XCTAssertEqual(emb.kind, 2)
        XCTAssertEqual(emb.dims, [32768, 96])
        XCTAssertEqual(emb.rowScale?.count, 32768)
        XCTAssertNil(emb.f)
        XCTAssertEqual(emb.qOffset, embWeight.qOffset)
        XCTAssertLessThanOrEqual(emb.qOffset + emb.count, ctxWeights.data.count)

        let pos = try ctxWeights.get("pos")
        let posWeight = try ctxWeights.get("pos.weight")
        XCTAssertEqual(pos.kind, 0)
        XCTAssertEqual(pos.dims, [11, 96])
        XCTAssertEqual(pos.f?.count, 11 * 96)
        XCTAssertEqual(pos.f, posWeight.f)
    }

    func testGgufV3ParsingAndErrorHandling() throws {
        // 1. Valid synthetic GGUF v3 with custom alignment (64), string/array KVs, F32, I8 scalar, I8 per-row, and aliases
        var alignPayload = Data()
        Self.appendUInt32LE(64, to: &alignPayload)
        var strPayload = Data()
        Self.appendGgufString("tlm_test", to: &strPayload)
        var arrPayload = Data()
        Self.appendUInt32LE(4, to: &arrPayload) // elemType = UINT32
        Self.appendUInt64LE(2, to: &arrPayload) // count = 2
        Self.appendUInt32LE(10, to: &arrPayload)
        Self.appendUInt32LE(20, to: &arrPayload)

        let validV3 = Self.buildSyntheticGguf(
            version: 3,
            kvEntries: [
                ("general.alignment", 4, alignPayload),
                ("general.architecture", 8, strPayload),
                ("tlm.extra_ids", 9, arrPayload),
            ],
            tensors: [
                ("lin.weight", [3, 2], 24, nil, Self.int8Data([2, -4, 6, -8, 10, -12])),
                ("lin.scale", [1], 0, nil, Self.floatData([0.5])),
                ("emb.weight", [2, 2], 24, nil, Self.int8Data([1, 2, -3, 4])),
                ("emb.scale", [2], 0, nil, Self.floatData([0.25, 0.5])),
                ("pos.weight", [2, 2], 0, nil, Self.floatData([1.0, 2.0, 3.0, 4.0])),
            ],
            alignment: 64
        )
        let weightsV3 = try TlmWeights(data: validV3)
        let lin = try weightsV3.get("lin.weight")
        XCTAssertEqual(lin.kind, 1)
        XCTAssertEqual(lin.dims, [2, 3]) // reversed from GGML [ne0=3, ne1=2]
        XCTAssertNil(lin.f)
        XCTAssertEqual(lin.scale, 0.5)
        XCTAssertEqual(try weightsV3.f("lin.weight"), [1.0, -2.0, 3.0, -4.0, 5.0, -6.0])

        let emb = try weightsV3.get("emb")
        XCTAssertEqual(emb.kind, 2)
        XCTAssertEqual(emb.dims, [2, 2])
        XCTAssertEqual(emb.rowScale, [0.25, 0.5])
        XCTAssertEqual(try weightsV3.f("pos"), [1.0, 2.0, 3.0, 4.0])

        // 2. Valid GGUF v2 is also accepted
        let validV2 = Self.buildSyntheticGguf(
            version: 2,
            tensors: [("bias", [2], 0, nil, Self.floatData([1.5, -2.5]))]
        )
        let weightsV2 = try TlmWeights(data: validV2)
        XCTAssertEqual(try weightsV2.f("bias"), [1.5, -2.5])

        // 3. Unsupported GGUF versions (outside 2 and 3) are rejected
        for badVersion in [UInt32(1), UInt32(4)] {
            let badVerData = Self.buildSyntheticGguf(version: badVersion, tensors: [])
            XCTAssertThrowsError(try TlmWeights(data: badVerData)) { error in
                guard case TlmWeightsError.unsupportedVersion(let v) = error else {
                    XCTFail("Expected unsupportedVersion(\(badVersion)), got \(error)")
                    return
                }
                XCTAssertEqual(v, badVersion)
            }
        }

        // 4. Bad magic (including removed legacy TLW1) is rejected
        for badMagic in [Data("NOPE1234".utf8), Data("TLW1\u{00}\u{00}\u{00}\u{00}".utf8)] {
            XCTAssertThrowsError(try TlmWeights(data: badMagic)) { error in
                guard case TlmWeightsError.badMagic = error else {
                    XCTFail("Expected badMagic, got \(error)")
                    return
                }
            }
        }

        // 5. Truncated buffers are rejected (empty, short magic, short header, mid-KV, and mid-tensor payload past padding)
        for truncated in [
            Data(),
            Data("GGU".utf8),
            Data("GGUF\u{03}\u{00}\u{00}\u{00}".utf8),
            validV3.prefix(30),
            validV3.prefix(validV3.count - 50),
        ] {
            XCTAssertThrowsError(try TlmWeights(data: Data(truncated))) { error in
                guard case TlmWeightsError.truncated = error else {
                    XCTFail("Expected truncated for len=\(truncated.count), got \(error)")
                    return
                }
            }
        }

        // 6. Unsupported GGML tensor type is rejected
        let badTypeData = Self.buildSyntheticGguf(
            tensors: [("bad.weight", [4], 8, nil, Data(repeating: 0, count: 16))]
        )
        XCTAssertThrowsError(try TlmWeights(data: badTypeData)) { error in
            guard case TlmWeightsError.unsupportedTensorType(let t, let name) = error else {
                XCTFail("Expected unsupportedTensorType, got \(error)")
                return
            }
            XCTAssertEqual(t, 8)
            XCTAssertEqual(name, "bad.weight")
        }

        // 7. Unaligned tensor offset is rejected
        let unalignedData = Self.buildSyntheticGguf(
            tensors: [("bias", [1], 0, 1, Data(repeating: 0, count: 32))]
        )
        XCTAssertThrowsError(try TlmWeights(data: unalignedData)) { error in
            guard case TlmWeightsError.invalidLayout = error else {
                XCTFail("Expected invalidLayout for unaligned offset, got \(error)")
                return
            }
        }

        // 8. Out-of-bounds tensor offset is rejected
        let oobData = Self.buildSyntheticGguf(
            tensors: [("bias", [1], 0, 1024, Data(repeating: 0, count: 32))]
        )
        XCTAssertThrowsError(try TlmWeights(data: oobData)) { error in
            guard case TlmWeightsError.truncated = error else {
                XCTFail("Expected truncated for out-of-bounds offset, got \(error)")
                return
            }
        }

        // 9. I8 tensor without a matching .scale tensor is rejected
        let missingScaleData = Self.buildSyntheticGguf(
            tensors: [("orphan.weight", [2, 2], 24, nil, Self.int8Data([1, 2, 3, 4]))]
        )
        XCTAssertThrowsError(try TlmWeights(data: missingScaleData)) { error in
            guard case TlmWeightsError.missingTensor(let name) = error else {
                XCTFail("Expected missingTensor for missing .scale, got \(error)")
                return
            }
            XCTAssertEqual(name, "orphan.scale")
        }
    }

    func testTlmLoaderThrowsWhenGgufMissing() async throws {
        let dir = Self.assetsDirURL()
        final class LockedLog: @unchecked Sendable {
            private let lock = NSLock()
            private var items: [String] = []
            func append(_ item: String) {
                lock.lock()
                items.append(item)
                lock.unlock()
            }
            func snapshot() -> [String] {
                lock.lock()
                defer { lock.unlock() }
                return items
            }
        }

        for missingFile in ["s2s.q8_0.gguf", "ctx.q8_0.gguf"] {
            let requestedLog = LockedLog()
            do {
                _ = try await TlmLoader.load(readData: { name in
                    requestedLog.append(name)
                    if name == missingFile {
                        throw TlmLoaderError.missingAsset(name)
                    }
                    return try Data(contentsOf: dir.appendingPathComponent(name), options: .mappedIfSafe)
                })
                XCTFail("Expected TlmLoaderError.missingAsset(\(missingFile)) when \(missingFile) is missing")
            } catch let error as TlmLoaderError {
                guard case .missingAsset(let name) = error else {
                    XCTFail("Expected missingAsset(\(missingFile)), got \(error)")
                    return
                }
                XCTAssertEqual(name, missingFile)
            }
            let requested = requestedLog.snapshot()
            XCTAssertTrue(requested.contains(missingFile))
            XCTAssertFalse(requested.contains { $0.hasSuffix(".tlmw") })
        }
    }

    private static func referenceAttend(
        q: [Float], qo: Int,
        k: [Float], v: [Float],
        n: Int,
        heads: Int, d: Int,
        skip: [Bool]? = nil
    ) -> [Float] {
        var expected = [Float](repeating: 0, count: d)
        guard n > 0, heads > 0, d > 0 else { return expected }
        let dk = d / heads
        guard dk > 0 else { return expected }
        let scale = 1.0 / sqrtf(Float(dk))
        for h in 0..<heads {
            let ho = h * dk
            var scores = [Float](repeating: -3.4e38, count: n)
            var mx: Float = -3.4e38
            for j in 0..<n {
                if let skip = skip, skip[j] { continue }
                var sum: Float = 0
                for i in 0..<dk {
                    sum += q[qo + ho + i] * k[j * d + ho + i]
                }
                let s = sum * scale
                scores[j] = s
                if s > mx { mx = s }
            }
            var weights = [Float](repeating: 0, count: n)
            var z: Float = 0
            for j in 0..<n {
                if let skip = skip, skip[j] { continue }
                let e = expf(scores[j] - mx)
                weights[j] = e
                z += e
            }
            let inv = 1.0 / z
            for i in 0..<dk {
                var acc: Float = 0
                for j in 0..<n {
                    let w = weights[j]
                    if w == 0 { continue }
                    acc += w * v[j * d + ho + i]
                }
                expected[ho + i] = acc * inv
            }
        }
        return expected
    }

    private static func deterministicFloats(count: Int, seed: UInt64) -> [Float] {
        var state = seed
        var result = [Float](repeating: 0, count: count)
        for i in 0..<count {
            state = state &* 6364136223846793005 &+ 1442695040888963407
            let bits = UInt32(truncatingIfNeeded: state >> 32)
            result[i] = (Float(bits) / Float(UInt32.max)) * 2.0 - 1.0
        }
        return result
    }

    func testAttendMatchesReferenceWithoutSkip() {
        let d = 256
        let heads = 8
        let n = 16
        let q = Self.deterministicFloats(count: 3 * d, seed: 0x1234_5678)
        let k = Self.deterministicFloats(count: n * d, seed: 0x9ABC_DEF0)
        let v = Self.deterministicFloats(count: n * d, seed: 0x0FED_CBA9)
        let qo = 2 * d
        let oo = d
        let sentinel: Float = -123.5
        var out = [Float](repeating: sentinel, count: 3 * d)
        var sc = [Float](repeating: 0, count: n)

        TlmNn.attend(
            q: q, qo: qo,
            k: k, v: v,
            n: n,
            out: &out, oo: oo,
            heads: heads, d: d,
            sc: &sc
        )

        let expected = Self.referenceAttend(q: q, qo: qo, k: k, v: v, n: n, heads: heads, d: d)
        for i in 0..<d {
            XCTAssertEqual(out[oo + i], expected[i], accuracy: 1e-5, "Mismatch at output index \(i)")
        }
        for i in 0..<oo {
            XCTAssertEqual(out[i], sentinel, "Prefix sentinel modified at index \(i)")
        }
        for i in (oo + d)..<out.count {
            XCTAssertEqual(out[i], sentinel, "Suffix sentinel modified at index \(i)")
        }
    }

    func testAttendMatchesReferenceWithSkipMask() {
        let d = 128
        let heads = 4
        let n = 11
        let q = Self.deterministicFloats(count: 3 * d, seed: 0xCAFE_BABE)
        var k = Self.deterministicFloats(count: n * d, seed: 0xDEAD_BEEF)
        var v = Self.deterministicFloats(count: n * d, seed: 0xFACE_B00C)
        let skip = [true, true, false, false, true, false, false, false, true, true, true]

        // Poison skipped key/value rows so any accidental read fails loudly.
        for j in 0..<n where skip[j] {
            for i in 0..<d {
                k[j * d + i] = 1e12
                v[j * d + i] = -1e12
            }
        }

        let qo = d
        let oo = 0
        var out = [Float](repeating: 7.0, count: d)
        var sc = [Float](repeating: 0, count: n)

        TlmNn.attend(
            q: q, qo: qo,
            k: k, v: v,
            n: n,
            out: &out, oo: oo,
            heads: heads, d: d,
            sc: &sc,
            skip: skip
        )

        let expected = Self.referenceAttend(q: q, qo: qo, k: k, v: v, n: n, heads: heads, d: d, skip: skip)
        for i in 0..<d {
            XCTAssertEqual(out[i], expected[i], accuracy: 1e-5, "Masked mismatch at output index \(i)")
        }
    }

    func testAttendHandlesZeroLengthAndEmptyInputs() {
        var out: [Float] = [1, 2, 3, 4]
        var sc: [Float] = [0, 0]
        let q: [Float] = [1, 2, 3, 4]
        let k: [Float] = [1, 2, 3, 4]
        let v: [Float] = [1, 2, 3, 4]

        TlmNn.attend(q: q, qo: 0, k: k, v: v, n: 0, out: &out, oo: 0, heads: 2, d: 4, sc: &sc)
        XCTAssertEqual(out, [1, 2, 3, 4])

        var emptyOut: [Float] = []
        var emptySc: [Float] = []
        TlmNn.attend(q: [], qo: 0, k: [], v: [], n: 0, out: &emptyOut, oo: 0, heads: 2, d: 4, sc: &emptySc)
        XCTAssertTrue(emptyOut.isEmpty)

        TlmNn.attend(q: [], qo: 0, k: k, v: v, n: 1, out: &out, oo: 0, heads: 2, d: 4, sc: &sc)
        XCTAssertEqual(out, [1, 2, 3, 4])
    }

    func testAttendLatencyBenchmark() throws {
        let d = 256
        let heads = 8
        let n = 34
        let iterations = 4000
        let q = Self.deterministicFloats(count: d, seed: 0x1111_2222)
        let k = Self.deterministicFloats(count: n * d, seed: 0x3333_4444)
        let v = Self.deterministicFloats(count: n * d, seed: 0x5555_6666)
        var out = [Float](repeating: 0, count: d)
        var sc = [Float](repeating: 0, count: n)

        // Warmup
        for _ in 0..<100 {
            TlmNn.attend(q: q, qo: 0, k: k, v: v, n: n, out: &out, oo: 0, heads: heads, d: d, sc: &sc)
        }

        let t0 = DispatchTime.now().uptimeNanoseconds
        var checksum: Float = 0
        for _ in 0..<iterations {
            TlmNn.attend(q: q, qo: 0, k: k, v: v, n: n, out: &out, oo: 0, heads: heads, d: d, sc: &sc)
            checksum += out[0]
        }
        let elapsedMs = Double(DispatchTime.now().uptimeNanoseconds - t0) / 1_000_000.0
        let usPerCall = (elapsedMs * 1000.0) / Double(iterations)
        print(String(format: "[BENCH] TlmNn.attend (d=%d, h=%d, n=%d, iters=%d): %.2f ms (%.3f us/call, checksum=%.4f)", d, heads, n, iterations, elapsedMs, usPerCall, checksum))
        XCTAssertTrue(checksum.isFinite)

        if let benchDirPath = ProcessInfo.processInfo.environment["TLM_BENCH_ASSETS_DIR"] {
            let benchDir = URL(fileURLWithPath: benchDirPath, isDirectory: true)
            let cfgData = try Data(contentsOf: benchDir.appendingPathComponent("config.json"))
            let vocabData = try Data(contentsOf: benchDir.appendingPathComponent("vocab.json"))
            let s2sURL = benchDir.appendingPathComponent("s2s.q8_0.gguf")
            let s2sData = try Data(contentsOf: s2sURL)
            let cfg = try JSONSerialization.jsonObject(with: cfgData) as! [String: Any]
            let vocab = try JSONSerialization.jsonObject(with: vocabData) as! [String: Any]
            let m = cfg["cfg"] as! [String: Any]
            let srcVocab = vocab["src"] as! [String]
            let tgtVocab = vocab["tgt"] as! [String]
            let neural = try SwiftNeural(
                data: s2sData,
                vocabSrc: srcVocab,
                vocabTgt: tgtVocab,
                maxSrc: cfg["max_src"] as! Int,
                d: m["d"] as! Int,
                heads: m["h"] as! Int,
                nEnc: m["enc"] as! Int,
                nDec: m["dec"] as! Int,
                lower: srcVocab.count < 50
            )
            let words = ["prabidhiharu", "kathmandubata", "transliteration", "namaste", "byakaran"]

            // Warmup
            let warmEnc = try neural.encode(word: "namaste", lang: "ne")
            _ = try neural.beam(enc: warmEnc, k: 5)

            let n0 = DispatchTime.now().uptimeNanoseconds
            var topWords: [String] = []
            for _ in 0..<3 {
                for w in words {
                    let enc = try neural.encode(word: w, lang: "ne")
                    let beams = try neural.beam(enc: enc, k: 5)
                    topWords.append(beams.first?.0 ?? "")
                }
            }
            let neuralMs = Double(DispatchTime.now().uptimeNanoseconds - n0) / 1_000_000.0
            print(String(format: "[BENCH] SwiftNeural uncached encode+beam (15 calls): %.2f ms (%.2f ms/call, top=%@)", neuralMs, neuralMs / 15.0, topWords.prefix(5).joined(separator: ",")))
            XCTAssertEqual(topWords.count, 15)
        }
    }

    func testRun4DirectVariantsAndTawLock() async throws {
        let engine = try await TlmLoader.load(from: Self.assetsDirURL(), usePrefixes: false).engine
        let directCases: [(String, String)] = [
            ("taw", "त"),
            ("vay", "भए"),
            ("vae", "भए"),
            ("mamu", "मामु"),
            ("manxaina", "मन छैन"),
            ("chodihaleu", "छोडिहाल्यौ"),
            ("uthaisena", "उठाइनस्"),
            ("rajniti", "राजनीति"),
            ("bewastha", "व्यवस्था"),
            ("gardinu", "गरिदिनु"),
            ("vhanne", "भन्ने"),
            ("vayeni", "भए नि"),
            ("denxu", "दिन्छु"),
        ]
        XCTAssertTrue(engine.definitive.contains("taw"), "taw must be locked in definitive set")
        for (roman, expected) in directCases {
            let cands = try engine.candidates(roman, n: 8)
            XCTAssertTrue(cands.contains(expected), "Expected '\(expected)' in candidates for '\(roman)', got \(cands)")
        }
        XCTAssertEqual(try engine.transliterate("taw"), "त")
    }

    func testV11FreqTabAndDirectRanking() async throws {
        let dir = Self.assetsDirURL()
        let loadResult = try await TlmLoader.load(from: dir)
        let engine = loadResult.engine
        XCTAssertNotNil(engine.freqTab, "freq_ne.bin must load into TlmFreqTab: \(loadResult.notes)")
        XCTAssertNotNil(engine.prefixes, "prefixes.bin (fingerprint v3) must validate cleanly: \(loadResult.notes)")

        // Direct frequency table lookups match known Nepali spellings and return NaN on unseen strings
        let ft = try XCTUnwrap(engine.freqTab)
        XCTAssertFalse(ft.logf("नेपाल").isNaN)
        XCTAssertFalse(ft.logf("अलि").isNaN)
        XCTAssertFalse(ft.logf("बजे").isNaN)
        XCTAssertFalse(ft.logf("कि").isNaN)
        XCTAssertTrue(ft.logf("असम्भवशब्द१२३").isNaN)

        // Direct dictionary rankings & number/Latin context
        XCTAssertEqual(try engine.suggest(left: "", roman: "ali").words.first, "अलि")
        XCTAssertEqual(try engine.suggest(left: "", roman: "baje").words.first, "बजे")
        XCTAssertEqual(try engine.suggest(left: "", roman: "ki").words.first, "कि")
        XCTAssertEqual(try engine.transliterate("ki"), "कि")
        XCTAssertEqual(try engine.transliterate("6:30 baje"), "६:३० बजे")

        // Invalid/missing freq_ne.bin falls back cleanly to lexicon scoring without crashing
        let corruptRes = try await TlmLoader.load(readData: { name in
            if name == "freq_ne.bin" { return Data([0x00, 0x01, 0x02, 0x03]) }
            return try Data(contentsOf: dir.appendingPathComponent(name), options: .mappedIfSafe)
        })
        XCTAssertNil(corruptRes.engine.freqTab)
        XCTAssertTrue(corruptRes.notes.contains { $0.contains("Frequency table unavailable") })
        XCTAssertEqual(try corruptRes.engine.transliterate("namaste"), "नमस्ते")
    }

    // MARK: - Batched int8 projection tests & benchmarks

    func testTlmLinBatchedMatchesMv() throws {
        let dir = Self.assetsDirURL()
        let s2sWeights = try TlmWeights(contentsOf: dir.appendingPathComponent("s2s.q8_0.gguf"))
        let int8Layers: [(String, TlmLin)] = [
            ("enc.0.att.q", try s2sWeights.lin("enc.0.att.q")),
            ("enc.0.ff.a", try s2sWeights.lin("enc.0.ff.a")),
            ("enc.0.ff.b", try s2sWeights.lin("enc.0.ff.b")),
            ("out", try s2sWeights.lin("out")),
        ]

        // Also build synthetic int8 (non-multiple of tileRows) and float32 linear layers.
        let synNOut = 135
        let synNIn = 97
        let synInt8Raw: [Int8] = (0..<(synNOut * synNIn)).map { idx in
            let v = ((idx * 37 + 13) % 251) - 125
            return Int8(v)
        }
        let synFloatW = Self.deterministicFloats(count: synNOut * synNIn, seed: 0x5151_6262)
        let synBias = Self.deterministicFloats(count: synNOut, seed: 0x7373_8484)
        let synGguf = Self.buildSyntheticGguf(
            tensors: [
                ("q.weight", [UInt64(synNIn), UInt64(synNOut)], 24, nil, Self.int8Data(synInt8Raw)),
                ("q.scale", [1], 0, nil, Self.floatData([0.03125])),
                ("q.bias", [UInt64(synNOut)], 0, nil, Self.floatData(synBias)),
                ("f.weight", [UInt64(synNIn), UInt64(synNOut)], 0, nil, Self.floatData(synFloatW)),
                ("f.bias", [UInt64(synNOut)], 0, nil, Self.floatData(synBias)),
            ]
        )
        let synWeights = try TlmWeights(data: synGguf)
        let allLayers: [(String, TlmLin)] = int8Layers + [
            ("synthetic.int8", try synWeights.lin("q")),
            ("synthetic.float32", try synWeights.lin("f")),
        ]

        let batchSizes = [1, 5, 11, 34]
        var rowScratch: [Float] = []
        var stripScratch: [Float] = []

        for (name, lin) in allLayers {
            for batch in batchSizes {
                let xo = 7
                let yo = 11
                let sentinel: Float = -999.25
                let x = Self.deterministicFloats(count: xo + batch * lin.nIn + 5, seed: UInt64(batch * 1009 + lin.nOut * 31 + lin.nIn))
                var yExpected = [Float](repeating: sentinel, count: yo + batch * lin.nOut + 5)
                var yActual = [Float](repeating: sentinel, count: yo + batch * lin.nOut + 5)

                for b in 0..<batch {
                    lin.mv(x, xo + b * lin.nIn, &yExpected, yo + b * lin.nOut, rowScratch: &rowScratch)
                }
                lin.mm(x, xo, batch: batch, &yActual, yo, stripScratch: &stripScratch)

                for i in 0..<yo {
                    XCTAssertEqual(yActual[i], sentinel, "\(name) B=\(batch) prefix sentinel clobbered at \(i)")
                }
                for i in (yo + batch * lin.nOut)..<yActual.count {
                    XCTAssertEqual(yActual[i], sentinel, "\(name) B=\(batch) suffix sentinel clobbered at \(i)")
                }
                for b in 0..<batch {
                    for o in 0..<lin.nOut {
                        let idx = yo + b * lin.nOut + o
                        XCTAssertEqual(
                            yActual[idx],
                            yExpected[idx],
                            accuracy: 1e-4,
                            "\(name) B=\(batch) mismatch at b=\(b) o=\(o)"
                        )
                    }
                }
            }
        }
    }

    func testStepCausalBatchAndScoreParity() throws {
        let dir = Self.assetsDirURL()
        let cfg = try JSONSerialization.jsonObject(with: Data(contentsOf: dir.appendingPathComponent("config.json"))) as! [String: Any]
        let vocab = try JSONSerialization.jsonObject(with: Data(contentsOf: dir.appendingPathComponent("vocab.json"))) as! [String: Any]
        let m = cfg["cfg"] as! [String: Any]
        let srcVocab = vocab["src"] as! [String]
        let tgtVocab = vocab["tgt"] as! [String]

        let s2sData = try Data(contentsOf: dir.appendingPathComponent("s2s.q8_0.gguf"), options: .mappedIfSafe)
        let s2sWeights = try TlmWeights(data: s2sData)
        let net = try TlmSeq2Seq(
            weights: s2sWeights,
            d: m["d"] as! Int,
            heads: m["h"] as! Int,
            nEnc: m["enc"] as! Int,
            nDec: m["dec"] as! Int,
            nTgt: tgtVocab.count
        )
        let neural = try SwiftNeural(
            data: s2sData,
            vocabSrc: srcVocab,
            vocabTgt: tgtVocab,
            maxSrc: cfg["max_src"] as! Int,
            d: m["d"] as! Int,
            heads: m["h"] as! Int,
            nEnc: m["enc"] as! Int,
            nDec: m["dec"] as! Int,
            lower: srcVocab.count < 50
        )

        var t2iScalar: [UnicodeScalar: Int] = [:]
        for (i, tok) in tgtVocab.enumerated() {
            if tok.unicodeScalars.count == 1, let sc = tok.unicodeScalars.first {
                t2iScalar[sc] = i
            }
        }
        func tokenizeTgt(_ cand: String) -> [Int] {
            var a = [1]
            for sc in cand.unicodeScalars {
                a.append(t2iScalar[sc]!)
            }
            a.append(2)
            return a
        }
        func referenceSequentialScore(_ enc: TlmSeq2Seq.Enc, cands: [String]) -> [Float] {
            let r = net.newScr()
            var stepOut = [Float](repeating: 0, count: net.nTgt)
            return cands.map { cand in
                let t = tokenizeTgt(cand)
                let st = net.newDec()
                var total: Float = 0
                for j in 0..<(t.count - 1) {
                    net.step(enc, st, token: t[j], pos: j, r, out: &stepOut)
                    total += stepOut[t[j + 1]]
                }
                return total
            }
        }

        // 1. Direct TlmSeq2Seq.stepCausalBatch vs sequential TlmSeq2Seq.step (full, split prefix+suffix, and single-token).
        let encAny = try neural.encode(word: "prabidhiharu", lang: "ne")
        let enc = encAny as! TlmSeq2Seq.Enc
        let fullTokens = tokenizeTgt("प्रविधिहरू")
        let steps = fullTokens.count - 1
        let nTgt = net.nTgt

        let refScr = net.newScr()
        let refDec = net.newDec()
        var refLp = [Float](repeating: 0, count: steps * nTgt)
        var stepOut = [Float](repeating: 0, count: nTgt)
        for j in 0..<steps {
            net.step(enc, refDec, token: fullTokens[j], pos: j, refScr, out: &stepOut)
            for v in 0..<nTgt {
                refLp[j * nTgt + v] = stepOut[v]
            }
        }

        // Full sequence in one stepCausalBatch call.
        let fullScr = net.newScr()
        let fullDec = net.newDec()
        var fullLp = [Float](repeating: 0, count: steps * nTgt)
        try net.stepCausalBatch(enc, fullDec, tokens: fullTokens, tokenOffset: 0, startPos: 0, count: steps, fullScr, out: &fullLp, outOffset: 0)
        for idx in 0..<(steps * nTgt) {
            XCTAssertEqual(fullLp[idx], refLp[idx], accuracy: 1e-4, "stepCausalBatch full mismatch at \(idx)")
        }

        // Split prefix (3 tokens) + suffix (remaining tokens) reusing KV cache.
        let splitAt = 3
        let splitScr = net.newScr()
        let splitDec = net.newDec()
        var splitLp = [Float](repeating: 0, count: steps * nTgt)
        try net.stepCausalBatch(enc, splitDec, tokens: fullTokens, tokenOffset: 0, startPos: 0, count: splitAt, splitScr, out: &splitLp, outOffset: 0)
        try net.stepCausalBatch(enc, splitDec, tokens: fullTokens, tokenOffset: splitAt, startPos: splitAt, count: steps - splitAt, splitScr, out: &splitLp, outOffset: splitAt * nTgt)
        for idx in 0..<(steps * nTgt) {
            XCTAssertEqual(splitLp[idx], refLp[idx], accuracy: 1e-4, "stepCausalBatch split mismatch at \(idx)")
        }

        // Single-token causal batch (count = 1).
        let singleScr = net.newScr()
        let singleDec = net.newDec()
        var singleLp = [Float](repeating: 0, count: nTgt)
        try net.stepCausalBatch(enc, singleDec, tokens: fullTokens, tokenOffset: 0, startPos: 0, count: 1, singleScr, out: &singleLp, outOffset: 0)
        for v in 0..<nTgt {
            XCTAssertEqual(singleLp[v], refLp[v], accuracy: 1e-4, "stepCausalBatch single-token mismatch at \(v)")
        }

        // 2. SwiftNeural.score parity across shared-prefix (including duplicate & prefix rem==0), disjoint, and single-token candidates.
        let sharedPrefixCands = ["प्रविधिहरू", "प्रविधि", "प्रविधिहरु", "प्रविधिमा", "प्रविधि", "प्रविधिहरूको"]
        let disjointCands = ["नेपाल", "काठमाडौँ", "नमस्ते", "व्याकरण"]
        let singleTokenCands = ["म", "क", "न", "म"]

        for (label, cands) in [
            ("shared-prefix", sharedPrefixCands),
            ("disjoint", disjointCands),
            ("single-token", singleTokenCands),
        ] {
            let expected = referenceSequentialScore(enc, cands: cands)
            let actual = try neural.score(enc: encAny, cands: cands)
            XCTAssertEqual(actual.count, expected.count)
            for i in 0..<cands.count {
                XCTAssertEqual(actual[i], expected[i], accuracy: 1e-4, "\(label) candidate \(cands[i]) score mismatch")
            }
        }

        // 3. Cancellation check via stale closure.
        neural.stale = { true }
        defer { neural.stale = nil }
        XCTAssertThrowsError(try neural.score(enc: encAny, cands: sharedPrefixCands)) { error in
            XCTAssertTrue(error is TlmStaleError, "Expected TlmStaleError, got \(error)")
        }
    }

    func testBatchedInt8DequantizationPassCount() throws {
        let dir = Self.assetsDirURL()
        let cfg = try JSONSerialization.jsonObject(with: Data(contentsOf: dir.appendingPathComponent("config.json"))) as! [String: Any]
        let vocab = try JSONSerialization.jsonObject(with: Data(contentsOf: dir.appendingPathComponent("vocab.json"))) as! [String: Any]
        let m = cfg["cfg"] as! [String: Any]
        let srcVocab = vocab["src"] as! [String]
        let tgtVocab = vocab["tgt"] as! [String]

        let s2sData = try Data(contentsOf: dir.appendingPathComponent("s2s.q8_0.gguf"), options: .mappedIfSafe)
        let s2sWeights = try TlmWeights(data: s2sData)
        let net = try TlmSeq2Seq(
            weights: s2sWeights,
            d: m["d"] as! Int,
            heads: m["h"] as! Int,
            nEnc: m["enc"] as! Int,
            nDec: m["dec"] as! Int,
            nTgt: tgtVocab.count
        )

        let ctxData = try Data(contentsOf: dir.appendingPathComponent("ctx.q8_0.gguf"), options: .mappedIfSafe)
        let ctxWords = try String(contentsOf: dir.appendingPathComponent("ctx_vocab.txt"), encoding: .utf8)
            .split(separator: "\n", omittingEmptySubsequences: false)
            .map(String.init)
        let ctx = try SwiftCtx(data: ctxData, words: ctxWords)

        TlmLin.trackDequantization = true
        defer {
            TlmLin.trackDequantization = false
            TlmLin.resetDequantizationCounters()
        }

        // 1. TlmSeq2Seq.encode: s=11 must dequantize each int8 matrix once (same as s=1).
        let d = m["d"] as! Int
        let nEnc = m["enc"] as! Int
        let nDec = m["dec"] as! Int
        let ff = m["ff"] as! Int
        let expectedEncCalls = nEnc * 6 + nDec * 2
        let expectedEncRows = nEnc * (5 * d + ff) + nDec * (2 * d)
        let expectedEncElems = nEnc * (4 * d * d + 2 * d * ff) + nDec * (2 * d * d)

        TlmLin.resetDequantizationCounters()
        _ = try net.encode([1], stale: nil)
        let enc1Calls = TlmLin.int8ProjectionCalls
        let enc1Rows = TlmLin.dequantizedInt8Rows
        let enc1Elems = TlmLin.dequantizedInt8Elements

        TlmLin.resetDequantizationCounters()
        let enc11 = try net.encode([1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11], stale: nil)
        XCTAssertEqual(TlmLin.int8ProjectionCalls, expectedEncCalls, "Expected \(expectedEncCalls) int8 projection passes in encode")
        XCTAssertEqual(TlmLin.int8ProjectionCalls, enc1Calls)
        XCTAssertEqual(TlmLin.dequantizedInt8Rows, enc1Rows)
        XCTAssertEqual(TlmLin.dequantizedInt8Elements, enc1Elems)
        XCTAssertEqual(TlmLin.dequantizedInt8Rows, expectedEncRows)
        XCTAssertEqual(TlmLin.dequantizedInt8Elements, expectedEncElems)

        // 2. TlmSeq2Seq.stepBatch / SwiftNeural.beam: k=5 active beams must perform 1 pass per int8 decoder layer.
        let r = net.newScr()
        let states = (0..<5).map { _ in net.newDec() }
        var lpBatch = [Float](repeating: 0, count: 5 * net.nTgt)

        TlmLin.resetDequantizationCounters()
        try net.stepBatch(enc11, states: states, activeIndices: [0], tokens: [1], activeCount: 1, pos: 0, r, out: &lpBatch)
        let dec1Calls = TlmLin.int8ProjectionCalls
        let dec1Rows = TlmLin.dequantizedInt8Rows
        let dec1Elems = TlmLin.dequantizedInt8Elements

        TlmLin.resetDequantizationCounters()
        try net.stepBatch(enc11, states: states, activeIndices: [0, 1, 2, 3, 4], tokens: [3, 4, 5, 6, 7], activeCount: 5, pos: 1, r, out: &lpBatch)
        XCTAssertEqual(TlmLin.int8ProjectionCalls, dec1Calls, "stepBatch dequantization calls must not scale with beam count")
        XCTAssertEqual(TlmLin.dequantizedInt8Rows, dec1Rows)
        XCTAssertEqual(TlmLin.dequantizedInt8Elements, dec1Elems)
        XCTAssertGreaterThanOrEqual(TlmLin.int8ProjectionCalls, nDec * 8)

        // Also verify full SwiftNeural.beam(k=5) matches step-by-step single-pass invariant.
        let neural = try SwiftNeural(
            data: s2sData,
            vocabSrc: srcVocab,
            vocabTgt: tgtVocab,
            maxSrc: cfg["max_src"] as! Int,
            d: m["d"] as! Int,
            heads: m["h"] as! Int,
            nEnc: m["enc"] as! Int,
            nDec: m["dec"] as! Int,
            lower: srcVocab.count < 50
        )
        let encodedWord = try neural.encode(word: "prabidhiharu", lang: "ne")
        TlmLin.resetDequantizationCounters()
        let beams = try neural.beam(enc: encodedWord, k: 5)
        XCTAssertFalse(beams.isEmpty)
        XCTAssertEqual(TlmLin.int8ProjectionCalls % dec1Calls, 0, "Each beam decode step must perform exactly one pass over decoder int8 layers")
        let decodeSteps = TlmLin.int8ProjectionCalls / dec1Calls
        XCTAssertGreaterThan(decodeSteps, 1)
        XCTAssertLessThanOrEqual(decodeSteps, 34)

        // 2b. TlmSeq2Seq.stepCausalBatch / SwiftNeural.score: one int8 weight pass per candidate suffix.
        let expectedScoreCallsPerCand = nDec * 8
        let expectedScoreElemsPerCand = nDec * (6 * d * d + 2 * d * ff)
        XCTAssertEqual(expectedScoreCallsPerCand, 16)
        XCTAssertEqual(expectedScoreElemsPerCand, 884_736)

        TlmLin.resetDequantizationCounters()
        let singleCandScores = try neural.score(enc: encodedWord, cands: ["प्रविधिहरू"])
        XCTAssertEqual(singleCandScores.count, 1)
        XCTAssertEqual(
            TlmLin.int8ProjectionCalls,
            expectedScoreCallsPerCand,
            "Single multi-token candidate must perform exactly nDec * 8 int8 projection calls"
        )
        XCTAssertEqual(
            TlmLin.dequantizedInt8Elements,
            expectedScoreElemsPerCand,
            "Single multi-token candidate must dequantize decoder weights exactly once"
        )

        // Disjoint multi-token candidates: calls scale by candidate count (not token count).
        let disjointCohort = ["प्रविधिहरू", "काठमाडौँ", "व्याकरण", "नमस्ते"]
        TlmLin.resetDequantizationCounters()
        let disjointScores = try neural.score(enc: encodedWord, cands: disjointCohort)
        XCTAssertEqual(disjointScores.count, disjointCohort.count)
        XCTAssertEqual(
            TlmLin.int8ProjectionCalls,
            disjointCohort.count * expectedScoreCallsPerCand,
            "SwiftNeural.score int8 projection calls must scale by candidate count, not token count"
        )
        XCTAssertEqual(
            TlmLin.dequantizedInt8Elements,
            disjointCohort.count * expectedScoreElemsPerCand
        )

        // Exact duplicate / prefix candidate (rem == 0) must not trigger extra dequantization passes.
        TlmLin.resetDequantizationCounters()
        let dupScores = try neural.score(enc: encodedWord, cands: ["प्रविधिहरू", "प्रविधिहरू"])
        XCTAssertEqual(dupScores.count, 2)
        XCTAssertEqual(dupScores[0], dupScores[1], accuracy: 1e-6)
        XCTAssertEqual(
            TlmLin.int8ProjectionCalls,
            expectedScoreCallsPerCand,
            "Exact duplicate candidate (rem == 0) must reuse cached log-probabilities with 0 extra passes"
        )

        // 3. SwiftCtx.encodeWindow: 11 active tokens must perform 1 pass per int8 linear layer (same as 1 active token).
        TlmLin.resetDequantizationCounters()
        ctx.encodeWindow([0, 0, 0, 0, 0, 6, 0, 0, 0, 0, 0])
        let ctx1Calls = TlmLin.int8ProjectionCalls
        let ctx1Rows = TlmLin.dequantizedInt8Rows
        let ctx1Elems = TlmLin.dequantizedInt8Elements

        TlmLin.resetDequantizationCounters()
        ctx.encodeWindow([1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11])
        XCTAssertEqual(TlmLin.int8ProjectionCalls, ctx1Calls, "encodeWindow dequantization calls must not scale with active token count")
        XCTAssertEqual(TlmLin.dequantizedInt8Rows, ctx1Rows)
        XCTAssertEqual(TlmLin.dequantizedInt8Elements, ctx1Elems)
    }

    func testBatchedInferenceLatencyBenchmark() throws {
        let dir = Self.assetsDirURL()
        let cfg = try JSONSerialization.jsonObject(with: Data(contentsOf: dir.appendingPathComponent("config.json"))) as! [String: Any]
        let vocab = try JSONSerialization.jsonObject(with: Data(contentsOf: dir.appendingPathComponent("vocab.json"))) as! [String: Any]
        let m = cfg["cfg"] as! [String: Any]
        let srcVocab = vocab["src"] as! [String]
        let tgtVocab = vocab["tgt"] as! [String]

        let s2sData = try Data(contentsOf: dir.appendingPathComponent("s2s.q8_0.gguf"), options: .mappedIfSafe)
        let s2sWeights = try TlmWeights(data: s2sData)
        let neural = try SwiftNeural(
            data: s2sData,
            vocabSrc: srcVocab,
            vocabTgt: tgtVocab,
            maxSrc: cfg["max_src"] as! Int,
            d: m["d"] as! Int,
            heads: m["h"] as! Int,
            nEnc: m["enc"] as! Int,
            nDec: m["dec"] as! Int,
            lower: srcVocab.count < 50
        )

        let ctxData = try Data(contentsOf: dir.appendingPathComponent("ctx.q8_0.gguf"), options: .mappedIfSafe)
        let ctxWords = try String(contentsOf: dir.appendingPathComponent("ctx_vocab.txt"), encoding: .utf8)
            .split(separator: "\n", omittingEmptySubsequences: false)
            .map(String.init)
        let ctx = try SwiftCtx(data: ctxData, words: ctxWords)

        // 1. Micro-benchmark: single-vector mv loop vs batched mm on real int8 FFN matrix (768x256, B=11).
        let ffA = try s2sWeights.lin("enc.0.ff.a")
        let batch = 11
        let x = Self.deterministicFloats(count: batch * ffA.nIn, seed: 0xA1B2_C3D4)
        var yMv = [Float](repeating: 0, count: batch * ffA.nOut)
        var yMm = [Float](repeating: 0, count: batch * ffA.nOut)
        var rowScratch: [Float] = []
        var stripScratch: [Float] = []

        for _ in 0..<5 {
            for b in 0..<batch { ffA.mv(x, b * ffA.nIn, &yMv, b * ffA.nOut, rowScratch: &rowScratch) }
            ffA.mm(x, 0, batch: batch, &yMm, 0, stripScratch: &stripScratch)
        }
        let microIters = 100
        let mvT0 = DispatchTime.now().uptimeNanoseconds
        for _ in 0..<microIters {
            for b in 0..<batch {
                ffA.mv(x, b * ffA.nIn, &yMv, b * ffA.nOut, rowScratch: &rowScratch)
            }
        }
        let mvMs = Double(DispatchTime.now().uptimeNanoseconds - mvT0) / 1_000_000.0

        let mmT0 = DispatchTime.now().uptimeNanoseconds
        for _ in 0..<microIters {
            ffA.mm(x, 0, batch: batch, &yMm, 0, stripScratch: &stripScratch)
        }
        let mmMs = Double(DispatchTime.now().uptimeNanoseconds - mmT0) / 1_000_000.0
        let microSpeedup = mvMs / max(mmMs, 0.001)
        print(String(format: "[BENCH] TlmLin enc.0.ff.a (768x256, B=%d, iters=%d): mv=%.2f ms vs mm=%.2f ms (%.2fx speedup)", batch, microIters, mvMs, mmMs, microSpeedup))
        XCTAssertLessThan(mmMs, mvMs, "Batched TlmLin.mm should be faster than per-vector TlmLin.mv loop")

        // 2. End-to-end uncached encode, beam, and encodeWindow timings.
        let words = ["prabidhiharu", "kathmandubata", "transliteration", "namaste", "byakaran"]
        let warmEnc = try neural.encode(word: "namaste", lang: "ne")
        _ = try neural.beam(enc: warmEnc, k: 5)

        let encT0 = DispatchTime.now().uptimeNanoseconds
        var encoded: [Any] = []
        for _ in 0..<3 {
            for w in words {
                encoded.append(try neural.encode(word: w, lang: "ne"))
            }
        }
        let encMs = Double(DispatchTime.now().uptimeNanoseconds - encT0) / 1_000_000.0

        let beamT0 = DispatchTime.now().uptimeNanoseconds
        var topWords: [String] = []
        for enc in encoded {
            let beams = try neural.beam(enc: enc, k: 5)
            topWords.append(beams.first?.0 ?? "")
        }
        let beamMs = Double(DispatchTime.now().uptimeNanoseconds - beamT0) / 1_000_000.0

        let win = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11]
        for _ in 0..<5 { ctx.encodeWindow(win) }
        let ctxIters = 40
        let ctxT0 = DispatchTime.now().uptimeNanoseconds
        for _ in 0..<ctxIters {
            ctx.encodeWindow(win)
        }
        let ctxMs = Double(DispatchTime.now().uptimeNanoseconds - ctxT0) / 1_000_000.0

        print(String(format: "[BENCH] Uncached encode (15 calls): %.2f ms (%.2f ms/call)", encMs, encMs / 15.0))
        print(String(format: "[BENCH] Uncached beam k=5 (15 calls): %.2f ms (%.2f ms/call, top=%@)", beamMs, beamMs / 15.0, topWords.prefix(5).joined(separator: ",")))
        print(String(format: "[BENCH] Uncached encodeWindow 11-active (%d calls): %.2f ms (%.2f ms/call)", ctxIters, ctxMs, ctxMs / Double(ctxIters)))

        // 3. SwiftNeural.score before-and-after latency benchmark on a fixed Nepali candidate cohort.
        let scoreNet = try TlmSeq2Seq(
            weights: s2sWeights,
            d: m["d"] as! Int,
            heads: m["h"] as! Int,
            nEnc: m["enc"] as! Int,
            nDec: m["dec"] as! Int,
            nTgt: tgtVocab.count
        )
        var t2iScalar: [UnicodeScalar: Int] = [:]
        for (i, tok) in tgtVocab.enumerated() {
            if tok.unicodeScalars.count == 1, let sc = tok.unicodeScalars.first {
                t2iScalar[sc] = i
            }
        }
        let scoreCohort = [
            "प्रविधिहरू", "प्रविधिहरु", "प्रविधिमा", "प्रविधि",
            "काठमाडौँबाट", "काठमाडौँ", "नमस्ते", "व्याकरण",
        ]
        let scoreEncAny = try neural.encode(word: "prabidhiharu", lang: "ne")
        let scoreEnc = scoreEncAny as! TlmSeq2Seq.Enc
        let scoreSeqs: [[Int]] = scoreCohort.map { cand in
            var a = [1]
            for sc in cand.unicodeScalars { a.append(t2iScalar[sc]!) }
            a.append(2)
            return a
        }
        let seqScr = scoreNet.newScr()
        var seqStepOut = [Float](repeating: 0, count: scoreNet.nTgt)
        func runSequentialBaseline() -> [Float] {
            var order = Array(0..<scoreSeqs.count)
            order.sort { a, b in
                let x = scoreSeqs[a]
                let y = scoreSeqs[b]
                var i = 0
                while i < x.count && i < y.count && x[i] == y[i] { i += 1 }
                if i < x.count && i < y.count { return x[i] < y[i] }
                return x.count < y.count
            }
            var lpCache = (0..<scoreNet.maxPos).map { _ in [Float](repeating: 0, count: scoreNet.nTgt) }
            var out = [Float](repeating: -1e9, count: scoreSeqs.count)
            seqScr.consumedLen = 0
            for ci in order {
                let t = scoreSeqs[ci]
                var common = 0
                while common < seqScr.consumedLen && common < t.count - 1 && seqScr.consumed[common] == t[common] {
                    common += 1
                }
                for j in common..<(t.count - 1) {
                    scoreNet.step(scoreEnc, seqScr.dec, token: t[j], pos: j, seqScr, out: &seqStepOut)
                    lpCache[j] = seqStepOut
                    seqScr.consumed[j] = t[j]
                }
                seqScr.consumedLen = t.count - 1
                var s: Float = 0
                for j in 0..<(t.count - 1) { s += lpCache[j][t[j + 1]] }
                out[ci] = s
            }
            return out
        }

        // Warmup
        _ = runSequentialBaseline()
        _ = try neural.score(enc: scoreEncAny, cands: scoreCohort)

        let scoreIters = 10
        let seqScoreT0 = DispatchTime.now().uptimeNanoseconds
        var seqScores: [Float] = []
        for _ in 0..<scoreIters {
            seqScores = runSequentialBaseline()
        }
        let seqScoreMs = Double(DispatchTime.now().uptimeNanoseconds - seqScoreT0) / 1_000_000.0

        let batchScoreT0 = DispatchTime.now().uptimeNanoseconds
        var batchScores: [Float] = []
        for _ in 0..<scoreIters {
            batchScores = try neural.score(enc: scoreEncAny, cands: scoreCohort)
        }
        let batchScoreMs = Double(DispatchTime.now().uptimeNanoseconds - batchScoreT0) / 1_000_000.0
        let scoreSpeedup = seqScoreMs / max(batchScoreMs, 0.001)
        print(String(format: "[BENCH] SwiftNeural.score (%d cands, iters=%d): sequential=%.2f ms vs causalBatch=%.2f ms (%.2fx speedup)", scoreCohort.count, scoreIters, seqScoreMs, batchScoreMs, scoreSpeedup))
        for i in 0..<scoreCohort.count {
            XCTAssertEqual(batchScores[i], seqScores[i], accuracy: 1e-4)
        }

        XCTAssertEqual(topWords.count, 15)
        XCTAssertEqual(stripScratch.count * MemoryLayout<Float>.size, TlmLin.tileRows * ffA.nIn * MemoryLayout<Float>.size)
        XCTAssertLessThan(stripScratch.count * MemoryLayout<Float>.size, 1024 * 1024)
    }

    func testExpandedDigit6AndNumeralCounterFiltersAndGuardrails() async throws {
        XCTAssertEqual(altRoman("hun6"), "hunchha")
        XCTAssertEqual(altRoman("gar6"), "garchha")
        XCTAssertEqual(altRoman("par6"), "parchha")
        XCTAssertEqual(altRoman("lag6"), "lagchha")
        XCTAssertEqual(altRoman("6n"), "chhan")
        XCTAssertEqual(altRoman("hun6n"), "hunchhan")
        XCTAssertEqual(altRoman("v6"), "v6")
        XCTAssertEqual(altRoman("ipv6"), "ipv6")
        XCTAssertEqual(altRoman("2wata"), "duiwata")
        XCTAssertEqual(altRoman("2wota"), "duiwata")
        XCTAssertEqual(altRoman("2wotai"), "duiwatai")
        XCTAssertEqual(altRoman("10ta"), "10ta")
        XCTAssertEqual(altRoman("2din"), "2din")
        XCTAssertEqual(altRoman("5baje"), "5baje")

        let engine = try await TlmLoader.load(from: Self.assetsDirURL(), usePrefixes: false).engine
        let positive: [(String, String)] = [
            ("hun6", "हुन्छ"),
            ("gar6", "गर्छ"),
            ("par6", "पर्छ"),
            ("lag6", "लाग्छ"),
            ("6n", "छन्"),
            ("hun6n", "हुन्छन्"),
            ("2wata", "दुईवटा"),
            ("2wota", "दुईवटा"),
            ("10ta", "१०टा"),
            ("12jana", "१२जना"),
            ("20wata", "२०वटा"),
            ("20wota", "२०वटा"),
            ("2din", "२दिन"),
            ("5baje", "५बजे"),
            ("7arba", "७अर्ब"),
            ("18khoka", "१८खोका"),
            ("5lakh", "५लाख"),
            ("50hajar", "५०हजार"),
            ("3barsa", "३वर्ष"),
            ("2082ma", "२०८२मा"),
            ("100jana", "१००जना"),
        ]
        for (roman, expected) in positive {
            XCTAssertEqual(try engine.transliterate(roman), expected, "Expected \(roman) -> \(expected)")
        }

        let negative = [
            "6am", "6AM", "6pm", "v6", "i6", "a6", "ipv6", "mp3", "4k", "50k", "15k", "300k",
            "12months", "5g", "100mb", "1st", "2nd", "3rd", "1080p", "0ta", "500mA",
        ]
        for tok in negative {
            XCTAssertEqual(try engine.transliterate(tok), tok, "Expected \(tok) to remain Latin")
        }
        XCTAssertEqual(try engine.transliterate("2026"), "२०२६")
    }

    func testDandaDevlAndNepaliAbbreviationGuards() async throws {
        let engine = try await TlmLoader.load(from: Self.assetsDirURL()).engine

        // Devanagari numbered lists
        XCTAssertEqual(try engine.transliterate("१. पहिलो बुँदा २. दोस्रो बुँदा"), "१. पहिलो बुँदा २. दोस्रो बुँदा")
        // ASCII numbered lists with Devanagari digits
        XCTAssertEqual(try engine.transliterate("1. pahilo kura 2. dosro kura"), "१. पहिलो कुरा २. दोस्रो कुरा")
        // Single-token Nepali abbreviations
        for abbrev in ["डा.", "प्रा.", "ई.", "रू.", "रु.", "सं.", "पं.", "नं.", "पृ.", "स्व."] {
            XCTAssertEqual(try engine.transliterate(abbrev), abbrev, "Expected abbreviation '\(abbrev)' to keep period")
        }
        XCTAssertEqual(try engine.transliterate("डा. शर्मा"), "डा. शर्मा")
        // Dotted Devanagari initialisms
        XCTAssertEqual(try engine.transliterate("वि.सं."), "वि.सं.")
        XCTAssertEqual(try engine.transliterate("वि.सं. २०८०"), "वि.सं. २०८०")
        XCTAssertEqual(try engine.transliterate("ने.क.पा."), "ने.क.पा.")
        // Standard sentence-final periods (including spaced period)
        XCTAssertEqual(try engine.transliterate("म घर जान्छु."), "म घर जान्छु।")
        XCTAssertEqual(try engine.transliterate("ghar ."), "घर ।")
        XCTAssertEqual(try engine.transliterate("ghar\n."), "घर\n.")
    }

    private static func legacyRkeyReference(_ r: String) -> String {
        let rcl: [(String, String)] = [
            ("kshy", "C"), ("ksh", "C"), ("chh", "C"), ("ch", "C"), ("gny", "J"), ("gy", "J"), ("jny", "J"), ("jn", "J"),
            ("sh", "s"), ("kh", "K"), ("gh", "G"), ("th", "T"), ("dh", "D"), ("ph", "P"), ("bh", "B"), ("jh", "Z"),
            ("ee", "i"), ("ii", "i"), ("oo", "u"), ("uu", "u"), ("ks", "C"),
        ]
        let rsg: [UInt8: UInt8] = [
            UInt8(ascii: "x"): UInt8(ascii: "C"),
            UInt8(ascii: "6"): UInt8(ascii: "C"),
            UInt8(ascii: "f"): UInt8(ascii: "P"),
            UInt8(ascii: "w"): UInt8(ascii: "b"),
            UInt8(ascii: "v"): UInt8(ascii: "b"),
            UInt8(ascii: "z"): UInt8(ascii: "j"),
            UInt8(ascii: "q"): UInt8(ascii: "k"),
            UInt8(ascii: "c"): UInt8(ascii: "C"),
        ]
        let hasLetter = r.utf8.contains {
            ($0 >= UInt8(ascii: "a") && $0 <= UInt8(ascii: "z")) ||
                ($0 >= UInt8(ascii: "A") && $0 <= UInt8(ascii: "Z"))
        }
        guard hasLetter else { return "" }
        var bytes: [UInt8] = []
        bytes.reserveCapacity(r.utf8.count)
        var runByte: UInt8 = 0
        var runLen = 0
        for raw in r.utf8 {
            let b: UInt8
            if raw >= UInt8(ascii: "a") && raw <= UInt8(ascii: "z") {
                b = raw
            } else if raw >= UInt8(ascii: "A") && raw <= UInt8(ascii: "Z") {
                b = raw &+ 32
            } else if raw == UInt8(ascii: "6") {
                b = raw
            } else {
                continue
            }
            if b >= UInt8(ascii: "a") && b <= UInt8(ascii: "z") {
                if b == runByte {
                    runLen += 1
                    if runLen == 3 {
                        bytes.removeLast()
                    } else if runLen < 3 {
                        bytes.append(b)
                    }
                } else {
                    runByte = b
                    runLen = 1
                    bytes.append(b)
                }
            } else {
                runByte = 0
                runLen = 0
                bytes.append(b)
            }
        }
        var s = String(decoding: bytes, as: UTF8.self)
        for (a, b) in rcl {
            s = s.scalarReplacing(a, with: b)
        }
        var mapped: [UInt8] = []
        mapped.reserveCapacity(s.utf8.count)
        for b in s.utf8 {
            mapped.append(rsg[b] ?? b)
        }
        guard !mapped.isEmpty else { return "" }
        var out: [UInt8] = []
        out.reserveCapacity(mapped.count)
        out.append(mapped[0])
        for i in 1..<mapped.count {
            let c = mapped[i]
            if c == UInt8(ascii: "a") { continue }
            if out.last != c { out.append(c) }
        }
        return String(decoding: out, as: UTF8.self)
    }

    func testRkeySinglePassClustersMappingsAndEdgeCases() {
        // All 21 multi-byte phonetic clusters
        let clusterCases: [(String, String)] = [
            ("kshy", "C"), ("kshya", "C"),
            ("ksh", "C"), ("ksha", "C"),
            ("chh", "C"), ("chha", "C"),
            ("ch", "C"), ("cha", "C"),
            ("gny", "J"), ("gnya", "J"),
            ("gy", "J"), ("gyan", "Jn"),
            ("jny", "J"), ("jnya", "J"),
            ("jn", "J"), ("jnan", "Jn"),
            ("sh", "s"), ("shree", "sri"),
            ("kh", "K"), ("khana", "Kn"),
            ("gh", "G"), ("ghar", "Gr"),
            ("th", "T"), ("thiyo", "Tiyo"),
            ("dh", "D"), ("dhan", "Dn"),
            ("ph", "P"), ("phool", "Pul"),
            ("bh", "B"), ("bhat", "Bt"),
            ("jh", "Z"), ("jhanda", "Znd"),
            ("ee", "i"), ("geet", "git"),
            ("ii", "i"), ("diin", "din"),
            ("oo", "u"), ("fool", "Pul"),
            ("uu", "u"), ("duur", "dur"),
            ("ks", "C"), ("aksa", "aC"),
        ]
        for (inp, want) in clusterCases {
            XCTAssertEqual(TlmKeys.rkey(inp), want, "cluster rkey(\(inp))")
            XCTAssertEqual(TlmKeys.rkey(inp), Self.legacyRkeyReference(inp), "cluster parity rkey(\(inp))")
        }

        // All single-byte mappings (x, c, 6 -> C; f -> P; w, v -> b; z -> j; q -> k)
        let singleByteCases: [(String, String)] = [
            ("x", "C"), ("xa", "C"),
            ("c", "C"), ("ca", "C"),
            ("hun6", "hunC"), ("6n", "Cn"), ("a666", "aC"), ("666a", "C"),
            ("f", "P"), ("fal", "Pl"),
            ("w", "b"), ("wata", "bt"),
            ("v", "b"), ("vat", "bt"),
            ("z", "j"), ("zindagi", "jindgi"),
            ("q", "k"), ("quran", "kurn"),
        ]
        for (inp, want) in singleByteCases {
            XCTAssertEqual(TlmKeys.rkey(inp), want, "single-byte rkey(\(inp))")
            XCTAssertEqual(TlmKeys.rkey(inp), Self.legacyRkeyReference(inp), "single-byte parity rkey(\(inp))")
        }

        // 3+ letter run collapse vs 2-letter preservation, leading 'a', uppercase, empty, digits-only, non-ASCII
        let edgeCases: [(String, String)] = [
            ("", ""),
            ("   ", ""),
            ("12345", ""),
            ("6", ""),
            ("666", ""),
            ("!@#$%", ""),
            ("नमस्ते", ""),
            ("नमस्तेghar", "Gr"),
            ("café", "CP"),
            ("İ", ""),
            ("a", "a"),
            ("aa", "a"),
            ("aaa", "a"),
            ("ab", "ab"),
            ("aba", "ab"),
            ("ka", "k"),
            ("aka", "ak"),
            ("eee", "e"),
            ("ooo", "o"),
            ("iii", "i"),
            ("uuu", "u"),
            ("KSHY", "C"),
            ("ChhA", "C"),
            ("Nepal", "nepl"),
            ("HUN6", "hunC"),
            ("PhOoL", "Pul"),
        ]
        for (inp, want) in edgeCases {
            XCTAssertEqual(TlmKeys.rkey(inp), want, "edge rkey(\(inp))")
            XCTAssertEqual(TlmKeys.rkey(inp), Self.legacyRkeyReference(inp), "edge parity rkey(\(inp))")
        }
    }

    func testRkeyMatchesLegacyAcrossConfigKeepWordsAndOverlappingClusters() throws {
        let configURL = Self.rawAssetsDirURL().appendingPathComponent("config.json")
        let data = try Data(contentsOf: configURL)
        guard let cfg = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            XCTFail("Failed to parse config.json")
            return
        }
        let keepWords = cfg["keep"] as? [String] ?? []
        let keepTiers = cfg["keep_tiers"] as? [String: [String]] ?? [:]
        let chatKeepWords = keepTiers["chat"] ?? (cfg["chat_keep"] as? [String] ?? [])

        XCTAssertFalse(keepWords.isEmpty, "Expected non-empty keep list in config.json")
        XCTAssertFalse(chatKeepWords.isEmpty, "Expected non-empty keep_tiers.chat list in config.json")

        let overlappingClusters = [
            "kshy", "ksh", "kssh", "kshh", "kksh", "ks", "sh", "shh", "ssh",
            "chh", "ch", "cch", "chhh", "gny", "gy", "gnyh", "ggy",
            "jny", "jn", "jnyh", "jnh", "eei", "iee", "eeii", "oou", "uoo", "oouu",
            "kshychh", "ksshgny", "eeioou", "a666chh", "KSHY666", "kshya6",
        ]

        XCTAssertEqual(TlmKeys.rkey("kssh"), "Cs")
        XCTAssertEqual(TlmKeys.rkey("eei"), "i")
        XCTAssertEqual(TlmKeys.rkey("oou"), "u")

        let allInputs = keepWords + chatKeepWords + overlappingClusters
        for word in allInputs {
            let actual = TlmKeys.rkey(word)
            let expected = Self.legacyRkeyReference(word)
            XCTAssertEqual(actual, expected, "Mismatch for \(word): got \(actual), expected \(expected)")
        }
    }

    func testRkeyPerformance() {
        let samples = [
            "namaste", "kathmandu", "kshyatrapati", "chhaitra", "gnyanendra",
            "dhanyabaadddd", "hun6", "merooo", "shree", "phool",
            "kssh", "eei", "oou", "onlinekhabar", "Nepal", "parneeeee",
            "666", "12345", "नमस्तेghar", "jhanda",
        ]
        let batchCount = 10_000
        measure {
            var totalBytes = 0
            for idx in 0..<batchCount {
                totalBytes &+= TlmKeys.rkey(samples[idx % samples.count]).utf8.count
            }
            XCTAssertGreaterThan(totalBytes, 0)
        }
    }

    func testDirectFloorAndDirectSentCuratedEntriesBeatFreqTabCompetitors() async throws {
        // Default fallback dfloor must be -1.5 when omitted from config
        XCTAssertEqual(TlmParams().dfloor, -1.5)

        let dir = Self.assetsDirURL()
        let cfgData = try Data(contentsOf: dir.appendingPathComponent("config.json"))
        let cfgObj = try JSONSerialization.jsonObject(with: cfgData) as! [String: Any]
        let hybridObj = cfgObj["hybrid"] as! [String: Any]
        let params = TlmParams.fromConfig(hybridObj)
        XCTAssertEqual(params.dfloor, -1.5)
        XCTAssertEqual(params.directSent, 7.0)
        XCTAssertEqual(params.direct, 8.0)
        XCTAssertEqual(params.directStep, 3.0)
        XCTAssertEqual(params.ctxMargin, 4.5)

        let engine = try await TlmLoader.load(from: dir).engine
        let cases: [(String, String)] = [
            ("timle", "तिमीले"),
            ("tymley", "तिमीले"),
            ("tmle", "तिमीले"),
            ("sanchai", "सन्चै"),
            ("kta", "केटा"),
            ("kti", "केटी"),
            ("aauta", "एउटा"),
            ("ghato", "घट्यो"),
            ("deko", "दिएको"),
            ("esto", "यस्तो"),
            ("garni", "गर्ने"),
        ]
        for (roman, expected) in cases {
            XCTAssertEqual(try engine.transliterate(roman), expected, "Single-word mismatch for \(roman)")
            let sentTop = try engine.rankWord(roman, topn: 5, lang: "ne", sent: true).first?.word
            XCTAssertEqual(sentTop, expected, "Sentence-mode mismatch for \(roman)")
        }
    }

    func testUppercaseLatinGuardAcronymsVsNepaliWords() async throws {
        let engine = try await TlmLoader.load(from: Self.assetsDirURL(), usePrefixes: false).engine
        let acronyms = [
            "PM", "QR", "NPL", "AI", "CAN", "NTA", "RSP", "NEA", "IME",
            "OTP", "NEPSE", "COVID", "CCTV", "HTTP", "HTTPS", "JSON", "HTML", "USA",
        ]
        for tok in acronyms {
            XCTAssertTrue(engine.keepsLatin(tok), "Expected acronym \(tok) to stay Latin")
            XCTAssertEqual(try engine.transliterate(tok), tok, "Expected acronym \(tok) to remain Latin")
        }

        let nepaliCaps = [
            "NAMASTE", "KATHMANDU", "NEPAL", "SAHAKARI", "GAJEDI",
            "NATAK", "CHEPARE", "DEUBA", "BALEN", "CHHA", "KO",
        ]
        for tok in nepaliCaps {
            XCTAssertFalse(engine.keepsLatin(tok), "Expected uppercase Nepali word \(tok) not to stay Latin")
        }
        let directExpected: [(String, String)] = [
            ("NAMASTE", "नमस्ते"),
            ("KATHMANDU", "काठमाडौँ"),
            ("NEPAL", "नेपाल"),
            ("NATAK", "नाटक"),
            ("CHHA", "छ"),
            ("KO", "को"),
        ]
        for (tok, expected) in directExpected {
            XCTAssertEqual(try engine.transliterate(tok), expected, "Expected \(tok) -> \(expected)")
        }

        // Short 2-4 letter uppercase words absent from direct_ne.tsv stay Latin; pure digits fail ASCII letter check
        XCTAssertTrue(engine.keepsLatin("ABA"))
        XCTAssertTrue(engine.keepsLatin("THUG"))
        XCTAssertFalse(engine.keepsLatin("2080"))

        // Chat-keep uppercase tokens check keep before direct
        XCTAssertTrue(engine.keepsLatin("BRO"))
        XCTAssertTrue(engine.keepsLatin("VAT"))
        engine.chatKeepEnabled = false
        XCTAssertFalse(engine.keepsLatin("BRO"))
        XCTAssertFalse(engine.keepsLatin("VAT"))
        XCTAssertEqual(try engine.transliterate("BRO"), "ब्रो")
        XCTAssertEqual(try engine.transliterate("VAT"), "भात")
    }

    func testLayer3MaAndKiDisambiguation() async throws {
        let engine = try await TlmLoader.load(from: Self.assetsDirURL(), usePrefixes: false).engine
        let cases: [(String, String)] = [
            ("thau haru ma gaye", "ठाउँहरूमा गए"),
            ("kura haru ma dhyan deu", "कुराहरूमा ध्यान देऊ"),
            ("2100 samma ma PM huna saknu hunchha", "२१०० सम्म मा PM हुन सक्नुहुन्छ"),
            ("QR ma ki Cash ma?", "QR मा कि क्यासमा?"),
            ("chiya ki coffee?", "चिया कि कफी?"),
            ("aaja ki bholi?", "आज कि भोलि?"),
            ("ramro ki naramro?", "राम्रो कि नराम्रो?"),
            ("ram ki aama", "रामकी आमा"),
            ("16 barsa ki thiin", "१६ वर्षकी थिइन्"),
            ("uslai ma bhanchhu", "उसलाई म भन्छु"),
            ("sathi haru ma lai", "साथीहरू मलाई"),
            ("xas ki", "छस् कि"),
            ("xas ki chhainas", "छस् कि छैनस्"),
            ("xas ki xainas", "छस् कि छैनस्"),
            ("xas ki didi", "छस् कि दिदी"),
        ]
        for (roman, expected) in cases {
            XCTAssertEqual(try engine.transliterate(roman), expected, "Expected \(roman) -> \(expected)")
        }
        let sugg = try engine.suggest(left: "छस् ", roman: "ki")
        XCTAssertEqual(sugg.words.first, "कि")
        XCTAssertEqual(sugg.joins.first, false)
    }

    private final class StubNeural: TlmNeuralProtocol {
        var stale: (() -> Bool)? = nil
        func encode(word: String, lang: String) throws -> Any { word }
        func score(enc: Any, cands: [String]) throws -> [Float] { Array(repeating: 0, count: cands.count) }
        func beam(enc: Any, k: Int) throws -> [(String, Float)] { [] }
    }

    func testFsmOkRejectsDuplicateIndependentVowelFamilies() {
        let badWords = [
            // उ/ऊ duplicates
            "आउउँछु", "आउउँछौ", "आउउँछ", "गाउउँछु", "पाउउँछु",
            "आउउछु", "आउउउँछु", "आउऊँछु", "आउँउछु", "आउंउछु",
            // इ/ई duplicates
            "आइइरहेको", "आइइरहेछ", "खाइइरहेछु", "इइ", "इई", "ईइ", "ईई", "इँइ", "इंई",
            // ए/ऐ duplicates
            "आएएको", "ल्याएएको", "एए", "एऐ", "ऐए", "ऐऐ", "एँए",
            // अ, ऋ, ओ/औ duplicates
            "अअ", "अंअ", "ऋऋ", "ओओ", "ओऔ", "औओ", "औऔ", "ओंओ",
            // आ nasalized duplicate or triple आ
            "आँआफ्नो", "आंआफ्नो", "आआआफ्नो", "आँआ", "आंआ", "आआआ",
        ]
        for bad in badWords {
            XCTAssertFalse(fsmOk(bad), "fsmOk should reject duplicate independent vowel in \(bad)")
        }
        let goodWords = [
            "आउँछु", "आउँछौ", "आउँछ", "आउँछन्", "आउँछिन्", "आउछु",
            "गाउँछु", "पाउँछु", "खाउँछु", "लाउँछु",
            "आआफ्नो", "आआफ्ना", "आआफ्नै",
            "आइरहेको", "आएको", "ल्याएको", "खाइए", "बनाइएका", "आए",
            "एउटा", "ओइरो", "ठाउँअनुसार", "गर्\u{200D}यो", "पर्\u{200D}यो", "उनी",
        ]
        for good in goodWords {
            XCTAssertTrue(fsmOk(good), "fsmOk should accept valid \(good)")
        }
    }

    func testCanonUnchhVariantsNormalizeWithoutDuplicatingU() {
        let lex = TlmLexicon(text: [
            "आउँछु\t400", "आउँछ\t2115", "आउँछौ\t200", "आउँछन्\t725", "आउँछिन्\t100",
            "आउँछस्\t50", "आउँछौं\t100", "आउँछौँ\t100",
            "पाउँछु\t400", "पाउँछ\t403", "खाउँछु\t100", "लाउँछु\t100", "गाउँछु\t100",
            "बनाउँछ\t1613", "धुन्छु\t50", "हुन्छ\t5000",
        ].joined(separator: "\n") + "\n")
        let engine = HybridEngine(
            neural: StubNeural(),
            lexicon: lex,
            direct: [:],
            keep: [],
            suffixes: [],
            join: []
        )
        let cases: [(String, String)] = [
            ("आउन्छ", "आउँछ"),
            ("आउन्छु", "आउँछु"),
            ("आउन्छौ", "आउँछौ"),
            ("आउन्छन्", "आउँछन्"),
            ("आउन्छिन्", "आउँछिन्"),
            ("आउन्छस्", "आउँछस्"),
            ("आउन्छौं", "आउँछौं"),
            ("आउन्छौँ", "आउँछौँ"),
            ("पाउन्छु", "पाउँछु"),
            ("पाउन्छ", "पाउँछ"),
            ("खाउन्छु", "खाउँछु"),
            ("लाउन्छु", "लाउँछु"),
            ("गाउन्छु", "गाउँछु"),
            ("बनाउन्छ", "बनाउँछ"),
            // Matra ु (not independent उ) must stay unchanged
            ("धुन्छु", "धुन्छु"),
            ("हुन्छ", "हुन्छ"),
        ]
        for (input, expected) in cases {
            XCTAssertEqual(engine.canon(input, "beam", "auxu"), expected, "canon(\(input)) should normalize cleanly")
        }
    }

    func testComp2CandsGuardsConcatenationsWithFsmOk() {
        let lex = TlmLexicon(text: "आइ\t200\nइरहेको\t200\nराम्रो\t500\nमान्छे\t500\n")
        let engine = HybridEngine(
            neural: StubNeural(),
            lexicon: lex,
            direct: [:],
            keep: [],
            suffixes: [],
            join: []
        )
        XCTAssertFalse(engine.comp2Cands("aaiiraheko").contains("आइइरहेको"), "comp2Cands should reject orthotactically invalid आइइरहेको")
        XCTAssertTrue(engine.comp2Cands("ramromanchhe").contains("राम्रोमान्छे"), "comp2Cands should accept valid राम्रोमान्छे")
    }

    func testLexCandsPreventsDoubledCompoundSuffixesWhilePreservingRepeatedSyllables() {
        let lex = TlmLexicon(text: [
            "हेरिरहेको\t6", "लागिरहेको\t50", "बसिरहेको\t40", "सोचिरहेको\t30",
            "टाउको\t300", "अमेरिका\t500", "सीमा\t400", "गाउँले\t200",
            "तिनीहरू\t400", "उनीहरू\t800", "उनीहरु\t200",
        ].joined(separator: "\n") + "\n")
        let direct: [String: [String]] = [
            "herira": ["हेरिरहेको"],
            "lagira": ["लागिरा", "लागिरहेको"],
            "basira": ["बसिरा", "बसिरहेको"],
            "sochira": ["सोचिरा", "सोचिरहेको"],
            "tinaru": ["तिनीहरू"],
            "unaru": ["उनीहरू"],
        ]
        let suffixes: [(String, String)] = [
            ("harulai", "हरूलाई"),
            ("haru", "हरू"),
            ("ko", "को"),
            ("ka", "का"),
            ("ma", "मा"),
            ("le", "ले"),
        ]
        let engine = HybridEngine(
            neural: StubNeural(),
            lexicon: lex,
            direct: direct,
            keep: [],
            suffixes: suffixes,
            join: []
        )

        // Clipped direct stems that already end in को must not get को appended again
        XCTAssertFalse(engine.lexCands("herirako").contains("हेरिरहेकोको"))
        XCTAssertFalse(engine.lexCands("lagirako").contains("लागिरहेकोको"))
        XCTAssertFalse(engine.lexCands("basirako").contains("बसिरहेकोको"))
        XCTAssertFalse(engine.lexCands("sochirako").contains("सोचिरहेकोको"))

        // Plural stems must not get हरू* appended again
        XCTAssertFalse(engine.lexCands("tinaruharu").contains("तिनीहरूहरू"))
        XCTAssertFalse(engine.lexCands("unaruharu").contains("उनीहरूहरू"))
        XCTAssertFalse(engine.lexCands("uniharuharu").contains("उनीहरूहरू"))
        XCTAssertFalse(engine.lexCands("uniharuharu").contains("उनीहरुहरू"))
        XCTAssertFalse(engine.lexCands("uniharuharulai").contains("उनीहरूहरूलाई"))

        // Genuine noun stems ending in the same syllable where Roman also has it must be preserved
        XCTAssertTrue(engine.lexCands("taukoko").contains("टाउकोको"))
        XCTAssertTrue(engine.lexCands("amerikaka").contains("अमेरिकाका"))
        XCTAssertTrue(engine.lexCands("simama").contains("सीमामा"))
        XCTAssertTrue(engine.lexCands("gaunlele").contains("गाउँलेले"))
    }

    func testAuxuAndAuVerbFormsNoDuplicateVowelsOrDoubledSuffixes() async throws {
        let dir = Self.assetsDirURL()
        let engine = try await TlmLoader.load(from: dir).engine
        let dupVowel = try NSRegularExpression(pattern: "([अइईउऊऋएऐओऔ])[ंँ]?\\1|[इई][ंँ]?[इई]|[उऊ][ंँ]?[उऊ]|[एऐ][ंँ]?[एऐ]|[ओऔ][ंँ]?[ओऔ]|आ[ंँ]आ|आआआ")
        let cases: [(String, String)] = [
            ("auxu", "आउँछु"),
            ("aauxu", "आउँछु"),
            ("auchhu", "आउँछु"),
            ("aunchhu", "आउँछु"),
            ("auxa", "आउँछ"),
            ("auxan", "आउँछन्"),
            ("auxau", "आउँछौ"),
            ("auxin", "आउँछिन्"),
            ("pauxu", "पाउँछु"),
            ("khauxu", "खाउँछु"),
            ("lauxu", "लाउँछु"),
            ("gauxu", "गाउँछु"),
            ("gauxau", "गाउँछौ"),
            ("hauxu", "हाउँछु"),
        ]
        for (roman, expected) in cases {
            let cands = try engine.candidates(roman, n: 5)
            XCTAssertEqual(cands.first, expected, "Expected first choice \(expected) for \(roman), got \(cands)")
            for cand in cands {
                let ns = cand as NSString
                let hasDup = dupVowel.firstMatch(in: cand, options: [], range: NSRange(location: 0, length: ns.length)) != nil
                XCTAssertFalse(hasDup, "Candidate \(cand) for \(roman) contains duplicate independent vowel")
            }
        }
        for roman in ["aayeko", "lyaayeko", "aaiiraheko", "khaiirahexu"] {
            let cands = try engine.candidates(roman, n: 5)
            for cand in cands {
                let ns = cand as NSString
                let hasDup = dupVowel.firstMatch(in: cand, options: [], range: NSRange(location: 0, length: ns.length)) != nil
                XCTAssertFalse(hasDup, "Candidate \(cand) for \(roman) contains duplicate independent vowel")
            }
        }
        for roman in ["herirako", "lagirako", "basirako", "sochirako"] {
            let cands = try engine.candidates(roman, n: 5)
            for cand in cands {
                XCTAssertFalse(cand.hasSuffix("कोको"), "Candidate \(cand) for \(roman) has doubled कोको suffix")
            }
        }
        XCTAssertEqual(try engine.candidates("herirako", n: 5).first, "हेरिरहेको")
        XCTAssertEqual(try engine.candidates("taukoko", n: 5).first, "टाउकोको")
        XCTAssertEqual(try engine.candidates("amerikaka", n: 5).first, "अमेरिकाका")
        XCTAssertEqual(try engine.candidates("simama", n: 5).first, "सीमामा")
        XCTAssertEqual(try engine.candidates("gaunlele", n: 5).first, "गाउँलेले")

        XCTAssertEqual(try engine.transliterate("ma bholi auxu"), "म भोलि आउँछु")
        XCTAssertEqual(try engine.transliterate("timi kahile auxau"), "तिमी कहिले आउँछौ")
        XCTAssertEqual(try engine.transliterate("timi geet gauxau"), "तिमी गीत गाउँछौ")
    }

    func testUnifiedKeepPolicyChatTermsDirectStemPrecedenceAndOovGuards() async throws {
        // altRoman v -> bh guard
        for enV in ["live", "service", "active", "device", "server", "delivery", "level", "positive"] {
            XCTAssertEqual(altRoman(enV), enV, "English v-word \(enV) must skip v->bh")
        }
        XCTAssertFalse(altRoman("survey").contains("bh"))
        for (neV, want) in [
            ("vanda", "bhanda"),
            ("vayo", "bhayo"),
            ("vannu", "bhannu"),
            ("gharvanda", "gharbhanda"),
            ("vayerw", "bhayera"),
        ] {
            XCTAssertEqual(altRoman(neV), want, "Nepali v-word \(neV) should rewrite to \(want)")
        }

        let engine = try await TlmLoader.load(from: Self.assetsDirURL(), usePrefixes: false).engine
        engine.chatKeepEnabled = true

        let chatTech = ["app", "link", "online", "offline", "internet", "password", "file", "video", "photo"]
        let nepalSupport = [
            "gen", "recharge", "offer", "technician", "service", "live",
            "complaint", "customer", "balance", "website", "subscription", "ime",
        ]
        for tok in chatTech + nepalSupport {
            XCTAssertTrue(engine.keepsLatin(tok), "Expected \(tok) to stay Latin when chatKeepEnabled=true")
            XCTAssertEqual(try engine.transliterate(tok), tok)
        }

        // Inflected forms in chat mode
        XCTAssertEqual(engine.keepStemSplit("appma")?.0, "app")
        XCTAssertEqual(engine.keepStemSplit("appma")?.1, "मा")
        XCTAssertEqual(engine.keepStemSplit("linkko")?.0, "link")
        XCTAssertEqual(engine.keepStemSplit("linkko")?.1, "को")
        XCTAssertEqual(try engine.transliterate("appma"), "appमा")
        XCTAssertEqual(try engine.transliterate("linkko"), "linkको")

        // Formal mode (chatKeepEnabled = false)
        engine.chatKeepEnabled = false
        for (rom, want) in [
            ("file", "फाइल"),
            ("app", "एप"),
            ("link", "लिङ्क"),
            ("internet", "इन्टरनेट"),
            ("offline", "अफलाइन"),
            ("password", "पासवर्ड"),
            ("computer", "कम्प्युटर"),
            ("appma", "एपमा"),
            ("linkko", "लिङ्कको"),
            ("fileko", "फाइलको"),
            ("sitale", "सीताले"),
        ] {
            XCTAssertEqual(try engine.transliterate(rom), want, "Formal mode \(rom) -> \(want)")
        }
    }

    func testNonDestructiveElongationAndNormalizedKeepsLatin() async throws {
        XCTAssertEqual(normRoman2("aaako"), "aako")
        XCTAssertEqual(normRoman2("pakkka"), "pakka")
        XCTAssertEqual(normRoman2("paaako"), "paako")
        XCTAssertEqual(normRoman2("chhhha"), "chha")
        XCTAssertEqual(normRoman2("merooo"), "meroo")
        XCTAssertEqual(normRoman2("phool"), "phool")

        XCTAssertEqual(altRoman("hoo"), "ho")
        XCTAssertEqual(altRoman("yoo"), "yo")
        XCTAssertEqual(altRoman("kastoo"), "kasto")
        XCTAssertEqual(altRoman("estoo"), "esto")
        XCTAssertEqual(altRoman("chaiyoo"), "chaiyo")
        XCTAssertEqual(altRoman("haii"), "hai")
        XCTAssertEqual(altRoman("yeii"), "yei")
        XCTAssertEqual(altRoman("vayenaa"), "bhayena")
        XCTAssertEqual(altRoman("laagxaa"), "laagxa")
        XCTAssertEqual(altRoman("hunnaa"), "hunna")
        XCTAssertEqual(altRoman("aa"), "aa")

        let engine = try await TlmLoader.load(from: Self.assetsDirURL(), usePrefixes: false).engine
        for tok in ["plzzz", "Plzzz", "thanksss", "zoooom", "goooogle", "whats-apppp", "brooo", "loool", "yallll"] {
            XCTAssertTrue(engine.keepsLatin(tok), "Expected \(tok) to stay Latin when chatKeepEnabled=true")
            XCTAssertEqual(try engine.transliterate(tok), tok)
        }
        engine.chatKeepEnabled = false
        for tok in ["plzzz", "thanksss", "zoooom", "goooogle", "whats-apppp"] {
            XCTAssertTrue(engine.keepsLatin(tok), "Expected base keep token \(tok) to stay Latin when chatKeepEnabled=false")
        }
        for tok in ["brooo", "loool", "yallll"] {
            XCTAssertFalse(engine.keepsLatin(tok), "Expected chat keep token \(tok) to transliterate when chatKeepEnabled=false")
        }
        engine.chatKeepEnabled = true

        for (rom, want) in [
            ("hoo", "हो"),
            ("yoo", "यो"),
            ("kastoo", "कस्तो"),
            ("estoo", "यस्तो"),
            ("haii", "है"),
            ("yeii", "यही"),
            ("vayenaa", "भएन"),
            ("laagxaa", "लाग्छ"),
            ("hunnaa", "हुन्न"),
            ("pakkka", "पक्का"),
            ("chhhha", "छ"),
            ("merooo", "मेरो"),
            ("paani", "पानी"),
            ("phool", "फूल"),
            ("pakka", "पक्का"),
            ("kuraa", "कुरा"),
            ("maa", "मा"),
            ("laai", "लाई"),
        ] {
            XCTAssertEqual(try engine.transliterate(rom), want, "Expected \(rom) -> \(want)")
        }
    }

    func testLayer1VerbRulesAndSlangOverrides() async throws {
        XCTAssertEqual(altRoman("lagayera"), "lagaera")
        XCTAssertEqual(altRoman("dekhayera"), "dekhaera")
        XCTAssertEqual(altRoman("ghatayera"), "ghataera")
        XCTAssertEqual(altRoman("ayera"), "ayera")
        XCTAssertEqual(altRoman("thiyena"), "thiena")
        XCTAssertEqual(altRoman("thiyenan"), "thienan")
        XCTAssertEqual(altRoman("garnubhako"), "garnubhaeko")
        XCTAssertEqual(altRoman("garnuvako"), "garnubhaeko")
        XCTAssertEqual(altRoman("farkinubhako"), "farkinubhaeko")
        XCTAssertEqual(altRoman("khatinubhako"), "khatinubhaeko")
        XCTAssertEqual(altRoman("bitaunubhako"), "bitaunubhaeko")
        XCTAssertEqual(altRoman("garnubhaka"), "garnubhaeka")
        XCTAssertEqual(altRoman("garnubhaki"), "garnubhaeki")

        let engine = try await TlmLoader.load(from: Self.assetsDirURL(), usePrefixes: false).engine
        let verbCases: [(String, String)] = [
            ("lagayera", "लगाएर"),
            ("dekhayera", "देखाएर"),
            ("ghatayera", "घटाएर"),
            ("thiyena", "थिएन"),
            ("garnubhako", "गर्नुभएको"),
            ("farkinubhako", "फर्किनुभएको"),
            ("khatinubhako", "खटिनुभएको"),
            ("bitaunubhako", "बिताउनुभएको"),
            ("bhetam", "भेटौँ"),
            ("heram", "हेरौँ"),
            ("basam", "बसौँ"),
            ("bolam", "बोलौँ"),
            ("sunam", "सुनौँ"),
            ("garem", "गर्यौँ"),
            ("bhanem", "भन्यौँ"),
            ("lakhetem", "लखेट्यौँ"),
            ("bhetnus", "भेट्नुस्"),
            ("bolnus", "बोल्नुस्"),
            ("hernus", "हेर्नुस्"),
        ]
        for (roman, expected) in verbCases {
            let cands = try engine.candidates(roman, n: 12)
            XCTAssertTrue(cands.contains(expected), "Expected \(expected) in candidates for \(roman), got \(cands)")
        }

        let slangTop1: [(String, String)] = [
            ("muji", "मुजी"),
            ("muzi", "मुजी"),
            ("khatey", "खाते"),
            ("vutro", "भुत्रो"),
            ("bhutro", "भुत्रो"),
            ("prachande", "प्रचण्डे"),
            ("prachandey", "प्रचण्डे"),
            ("hancy", "ह्यान्सी"),
            ("dherei", "धेरै"),
            ("guithe", "गुइँठे"),
            ("jail", "जेल"),
            ("badhai", "बधाई"),
        ]
        for (roman, expected) in slangTop1 {
            let top = try engine.candidates(roman, n: 3).first
            XCTAssertEqual(top, expected, "Expected top-1 \(roman) -> \(expected), got \(String(describing: top))")
        }
    }
}
