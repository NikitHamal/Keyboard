import Foundation

/// A single chip displayed in the candidate strip.
public struct CandidateChip: Equatable, Sendable, Identifiable {
    public let id: String
    public let text: String
    public let isLiteral: Bool
    public let isPrimaryPick: Bool
    public let joinPrev: Bool

    public init(text: String, isLiteral: Bool, isPrimaryPick: Bool, joinPrev: Bool) {
        self.id = "\(isLiteral ? "L" : "C"):\(text)"
        self.text = text
        self.isLiteral = isLiteral
        self.isPrimaryPick = isPrimaryPick
        self.joinPrev = joinPrev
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

/// Pure-Swift Romanized Nepali composing controller for iOS `UIInputViewController`.
///
/// Enforces the Android `CompositionController` invariants adapted for `UITextDocumentProxy`:
/// 1. The Roman buffer is the single source of truth while composing.
/// 2. The field shows the current Devanagari preview; updating or committing replaces the exact
///    displayed grapheme count in place (never leaving Roman + Devanagari duplicated).
/// 3. Backspace inside a composition deletes 1 Roman letter and re-renders the preview cleanly
///    (or clears the preview when the last Roman letter is deleted).
/// 4. Candidate strip is literal-first (Gboard order): typed Roman letters first, highlighted
///    TinyLM top pick second, alternatives following.
public final class RomanComposer {
    public private(set) var romanBuffer: String = ""
    public private(set) var displayedText: String = ""
    public private(set) var currentSuggestion: TlmSuggestion = TlmSuggestion(words: [], joins: [])
    public private(set) var keepsLatinCurrent: Bool = false
    public var joinPadayog: Bool = true
    public var isRomanizedNepali: Bool = true

    public init() {}

    public var isComposing: Bool {
        !romanBuffer.isEmpty
    }

    /// Literal-first candidate strip: typed Roman letters first, highlighted TLM pick second, alternatives after.
    public var chips: [CandidateChip] {
        guard !romanBuffer.isEmpty else { return [] }
        var out: [CandidateChip] = []
        out.append(CandidateChip(
            text: romanBuffer,
            isLiteral: true,
            isPrimaryPick: keepsLatinCurrent || currentSuggestion.words.isEmpty,
            joinPrev: false
        ))
        for (idx, word) in currentSuggestion.words.enumerated() {
            if word == romanBuffer { continue }
            let join = idx < currentSuggestion.joins.count ? currentSuggestion.joins[idx] : false
            out.append(CandidateChip(
                text: word,
                isLiteral: false,
                isPrimaryPick: !keepsLatinCurrent && idx == 0,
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
        romanBuffer.append(letter)
        replaceDisplayed(with: romanBuffer, in: proxy)
    }

    /// Applies an asynchronous TLM suggestion for the current `romanBuffer` in place.
    public func applySuggestion(_ suggestion: TlmSuggestion, keepsLatin: Bool, forBuffer expectedBuffer: String, in proxy: TextDocumentSink) {
        guard expectedBuffer == romanBuffer, !romanBuffer.isEmpty else { return }
        self.currentSuggestion = suggestion
        self.keepsLatinCurrent = keepsLatin
        let best = bestPreviewForm()
        replaceDisplayed(with: best, in: proxy)
    }

    /// Handles Backspace cleanly: edits 1 Roman letter when composing, or deletes 1 character outside composition.
    /// Returns `true` if a new suggestion should be requested for the remaining Roman buffer.
    @discardableResult
    public func handleBackspace(in proxy: TextDocumentSink) -> Bool {
        guard isComposing else {
            proxy.deleteBackward()
            return false
        }
        romanBuffer.removeLast()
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

    /// Commits the current primary pick (or literal if `keepsLatinCurrent`) followed by `trailing` (e.g., `" "` or `"\n"`).
    public func commitPrimary(trailing: String = "", in proxy: TextDocumentSink) {
        guard isComposing else {
            if !trailing.isEmpty { proxy.insertText(trailing) }
            return
        }
        let word = bestPreviewForm()
        let shouldJoin = joinPadayog && !keepsLatinCurrent && (currentSuggestion.joins.first == true)
        commitWord(word, joinPrev: shouldJoin, trailing: trailing, in: proxy)
    }

    /// Commits a specific chip tapped by the user.
    public func commitChip(_ chip: CandidateChip, appendSpace: Bool = true, in proxy: TextDocumentSink) {
        let shouldJoin = joinPadayog && !chip.isLiteral && chip.joinPrev
        commitWord(chip.text, joinPrev: shouldJoin, trailing: appendSpace ? " " : "", in: proxy)
    }

    /// Commits any active composition cleanly (without trailing text) and moves the text cursor by `offset` characters.
    public func moveCursor(byCharacterOffset offset: Int, in proxy: TextDocumentSink) {
        if isComposing {
            commitPrimary(trailing: "", in: proxy)
        }
        guard offset != 0 else { return }
        proxy.adjustTextPosition(byCharacterOffset: offset)
    }

    /// Resets composition state (e.g., on external caret move, editor change, or script switch).
    public func resetState() {
        romanBuffer = ""
        displayedText = ""
        currentSuggestion = TlmSuggestion(words: [], joins: [])
        keepsLatinCurrent = false
    }

    private func bestPreviewForm() -> String {
        if keepsLatinCurrent { return romanBuffer }
        return currentSuggestion.words.first ?? romanBuffer
    }

    private func commitWord(_ word: String, joinPrev: Bool, trailing: String, in proxy: TextDocumentSink) {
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
        resetState()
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
}
