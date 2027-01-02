import Foundation
import XCTest
@testable import NepaliKeyboardTLM

private final class StubNeural: TlmNeuralProtocol, @unchecked Sendable {
    var stale: (() -> Bool)? = nil
    func encode(word: String, lang: String) throws -> Any { word }
    func score(enc: Any, cands: [String]) throws -> [Float] {
        [Float](repeating: -5.0, count: cands.count)
    }
    func beam(enc: Any, k: Int) throws -> [(String, Float)] { [] }
}

private final class Phase4MockDocumentProxy: TextDocumentSink {
    var text: String = ""
    var documentContextBeforeInput: String? { text }

    func insertText(_ newText: String) {
        text.append(newText)
    }

    func deleteBackward() {
        guard !text.isEmpty else { return }
        var scalars = text.unicodeScalars
        scalars.removeLast()
        text = String(scalars)
    }
}

final class Phase4ContextualSpatialGlideTests: XCTestCase {
    private static func repoRootURL() -> URL {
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

    private static func tapsForWord(
        _ word: String,
        layout: SpatialQwerty.QwertyLayout = .standard,
        normalized: Bool = true
    ) -> [SpatialPoint] {
        word.compactMap { layout.keyCenter($0, normalized: normalized) }
    }

    private func makeMiniEngine() -> HybridEngine {
        let lexText = """
        नमस्ते\t12000
        नेपाल\t25000
        धन्यवाद\t9000
        तपाईं\t18000
        तपाईंले\t14000
        विद्यार्थीहरूको\t6000
        पनि\t95000
        पानी\t28000
        जान\t22000
        जना\t19000
        काम\t35000
        कम\t16000
        फूल\t8500
        फुल\t6200
        घर\t30000
        चिसो\t7500
        तातो\t7000
        मान्छे\t24000
        कस्तो\t15000
        छ\t120000
        पर्छ\t32000
        पर्‍यो\t11000
        """
        let lex = TlmLexicon(text: lexText)
        let direct: [String: [String]] = [
            "namaste": ["नमस्ते"],
            "nepal": ["नेपाल"],
            "dhanyabad": ["धन्यवाद"],
            "tapai": ["तपाईं"],
            "tapaile": ["तपाईंले"],
            "pani": ["पनि", "पानी"],
            "jana": ["जान", "जना"],
            "kam": ["काम", "कम"],
            "ful": ["फूल", "फुल"],
            "ghar": ["घर"],
        ]
        let keep: Set<String> = ["gmail", "pdf", "wifi", "email"]
        let keepTiers: [String: Set<String>] = ["chat": ["bro", "ok", "lol"]]
        return HybridEngine(
            neural: StubNeural(),
            lexicon: lex,
            direct: direct,
            keep: keep,
            suffixes: [("haruko", "हरूको"), ("le", "ले")],
            join: ["ले", "को", "मा"],
            keepTiers: keepTiers,
            chatKeepEnabled: true
        )
    }

    // MARK: - 1. Contextual Homograph / Homophone Reranker

    func testContextualRerankerDisambiguatesPaniAndJana() {
        let paniCands: [(String, Double)] = [("पनि", 0.0), ("पानी", -0.6)]
        let coldWater = ContextualReranker.rerankCandidates(
            paniCands,
            leftContext: ["चिसो"],
            roman: "pani"
        )
        XCTAssertEqual(coldWater.first?.0, "पानी")

        let adverbPani = ContextualReranker.rerankCandidates(
            paniCands,
            leftContext: ["म"],
            roman: "pani"
        )
        XCTAssertEqual(adverbPani.first?.0, "पनि")

        let janaCands: [(String, Double)] = [("जान", 0.0), ("जना", -0.5)]
        let fivePeople = ContextualReranker.rerankCandidates(
            janaCands,
            leftContext: ["पाँच"],
            roman: "jana"
        )
        XCTAssertEqual(fivePeople.first?.0, "जना")

        let goHome = ContextualReranker.rerankCandidates(
            janaCands,
            leftContext: ["घर"],
            rightContext: "पर्छ",
            roman: "jana"
        )
        XCTAssertEqual(goHome.first?.0, "जान")
    }

    func testContextualRerankerDisambiguatesKataKamPast3pAndKtiKta() {
        let kataCands: [(String, Double)] = [("कथा", 0.0), ("कता", -0.8)]
        let whereGo = ContextualReranker.rerankCandidates(
            kataCands,
            leftContext: ["तिमी"],
            rightContext: "जान",
            roman: "kata"
        )
        XCTAssertEqual(whereGo.first?.0, "कता")

        let storyTell = ContextualReranker.rerankCandidates(
            [("कता", 0.0), ("कथा", -0.8)],
            leftContext: ["राम्रो"],
            rightContext: "सुनाऊ",
            roman: "katha"
        )
        XCTAssertEqual(storyTell.first?.0, "कथा")

        let kamCands: [(String, Double)] = [("काम", 0.0), ("कम", -1.0)]
        let lessMoney = ContextualReranker.rerankCandidates(
            kamCands,
            leftContext: ["पैसा"],
            rightContext: "पर्‍यो",
            roman: "kam"
        )
        XCTAssertEqual(lessMoney.first?.0, "कम")

        let workDone = ContextualReranker.rerankCandidates(
            [("कम", 0.0), ("काम", -0.8)],
            leftContext: ["मेरो"],
            rightContext: "सकियो",
            roman: "kam"
        )
        XCTAssertEqual(workDone.first?.0, "काम")

        let pastCands: [(String, Double)] = [("आएँ", 0.0), ("आए", -0.8)]
        let pluralPast = ContextualReranker.rerankCandidates(
            pastCands,
            leftContext: ["पाँच", "जना", "मान्छे"],
            roman: "aaye"
        )
        XCTAssertEqual(pluralPast.first?.0, "आए")

        let firstPersonPast = ContextualReranker.rerankCandidates(
            [("आए", 0.0), ("आएँ", -0.8)],
            leftContext: ["म", "घर"],
            roman: "aaye"
        )
        XCTAssertEqual(firstPersonPast.first?.0, "आएँ")

        let ktiBoost = ContextualReranker.rerankCandidates(
            [("कति", 0.0), ("केटी", -1.0)],
            leftContext: ["यो"],
            roman: "kti"
        )
        XCTAssertEqual(ktiBoost.first?.0, "केटी")

        let ktaBoost = ContextualReranker.rerankCandidates(
            [("कता", 0.0), ("केटा", -1.0)],
            leftContext: ["यो"],
            roman: "kta"
        )
        XCTAssertEqual(ktaBoost.first?.0, "केटा")
    }

    func testCtx1BinaryRoundTripAndValidation() throws {
        let data = Ctx1Table.serialize(
            unigramNext: [
                ContextualReranker.lmSkel("नेपाल"): [("सरकार", 10.0), ("र", 4.0)],
                ContextualReranker.lmSkel("मेरो"): [("नाम", 9.0)],
            ],
            trigramNext: [
                "\(ContextualReranker.lmSkel("मेरो"))\t\(ContextualReranker.lmSkel("नाम"))": [("नेपाल", 12.0)],
            ]
        )
        let table = try Ctx1Table(data: data)
        let bg = table.lookupBigram(prev1: "नेपाल")
        XCTAssertEqual(bg.first?.0, "सरकार")
        let tg = table.lookupTrigram(prev2: "मेरो", prev1: "नाम")
        XCTAssertEqual(tg.first?.0, "नेपाल")

        XCTAssertThrowsError(try Ctx1Table(data: Data([0, 1, 2, 3])))
    }

    func testRetrospectivePreviousWordRerankAndComposerReplacement() {
        let prevBase: [(String, Double)] = [("पनि", 0.0), ("पानी", -0.4)]
        let repl = ContextualReranker.rerankPreviousWord(
            prevCommitted: "पनि",
            prevBaseCandidates: prevBase,
            prevLeftContext: ["यहाँ"],
            prevRoman: "pani",
            nextWord: "पर्‍यो"
        )
        XCTAssertEqual(repl, "पानी")

        let proxy = Phase4MockDocumentProxy()
        proxy.text = "यहाँ पनि पर्‍यो "
        let composer = RomanComposer()
        let ok = composer.replacePreviousWord(
            oldWord: "पनि",
            newWord: "पानी",
            trailingText: " पर्‍यो ",
            in: proxy
        )
        XCTAssertTrue(ok)
        XCTAssertEqual(proxy.text, "यहाँ पानी पर्‍यो ")
    }

    // MARK: - 2. Top-3 Spacebar Next-Word Prediction

    func testTop3NextWordPredictionAndChipCommit() {
        let engine = makeMiniEngine()
        let emptyPred = engine.predictNext(leftWords: [], topK: 3)
        XCTAssertEqual(emptyPred.count, 3)

        let afterTapai = engine.predictNext(leftWords: ["तपाईं"], topK: 3)
        XCTAssertEqual(afterTapai.count, 3)
        XCTAssertFalse(afterTapai.contains("तपाईं"))

        let proxy = Phase4MockDocumentProxy()
        proxy.text = "तपाईं "
        let composer = RomanComposer()
        let chip = CandidateChip(
            text: afterTapai[0],
            isLiteral: false,
            isPrimaryPick: false,
            joinPrev: false,
            isPrediction: true
        )
        composer.commitChip(chip, appendSpace: true, in: proxy)
        XCTAssertEqual(proxy.text, "तपाईं \(afterTapai[0]) ")
    }

    // MARK: - 3. 2D QWERTY Spatial Touch Gaussian Correction & Clean-Tap Zero-Regression

    func testSpatialTouchCleanTapZeroRegressionAndTypoRecovery() throws {
        let engine = makeMiniEngine()
        let layout = SpatialQwerty.QwertyLayout.standard

        let cleanTaps = Self.tapsForWord("namaste", layout: layout, normalized: true)
        let (isClean, str) = layout.isCleanTapSequence(cleanTaps, normalized: true, eps: 1e-4)
        XCTAssertTrue(isClean)
        XCTAssertEqual(str, "namaste")
        let cleanRes = try engine.spatialSuggest(taps: cleanTaps, limit: 4, normalized: true, layout: layout)
        XCTAssertEqual(cleanRes.first, "नमस्ते")

        var noisyTaps = Self.tapsForWord("nepal", layout: layout, normalized: true)
        let rCenter = layout.keyCenter("r", normalized: true)!
        noisyTaps[1] = SpatialPoint(
            x: noisyTaps[1].x * 0.45 + rCenter.x * 0.55,
            y: noisyTaps[1].y
        )
        let (isNoisyClean, _) = layout.isCleanTapSequence(noisyTaps, normalized: true, eps: 1e-4)
        XCTAssertFalse(isNoisyClean)
        let recovered = try engine.spatialSuggest(taps: noisyTaps, limit: 5, normalized: true, layout: layout)
        XCTAssertTrue(recovered.contains("नेपाल"), "Expected नेपाल in \(recovered)")
    }

    // MARK: - 4. Path-to-Key-Sequence Glide Typing & Backspace Undo

    func testGlideTypingDecodeAndBackspaceUndo() {
        let engine = makeMiniEngine()
        let layout = SpatialQwerty.QwertyLayout.standard

        XCTAssertEqual(SpatialQwerty.devaToRoman("नेपाल"), "nepal")
        XCTAssertEqual(SpatialQwerty.devaToRoman("नमस्ते"), "namaste")

        let keyPts = Self.tapsForWord("namaste", layout: layout, normalized: true)
        var densePath: [SpatialPoint] = []
        for i in 0..<(keyPts.count - 1) {
            let a = keyPts[i]
            let b = keyPts[i + 1]
            for s in 0..<4 {
                let t = Double(s) / 4.0
                densePath.append(SpatialPoint(x: a.x + (b.x - a.x) * t, y: a.y + (b.y - a.y) * t))
            }
        }
        densePath.append(keyPts.last!)

        let glideHits = engine.glideSuggest(path: densePath, limit: 5, normalized: true)
        XCTAssertEqual(glideHits.first, "नमस्ते", "Expected नमस्ते first, got \(glideHits)")

        let proxy = Phase4MockDocumentProxy()
        proxy.text = "मेरो "
        let composer = RomanComposer()
        composer.commitGlideWord("नमस्ते", alternatives: glideHits, appendSpace: true, in: proxy)
        XCTAssertEqual(proxy.text, "मेरो नमस्ते ")

        let needsRefresh = composer.handleBackspace(in: proxy, allowReopen: true)
        XCTAssertFalse(needsRefresh)
        XCTAssertEqual(proxy.text, "मेरो ")
    }

    // MARK: - 5. Zero-Eager-Heap MappedTlmLexicon + English Pass-Through + Academy Defaults

    func testEnglishPassThroughAndAcademyDefaults() {
        let engine = makeMiniEngine()
        XCTAssertTrue(engine.keepsLatin("bro"))
        XCTAssertTrue(engine.keepsLatin("gmail"))
        XCTAssertTrue(engine.keepsLatin("pdf"))
        XCTAssertTrue(engine.keepsLatin("wifi"))

        XCTAssertEqual(ContextualReranker.academyNorm("छन"), "छन्")
        XCTAssertEqual(ContextualReranker.academyNorm("हुन"), "हुन्")
        XCTAssertEqual(ContextualReranker.academyNorm("हेर्नुहोस"), "हेर्नुहोस्")
    }

    func testMappedTlmLexiconForEachTopWordsWhenAssetsPresent() throws {
        let tlx2URL = Self.rawAssetsDirURL().appendingPathComponent("lex_ne.tlx2")
        guard FileManager.default.fileExists(atPath: tlx2URL.path) else { return }
        let data = try Data(contentsOf: tlx2URL, options: .mappedIfSafe)
        let mapped = try MappedTlmLexicon(data: data)

        var seen: [(String, Int)] = []
        mapped.forEachTopWords(limit: 25) { w, f in
            seen.append((w, f))
        }
        XCTAssertEqual(seen.count, 25)
        for i in 1..<seen.count {
            XCTAssertGreaterThanOrEqual(seen[i - 1].1, seen[i].1)
        }
    }
}
