import Foundation
import XCTest
@testable import NepaliKeyboardTLM

final class EmojiCatalogTests: XCTestCase {
    func testAllCategoriesPresentAndCuratedNonEmpty() {
        XCTAssertEqual(EmojiCategory.allCases.count, 10)
        XCTAssertEqual(
            EmojiCategory.allCases.map(\.displayName),
            ["Recent", "Smileys", "People", "Animals", "Food", "Travel", "Activities", "Objects", "Symbols", "Flags"]
        )

        XCTAssertTrue(EmojiCatalog.entries(for: .recent).isEmpty)
        for category in EmojiCategory.allCases where category != .recent {
            let entries = EmojiCatalog.entries(for: category)
            XCTAssertFalse(entries.isEmpty, "Expected non-empty catalog for \(category.displayName)")
            let uniqueIDs = Set(entries.map(\.id))
            XCTAssertEqual(uniqueIDs.count, entries.count, "Duplicate entry IDs in \(category.displayName)")
        }

        // Nepal flag should lead the Flags category for Nepali messaging parity.
        XCTAssertEqual(EmojiCatalog.flags.first?.emoji, "🇳🇵")
    }

    func testSkinToneVariantsForBasicHandsAndPeople() {
        let waveVariants = EmojiCatalog.skinToneVariants(for: "👋")
        XCTAssertEqual(waveVariants, ["👋", "👋🏻", "👋🏼", "👋🏽", "👋🏾", "👋🏿"])
        XCTAssertTrue(EmojiCatalog.supportsSkinTone("👋"))

        // Passing an already-modified emoji still returns all 6 variants starting with default base.
        let fromMedium = EmojiCatalog.skinToneVariants(for: "👋🏽")
        XCTAssertEqual(fromMedium, waveVariants)

        let foldedVariants = EmojiCatalog.skinToneVariants(for: "🙏")
        XCTAssertEqual(foldedVariants, ["🙏", "🙏🏻", "🙏🏼", "🙏🏽", "🙏🏾", "🙏🏿"])
    }

    func testSkinToneVariantsHandleFE0FAndZWJSequences() {
        // Victory hand uses U+FE0F in its default presentation, stripped before Fitzpatrick modifier.
        let victoryVariants = EmojiCatalog.skinToneVariants(for: "✌️")
        XCTAssertEqual(victoryVariants.count, 6)
        XCTAssertEqual(victoryVariants.first, "✌️")
        XCTAssertEqual(victoryVariants[1], "✌\u{1F3FB}")
        XCTAssertEqual(EmojiCatalog.skinToneVariants(for: "✌\u{1F3FD}").first, "✌️")

        // ZWJ profession inserts modifier immediately before U+200D.
        let doctorVariants = EmojiCatalog.skinToneVariants(for: "👩‍⚕️")
        XCTAssertEqual(doctorVariants.count, 6)
        XCTAssertEqual(doctorVariants.first, "👩‍⚕️")
        XCTAssertEqual(doctorVariants[3], "👩\u{1F3FD}\u{200D}⚕️")
    }

    func testNonSkinToneEmojisReturnEmptyVariants() {
        for emoji in ["😀", "👻", "💀", "👤", "👪", "🇳🇵", "❤️", ""] {
            XCTAssertTrue(EmojiCatalog.skinToneVariants(for: emoji).isEmpty, "Unexpected variants for \(emoji)")
            XCTAssertFalse(EmojiCatalog.supportsSkinTone(emoji))
        }
    }

    func testAccessibilityLabelsIncludeSkinToneDescription() {
        XCTAssertEqual(EmojiCatalog.accessibilityLabel(for: "👋"), "waving hand")
        let mediumWaveLabel = EmojiCatalog.accessibilityLabel(for: "👋🏽")
        XCTAssertEqual(mediumWaveLabel, "waving hand, medium skin tone")
        XCTAssertTrue(mediumWaveLabel.contains("medium skin tone"), "Got: \(mediumWaveLabel)")
    }

    func testAccessibilityLabelsMatchAccurateUnicodeNamesAcrossAllCategories() {
        let expectedLabels: [(EmojiCategory, String, String)] = [
            (.smileys, "🥳", "partying face"),
            (.people, "👴", "old man"),
            (.people, "👋", "waving hand"),
            (.animals, "🐾", "paw prints"),
            (.food, "🍎", "red apple"),
            (.travel, "🚓", "police car"),
            (.activities, "🏐", "volleyball"),
            (.objects, "🛏️", "bed"),
            (.symbols, "🕉️", "om"),
            (.flags, "🇳🇵", "flag: Nepal"),
        ]

        for (category, emoji, expectedLabel) in expectedLabels {
            let entry = EmojiCatalog.entries(for: category).first { $0.emoji == emoji }
            XCTAssertNotNil(entry, "Expected \(emoji) in \(category.displayName)")
            XCTAssertEqual(entry?.accessibilityLabel, expectedLabel, "Unexpected catalog label for \(emoji)")
            XCTAssertEqual(EmojiCatalog.accessibilityLabel(for: emoji), expectedLabel, "Unexpected lookup label for \(emoji)")
        }

        XCTAssertEqual(EmojiCatalog.accessibilityLabel(for: "👋🏽"), "waving hand, medium skin tone")

        var totalEntries = 0
        for category in EmojiCategory.allCases where category != .recent {
            let entries = EmojiCatalog.entries(for: category)
            totalEntries += entries.count
            for entry in entries {
                XCTAssertFalse(
                    entry.accessibilityLabel.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                    "Empty accessibilityLabel for \(entry.id)"
                )
            }
        }
        XCTAssertEqual(totalEntries, 644)
    }

    func testUpdatedRecentsDeduplicatesOrdersMRUAndCapsAt32() {
        var recents: [String] = []
        for i in 0..<40 {
            let scalar = UnicodeScalar(0x1F600 + i)!
            recents = EmojiCatalog.updatedRecents(inserting: String(scalar), into: recents)
        }
        XCTAssertEqual(recents.count, 32)
        XCTAssertEqual(recents.first, String(UnicodeScalar(0x1F600 + 39)!))

        // Re-inserting an existing emoji moves it to front without duplicating.
        let target = recents[10]
        let updated = EmojiCatalog.updatedRecents(inserting: target, into: recents)
        XCTAssertEqual(updated.count, 32)
        XCTAssertEqual(updated.first, target)
        XCTAssertEqual(updated.filter { $0 == target }.count, 1)

        // Empty string is ignored.
        XCTAssertEqual(EmojiCatalog.updatedRecents(inserting: "", into: updated), updated)
    }
}
