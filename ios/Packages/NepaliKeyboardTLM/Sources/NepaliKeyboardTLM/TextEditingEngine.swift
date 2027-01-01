import Foundation

/// Availability state for clipboard controls (Cut, Copy, Paste) in the text-editing panel.
public enum TextEditingClipboardAvailability: Equatable, Sendable {
    /// Full Access is enabled and the host field is not secure.
    case available
    /// Host field is not secure, but Full Access is disabled; tapping shows a setup hint.
    case requiresFullAccess
    /// Host field is a secure text entry field; clipboard controls are disabled.
    case disabledInSecureField
}

/// Pure-Swift cursor navigation, boundary-jump, delete, and clipboard-guard engine for the iOS editing panel.
///
/// All offsets are computed in UTF-16 code units matching `UITextDocumentProxy.adjustTextPosition(byCharacterOffset:)`
/// while preserving extended grapheme clusters and Devanagari halant conjuncts so combining marks are never split.
public enum TextEditingEngine {

    /// Resolves clipboard control availability for the active keyboard permissions and field traits.
    public static func clipboardAvailability(
        hasFullAccess: Bool,
        isSecureTextEntry: Bool
    ) -> TextEditingClipboardAvailability {
        if isSecureTextEntry {
            return .disabledInSecureField
        }
        return hasFullAccess ? .available : .requiresFullAccess
    }

    // MARK: - Grapheme & Devanagari Conjunct Safe Boundaries

    /// Returns the start index of the grapheme/conjunct cluster immediately preceding `index`.
    public static func previousClusterBoundary(in text: String, before index: String.Index) -> String.Index {
        guard index > text.startIndex else { return text.startIndex }
        var boundary = text.index(before: index)
        while boundary > text.startIndex {
            guard startsWithDevanagariConsonant(text[boundary]) else { break }
            let prev = text.index(before: boundary)
            if endsWithDevanagariViramaCluster(text[prev]) {
                boundary = prev
            } else {
                break
            }
        }
        return boundary
    }

    /// Returns the end index of the grapheme/conjunct cluster starting at `index`.
    public static func nextClusterBoundary(in text: String, after index: String.Index) -> String.Index {
        guard index < text.endIndex else { return text.endIndex }
        var boundary = text.index(after: index)
        while boundary < text.endIndex {
            let prev = text.index(before: boundary)
            if endsWithDevanagariViramaCluster(text[prev]) && startsWithDevanagariConsonant(text[boundary]) {
                boundary = text.index(after: boundary)
            } else {
                break
            }
        }
        return boundary
    }

    /// Computes the negative UTF-16 character offset to step left by one grapheme/conjunct cluster.
    ///
    /// Returns `-1` when `before` is `nil` (host did not supply context) and `0` when `before` is empty.
    public static func previousCharacterUTF16Offset(in before: String?) -> Int {
        guard let before = before else { return -1 }
        guard !before.isEmpty else { return 0 }
        let target = previousClusterBoundary(in: before, before: before.endIndex)
        return -before.utf16.distance(from: target, to: before.endIndex)
    }

    /// Computes the positive UTF-16 character offset to step right by one grapheme/conjunct cluster.
    ///
    /// Returns `+1` when `after` is `nil` (host did not supply context) and `0` when `after` is empty.
    public static func nextCharacterUTF16Offset(in after: String?) -> Int {
        guard let after = after else { return 1 }
        guard !after.isEmpty else { return 0 }
        let target = nextClusterBoundary(in: after, after: after.startIndex)
        return after.utf16.distance(from: after.startIndex, to: target)
    }

    /// Computes the negative UTF-16 character offset to jump left by one word from `documentContextBeforeInput`.
    public static func wordLeftUTF16Offset(in before: String?) -> Int {
        guard let before = before, !before.isEmpty else { return 0 }
        var idx = before.endIndex

        let immediatePrev = previousClusterBoundary(in: before, before: idx)
        if isNewlineCluster(before[immediatePrev..<idx]) {
            return -before.utf16.distance(from: immediatePrev, to: before.endIndex)
        }

        // Skip horizontal whitespace immediately left of the caret.
        while idx > before.startIndex {
            let prev = previousClusterBoundary(in: before, before: idx)
            let cluster = before[prev..<idx]
            if isHorizontalWhitespaceCluster(cluster) {
                idx = prev
            } else {
                break
            }
        }

        if idx == before.startIndex {
            return -before.utf16.distance(from: idx, to: before.endIndex)
        }

        let tokenEndPrev = previousClusterBoundary(in: before, before: idx)
        let tokenCluster = before[tokenEndPrev..<idx]
        if isNewlineCluster(tokenCluster) {
            return -before.utf16.distance(from: idx, to: before.endIndex)
        }

        let targetIsWord = isWordCluster(tokenCluster)
        idx = tokenEndPrev

        while idx > before.startIndex {
            let prev = previousClusterBoundary(in: before, before: idx)
            let cluster = before[prev..<idx]
            if isNewlineCluster(cluster) || isHorizontalWhitespaceCluster(cluster) {
                break
            }
            if isWordCluster(cluster) != targetIsWord {
                break
            }
            idx = prev
        }

        return -before.utf16.distance(from: idx, to: before.endIndex)
    }

    /// Computes the positive UTF-16 character offset to jump right by one word from `documentContextAfterInput`.
    public static func wordRightUTF16Offset(in after: String?) -> Int {
        guard let after = after, !after.isEmpty else { return 0 }
        var idx = after.startIndex

        let immediateNext = nextClusterBoundary(in: after, after: idx)
        if isNewlineCluster(after[idx..<immediateNext]) {
            return after.utf16.distance(from: after.startIndex, to: immediateNext)
        }

        // Skip horizontal whitespace immediately right of the caret.
        while idx < after.endIndex {
            let next = nextClusterBoundary(in: after, after: idx)
            let cluster = after[idx..<next]
            if isHorizontalWhitespaceCluster(cluster) {
                idx = next
            } else {
                break
            }
        }

        if idx == after.endIndex {
            return after.utf16.distance(from: after.startIndex, to: idx)
        }

        let tokenNext = nextClusterBoundary(in: after, after: idx)
        let tokenCluster = after[idx..<tokenNext]
        if isNewlineCluster(tokenCluster) {
            return after.utf16.distance(from: after.startIndex, to: idx)
        }

        let targetIsWord = isWordCluster(tokenCluster)
        idx = tokenNext

        while idx < after.endIndex {
            let next = nextClusterBoundary(in: after, after: idx)
            let cluster = after[idx..<next]
            if isNewlineCluster(cluster) || isHorizontalWhitespaceCluster(cluster) {
                break
            }
            if isWordCluster(cluster) != targetIsWord {
                break
            }
            idx = next
        }

        return after.utf16.distance(from: after.startIndex, to: idx)
    }

    /// Computes the negative UTF-16 character offset to jump to the start of the current line.
    public static func lineStartUTF16Offset(in before: String?) -> Int {
        guard let before = before, !before.isEmpty else { return 0 }
        var idx = before.endIndex
        while idx > before.startIndex {
            let prev = before.index(before: idx)
            if before[prev].isNewline {
                break
            }
            idx = prev
        }
        return -before.utf16.distance(from: idx, to: before.endIndex)
    }

    /// Computes the positive UTF-16 character offset to jump to the end of the current line.
    public static func lineEndUTF16Offset(in after: String?) -> Int {
        guard let after = after, !after.isEmpty else { return 0 }
        var idx = after.startIndex
        while idx < after.endIndex {
            if after[idx].isNewline {
                break
            }
            idx = after.index(after: idx)
        }
        return after.utf16.distance(from: after.startIndex, to: idx)
    }

    // MARK: - Editing Actions (Composition-Flushing)

    /// Flushes any active Roman composition before moving the cursor left by one grapheme/conjunct cluster.
    @discardableResult
    public static func moveLeft(composer: RomanComposer, in sink: TextDocumentSink) -> Int {
        flushComposition(composer, in: sink)
        let offset = previousCharacterUTF16Offset(in: sink.documentContextBeforeInput)
        if offset != 0 {
            sink.adjustTextPosition(byCharacterOffset: offset)
        }
        return offset
    }

    /// Flushes any active Roman composition before moving the cursor right by one grapheme/conjunct cluster.
    @discardableResult
    public static func moveRight(composer: RomanComposer, in sink: TextDocumentSink) -> Int {
        flushComposition(composer, in: sink)
        let offset = nextCharacterUTF16Offset(in: sink.documentContextAfterInput)
        if offset != 0 {
            sink.adjustTextPosition(byCharacterOffset: offset)
        }
        return offset
    }

    /// Flushes any active Roman composition before jumping left by one word.
    @discardableResult
    public static func moveWordLeft(composer: RomanComposer, in sink: TextDocumentSink) -> Int {
        flushComposition(composer, in: sink)
        let offset = wordLeftUTF16Offset(in: sink.documentContextBeforeInput)
        if offset != 0 {
            sink.adjustTextPosition(byCharacterOffset: offset)
        }
        return offset
    }

    /// Flushes any active Roman composition before jumping right by one word.
    @discardableResult
    public static func moveWordRight(composer: RomanComposer, in sink: TextDocumentSink) -> Int {
        flushComposition(composer, in: sink)
        let offset = wordRightUTF16Offset(in: sink.documentContextAfterInput)
        if offset != 0 {
            sink.adjustTextPosition(byCharacterOffset: offset)
        }
        return offset
    }

    /// Flushes any active Roman composition before jumping to the start of the current line.
    @discardableResult
    public static func moveToLineStart(composer: RomanComposer, in sink: TextDocumentSink) -> Int {
        flushComposition(composer, in: sink)
        let offset = lineStartUTF16Offset(in: sink.documentContextBeforeInput)
        if offset != 0 {
            sink.adjustTextPosition(byCharacterOffset: offset)
        }
        return offset
    }

    /// Flushes any active Roman composition before jumping to the end of the current line.
    @discardableResult
    public static func moveToLineEnd(composer: RomanComposer, in sink: TextDocumentSink) -> Int {
        flushComposition(composer, in: sink)
        let offset = lineEndUTF16Offset(in: sink.documentContextAfterInput)
        if offset != 0 {
            sink.adjustTextPosition(byCharacterOffset: offset)
        }
        return offset
    }

    /// Flushes any active Roman composition and deletes backward once.
    @discardableResult
    public static func deleteBackward(composer: RomanComposer, in sink: TextDocumentSink) -> Bool {
        flushComposition(composer, in: sink)
        if let selected = sink.selectedText, !selected.isEmpty {
            sink.deleteBackward()
            return true
        }
        if let before = sink.documentContextBeforeInput, before.isEmpty {
            return false
        }
        sink.deleteBackward()
        return true
    }

    /// Flushes any active Roman composition and forward-deletes one character when trailing text exists.
    ///
    /// If text is currently selected, deletes the selection directly. Otherwise moves right by one
    /// grapheme/conjunct cluster and invokes `deleteBackward()`.
    @discardableResult
    public static func deleteForward(composer: RomanComposer, in sink: TextDocumentSink) -> Bool {
        flushComposition(composer, in: sink)
        if let selected = sink.selectedText, !selected.isEmpty {
            sink.deleteBackward()
            return true
        }
        guard let after = sink.documentContextAfterInput, !after.isEmpty else {
            return false
        }
        let stepOffset = nextCharacterUTF16Offset(in: after)
        guard stepOffset > 0 else { return false }
        sink.adjustTextPosition(byCharacterOffset: stepOffset)
        sink.deleteBackward()
        return true
    }

    /// Clears any active Roman composition and deletes one whole word backward from the caret,
    /// returning the deleted substring for in-memory Undo capture.
    ///
    /// Uses `wordLeftUTF16Offset(in:)` and `previousClusterBoundary(in:before:)` so Devanagari
    /// halant conjuncts and combining vowel marks are never split.
    @discardableResult
    public static func deleteWordBackward(composer: RomanComposer, in sink: TextDocumentSink) -> String {
        if composer.isComposing {
            composer.resetState()
        } else {
            composer.clearLastCommitSnapshot()
        }
        if let selected = sink.selectedText, !selected.isEmpty {
            sink.deleteBackward()
            return selected
        }
        guard let before = sink.documentContextBeforeInput, !before.isEmpty else {
            return ""
        }
        let offset = wordLeftUTF16Offset(in: before)
        guard offset < 0 else { return "" }
        guard let targetIndex = before.utf16.index(
            before.endIndex,
            offsetBy: offset,
            limitedBy: before.startIndex
        ) else {
            return ""
        }
        let deleted = String(before[targetIndex..<before.endIndex])
        guard !deleted.isEmpty else { return "" }

        let expectedPrefix = String(before[..<targetIndex])
        let scalarCount = deleted.unicodeScalars.count
        let maxDeletes = scalarCount + 4
        var prev = before
        var deleteCalls = 0

        while deleteCalls < maxDeletes {
            sink.deleteBackward()
            deleteCalls += 1
            guard let current = sink.documentContextBeforeInput else {
                if deleteCalls < scalarCount {
                    for _ in deleteCalls..<scalarCount {
                        sink.deleteBackward()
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

        if let finalBefore = sink.documentContextBeforeInput,
           before.hasPrefix(finalBefore),
           finalBefore.count <= before.count {
            return String(before.dropFirst(finalBefore.count))
        }
        return deleted
    }

    /// Applies an in-memory `UndoSnapshot`, reinserting swipe-deleted text or reverting the last commit.
    /// Never performs any restoration when `isSecureTextEntry` is `true`.
    @discardableResult
    public static func applyUndo(
        _ snapshot: UndoSnapshot,
        composer: RomanComposer,
        in sink: TextDocumentSink,
        isSecureTextEntry: Bool
    ) -> Bool {
        guard !isSecureTextEntry else { return false }
        switch snapshot.kind {
        case .swipeDelete:
            guard !snapshot.originalText.isEmpty else { return false }
            flushComposition(composer, in: sink)
            sink.insertText(snapshot.originalText)
            return true
        case .commitRevert:
            return composer.revertLastCommit(in: sink)
        }
    }

    /// Flushes any active Roman composition and returns the active selection for copying when allowed.
    public static func copySelectedText(
        composer: RomanComposer,
        in sink: TextDocumentSink,
        hasFullAccess: Bool,
        isSecureTextEntry: Bool
    ) -> String? {
        flushComposition(composer, in: sink)
        guard hasFullAccess, !isSecureTextEntry else { return nil }
        guard let selected = sink.selectedText, !selected.isEmpty else { return nil }
        return selected
    }

    /// Flushes any active Roman composition, deletes the active selection, and returns it for cutting when allowed.
    public static func cutSelectedText(
        composer: RomanComposer,
        in sink: TextDocumentSink,
        hasFullAccess: Bool,
        isSecureTextEntry: Bool
    ) -> String? {
        flushComposition(composer, in: sink)
        guard hasFullAccess, !isSecureTextEntry else { return nil }
        guard let selected = sink.selectedText, !selected.isEmpty else { return nil }
        sink.deleteBackward()
        return selected
    }

    /// Flushes any active Roman composition and inserts pasted text at the caret when allowed.
    @discardableResult
    public static func pasteText(
        _ text: String,
        composer: RomanComposer,
        in sink: TextDocumentSink,
        hasFullAccess: Bool,
        isSecureTextEntry: Bool
    ) -> Bool {
        flushComposition(composer, in: sink)
        guard hasFullAccess, !isSecureTextEntry, !text.isEmpty else { return false }
        sink.insertText(text)
        return true
    }

    // MARK: - Private Helpers

    private static func flushComposition(_ composer: RomanComposer, in sink: TextDocumentSink) {
        if composer.isComposing {
            composer.commitPrimary(trailing: "", in: sink)
        }
        composer.clearLastCommitSnapshot()
    }

    private static func isDevanagariConsonant(_ scalar: UnicodeScalar) -> Bool {
        let v = scalar.value
        return (v >= 0x0915 && v <= 0x0939) || (v >= 0x0958 && v <= 0x095F)
    }

    private static func isDevanagariVirama(_ scalar: UnicodeScalar) -> Bool {
        scalar.value == 0x094D
    }

    private static func isJoiner(_ scalar: UnicodeScalar) -> Bool {
        scalar.value == 0x200D || scalar.value == 0x200C
    }

    private static func startsWithDevanagariConsonant(_ ch: Character) -> Bool {
        guard let first = ch.unicodeScalars.first else { return false }
        return isDevanagariConsonant(first)
    }

    private static func endsWithDevanagariViramaCluster(_ ch: Character) -> Bool {
        let scalars = Array(ch.unicodeScalars)
        guard let first = scalars.first, isDevanagariConsonant(first) else { return false }
        var end = scalars.count - 1
        while end > 0 && isJoiner(scalars[end]) {
            end -= 1
        }
        return end > 0 && isDevanagariVirama(scalars[end])
    }

    private static func isNewlineCluster(_ cluster: Substring) -> Bool {
        cluster.first?.isNewline == true
    }

    private static func isHorizontalWhitespaceCluster(_ cluster: Substring) -> Bool {
        guard let first = cluster.first else { return false }
        return first.isWhitespace && !first.isNewline
    }

    private static func isWordCluster(_ cluster: Substring) -> Bool {
        for scalar in cluster.unicodeScalars {
            let v = scalar.value
            // Devanagari letters, vowel signs, combining marks, and digits (excluding danda 0x0964 / double danda 0x0965 / abbreviation 0x0970)
            if (v >= 0x0900 && v <= 0x0963) || (v >= 0x0966 && v <= 0x096F) || (v >= 0x0971 && v <= 0x097F) {
                return true
            }
            if scalar == "_" {
                return true
            }
        }
        guard let first = cluster.first else { return false }
        return first.isLetter || first.isNumber
    }
}
