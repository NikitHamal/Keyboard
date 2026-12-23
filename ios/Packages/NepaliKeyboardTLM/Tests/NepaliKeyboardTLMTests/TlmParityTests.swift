import Foundation
import XCTest
@testable import NepaliKeyboardTLM

private final class MockTextDocumentProxy: TextDocumentSink {
    var text: String = ""
    var simulateNilContext: Bool = false
    var truncatedContextScalarLimit: Int? = nil

    var documentContextBeforeInput: String? {
        if simulateNilContext { return nil }
        if let limit = truncatedContextScalarLimit, text.unicodeScalars.count > limit {
            let view = text.unicodeScalars
            let start = view.index(view.endIndex, offsetBy: -limit)
            return String(view[start..<view.endIndex])
        }
        return text
    }

    func insertText(_ newText: String) {
        text.append(newText)
    }

    func deleteBackward() {
        guard !text.unicodeScalars.isEmpty else { return }
        var scalars = text.unicodeScalars
        scalars.removeLast()
        text = String(scalars)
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
        XCTAssertEqual(engine.prefixes?.count, 3999)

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

    func testMappedLexiconParityAndFallback() throws {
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

        // Validation rejections: bad magic, corrupt checksum, source size/CRC mismatch
        var badMagic = tlxData
        badMagic[3] = UInt8(ascii: "1")
        XCTAssertThrowsError(try MappedTlmLexicon(data: badMagic, expectedSourceSize: tsvData.count, expectedSourceCRC32: sourceCrc.value))

        var badChecksum = tlxData
        badChecksum[badChecksum.count - 1] ^= 0x01
        XCTAssertThrowsError(try MappedTlmLexicon(data: badChecksum, expectedSourceSize: tsvData.count, expectedSourceCRC32: sourceCrc.value))

        XCTAssertThrowsError(try MappedTlmLexicon(data: tlxData, expectedSourceSize: tsvData.count + 1, expectedSourceCRC32: sourceCrc.value))
        XCTAssertThrowsError(try MappedTlmLexicon(data: tlxData, expectedSourceSize: tsvData.count, expectedSourceCRC32: sourceCrc.value ^ 1))

        // Happy path in TlmLoader uses MappedTlmLexicon with valid prefixes.bin
        let happyResult = try TlmLoader.load(from: dir)
        XCTAssertTrue(happyResult.engine.lexicon is MappedTlmLexicon)
        XCTAssertNotNil(happyResult.engine.prefixes)
        XCTAssertTrue(happyResult.notes.isEmpty)

        // Corrupt lex_ne.tlx falls back cleanly to TSV while preserving prefixes.bin fingerprint
        let corruptResult = try TlmLoader.load(readData: { name in
            if name == "lex_ne.tlx" { return badChecksum }
            return try Data(contentsOf: dir.appendingPathComponent(name), options: .mappedIfSafe)
        })
        XCTAssertTrue(corruptResult.engine.lexicon is TlmLexicon)
        XCTAssertNotNil(corruptResult.engine.prefixes)
        XCTAssertEqual(corruptResult.engine.modelFingerprint, happyResult.engine.modelFingerprint)
        XCTAssertTrue(corruptResult.notes.contains { $0.contains("Binary lexicon unavailable") })

        // Missing lex_ne.tlx falls back cleanly to TSV while preserving prefixes.bin fingerprint
        let missingResult = try TlmLoader.load(readData: { name in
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
            XCTAssertEqual(a, b)
            XCTAssertEqual(a, c)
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
}
