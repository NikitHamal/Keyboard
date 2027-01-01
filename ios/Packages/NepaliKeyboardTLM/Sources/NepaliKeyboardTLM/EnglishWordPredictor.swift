import Foundation

/// Casing pattern detected from a typed English word prefix.
public enum EnglishWordCaseStyle: Equatable, Hashable, Sendable {
    case lowercase
    case capitalized
    case uppercase
}

/// Offline English prediction result separating prefix completions from spelling corrections.
public struct EnglishPredictionResult: Equatable, Hashable, Sendable {
    public let completions: [String]
    public let guesses: [String]
    public let isMisspelled: Bool

    public static let empty = EnglishPredictionResult(completions: [], guesses: [], isMisspelled: false)

    public init(completions: [String], guesses: [String], isMisspelled: Bool) {
        self.completions = completions
        self.guesses = guesses
        self.isMisspelled = isMisspelled
    }
}

/// Single-step record describing the most recent automatic English spelling correction.
public struct EnglishAutoCorrectRevertRecord: Equatable, Hashable, Sendable {
    public let originalWord: String
    public let replacementWord: String
    public let trailingDelimiter: String

    public init(originalWord: String, replacementWord: String, trailingDelimiter: String) {
        self.originalWord = originalWord
        self.replacementWord = replacementWord
        self.trailingDelimiter = trailingDelimiter
    }

    /// Full text inserted by the auto-correction (`replacementWord + trailingDelimiter`).
    public var committedText: String {
        replacementWord + trailingDelimiter
    }
}

/// Pure-Swift state machine for single-step English auto-correction undo and immediate re-correction suppression.
public struct EnglishAutoCorrectState: Equatable, Sendable {
    private static let posixLocale = Locale(identifier: "en_US_POSIX")

    /// Pending single-step revert record available for immediate Backspace or Undo chip tap.
    public private(set) var pendingRevert: EnglishAutoCorrectRevertRecord? = nil

    /// Lowercased original word that was just reverted and must not be auto-corrected again on the next boundary key.
    public private(set) var suppressedWordKey: String? = nil

    public init() {}

    /// Records a newly applied auto-correction and clears any prior suppression.
    public mutating func recordAutoCorrection(
        originalWord: String,
        replacementWord: String,
        trailingDelimiter: String
    ) {
        pendingRevert = EnglishAutoCorrectRevertRecord(
            originalWord: originalWord,
            replacementWord: replacementWord,
            trailingDelimiter: trailingDelimiter
        )
        suppressedWordKey = nil
    }

    /// Returns `true` when `word` matches the just-reverted original word and should not be re-corrected.
    public func isSuppressed(word: String) -> Bool {
        guard let suppressedWordKey, !word.isEmpty else { return false }
        return word.lowercased(with: Self.posixLocale) == suppressedWordKey
    }

    /// Clears only the pending revert record (for example when the user starts typing the next word).
    public mutating func clearRevert() {
        pendingRevert = nil
    }

    /// Clears the reverted-word suppression (for example after the user commits the restored word).
    public mutating func clearSuppression() {
        suppressedWordKey = nil
    }

    /// Clears suppression if the active word before the cursor no longer matches the suppressed word.
    public mutating func clearSuppressionIfWordChanged(activeWord: String?) {
        guard let suppressedWordKey else { return }
        guard let activeWord, activeWord.lowercased(with: Self.posixLocale) == suppressedWordKey else {
            self.suppressedWordKey = nil
            return
        }
    }

    /// Clears both pending revert state and reverted-word suppression.
    public mutating func clearAll() {
        pendingRevert = nil
        suppressedWordKey = nil
    }

    /// Reverts the pending auto-correction in `proxy`, restoring `originalWord` with the cursor at the word boundary,
    /// and suppresses re-correction for `originalWord`.
    ///
    /// - Returns: The reverted record if the revert was applied, or `nil` if no revert was pending or the document
    ///   context no longer ends with `replacementWord + trailingDelimiter`.
    @discardableResult
    public mutating func revert(in proxy: TextDocumentSink) -> EnglishAutoCorrectRevertRecord? {
        guard let record = pendingRevert else { return nil }
        pendingRevert = nil

        let expectedSuffix = record.committedText
        let suffixScalarCount = expectedSuffix.unicodeScalars.count

        if let before = proxy.documentContextBeforeInput {
            guard before.scalarEnds(with: expectedSuffix) else {
                return nil
            }
            let expectedPrefix = before.dropLastScalars(suffixScalarCount)
            EnglishWordPredictor.deleteWordSuffix(
                scalarCount: suffixScalarCount,
                before: before,
                expectedPrefix: expectedPrefix,
                in: proxy
            )
            proxy.insertText(record.originalWord)
        } else {
            for _ in 0..<suffixScalarCount {
                proxy.deleteBackward()
            }
            proxy.insertText(record.originalWord)
        }

        suppressedWordKey = record.originalWord.lowercased(with: Self.posixLocale)
        return record
    }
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
    private static let autoCorrectBoundaryPunctuation: Set<Character> = [
        ".", ",", "?", "!", ":", ";", ")", "]", "}", "\""
    ]

    /// Returns `true` if `text` is a single character that can participate in an English word
    /// (an ASCII letter or an ASCII/curly apostrophe for contractions).
    public static func isWordCharacter(_ text: String) -> Bool {
        guard text.unicodeScalars.count == 1, let scalar = text.unicodeScalars.first else {
            return false
        }
        return isASCIIAlpha(scalar) || isApostrophe(scalar)
    }

    /// Returns `true` if `text` is a single terminating punctuation character that commits
    /// a pending English auto-correction before inserting itself.
    public static func isAutoCorrectBoundaryPunctuation(_ text: String) -> Bool {
        guard text.count == 1, let ch = text.first else {
            return false
        }
        return autoCorrectBoundaryPunctuation.contains(ch)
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

    /// Returns the primary case-matched spelling correction for `typedWord` when auto-correction is enabled
    /// and `UITextChecker` flagged `typedWord` as misspelled with a distinct non-empty guess.
    public static func primaryAutoCorrection(
        for typedWord: String,
        guesses: [String],
        isMisspelled: Bool,
        autoCorrectionEnabled: Bool = true
    ) -> String? {
        guard autoCorrectionEnabled, isMisspelled, !typedWord.isEmpty else {
            return nil
        }
        let typedLower = typedWord.lowercased(with: posixLocale)
        for raw in guesses {
            let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty else { continue }
            if trimmed.lowercased(with: posixLocale) == typedLower {
                continue
            }
            return applyCasePattern(from: typedWord, to: trimmed)
        }
        return nil
    }

    /// Builds ranked `CandidateChip` items for the English candidate strip:
    /// the literal typed word first, followed by an optional exact Text Replacement expansion,
    /// case-preserved Contact names / personal words, and case-matched, deduplicated spelling guesses and completions.
    ///
    /// Marks `isPrimaryPick: true` only for an exact Text Replacement shortcut expansion or for the top
    /// spelling guess when `autoCorrectionEnabled` is `true`, `isMisspelled` is `true`, and guesses are not suppressed.
    /// Prefix completions for valid words always render as non-primary chips so they require an explicit tap.
    public static func buildChips(
        for typedWord: String,
        completions: [String],
        guesses: [String],
        isMisspelled: Bool = false,
        autoCorrectionEnabled: Bool = true,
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
        var primaryCandidateIndex: Int? = nil

        if let rawShortcut = shortcutExpansion?.trimmingCharacters(in: .whitespacesAndNewlines),
           !rawShortcut.isEmpty,
           rawShortcut != typedWord,
           rankedCandidates.count < maxCandidates {
            primaryCandidateIndex = rankedCandidates.count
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

        func appendCandidates(_ source: [String], isGuessSource: Bool) {
            for raw in source {
                guard rankedCandidates.count < maxCandidates else { return }
                let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
                guard !trimmed.isEmpty else { continue }
                let key = trimmed.lowercased(with: posixLocale)
                guard seenLowercased.insert(key).inserted else { continue }
                if isGuessSource && autoCorrectionEnabled && isMisspelled && primaryCandidateIndex == nil {
                    primaryCandidateIndex = rankedCandidates.count
                }
                rankedCandidates.append(applyCasePattern(from: typedWord, to: trimmed))
            }
        }

        if isMisspelled && !suppressGuesses {
            appendCandidates(guesses, isGuessSource: true)
            appendCandidates(orderedCompletions, isGuessSource: false)
        } else {
            appendCandidates(orderedCompletions, isGuessSource: false)
            if !suppressGuesses {
                appendCandidates(guesses, isGuessSource: true)
            }
        }

        var chips: [CandidateChip] = []
        chips.reserveCapacity(1 + rankedCandidates.count)
        chips.append(CandidateChip(
            text: typedWord,
            isLiteral: true,
            isPrimaryPick: false,
            joinPrev: false
        ))
        for (idx, candidate) in rankedCandidates.enumerated() {
            chips.append(CandidateChip(
                text: candidate,
                isLiteral: false,
                isPrimaryPick: primaryCandidateIndex == idx,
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
        replaceActiveWord(
            with: replacement,
            expectedWord: expectedWord,
            trailingText: appendSpace ? " " : "",
            in: proxy
        )
    }

    /// Replaces the active English word immediately before the cursor with `replacement` followed by `trailingText`.
    ///
    /// - Parameters:
    ///   - replacement: The replacement word to insert.
    ///   - expectedWord: Optional fallback word used only when `proxy.documentContextBeforeInput` is `nil`.
    ///   - trailingText: Delimiter text to append immediately after `replacement` (e.g., `" "`, `"."`, `"\n"`, or `""`).
    ///   - proxy: The active text document sink.
    /// - Returns: `true` if a replacement (or literal trailing append) was performed, `false` if no active word existed.
    @discardableResult
    public static func replaceActiveWord(
        with replacement: String,
        expectedWord: String? = nil,
        trailingText: String,
        in proxy: TextDocumentSink
    ) -> Bool {
        if let before = proxy.documentContextBeforeInput {
            guard let wordToReplace = activeWord(beforeInput: before) else {
                return false
            }
            if replacement == wordToReplace {
                if !trailingText.isEmpty {
                    proxy.insertText(trailingText)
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
            proxy.insertText(replacement + trailingText)
            return true
        }

        // Fallback when the host app returns `nil` for `documentContextBeforeInput`.
        guard let fallbackWord = expectedWord, !fallbackWord.isEmpty else {
            return false
        }
        if replacement == fallbackWord {
            if !trailingText.isEmpty {
                proxy.insertText(trailingText)
            }
            return true
        }
        for _ in 0..<fallbackWord.unicodeScalars.count {
            proxy.deleteBackward()
        }
        proxy.insertText(replacement + trailingText)
        return true
    }

    internal static func deleteWordSuffix(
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
