import Foundation
import XCTest
@testable import NepaliKeyboardTLM

final class TlmEnglishClauseParityTests: XCTestCase {
    private struct ParityCase: Decodable {
        let id: String
        let category: String
        let text: String
        let expected_preserved: [String]
        let expected_latin_exact: String?
        let expect_ascii_period: Bool?
    }

    private struct ParityFixture: Decodable {
        let keep: [String]
        let cases: [ParityCase]
    }

    private static func repoRootURL() -> URL {
        URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent() // NepaliKeyboardTLMTests
            .deletingLastPathComponent() // Tests
            .deletingLastPathComponent() // NepaliKeyboardTLM
            .deletingLastPathComponent() // Packages
            .deletingLastPathComponent() // ios
            .deletingLastPathComponent() // repo root
    }

    private static func fixtureURL() -> URL {
        URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .appendingPathComponent("Fixtures/english_clause_parity_cases.json")
    }

    func testWordSetsDisjointAndSized() {
        XCTAssertGreaterThanOrEqual(EN_CLAUSE_FUNC.count, 80)
        XCTAssertLessThanOrEqual(EN_CLAUSE_FUNC.count, 120)
        XCTAssertTrue(EN_CLAUSE_FUNC.intersection(EN_CLAUSE_VETO).isEmpty)
    }

    func testSharedEnglishClauseParityFixture() async throws {
        let data = try Data(contentsOf: Self.fixtureURL())
        let fixture = try JSONDecoder().decode(ParityFixture.self, from: data)
        let keepSet = Set(fixture.keep)

        let assetsDir = Self.repoRootURL().appendingPathComponent("app/src/main/assets/tlm", isDirectory: true)
        let loaded = try await TlmLoader.load(from: assetsDir)
        let engine = loaded.engine

        for c in fixture.cases {
            let preserved = engine.englishClauseTokens(c.text, keepSet: keepSet)
            XCTAssertEqual(preserved, c.expected_preserved, "Token span mismatch for \(c.id)")

            let out = try engine.transliterate(c.text)
            if let exact = c.expected_latin_exact {
                XCTAssertEqual(out, exact, "Output mismatch for \(c.id)")
            }
            if c.expect_ascii_period == true {
                XCTAssertTrue(out.hasSuffix("."), "Trailing period should remain ASCII '.' for \(c.id): \(out)")
                XCTAssertFalse(out.hasSuffix("।"), "Unexpected danda for \(c.id): \(out)")
            }
            if c.category == "romanized_nepali_control" {
                let hasDeva = out.unicodeScalars.contains { $0.value >= 0x0900 && $0.value <= 0x097F }
                XCTAssertTrue(hasDeva, "Control sentence should transliterate to Devanagari for \(c.id): \(out)")
            }
        }

        for fnWord in ["the", "is", "are", "to", "a", "in", "you", "ready"] {
            XCTAssertFalse(engine.keepsLatin(fnWord), "Single function word '\(fnWord)' must not be in keepsLatin")
        }
    }
}
