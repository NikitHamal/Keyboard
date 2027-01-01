import Foundation

/// A single chip displayed in the candidate strip.
public struct CandidateChip: Equatable, Sendable, Identifiable {
    public let id: String
    public let text: String
    public let isLiteral: Bool
    public let isPrimaryPick: Bool
    public let joinPrev: Bool
    public let isUtility: Bool
    public let replaceLeftScalars: Int

    public init(
        text: String,
        isLiteral: Bool,
        isPrimaryPick: Bool,
        joinPrev: Bool,
        isUtility: Bool = false,
        replaceLeftScalars: Int = 0
    ) {
        let prefix = isUtility ? "U" : (isLiteral ? "L" : "C")
        self.id = "\(prefix):\(text)"
        self.text = text
        self.isLiteral = isLiteral
        self.isPrimaryPick = isPrimaryPick
        self.joinPrev = joinPrev
        self.isUtility = isUtility
        self.replaceLeftScalars = max(0, replaceLeftScalars)
    }
}

/// Abstract text document sink matching `UITextDocumentProxy` so composing logic is 100% unit-testable off-device.
public protocol TextDocumentSink: AnyObject {
    var documentContextBeforeInput: String? { get }
    var documentContextAfterInput: String? { get }
    var selectedText: String? { get }
    func insertText(_ text: String)
    func deleteBackward()
    func adjustTextPosition(byCharacterOffset offset: Int)
}

public extension TextDocumentSink {
    var documentContextAfterInput: String? { nil }
    var selectedText: String? { nil }
    func adjustTextPosition(byCharacterOffset offset: Int) {}
}

/// Pure-Swift horizontal drag quantizer for spacebar trackpad cursor movement.
/// Accumulates fractional drag points so slow and fast drags move the cursor smoothly without drift.
public struct TrackpadCursorStepper: Equatable, Sendable {
    public let pointsPerCharacter: Double
    private var residualPoints: Double = 0

    public init(pointsPerCharacter: Double = 10.0) {
        self.pointsPerCharacter = max(1.0, pointsPerCharacter)
    }

    /// Consumes a horizontal drag delta in points and returns the discrete character offset to apply.
    public mutating func consume(deltaX: Double) -> Int {
        residualPoints += deltaX
        let steps = Int((residualPoints / pointsPerCharacter).rounded(.towardZero))
        if steps != 0 {
            residualPoints -= Double(steps) * pointsPerCharacter
        }
        return steps
    }

    /// Clears any accumulated sub-character remainder when trackpad mode starts or ends.
    public mutating func reset() {
        residualPoints = 0
    }
}

/// Outcome returned when `RomanComposer.commitPrimary` finishes committing an active composition.
public struct RomanCommitResult: Equatable, Sendable {
    public let romanBuffer: String
    public let committedText: String
    public let wasShortcutExpansion: Bool
    public let wasLiteral: Bool

    public init(romanBuffer: String, committedText: String, wasShortcutExpansion: Bool, wasLiteral: Bool) {
        self.romanBuffer = romanBuffer
        self.committedText = committedText
        self.wasShortcutExpansion = wasShortcutExpansion
        self.wasLiteral = wasLiteral
    }
}

/// Pure-Swift Romanized Nepali composing controller for iOS `UIInputViewController`.
///
/// Enforces the Android `CompositionController` invariants adapted for `UITextDocumentProxy`:
/// 1. The Roman buffer is the single source of truth while composing.
/// 2. The field shows the current Devanagari preview; updating or committing replaces the exact
///    displayed grapheme count in place (never leaving Roman + Devanagari duplicated).
/// 3. Backspace inside a composition deletes 1 Roman letter and re-renders the preview cleanly
///    (or clears the preview when the last Roman letter is deleted).
/// 4. Candidate strip is literal-first (Gboard order): typed Roman letters first, highlighted
///    TinyLM top pick (or exact Text Replacement expansion) second, alternatives following.
public final class RomanComposer {
    public private(set) var romanBuffer: String = ""
    public private(set) var displayedText: String = ""
    public private(set) var currentSuggestion: TlmSuggestion = TlmSuggestion(words: [], joins: [])
    public private(set) var keepsLatinCurrent: Bool = false
    public private(set) var activeShortcutExpansion: String? = nil
    public var joinPadayog: Bool = true
    public var isRomanizedNepali: Bool = true

    private static let maxRecentCommits = 16
    private var recentCommits: [(word: String, roman: String)] = []

    public init() {}

    public var isComposing: Bool {
        !romanBuffer.isEmpty
    }

    /// Literal-first candidate strip: typed Roman letters first, highlighted Text Replacement expansion
    /// or TinyLM top pick second, alternatives after.
    public var chips: [CandidateChip] {
        guard !romanBuffer.isEmpty else { return [] }
        let shortcut = activeShortcutExpansion.flatMap { $0.isEmpty || $0 == romanBuffer ? nil : $0 }
        var out: [CandidateChip] = []
        out.append(CandidateChip(
            text: romanBuffer,
            isLiteral: true,
            isPrimaryPick: shortcut == nil && (keepsLatinCurrent || currentSuggestion.words.isEmpty),
            joinPrev: false
        ))
        if let shortcut {
            out.append(CandidateChip(
                text: shortcut,
                isLiteral: false,
                isPrimaryPick: true,
                joinPrev: false
            ))
        }
        for (idx, word) in currentSuggestion.words.enumerated() {
            if word == romanBuffer || word == shortcut { continue }
            let join = idx < currentSuggestion.joins.count ? currentSuggestion.joins[idx] : false
            out.append(CandidateChip(
                text: word,
                isLiteral: false,
                isPrimaryPick: shortcut == nil && !keepsLatinCurrent && idx == 0,
                joinPrev: join
            ))
        }
        return out
    }

    /// The text left of the active composition (used as left context for `HybridEngine.suggest`).
    public func leftContext(from proxy: TextDocumentSink) -> String {
        let raw = proxy.documentContextBeforeInput ?? ""
        guard !displayedText.isEmpty, raw.scalarEnds(with: displayedText) else {
            return raw
        }
        return raw.dropLastScalars(displayedText.scalarCount)
    }

    /// Inserts a typed ASCII letter into the Roman buffer and updates the in-field preview.
    public func typeRomanLetter(_ letter: String, into proxy: TextDocumentSink) {
        guard isRomanizedNepali else {
            proxy.insertText(letter)
            return
        }
        activeShortcutExpansion = nil
        romanBuffer.append(letter)
        replaceDisplayed(with: romanBuffer, in: proxy)
    }

    /// Applies an asynchronous TLM suggestion (and optional exact Text Replacement expansion)
    /// for the current `romanBuffer` in place.
    public func applySuggestion(
        _ suggestion: TlmSuggestion,
        keepsLatin: Bool,
        shortcutExpansion: String? = nil,
        forBuffer expectedBuffer: String,
        in proxy: TextDocumentSink
    ) {
        guard expectedBuffer == romanBuffer, !romanBuffer.isEmpty else { return }
        self.currentSuggestion = suggestion
        self.keepsLatinCurrent = keepsLatin
        let cleanedShortcut = shortcutExpansion?.trimmingCharacters(in: .whitespacesAndNewlines)
        self.activeShortcutExpansion = (cleanedShortcut?.isEmpty == false && cleanedShortcut != romanBuffer) ? cleanedShortcut : nil
        // Keep the literal shortcut visible in-field until Space or chip tap expands it.
        let preview = activeShortcutExpansion != nil ? romanBuffer : bestPreviewForm()
        replaceDisplayed(with: preview, in: proxy)
    }

    /// Handles Backspace cleanly: edits 1 Roman letter when composing, or deletes 1 character outside composition.
    /// When `allowReopen` is `true` and a trailing space immediately after a recently committed Romanized word
    /// is deleted, reopens the word's Roman buffer and returns `true` so suggestions are refreshed.
    /// Returns `true` if a new suggestion should be requested for the active Roman buffer.
    @discardableResult
    public func handleBackspace(in proxy: TextDocumentSink, allowReopen: Bool = true) -> Bool {
        guard isComposing else {
            let hasSelection = !(proxy.selectedText?.isEmpty ?? true)
            let beforeDelete = proxy.documentContextBeforeInput
            let candidateReopen: (word: String, roman: String)?
            if allowReopen,
               isRomanizedNepali,
               !hasSelection,
               let last = recentCommits.last,
               let before = beforeDelete,
               before.scalarEnds(with: last.word + " ") {
                candidateReopen = last
            } else {
                candidateReopen = nil
            }

            proxy.deleteBackward()

            if let match = candidateReopen,
               let afterDelete = proxy.documentContextBeforeInput,
               afterDelete.scalarEnds(with: match.word) {
                recentCommits.removeLast()
                romanBuffer = match.roman
                displayedText = match.word
                if match.word == match.roman {
                    keepsLatinCurrent = true
                    currentSuggestion = TlmSuggestion(words: [], joins: [])
                } else {
                    keepsLatinCurrent = false
                    currentSuggestion = TlmSuggestion(words: [match.word], joins: [false])
                }
                return true
            }
            return false
        }
        romanBuffer.removeLast()
        activeShortcutExpansion = nil
        if romanBuffer.isEmpty {
            replaceDisplayed(with: "", in: proxy)
            currentSuggestion = TlmSuggestion(words: [], joins: [])
            keepsLatinCurrent = false
            return false
        }
        // Clear stale suggestion from the previous buffer length before showing
        // the shortened Roman buffer until the updated suggestion arrives.
        currentSuggestion = TlmSuggestion(words: [], joins: [])
        keepsLatinCurrent = false
        replaceDisplayed(with: romanBuffer, in: proxy)
        return true
    }

    /// Commits the current primary pick (Text Replacement expansion if active, otherwise TLM primary pick
    /// or literal if `keepsLatinCurrent`) followed by `trailing` (e.g., `" "` or `"\n"`).
    @discardableResult
    public func commitPrimary(trailing: String = "", in proxy: TextDocumentSink) -> RomanCommitResult {
        guard isComposing else {
            if !trailing.isEmpty { proxy.insertText(trailing) }
            return RomanCommitResult(romanBuffer: "", committedText: "", wasShortcutExpansion: false, wasLiteral: false)
        }
        let roman = romanBuffer
        if let expansion = activeShortcutExpansion {
            commitWord(expansion, joinPrev: false, trailing: trailing, in: proxy)
            return RomanCommitResult(
                romanBuffer: roman,
                committedText: expansion,
                wasShortcutExpansion: true,
                wasLiteral: false
            )
        }
        let word = bestPreviewForm()
        let wasLiteral = keepsLatinCurrent || currentSuggestion.words.isEmpty
        let shouldJoin = joinPadayog && !keepsLatinCurrent && (currentSuggestion.joins.first == true)
        commitWord(word, joinPrev: shouldJoin, trailing: trailing, in: proxy)
        return RomanCommitResult(
            romanBuffer: roman,
            committedText: word,
            wasShortcutExpansion: false,
            wasLiteral: wasLiteral
        )
    }

    /// Commits a specific chip tapped by the user.
    public func commitChip(_ chip: CandidateChip, appendSpace: Bool = true, in proxy: TextDocumentSink) {
        if chip.isUtility {
            commitUtilityChip(chip, appendSpace: appendSpace, in: proxy)
            return
        }
        let shouldJoin = joinPadayog && !chip.isLiteral && chip.joinPrev
        commitWord(chip.text, joinPrev: shouldJoin, trailing: appendSpace ? " " : "", in: proxy)
    }

    /// Commits an offline utility chip by deleting any active preview plus `chip.replaceLeftScalars`
    /// scalars immediately before it, then inserting the utility output (and optional trailing space).
    public func commitUtilityChip(_ chip: CandidateChip, appendSpace: Bool = true, in proxy: TextDocumentSink) {
        if !displayedText.isEmpty {
            deleteDisplayed(in: proxy)
        }
        if chip.replaceLeftScalars > 0 {
            deleteScalars(count: chip.replaceLeftScalars, in: proxy)
        }
        proxy.insertText(chip.text + (appendSpace ? " " : ""))
        resetState()
    }

    /// Commits any active composition cleanly (without trailing text) and moves the text cursor by `offset` characters.
    public func moveCursor(byCharacterOffset offset: Int, in proxy: TextDocumentSink) {
        if isComposing {
            commitPrimary(trailing: "", in: proxy)
        }
        guard offset != 0 else { return }
        proxy.adjustTextPosition(byCharacterOffset: offset)
        resetState()
    }

    /// Resets composition state and clears recorded commit history
    /// (e.g., on external caret move, editor change, secure-field entry, or script switch).
    public func resetState() {
        clearActiveComposition()
        recentCommits.removeAll()
    }

    private func clearActiveComposition() {
        romanBuffer = ""
        displayedText = ""
        currentSuggestion = TlmSuggestion(words: [], joins: [])
        keepsLatinCurrent = false
        activeShortcutExpansion = nil
    }

    private func recordCommit(word: String, roman: String) {
        guard !word.isEmpty, !roman.isEmpty else { return }
        if recentCommits.count >= Self.maxRecentCommits {
            recentCommits.removeFirst()
        }
        recentCommits.append((word: word, roman: roman))
    }

    private func bestPreviewForm() -> String {
        if keepsLatinCurrent { return romanBuffer }
        return currentSuggestion.words.first ?? romanBuffer
    }

    private func commitWord(_ word: String, joinPrev: Bool, trailing: String, in proxy: TextDocumentSink) {
        let committedRoman = romanBuffer
        // Delete currently displayed preview in place.
        deleteDisplayed(in: proxy)
        // Padayog join: delete exactly one ordinary space immediately before the composing word.
        if joinPrev {
            let before = proxy.documentContextBeforeInput ?? ""
            if before.hasSuffix(" ") {
                proxy.deleteBackward()
            }
        }
        proxy.insertText(word + trailing)
        recordCommit(word: word, roman: committedRoman)
        clearActiveComposition()
    }

    private func replaceDisplayed(with newText: String, in proxy: TextDocumentSink) {
        guard newText != displayedText else { return }
        deleteDisplayed(in: proxy)
        if !newText.isEmpty {
            proxy.insertText(newText)
        }
        displayedText = newText
    }

    private func deleteDisplayed(in proxy: TextDocumentSink) {
        guard !displayedText.isEmpty else { return }
        let scalarCount = displayedText.unicodeScalars.count
        if let before = proxy.documentContextBeforeInput, before.scalarEnds(with: displayedText) {
            let expectedPrefix = before.dropLastScalars(scalarCount)
            let maxDeletes = scalarCount + 4
            var prev = before
            var deleted = 0
            while deleted < maxDeletes {
                proxy.deleteBackward()
                deleted += 1
                guard let current = proxy.documentContextBeforeInput else {
                    // Host app stopped returning context mid-deletion; finish with scalar-count fallback.
                    if deleted < scalarCount {
                        for _ in deleted..<scalarCount {
                            proxy.deleteBackward()
                        }
                    }
                    break
                }
                if expectedPrefix.isEmpty {
                    if current.isEmpty { break }
                } else if current == expectedPrefix || (current.scalarCount >= expectedPrefix.scalarCount && current.scalarEnds(with: expectedPrefix)) {
                    break
                }
                if current == prev { break }
                prev = current
            }
        } else {
            // Fallback when documentContextBeforeInput is nil or truncated by the host app.
            for _ in 0..<scalarCount {
                proxy.deleteBackward()
            }
        }
        displayedText = ""
    }

    private func deleteScalars(count scalarCount: Int, in proxy: TextDocumentSink) {
        guard scalarCount > 0 else { return }
        if let before = proxy.documentContextBeforeInput, before.scalarCount >= scalarCount {
            let expectedPrefix = before.dropLastScalars(scalarCount)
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
                } else if current == expectedPrefix || (current.scalarCount >= expectedPrefix.scalarCount && current.scalarEnds(with: expectedPrefix)) {
                    break
                }
                if current == prev { break }
                prev = current
            }
        } else {
            // Fallback when documentContextBeforeInput is nil or shorter than scalarCount.
            for _ in 0..<scalarCount {
                proxy.deleteBackward()
            }
        }
    }
}
