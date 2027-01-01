import Foundation

/// Casing pattern detected from a typed English word prefix.
public enum EnglishWordCaseStyle: Equatable, Hashable, Sendable {
    case lowercase
    case capitalized
    case uppercase
}

/// Pure-Swift helpers for offline English word extraction, case preservation, candidate chip ranking,
/// locale resolution, and proxy replacement.
///
/// Kept free of UIKit so all edge cases are 100% unit-testable off-device in `NepaliKeyboardTLM`.
public enum EnglishWordPredictor {
    /// Maximum length of an active English word prefix considered for predictions.
    public static let maxWordLength: Int = 48

    /// Default maximum number of candidate chips rendered in the strip (1 literal + up to 4 predictions).
    public static let defaultMaxChips: Int = 5

    private static let posixLocale = Locale(identifier: "en_US_POSIX")

    /// Returns `true` if `text` is a single character that can participate in an English word
    /// (an ASCII letter or an ASCII/curly apostrophe for contractions).
    public static func isWordCharacter(_ text: String) -> Bool {
        guard text.unicodeScalars.count == 1, let scalar = text.unicodeScalars.first else {
            return false
        }
        return isASCIIAlpha(scalar) || isApostrophe(scalar)
    }

    /// Extracts the active English word prefix immediately before the cursor from `documentContextBeforeInput`.
    ///
    /// - Returns: A non-empty string containing at least one ASCII letter, with leading apostrophes stripped,
    ///   or `nil` if the cursor does not immediately follow an eligible English word.
    public static func activeWord(beforeInput context: String?) -> String? {
        guard let context, !context.isEmpty else { return nil }

        let scalars = context.unicodeScalars
        var start = scalars.endIndex
        var count = 0

        while start > scalars.startIndex {
            let prev = scalars.index(before: start)
            let scalar = scalars[prev]
            if isASCIIAlpha(scalar) || isApostrophe(scalar) {
                start = prev
                count += 1
                if count > maxWordLength {
                    return nil
                }
            } else {
                break
            }
        }

        guard start < scalars.endIndex else { return nil }

        // Reject words immediately preceded by another letter or digit (e.g., "123abc" or "नमस्तेtomor").
        if start > scalars.startIndex {
            let precedingChar = context[context.index(before: start)]
            if precedingChar.isLetter || precedingChar.isNumber {
                return nil
            }
        }

        // Strip leading apostrophes (e.g., "'hello" -> "hello") so opening quotes are preserved on replacement.
        var trimmedStart = start
        while trimmedStart < scalars.endIndex && isApostrophe(scalars[trimmedStart]) {
            trimmedStart = scalars.index(after: trimmedStart)
        }

        guard trimmedStart < scalars.endIndex else { return nil }

        let slice = scalars[trimmedStart..<scalars.endIndex]
        guard slice.contains(where: { isASCIIAlpha($0) }) else { return nil }
        return String(slice)
    }

    /// Classifies the casing pattern of `typedPrefix` into `.lowercase`, `.capitalized`, or `.uppercase`.
    ///
    /// - Single uppercase letters (e.g., `"T"` from sentence auto-capitalization) are treated as `.capitalized`
    ///   so completions render as `"Tomorrow"` rather than `"TOMORROW"`.
    /// - Two or more letters that are all uppercase (e.g., `"TOM"`) are treated as `.uppercase`.
    public static func caseStyle(for typedPrefix: String) -> EnglishWordCaseStyle {
        var letterCount = 0
        var uppercaseCount = 0
        var firstLetterIsUppercase = false

        for scalar in typedPrefix.unicodeScalars where isASCIIAlpha(scalar) {
            let isUpper = isASCIIUppercase(scalar)
            if letterCount == 0 {
                firstLetterIsUppercase = isUpper
            }
            letterCount += 1
            if isUpper {
                uppercaseCount += 1
            }
        }

        guard letterCount > 0 else { return .lowercase }
        if letterCount >= 2 && uppercaseCount == letterCount {
            return .uppercase
        }
        if firstLetterIsUppercase {
            return .capitalized
        }
        return .lowercase
    }

    /// Applies the casing pattern of `typedPrefix` to `candidate`.
    public static func applyCasePattern(from typedPrefix: String, to candidate: String) -> String {
        guard !candidate.isEmpty else { return candidate }
        switch caseStyle(for: typedPrefix) {
        case .lowercase:
            return candidate.lowercased(with: posixLocale)
        case .uppercase:
            return candidate.uppercased(with: posixLocale)
        case .capitalized:
            let lowered = candidate.lowercased(with: posixLocale)
            guard let firstIndex = lowered.firstIndex(where: { $0.isLetter }) else {
                return lowered
            }
            let nextIndex = lowered.index(after: firstIndex)
            let prefix = lowered[..<firstIndex]
            let firstChar = String(lowered[firstIndex]).uppercased(with: posixLocale)
            let suffix = lowered[nextIndex...]
            return "\(prefix)\(firstChar)\(suffix)"
        }
    }

    /// Selects the active English locale supported by `UITextChecker`, falling back to `"en_US"`.
    public static func resolveEnglishLanguage(
        preferredLanguages: [String],
        availableLanguages: [String]
    ) -> String {
        let availableSet = Set(availableLanguages)
        for preferred in preferredLanguages {
            let normalized = preferred.replacingOccurrences(of: "-", with: "_")
            if normalized == "en" || normalized.hasPrefix("en_") {
                if availableSet.contains(normalized) {
                    return normalized
                }
                // Match region-normalized identifier (e.g., "en_US_POSIX" -> "en_US").
                let parts = normalized.split(separator: "_")
                if parts.count >= 2 {
                    let langRegion = "\(parts[0])_\(parts[1])"
                    if availableSet.contains(langRegion) {
                        return langRegion
                    }
                }
            }
        }
        if availableSet.contains("en_US") {
            return "en_US"
        }
        if let anyEnglish = availableLanguages.first(where: { $0 == "en" || $0.hasPrefix("en_") || $0.hasPrefix("en-") }) {
            return anyEnglish
        }
        return "en_US"
    }

    /// Builds ranked `CandidateChip` items for the English candidate strip:
    /// the literal typed word first, followed by an optional exact Text Replacement expansion,
    /// case-preserved Contact names / personal words, and case-matched, deduplicated completions and spelling guesses.
    public static func buildChips(
        for typedWord: String,
        completions: [String],
        guesses: [String],
        maxChips: Int = defaultMaxChips,
        shortcutExpansion: String? = nil,
        preserveCaseCandidates: [String] = [],
        suppressGuesses: Bool = false,
        wordBoost: ((String) -> Int)? = nil
    ) -> [CandidateChip] {
        guard !typedWord.isEmpty, maxChips > 0 else { return [] }

        let typedLower = typedWord.lowercased(with: posixLocale)
        var seenLowercased: Set<String> = [typedLower]
        var seenPreservedCandidates: Set<String> = []
        var rankedCandidates: [String] = []
        let maxCandidates = max(0, maxChips - 1)

        if let rawShortcut = shortcutExpansion?.trimmingCharacters(in: .whitespacesAndNewlines),
           !rawShortcut.isEmpty,
           rawShortcut != typedWord,
           rankedCandidates.count < maxCandidates {
            rankedCandidates.append(rawShortcut)
            let shortcutKey = rawShortcut.lowercased(with: posixLocale)
            seenLowercased.insert(shortcutKey)
            seenPreservedCandidates.insert(shortcutKey)
        }

        for raw in preserveCaseCandidates {
            guard rankedCandidates.count < maxCandidates else { break }
            let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty, trimmed != typedWord else { continue }
            let key = trimmed.lowercased(with: posixLocale)
            guard seenPreservedCandidates.insert(key).inserted else { continue }
            seenLowercased.insert(key)
            rankedCandidates.append(trimmed)
        }

        let orderedCompletions: [String]
        if let wordBoost {
            orderedCompletions = completions.enumerated()
                .map { (idx: $0.offset, word: $0.element, boost: wordBoost($0.element)) }
                .sorted { lhs, rhs in
                    if lhs.boost != rhs.boost {
                        return lhs.boost > rhs.boost
                    }
                    return lhs.idx < rhs.idx
                }
                .map(\.word)
        } else {
            orderedCompletions = completions
        }

        func appendCandidates(_ source: [String]) {
            for raw in source {
                guard rankedCandidates.count < maxCandidates else { return }
                let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
                guard !trimmed.isEmpty else { continue }
                let key = trimmed.lowercased(with: posixLocale)
                guard seenLowercased.insert(key).inserted else { continue }
                rankedCandidates.append(applyCasePattern(from: typedWord, to: trimmed))
            }
        }

        appendCandidates(orderedCompletions)
        if !suppressGuesses {
            appendCandidates(guesses)
        }

        var chips: [CandidateChip] = []
        chips.reserveCapacity(1 + rankedCandidates.count)
        chips.append(CandidateChip(
            text: typedWord,
            isLiteral: true,
            isPrimaryPick: rankedCandidates.isEmpty,
            joinPrev: false
        ))
        for (idx, candidate) in rankedCandidates.enumerated() {
            chips.append(CandidateChip(
                text: candidate,
                isLiteral: false,
                isPrimaryPick: idx == 0,
                joinPrev: false
            ))
        }
        return chips
    }

    /// Replaces an exact trailing token immediately before the cursor (such as a Text Replacement
    /// shortcut like `"omw"` or `"@@"`) with `replacement` plus an optional trailing space.
    @discardableResult
    public static func replaceTrailingToken(
        _ token: String,
        with replacement: String,
        appendSpace: Bool = true,
        in proxy: TextDocumentSink
    ) -> Bool {
        guard !token.isEmpty else { return false }
        let trailing = appendSpace ? " " : ""

        if let before = proxy.documentContextBeforeInput {
            guard before.scalarEnds(with: token) else {
                return false
            }
            if replacement == token {
                if !trailing.isEmpty {
                    proxy.insertText(trailing)
                }
                return true
            }
            let scalarCount = token.unicodeScalars.count
            let expectedPrefix = before.dropLastScalars(scalarCount)
            deleteWordSuffix(
                scalarCount: scalarCount,
                before: before,
                expectedPrefix: expectedPrefix,
                in: proxy
            )
            proxy.insertText(replacement + trailing)
            return true
        }

        if replacement == token {
            if !trailing.isEmpty {
                proxy.insertText(trailing)
            }
            return true
        }
        for _ in 0..<token.unicodeScalars.count {
            proxy.deleteBackward()
        }
        proxy.insertText(replacement + trailing)
        return true
    }

    /// Replaces the active English word immediately before the cursor with `replacement` (plus an optional
    /// trailing space) in `proxy`.
    ///
    /// - Parameters:
    ///   - replacement: The selected chip text to insert.
    ///   - expectedWord: Optional fallback word length used only when `proxy.documentContextBeforeInput` is `nil`.
    ///   - appendSpace: Whether to append a trailing `" "` after `replacement`.
    ///   - proxy: The active text document sink.
    /// - Returns: `true` if a replacement (or literal space append) was performed, `false` if no active word existed.
    @discardableResult
    public static func replaceActiveWord(
        with replacement: String,
        expectedWord: String? = nil,
        appendSpace: Bool = true,
        in proxy: TextDocumentSink
    ) -> Bool {
        let trailing = appendSpace ? " " : ""

        if let before = proxy.documentContextBeforeInput {
            guard let wordToReplace = activeWord(beforeInput: before) else {
                return false
            }
            if replacement == wordToReplace {
                if !trailing.isEmpty {
                    proxy.insertText(trailing)
                }
                return true
            }
            let scalarCount = wordToReplace.unicodeScalars.count
            let expectedPrefix = before.dropLastScalars(scalarCount)
            deleteWordSuffix(
                scalarCount: scalarCount,
                before: before,
                expectedPrefix: expectedPrefix,
                in: proxy
            )
            proxy.insertText(replacement + trailing)
            return true
        }

        // Fallback when the host app returns `nil` for `documentContextBeforeInput`.
        guard let fallbackWord = expectedWord, !fallbackWord.isEmpty else {
            return false
        }
        if replacement == fallbackWord {
            if !trailing.isEmpty {
                proxy.insertText(trailing)
            }
            return true
        }
        for _ in 0..<fallbackWord.unicodeScalars.count {
            proxy.deleteBackward()
        }
        proxy.insertText(replacement + trailing)
        return true
    }

    private static func deleteWordSuffix(
        scalarCount: Int,
        before: String,
        expectedPrefix: String,
        in proxy: TextDocumentSink
    ) {
        let maxDeletes = scalarCount + 4
        var prev = before
        var deleted = 0
        while deleted < maxDeletes {
            proxy.deleteBackward()
            deleted += 1
            guard let current = proxy.documentContextBeforeInput else {
                if deleted < scalarCount {
                    for _ in deleted..<scalarCount {
                        proxy.deleteBackward()
                    }
                }
                break
            }
            if expectedPrefix.isEmpty {
                if current.isEmpty { break }
            } else if current == expectedPrefix
                || (current.scalarCount >= expectedPrefix.scalarCount && current.scalarEnds(with: expectedPrefix)) {
                break
            }
            if current == prev { break }
            prev = current
        }
    }

    private static func isASCIIUppercase(_ scalar: UnicodeScalar) -> Bool {
        scalar.value >= 0x41 && scalar.value <= 0x5A
    }

    private static func isASCIILowercase(_ scalar: UnicodeScalar) -> Bool {
        scalar.value >= 0x61 && scalar.value <= 0x7A
    }

    private static func isASCIIAlpha(_ scalar: UnicodeScalar) -> Bool {
        isASCIIUppercase(scalar) || isASCIILowercase(scalar)
    }

    private static func isApostrophe(_ scalar: UnicodeScalar) -> Bool {
        scalar.value == 0x27 || scalar.value == 0x2019
    }
}
