import Foundation
import XCTest
@testable import NepaliKeyboardTLM

/// Mock `TextDocumentSink` supporting both Swift-Character deletion and Unicode-scalar deletion
/// (matching real iOS `UITextDocumentProxy` behavior on Devanagari) plus context truncation/nil simulation.
private final class SwipeUndoMockSink: TextDocumentSink {
    var text: String
    var utf16Cursor: Int
    var utf16SelectionLength: Int = 0
    var deleteByScalar: Bool
    var simulateNilContext: Bool = false
    var truncatedContextScalarLimit: Int? = nil
    var deleteBackwardCount: Int = 0

    init(text: String = "", utf16Cursor: Int? = nil, deleteByScalar: Bool = false) {
        self.text = text
        self.utf16Cursor = utf16Cursor ?? text.utf16.count
        self.deleteByScalar = deleteByScalar
    }

    var documentContextBeforeInput: String? {
        guard !simulateNilContext else { return nil }
        let idx = utf16Index(at: utf16Cursor)
        let full = String(text[..<idx])
        if let limit = truncatedContextScalarLimit {
            let scalars = full.unicodeScalars
            if scalars.count > limit {
                return String(String.UnicodeScalarView(scalars.suffix(limit)))
            }
        }
        return full
    }

    var documentContextAfterInput: String? {
        guard !simulateNilContext else { return nil }
        let idx = utf16Index(at: utf16Cursor + utf16SelectionLength)
        return String(text[idx...])
    }

    var selectedText: String? {
        guard utf16SelectionLength > 0 else { return nil }
        let start = utf16Index(at: utf16Cursor)
        let end = utf16Index(at: utf16Cursor + utf16SelectionLength)
        return String(text[start..<end])
    }

    func select(utf16Start: Int, utf16Length: Int) {
        let clampedStart = max(0, min(text.utf16.count, utf16Start))
        let clampedLen = max(0, min(text.utf16.count - clampedStart, utf16Length))
        utf16Cursor = clampedStart
        utf16SelectionLength = clampedLen
    }

    func insertText(_ newText: String) {
        let start = utf16Index(at: utf16Cursor)
        let end = utf16Index(at: utf16Cursor + utf16SelectionLength)
        text.replaceSubrange(start..<end, with: newText)
        utf16Cursor += newText.utf16.count
        utf16SelectionLength = 0
    }

    func deleteBackward() {
        deleteBackwardCount += 1
        if utf16SelectionLength > 0 {
            let start = utf16Index(at: utf16Cursor)
            let end = utf16Index(at: utf16Cursor + utf16SelectionLength)
            text.removeSubrange(start..<end)
            utf16SelectionLength = 0
            return
        }
        guard utf16Cursor > 0 else { return }
        let end = utf16Index(at: utf16Cursor)
        let start: String.Index
        if deleteByScalar {
            start = text.unicodeScalars.index(before: end)
        } else {
            start = text.index(before: end)
        }
        let removedUTF16 = text.utf16.distance(from: start, to: end)
        text.removeSubrange(start..<end)
        utf16Cursor -= removedUTF16
    }

    func adjustTextPosition(byCharacterOffset offset: Int) {
        utf16SelectionLength = 0
        utf16Cursor = max(0, min(text.utf16.count, utf16Cursor + offset))
    }

    private func utf16Index(at offset: Int) -> String.Index {
        let clamped = max(0, min(text.utf16.count, offset))
        return text.utf16.index(text.utf16.startIndex, offsetBy: clamped)
    }
}

final class SwipeDeleteAndCommitRevertTests: XCTestCase {

    // MARK: - TextEditingEngine.deleteWordBackward

    func testDeleteWordBackwardDevanagariConjunctsAndEnglish() {
        for deleteByScalar in [false, true] {
            let sink = SwipeUndoMockSink(
                text: "Hello स्त्री क्ष नमस्ते ",
                deleteByScalar: deleteByScalar
            )
            let composer = RomanComposer()

            let first = TextEditingEngine.deleteWordBackward(composer: composer, in: sink)
            XCTAssertEqual(first, "नमस्ते ")
            XCTAssertEqual(sink.text, "Hello स्त्री क्ष ")

            let second = TextEditingEngine.deleteWordBackward(composer: composer, in: sink)
            XCTAssertEqual(second, "क्ष ")
            XCTAssertEqual(sink.text, "Hello स्त्री ")

            let third = TextEditingEngine.deleteWordBackward(composer: composer, in: sink)
            XCTAssertEqual(third, "स्त्री ")
            XCTAssertEqual(sink.text, "Hello ")

            let fourth = TextEditingEngine.deleteWordBackward(composer: composer, in: sink)
            XCTAssertEqual(fourth, "Hello ")
            XCTAssertEqual(sink.text, "")

            // Empty field returns "" and issues no extra deletes.
            let deletesBefore = sink.deleteBackwardCount
            XCTAssertEqual(TextEditingEngine.deleteWordBackward(composer: composer, in: sink), "")
            XCTAssertEqual(sink.deleteBackwardCount, deletesBefore)
        }
    }

    func testDeleteWordBackwardClearsActiveRomanCompositionFirst() {
        let sink = SwipeUndoMockSink(text: "मेरो ", deleteByScalar: true)
        let composer = RomanComposer()

        for ch in ["n", "a", "m", "a", "s", "t", "e"] {
            composer.typeRomanLetter(ch, into: sink)
        }
        composer.applySuggestion(
            TlmSuggestion(words: ["नमस्ते"], joins: [false]),
            keepsLatin: false,
            forBuffer: "namaste",
            in: sink
        )
        XCTAssertTrue(composer.isComposing)
        XCTAssertEqual(sink.text, "मेरो नमस्ते")

        // Swiping left during composition clears composition state and deletes the composed word cleanly.
        let deleted = TextEditingEngine.deleteWordBackward(composer: composer, in: sink)
        XCTAssertFalse(composer.isComposing)
        XCTAssertTrue(composer.chips.isEmpty)
        XCTAssertEqual(deleted, "नमस्ते")
        XCTAssertEqual(sink.text, "मेरो ")
    }

    func testDeleteWordBackwardHandlesSelectionPunctuationNewlinesAndNilContext() {
        // Active selection is deleted as one unit.
        let selSink = SwipeUndoMockSink(text: "नमस्ते नेपाल")
        selSink.select(utf16Start: 7, utf16Length: 5)
        let composer = RomanComposer()
        XCTAssertEqual(TextEditingEngine.deleteWordBackward(composer: composer, in: selSink), "नेपाल")
        XCTAssertEqual(selSink.text, "नमस्ते ")

        // Punctuation (danda) and newline boundaries.
        let punctSink = SwipeUndoMockSink(text: "घर।\nनेपाल")
        XCTAssertEqual(TextEditingEngine.deleteWordBackward(composer: composer, in: punctSink), "नेपाल")
        XCTAssertEqual(punctSink.text, "घर।\n")
        XCTAssertEqual(TextEditingEngine.deleteWordBackward(composer: composer, in: punctSink), "\n")
        XCTAssertEqual(punctSink.text, "घर।")
        XCTAssertEqual(TextEditingEngine.deleteWordBackward(composer: composer, in: punctSink), "।")
        XCTAssertEqual(punctSink.text, "घर")

        // Nil host context is a safe no-op.
        let nilSink = SwipeUndoMockSink(text: "secret")
        nilSink.simulateNilContext = true
        let deletesBefore = nilSink.deleteBackwardCount
        XCTAssertEqual(TextEditingEngine.deleteWordBackward(composer: composer, in: nilSink), "")
        XCTAssertEqual(nilSink.deleteBackwardCount, deletesBefore)
    }

    // MARK: - SwipeDeleteStepper

    func testSwipeDeleteStepperQuantizationAndReset() {
        var stepper = SwipeDeleteStepper(pointsPerWord: 28.0)

        // Sub-threshold leftward deltas accumulate until crossing 28pt.
        XCTAssertEqual(stepper.consume(deltaX: -10.0), 0)
        XCTAssertEqual(stepper.consume(deltaX: -10.0), 0)
        XCTAssertEqual(stepper.consume(deltaX: -10.0), 1)

        // Residual is 2pt; -26pt triggers the next word step.
        XCTAssertEqual(stepper.consume(deltaX: -26.0), 1)

        // Large single leftward drag triggers multiple steps.
        XCTAssertEqual(stepper.consume(deltaX: -60.0), 2) // residual 4pt

        // Rightward movement never triggers deletion and dampens residual.
        XCTAssertEqual(stepper.consume(deltaX: 12.0), 0)
        XCTAssertEqual(stepper.consume(deltaX: -27.0), 0)

        // Reset clears accumulated remainder.
        stepper.reset()
        XCTAssertEqual(stepper.consume(deltaX: -10.0), 0)
    }

    // MARK: - SwipeDeleteUndoSession & Undo Restoration

    func testSwipeDeleteUndoAccumulationAndOneTapRestore() {
        let sink = SwipeUndoMockSink(text: "म घर जान्छु", deleteByScalar: true)
        let composer = RomanComposer()
        var session = SwipeDeleteUndoSession()

        // Continuous leftward swipe deletes "जान्छु" then "घर ".
        let w1 = TextEditingEngine.deleteWordBackward(composer: composer, in: sink)
        session.recordSwipeDeleted(w1, isSecureTextEntry: false)
        XCTAssertEqual(session.snapshot, UndoSnapshot(kind: .swipeDelete, originalText: "जान्छु"))

        let w2 = TextEditingEngine.deleteWordBackward(composer: composer, in: sink)
        session.recordSwipeDeleted(w2, isSecureTextEntry: false)
        XCTAssertEqual(session.snapshot, UndoSnapshot(kind: .swipeDelete, originalText: "घर जान्छु"))
        XCTAssertEqual(sink.text, "म ")

        // Lifting the finger ends the gesture while preserving the Undo snapshot.
        session.finishGesture()
        XCTAssertFalse(session.isGestureActive)
        XCTAssertEqual(session.snapshot, UndoSnapshot(kind: .swipeDelete, originalText: "घर जान्छु"))

        // One-tap Undo restores all deleted words in order.
        let active = session.consumeSnapshot(isSecureTextEntry: false)
        XCTAssertNotNil(active)
        XCTAssertNil(session.snapshot)
        XCTAssertTrue(
            TextEditingEngine.applyUndo(active!, composer: composer, in: sink, isSecureTextEntry: false)
        )
        XCTAssertEqual(sink.text, "म घर जान्छु")
    }

    func testSeparateSwipeGestureReplacesPreviousUndoSnapshot() {
        var session = SwipeDeleteUndoSession()

        session.recordSwipeDeleted("world", isSecureTextEntry: false)
        session.finishGesture()
        XCTAssertEqual(session.snapshot?.originalText, "world")

        // New separate swipe gesture starts a fresh snapshot rather than prepending to the finished gesture.
        session.recordSwipeDeleted("hello ", isSecureTextEntry: false)
        XCTAssertEqual(session.snapshot?.originalText, "hello ")
    }

    func testSecureFieldNeverCapturesOrRestoresUndoSnapshot() {
        let sink = SwipeUndoMockSink(text: "my secret password")
        let composer = RomanComposer()
        var session = SwipeDeleteUndoSession()

        // Swipe-delete still deletes words in secure fields, but never retains deleted text.
        let deleted = TextEditingEngine.deleteWordBackward(composer: composer, in: sink)
        XCTAssertEqual(deleted, "password")
        XCTAssertEqual(sink.text, "my secret ")

        session.recordSwipeDeleted(deleted, isSecureTextEntry: true)
        XCTAssertNil(session.snapshot)
        XCTAssertFalse(session.isGestureActive)
        XCTAssertNil(session.consumeSnapshot(isSecureTextEntry: true))

        // Direct applyUndo is also blocked when isSecureTextEntry is true.
        let forged = UndoSnapshot(kind: .swipeDelete, originalText: "password")
        XCTAssertFalse(
            TextEditingEngine.applyUndo(forged, composer: composer, in: sink, isSecureTextEntry: true)
        )
        XCTAssertEqual(sink.text, "my secret ")
    }

    // MARK: - RomanComposer Commit Revert & Padayog Restoration

    func testCommitRevertAfterSpaceAndPunctuationReopensBufferAndChips() {
        let sink = SwipeUndoMockSink(text: "", deleteByScalar: true)
        let composer = RomanComposer()

        // Type "namaste" -> suggestion ["नमस्ते", "नमस्त"] -> commit with Space (via appendTrailingToLastCommit).
        for ch in ["n", "a", "m", "a", "s", "t", "e"] {
            composer.typeRomanLetter(ch, into: sink)
        }
        let suggestion = TlmSuggestion(words: ["नमस्ते", "नमस्त"], joins: [false, false])
        composer.applySuggestion(suggestion, keepsLatin: false, forBuffer: "namaste", in: sink)
        composer.commitPrimary(trailing: "", in: sink)
        sink.insertText(" ")
        composer.appendTrailingToLastCommit(" ")

        XCTAssertEqual(sink.text, "नमस्ते ")
        XCTAssertFalse(composer.isComposing)
        XCTAssertNotNil(composer.lastCommitSnapshot)

        // Immediate Backspace reverts the commit, removes trailing space, and reopens buffer + chips.
        let needsRefresh = composer.handleBackspace(in: sink)
        XCTAssertFalse(needsRefresh) // Saved suggestion already restored.
        XCTAssertTrue(composer.isComposing)
        XCTAssertEqual(composer.romanBuffer, "namaste")
        XCTAssertEqual(composer.displayedText, "नमस्ते")
        XCTAssertEqual(sink.text, "नमस्ते")
        XCTAssertEqual(composer.chips.map(\.text), ["namaste", "नमस्ते", "नमस्त"])
        XCTAssertNil(composer.lastCommitSnapshot)

        // Commit with punctuation ("।") and revert immediately.
        composer.commitPrimary(trailing: "।", in: sink)
        XCTAssertEqual(sink.text, "नमस्ते।")
        XCTAssertFalse(composer.isComposing)

        _ = composer.handleBackspace(in: sink)
        XCTAssertTrue(composer.isComposing)
        XCTAssertEqual(composer.romanBuffer, "namaste")
        XCTAssertEqual(sink.text, "नमस्ते")
    }

    func testCommitRevertWithPadayogJoinRestoresRemovedSpace() {
        let sink = SwipeUndoMockSink(text: "घर ", deleteByScalar: true)
        let composer = RomanComposer()
        composer.joinPadayog = true

        composer.typeRomanLetter("k", into: sink)
        composer.typeRomanLetter("o", into: sink)
        composer.applySuggestion(
            TlmSuggestion(words: ["को", "क"], joins: [true, false]),
            keepsLatin: false,
            forBuffer: "ko",
            in: sink
        )
        XCTAssertEqual(sink.text, "घर को")

        // Commit with Space -> Padayog removes space between "घर" and "को" -> "घरको ".
        composer.commitPrimary(trailing: " ", in: sink)
        XCTAssertEqual(sink.text, "घरको ")
        XCTAssertEqual(composer.lastCommitSnapshot?.didJoinPrev, true)

        // Immediate Backspace removes "को ", restores the Padayog space, and reopens "ko" -> "घर को".
        _ = composer.handleBackspace(in: sink)
        XCTAssertTrue(composer.isComposing)
        XCTAssertEqual(composer.romanBuffer, "ko")
        XCTAssertEqual(sink.text, "घर को")
        XCTAssertEqual(composer.chips.map(\.text), ["ko", "को", "क"])
    }

    func testCommitRevertAfterChipTapAndStartOfFieldPadayogEdgeCase() {
        // 1. Chip tap commit revert restores buffer and original suggestion chips.
        let sink = SwipeUndoMockSink(text: "मेरो ", deleteByScalar: true)
        let composer = RomanComposer()

        for ch in ["n", "a", "m"] {
            composer.typeRomanLetter(ch, into: sink)
        }
        composer.applySuggestion(
            TlmSuggestion(words: ["नम", "नाम"], joins: [false, false]),
            keepsLatin: false,
            forBuffer: "nam",
            in: sink
        )
        let secondChip = composer.chips[2] // "नाम"
        XCTAssertEqual(secondChip.text, "नाम")

        composer.commitChip(secondChip, appendSpace: true, in: sink)
        XCTAssertEqual(sink.text, "मेरो नाम ")

        _ = composer.handleBackspace(in: sink)
        XCTAssertTrue(composer.isComposing)
        XCTAssertEqual(composer.romanBuffer, "nam")
        XCTAssertEqual(sink.text, "मेरो नम")
        XCTAssertEqual(composer.chips.map(\.text), ["nam", "नम", "नाम"])

        // 2. Padayog join requested at start of empty field (no space existed) must not insert a leading space on revert.
        let startSink = SwipeUndoMockSink(text: "", deleteByScalar: true)
        let startComposer = RomanComposer()
        startComposer.typeRomanLetter("k", into: startSink)
        startComposer.typeRomanLetter("o", into: startSink)
        startComposer.applySuggestion(
            TlmSuggestion(words: ["को"], joins: [true]),
            keepsLatin: false,
            forBuffer: "ko",
            in: startSink
        )
        startComposer.commitPrimary(trailing: " ", in: startSink)
        XCTAssertEqual(startSink.text, "को ")
        XCTAssertEqual(startComposer.lastCommitSnapshot?.didJoinPrev, false)

        _ = startComposer.handleBackspace(in: startSink)
        XCTAssertEqual(startSink.text, "को")
        XCTAssertEqual(startComposer.romanBuffer, "ko")
    }

    func testCommitRevertFallsBackToSingleCharacterDeleteOnContextMismatch() {
        // 1. Caret moved externally by host app -> context no longer ends with committed suffix.
        let movedSink = SwipeUndoMockSink(text: "पहिलो ")
        let composer = RomanComposer()
        for ch in ["g", "h", "a", "r"] {
            composer.typeRomanLetter(ch, into: movedSink)
        }
        composer.applySuggestion(
            TlmSuggestion(words: ["घर"], joins: [false]),
            keepsLatin: false,
            forBuffer: "ghar",
            in: movedSink
        )
        composer.commitPrimary(trailing: " ", in: movedSink)
        XCTAssertEqual(movedSink.text, "पहिलो घर ")

        // Host app moves caret back to after "पहिलो".
        movedSink.adjustTextPosition(byCharacterOffset: -4)
        XCTAssertEqual(movedSink.documentContextBeforeInput, "पहिलो")

        let needsRefresh = composer.handleBackspace(in: movedSink)
        XCTAssertFalse(needsRefresh)
        XCTAssertFalse(composer.isComposing)
        XCTAssertNil(composer.lastCommitSnapshot)
        // Fell back to single-character deletion at the new caret position ("लो" is one Character).
        XCTAssertEqual(movedSink.documentContextBeforeInput, "पहि")

        // 2. Host app returns nil context -> falls back to single-character deletion.
        let nilSink = SwipeUndoMockSink(text: "")
        let nilComposer = RomanComposer()
        nilComposer.typeRomanLetter("g", into: nilSink)
        nilComposer.typeRomanLetter("h", into: nilSink)
        nilComposer.applySuggestion(
            TlmSuggestion(words: ["घ"], joins: [false]),
            keepsLatin: false,
            forBuffer: "gh",
            in: nilSink
        )
        nilComposer.commitPrimary(trailing: " ", in: nilSink)
        XCTAssertEqual(nilSink.text, "घ ")
        nilSink.simulateNilContext = true

        _ = nilComposer.handleBackspace(in: nilSink)
        XCTAssertFalse(nilComposer.isComposing)
        XCTAssertNil(nilComposer.lastCommitSnapshot)
        XCTAssertEqual(nilSink.text, "घ")

        // 3. Host app truncates context shorter than committed suffix -> falls back to single-character deletion.
        let truncSink = SwipeUndoMockSink(text: "")
        let truncComposer = RomanComposer()
        for ch in ["n", "a", "m", "a", "s", "t", "e"] {
            truncComposer.typeRomanLetter(ch, into: truncSink)
        }
        truncComposer.applySuggestion(
            TlmSuggestion(words: ["नमस्ते"], joins: [false]),
            keepsLatin: false,
            forBuffer: "namaste",
            in: truncSink
        )
        truncComposer.commitPrimary(trailing: " ", in: truncSink)
        XCTAssertEqual(truncSink.text, "नमस्ते ")
        truncSink.truncatedContextScalarLimit = 2

        _ = truncComposer.handleBackspace(in: truncSink)
        XCTAssertFalse(truncComposer.isComposing)
        XCTAssertNil(truncComposer.lastCommitSnapshot)
        XCTAssertEqual(truncSink.text, "नमस्ते")
    }

    func testCommitSnapshotClearedBySubsequentInputCursorMoveAndReset() {
        let sink = SwipeUndoMockSink(text: "")
        let composer = RomanComposer()

        // Commit a word, then move cursor -> clears commit-revert state.
        composer.typeRomanLetter("g", into: sink)
        composer.typeRomanLetter("h", into: sink)
        composer.applySuggestion(
            TlmSuggestion(words: ["घ"], joins: [false]),
            keepsLatin: false,
            forBuffer: "gh",
            in: sink
        )
        composer.commitPrimary(trailing: " ", in: sink)
        XCTAssertNotNil(composer.lastCommitSnapshot)

        composer.moveCursor(byCharacterOffset: 0, in: sink)
        XCTAssertNil(composer.lastCommitSnapshot)

        // Commit another word, then resetState() -> clears commit-revert state.
        composer.typeRomanLetter("m", into: sink)
        composer.typeRomanLetter("a", into: sink)
        composer.applySuggestion(
            TlmSuggestion(words: ["म"], joins: [false]),
            keepsLatin: false,
            forBuffer: "ma",
            in: sink
        )
        composer.commitPrimary(trailing: " ", in: sink)
        XCTAssertNotNil(composer.lastCommitSnapshot)

        composer.resetState()
        XCTAssertNil(composer.lastCommitSnapshot)

        // Backspace now deletes a single character (" ") instead of reverting.
        _ = composer.handleBackspace(in: sink)
        XCTAssertFalse(composer.isComposing)
        XCTAssertEqual(sink.text, "घ म")
    }
}
