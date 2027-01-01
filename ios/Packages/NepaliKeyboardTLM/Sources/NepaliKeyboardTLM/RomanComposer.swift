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
    public let isPrediction: Bool

    public init(
        text: String,
        isLiteral: Bool,
        isPrimaryPick: Bool,
        joinPrev: Bool,
        isUtility: Bool = false,
        replaceLeftScalars: Int = 0,
        isPrediction: Bool = false
    ) {
        let prefix = isPrediction ? "P" : (isUtility ? "U" : (isLiteral ? "L" : "C"))
        self.id = "\(prefix):\(text)"
        self.text = text
        self.isLiteral = isLiteral
        self.isPrimaryPick = isPrimaryPick
        self.joinPrev = joinPrev
        self.isUtility = isUtility
        self.replaceLeftScalars = max(0, replaceLeftScalars)
        self.isPrediction = isPrediction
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

/// Single in-memory snapshot of the immediately preceding Romanized Nepali commit,
/// enabling immediate Backspace commit revert with Padayog space restoration.
/// Never persisted to disk and cleared on any subsequent edit or external text change.
public struct LastCommitSnapshot: Equatable, Sendable {
    public let romanBuffer: String
    public let committedWord: String
    public let trailingText: String
    public let didJoinPrev: Bool
    public let currentSuggestion: TlmSuggestion
    public let keepsLatinCurrent: Bool

    public init(
        romanBuffer: String,
        committedWord: String,
        trailingText: String,
        didJoinPrev: Bool,
        currentSuggestion: TlmSuggestion,
        keepsLatinCurrent: Bool
    ) {
        self.romanBuffer = romanBuffer
        self.committedWord = committedWord
        self.trailingText = trailingText
        self.didJoinPrev = didJoinPrev
        self.currentSuggestion = currentSuggestion
        self.keepsLatinCurrent = keepsLatinCurrent
    }

    /// Full suffix inserted into the host text field (`committedWord + trailingText`).
    public var committedSuffix: String {
        committedWord + trailingText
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
    public private(set) var lastCommitSnapshot: LastCommitSnapshot? = nil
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
        lastCommitSnapshot = nil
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

    /// Handles Backspace cleanly: edits 1 Roman letter when composing, reverts an immediate commit
    /// when `allowReopen` is `true` and `documentContextBeforeInput` still ends with the committed suffix,
    /// reopens a recently committed word after its trailing space, or deletes 1 character outside composition.
    /// Returns `true` if a new suggestion should be requested for the remaining Roman buffer.
    @discardableResult
    public func handleBackspace(in proxy: TextDocumentSink, allowReopen: Bool = true) -> Bool {
        if isComposing {
            lastCommitSnapshot = nil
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
        let hasSelection = !(proxy.selectedText?.isEmpty ?? true)
        if allowReopen, isRomanizedNepali, !hasSelection {
            if revertLastCommit(in: proxy) {
                if !romanBuffer.isEmpty, !recentCommits.isEmpty {
                    recentCommits.removeLast()
                }
                return !romanBuffer.isEmpty && currentSuggestion.words.isEmpty
            }
            if let last = recentCommits.last,
               let before = proxy.documentContextBeforeInput,
               before.scalarEnds(with: last.word + " ") {
                proxy.deleteBackward()
                if let afterDelete = proxy.documentContextBeforeInput,
                   afterDelete.scalarEnds(with: last.word) {
                    recentCommits.removeLast()
                    romanBuffer = last.roman
                    displayedText = last.word
                    if last.word == last.roman {
                        keepsLatinCurrent = true
                        currentSuggestion = TlmSuggestion(words: [], joins: [])
                    } else {
                        keepsLatinCurrent = false
                        currentSuggestion = TlmSuggestion(words: [last.word], joins: [false])
                    }
                    return true
                }
                return false
            }
        } else {
            lastCommitSnapshot = nil
        }
        proxy.deleteBackward()
        return false
    }

    /// Reverts the immediately preceding Romanized Nepali commit if `documentContextBeforeInput`
    /// still ends with `committedWord + trailingText`, restoring any removed Padayog space and
    /// reopening the Roman composition buffer and candidate chips.
    ///
    /// Always consumes `lastCommitSnapshot`. Returns `false` if no snapshot exists or the host
    /// document context no longer matches (so callers can fall back to single-character deletion).
    @discardableResult
    public func revertLastCommit(in proxy: TextDocumentSink) -> Bool {
        guard !isComposing, let snapshot = lastCommitSnapshot else {
            return false
        }
        lastCommitSnapshot = nil

        let suffix = snapshot.committedSuffix
        guard !suffix.isEmpty,
              let before = proxy.documentContextBeforeInput,
              before.scalarEnds(with: suffix) else {
            return false
        }

        deleteSuffix(suffix, from: before, in: proxy)

        if snapshot.didJoinPrev {
            proxy.insertText(" ")
        }

        if snapshot.romanBuffer.isEmpty {
            clearComposingState()
            return true
        }

        romanBuffer = snapshot.romanBuffer
        currentSuggestion = snapshot.currentSuggestion
        keepsLatinCurrent = snapshot.keepsLatinCurrent
        let preview = bestPreviewForm()
        if !preview.isEmpty {
            proxy.insertText(preview)
        }
        displayedText = preview
        return true
    }

    /// Appends additional trailing text (such as a space inserted by `InputErgonomicsController.handleSpace`)
    /// to the active `lastCommitSnapshot` so immediate Backspace can still revert the full committed suffix.
    public func appendTrailingToLastCommit(_ extra: String) {
        guard !extra.isEmpty, let snapshot = lastCommitSnapshot else { return }
        lastCommitSnapshot = LastCommitSnapshot(
            romanBuffer: snapshot.romanBuffer,
            committedWord: snapshot.committedWord,
            trailingText: snapshot.trailingText + extra,
            didJoinPrev: snapshot.didJoinPrev,
            currentSuggestion: snapshot.currentSuggestion,
            keepsLatinCurrent: snapshot.keepsLatinCurrent
        )
    }

    /// Clears any retained commit-revert snapshot without altering active composition.
    public func clearLastCommitSnapshot() {
        lastCommitSnapshot = nil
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
        if chip.isPrediction {
            let before = proxy.documentContextBeforeInput ?? ""
            let needsLeadingSpace = !before.isEmpty && !before.hasSuffix(" ") && !before.hasSuffix("\n")
            let prefix = needsLeadingSpace ? " " : ""
            let suffix = appendSpace ? " " : ""
            proxy.insertText(prefix + chip.text + suffix)
            lastCommitSnapshot = nil
            clearComposingState()
            return
        }
        let shouldJoin = joinPadayog && !chip.isLiteral && chip.joinPrev
        commitWord(chip.text, joinPrev: shouldJoin, trailing: appendSpace ? " " : "", in: proxy)
    }

    /// Commits a glide-decoded Devanagari word with optional trailing space and records a
    /// `lastCommitSnapshot` so an immediate single-tap Backspace cleanly undoes the glide word.
    public func commitGlideWord(
        _ word: String,
        alternatives: [String] = [],
        appendSpace: Bool = true,
        in proxy: TextDocumentSink
    ) {
        guard !word.isEmpty else { return }
        if !displayedText.isEmpty {
            deleteDisplayed(in: proxy)
        }
        let before = proxy.documentContextBeforeInput ?? ""
        let needsLeadingSpace = !before.isEmpty && !before.hasSuffix(" ") && !before.hasSuffix("\n")
        let prefix = needsLeadingSpace ? " " : ""
        let trailing = appendSpace ? " " : ""
        proxy.insertText(prefix + word + trailing)
        clearComposingState()
        lastCommitSnapshot = LastCommitSnapshot(
            romanBuffer: "",
            committedWord: prefix + word,
            trailingText: trailing,
            didJoinPrev: false,
            currentSuggestion: TlmSuggestion(words: alternatives.isEmpty ? [word] : alternatives, joins: []),
            keepsLatinCurrent: false
        )
    }

    /// Safely replaces the immediately preceding word `oldWord` before the caret when followed
    /// by `middleText` (e.g. `" " + currentWord + trailing`) for 1-word retrospective disambiguation.
    @discardableResult
    public func replacePreviousWord(
        oldWord: String,
        newWord: String,
        trailingText: String,
        in proxy: TextDocumentSink
    ) -> Bool {
        guard !oldWord.isEmpty, !newWord.isEmpty, oldWord != newWord else { return false }
        let expectedSuffix = oldWord + trailingText
        guard let before = proxy.documentContextBeforeInput,
              before.scalarEnds(with: expectedSuffix) else {
            return false
        }
        deleteSuffix(expectedSuffix, from: before, in: proxy)
        proxy.insertText(newWord + trailingText)
        return true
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
        lastCommitSnapshot = nil
        guard offset != 0 else { return }
        proxy.adjustTextPosition(byCharacterOffset: offset)
        resetState()
    }

    /// Resets composition, commit history, and commit-revert state
    /// (e.g., on external caret move, editor change, secure-field entry, or script switch).
    public func resetState() {
        clearComposingState()
        recentCommits.removeAll()
        lastCommitSnapshot = nil
    }

    private func clearComposingState() {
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
        let snapshotRomanBuffer = romanBuffer
        let snapshotSuggestion = currentSuggestion
        let snapshotKeepsLatin = keepsLatinCurrent
        // Delete currently displayed preview in place.
        deleteDisplayed(in: proxy)
        // Padayog join: delete exactly one ordinary space immediately before the composing word.
        var didJoinPrev = false
        if joinPrev {
            let before = proxy.documentContextBeforeInput ?? ""
            if before.hasSuffix(" ") {
                proxy.deleteBackward()
                didJoinPrev = true
            }
        }
        proxy.insertText(word + trailing)
        recordCommit(word: word, roman: snapshotRomanBuffer)
        clearComposingState()
        if !snapshotRomanBuffer.isEmpty {
            lastCommitSnapshot = LastCommitSnapshot(
                romanBuffer: snapshotRomanBuffer,
                committedWord: word,
                trailingText: trailing,
                didJoinPrev: didJoinPrev,
                currentSuggestion: snapshotSuggestion,
                keepsLatinCurrent: snapshotKeepsLatin
            )
        } else {
            lastCommitSnapshot = nil
        }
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
            deleteSuffix(displayedText, from: before, in: proxy)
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

    private func deleteSuffix(_ suffix: String, from before: String, in proxy: TextDocumentSink) {
        let scalarCount = suffix.unicodeScalars.count
        guard scalarCount > 0 else { return }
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
    }
}
