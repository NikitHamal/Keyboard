import Foundation

/// Pure-Swift value representation of a `UILexiconEntry` so lexicon indexing, shortcut matching,
/// and Contact name lookups stay 100% unit-testable off-device without UIKit.
public struct SupplementaryLexiconEntry: Equatable, Hashable, Sendable {
    public let userInput: String
    public let documentText: String

    public init(userInput: String, documentText: String) {
        self.userInput = userInput
        self.documentText = documentText
    }
}

/// Offline index built from `UILexicon` entries returned by `UIInputViewController.requestSupplementaryLexicon`.
///
/// Separates:
/// - **Text Replacement shortcuts** (`userInput != documentText`, e.g., `"omw"` -> `"On my way!"`), and
/// - **Vocabulary entries** (`userInput == documentText`, e.g., iOS Contact names and system dictionary words).
public struct SupplementaryLexiconIndex: Equatable, Sendable {
    /// Upper bound on indexed entries to stay well within iOS keyboard extension memory budgets.
    public static let defaultMaxEntries: Int = 10_000

    /// Maximum length of a trailing shortcut token scanned before the cursor.
    public static let maxShortcutTokenLength: Int = 32

    public static let empty = SupplementaryLexiconIndex(entries: [])

    private static let posixLocale = Locale(identifier: "en_US_POSIX")

    private let exactShortcuts: [String: String]
    private let normalizedShortcuts: [String: String]
    private let vocabularyByNormalized: [String: String]
    private let sortedVocabulary: [VocabularyItem]

    private struct VocabularyItem: Equatable, Sendable {
        let normalized: String
        let original: String
    }

    public init(entries: [SupplementaryLexiconEntry], maxEntries: Int = defaultMaxEntries) {
        let cap = max(0, maxEntries)
        var exactShortcuts: [String: String] = [:]
        var normalizedShortcuts: [String: String] = [:]
        var vocabularyByNormalized: [String: String] = [:]

        var indexedCount = 0
        for entry in entries {
            guard indexedCount < cap else { break }
            let input = entry.userInput.trimmingCharacters(in: .whitespacesAndNewlines)
            let output = entry.documentText.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !input.isEmpty, !output.isEmpty else { continue }

            let normalizedInput = input.lowercased(with: Self.posixLocale)
            if input != output {
                if exactShortcuts[input] == nil {
                    exactShortcuts[input] = output
                }
                if normalizedShortcuts[normalizedInput] == nil {
                    normalizedShortcuts[normalizedInput] = output
                }
                indexedCount += 1
            } else {
                // Vocabulary entry (e.g., Contact name): prefer capitalized/mixed-case form if seen.
                if let existing = vocabularyByNormalized[normalizedInput] {
                    if existing == existing.lowercased(with: Self.posixLocale) && output != normalizedInput {
                        vocabularyByNormalized[normalizedInput] = output
                    }
                } else {
                    vocabularyByNormalized[normalizedInput] = output
                    indexedCount += 1
                }
            }
        }

        self.exactShortcuts = exactShortcuts
        self.normalizedShortcuts = normalizedShortcuts
        self.vocabularyByNormalized = vocabularyByNormalized
        self.sortedVocabulary = vocabularyByNormalized
            .map { VocabularyItem(normalized: $0.key, original: $0.value) }
            .sorted { lhs, rhs in
                if lhs.normalized.count != rhs.normalized.count {
                    return lhs.normalized.count < rhs.normalized.count
                }
                return lhs.normalized < rhs.normalized
            }
    }

    public var isEmpty: Bool {
        normalizedShortcuts.isEmpty && vocabularyByNormalized.isEmpty
    }

    public var shortcutCount: Int {
        normalizedShortcuts.count
    }

    public var vocabularyCount: Int {
        vocabularyByNormalized.count
    }

    /// Returns the expanded Text Replacement phrase for an exact `input` shortcut, or `nil` if none matches.
    ///
    /// Exact-case matches take precedence over case-insensitive matches; the returned phrase always
    /// preserves the user's configured `documentText` casing and punctuation.
    public func shortcutExpansion(for input: String) -> String? {
        let trimmed = input.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !normalizedShortcuts.isEmpty else { return nil }
        if let exact = exactShortcuts[trimmed] {
            return exact
        }
        return normalizedShortcuts[trimmed.lowercased(with: Self.posixLocale)]
    }

    /// Returns the original-cased vocabulary entry (such as a Contact name) matching `input`, or `nil`.
    public func exactVocabularyMatch(for input: String) -> String? {
        let trimmed = input.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !vocabularyByNormalized.isEmpty else { return nil }
        return vocabularyByNormalized[trimmed.lowercased(with: Self.posixLocale)]
    }

    /// Returns `true` when `input` matches a known vocabulary entry (e.g., an iOS Contact name).
    public func isKnownVocabulary(_ input: String) -> Bool {
        exactVocabularyMatch(for: input) != nil
    }

    /// Returns vocabulary entries (e.g., Contact names) whose normalized form starts with `prefix`,
    /// preserving original capitalization. Exact matches are placed first.
    public func vocabularyCompletions(forPrefix prefix: String, limit: Int = 4) -> [String] {
        let trimmed = prefix.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, limit > 0, !sortedVocabulary.isEmpty else { return [] }
        let normalizedPrefix = trimmed.lowercased(with: Self.posixLocale)

        var results: [String] = []
        results.reserveCapacity(min(limit, 4))

        if let exact = vocabularyByNormalized[normalizedPrefix] {
            results.append(exact)
            if results.count >= limit { return results }
        }

        for item in sortedVocabulary {
            if item.normalized == normalizedPrefix { continue }
            if item.normalized.hasPrefix(normalizedPrefix) {
                results.append(item.original)
                if results.count >= limit { break }
            }
        }
        return results
    }

    /// Extracts a trailing non-whitespace token immediately before the cursor that matches an exact
    /// Text Replacement shortcut (supporting both alphabetic shortcuts like `"omw"` and symbol shortcuts like `"@@"`).
    public func matchingShortcutBeforeCursor(in context: String?) -> (shortcut: String, expansion: String)? {
        guard !normalizedShortcuts.isEmpty, let context, !context.isEmpty else { return nil }
        let scalars = context.unicodeScalars
        var start = scalars.endIndex
        var count = 0

        while start > scalars.startIndex {
            let prev = scalars.index(before: start)
            let scalar = scalars[prev]
            if CharacterSet.whitespacesAndNewlines.contains(scalar) {
                break
            }
            start = prev
            count += 1
            if count > Self.maxShortcutTokenLength {
                return nil
            }
        }

        guard start < scalars.endIndex else { return nil }
        let token = String(scalars[start..<scalars.endIndex])
        guard let expansion = shortcutExpansion(for: token) else { return nil }
        return (shortcut: token, expansion: expansion)
    }
}

/// Snapshot of the most recent automatic Text Replacement expansion so a single Backspace tap
/// immediately afterward can revert to the literal shortcut.
public struct PendingTextReplacementUndo: Equatable, Sendable {
    public let originalShortcut: String
    public let expandedText: String
    public let trailing: String

    public var insertedText: String {
        expandedText + trailing
    }

    public init(originalShortcut: String, expandedText: String, trailing: String) {
        self.originalShortcut = originalShortcut
        self.expandedText = expandedText
        self.trailing = trailing
    }
}

/// Pure-Swift one-tap Backspace undo controller for automatic Space-triggered Text Replacement expansions.
public struct TextReplacementUndoTracker: Equatable, Sendable {
    public private(set) var pending: PendingTextReplacementUndo?

    public init(pending: PendingTextReplacementUndo? = nil) {
        self.pending = pending
    }

    public var hasPendingUndo: Bool {
        pending != nil
    }

    public mutating func recordExpansion(originalShortcut: String, expandedText: String, trailing: String = " ") {
        guard !originalShortcut.isEmpty, !expandedText.isEmpty, originalShortcut != expandedText else {
            pending = nil
            return
        }
        pending = PendingTextReplacementUndo(
            originalShortcut: originalShortcut,
            expandedText: expandedText,
            trailing: trailing
        )
    }

    public mutating func clear() {
        pending = nil
    }

    /// Reverts the pending Text Replacement expansion back to `originalShortcut` if the document
    /// immediately before the cursor still ends with `expandedText + trailing`.
    ///
    /// - Returns: The restored `originalShortcut` if undo succeeded, or `nil` if no undo was applicable.
    @discardableResult
    public mutating func undoIfApplicable(in proxy: TextDocumentSink) -> String? {
        guard let active = pending else { return nil }
        pending = nil

        let target = active.insertedText
        let scalarCount = target.unicodeScalars.count
        guard scalarCount > 0 else { return nil }

        if let before = proxy.documentContextBeforeInput {
            guard before.scalarEnds(with: target) else {
                return nil
            }
            let expectedPrefix = before.dropLastScalars(scalarCount)
            Self.deleteSuffix(
                scalarCount: scalarCount,
                before: before,
                expectedPrefix: expectedPrefix,
                in: proxy
            )
            proxy.insertText(active.originalShortcut)
            return active.originalShortcut
        }

        // Fallback when the host app returns nil for documentContextBeforeInput.
        for _ in 0..<scalarCount {
            proxy.deleteBackward()
        }
        proxy.insertText(active.originalShortcut)
        return active.originalShortcut
    }

    private static func deleteSuffix(
        scalarCount: Int,
        before: String,
        expectedPrefix: String,
        in proxy: TextDocumentSink
    ) {
        let maxDeletes = scalarCount + 8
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
}
