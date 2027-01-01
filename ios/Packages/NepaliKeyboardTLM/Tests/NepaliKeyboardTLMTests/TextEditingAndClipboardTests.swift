import Foundation
import XCTest
@testable import NepaliKeyboardTLM

/// UTF-16 cursor-based mock of `UITextDocumentProxy` implementing `TextDocumentSink`
/// with full support for `documentContextBeforeInput`, `documentContextAfterInput`,
/// `selectedText`, and UTF-16 `adjustTextPosition(byCharacterOffset:)`.
private final class EditingMockDocumentSink: TextDocumentSink {
    var text: String
    /// Caret position in UTF-16 code units within `text`.
    var utf16Cursor: Int
    /// Optional active selection range in UTF-16 code units `(start, length)`.
    var utf16SelectionLength: Int = 0
    var simulateNilContext: Bool = false
    var recordedOffsets: [Int] = []
    var deleteBackwardCount: Int = 0

    init(text: String = "", utf16Cursor: Int? = nil) {
        self.text = text
        self.utf16Cursor = utf16Cursor ?? text.utf16.count
    }

    var documentContextBeforeInput: String? {
        guard !simulateNilContext else { return nil }
        let idx = utf16Index(at: utf16Cursor)
        return String(text[..<idx])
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
        let start = text.index(before: end)
        let removedUTF16 = text.utf16.distance(from: start, to: end)
        text.removeSubrange(start..<end)
        utf16Cursor -= removedUTF16
    }

    func adjustTextPosition(byCharacterOffset offset: Int) {
        recordedOffsets.append(offset)
        utf16SelectionLength = 0
        utf16Cursor = max(0, min(text.utf16.count, utf16Cursor + offset))
    }

    private func utf16Index(at offset: Int) -> String.Index {
        let clamped = max(0, min(text.utf16.count, offset))
        return text.utf16.index(text.utf16.startIndex, offsetBy: clamped)
    }
}

final class TextEditingAndClipboardTests: XCTestCase {

    // MARK: - Grapheme-Cluster Safe Offsets (Devanagari, Conjuncts, Emoji, ASCII)

    func testGraphemeSafeOffsetsForDevanagariMatrasAndConjuncts() {
        // "नेपाल" = न(1) + े(1) + प(1) + ा(1) + ल(1) => clusters: "ने"(2), "पा"(2), "ल"(1)
        XCTAssertEqual(TextEditingEngine.previousCharacterUTF16Offset(in: "नेपाल"), -1)
        XCTAssertEqual(TextEditingEngine.previousCharacterUTF16Offset(in: "नेपा"), -2)
        XCTAssertEqual(TextEditingEngine.previousCharacterUTF16Offset(in: "ने"), -2)
        XCTAssertEqual(TextEditingEngine.nextCharacterUTF16Offset(in: "नेपाल"), 2)
        XCTAssertEqual(TextEditingEngine.nextCharacterUTF16Offset(in: "पाल"), 2)
        XCTAssertEqual(TextEditingEngine.nextCharacterUTF16Offset(in: "ल"), 1)

        // "नमस्ते" = न(1) + म(1) + स(1) + ्(1) + त(1) + े(1) => final conjunct cluster "स्ते" has UTF-16 length 4
        XCTAssertEqual(TextEditingEngine.previousCharacterUTF16Offset(in: "नमस्ते"), -4)
        XCTAssertEqual(TextEditingEngine.nextCharacterUTF16Offset(in: "स्ते"), 4)

        // "क्ष" = क + ् + ष (3 UTF-16 code units)
        XCTAssertEqual(TextEditingEngine.previousCharacterUTF16Offset(in: "क्ष"), -3)
        XCTAssertEqual(TextEditingEngine.nextCharacterUTF16Offset(in: "क्ष"), 3)

        // Multi-conjunct "स्त्री" = स + ् + त + ् + र + ी (6 UTF-16 code units)
        XCTAssertEqual(TextEditingEngine.previousCharacterUTF16Offset(in: "स्त्री"), -6)
        XCTAssertEqual(TextEditingEngine.nextCharacterUTF16Offset(in: "स्त्री"), 6)

        // Word-final halant followed by space should not merge space into the halant cluster
        XCTAssertEqual(TextEditingEngine.previousCharacterUTF16Offset(in: "कल् "), -1)
        XCTAssertEqual(TextEditingEngine.previousCharacterUTF16Offset(in: "कल्"), -2)
    }

    func testGraphemeSafeOffsetsForEmojiAndNilOrEmptyContext() {
        // Surrogate-pair emoji with skin tone modifier ("👍🏽" = 4 UTF-16 code units)
        XCTAssertEqual(TextEditingEngine.previousCharacterUTF16Offset(in: "Hi 👍🏽"), -4)
        XCTAssertEqual(TextEditingEngine.nextCharacterUTF16Offset(in: "👍🏽 ok"), 4)

        // Empty context returns 0 (at boundary); nil context falls back to +/-1
        XCTAssertEqual(TextEditingEngine.previousCharacterUTF16Offset(in: ""), 0)
        XCTAssertEqual(TextEditingEngine.nextCharacterUTF16Offset(in: ""), 0)
        XCTAssertEqual(TextEditingEngine.previousCharacterUTF16Offset(in: nil), -1)
        XCTAssertEqual(TextEditingEngine.nextCharacterUTF16Offset(in: nil), 1)
    }

    func testCursorSteppingAcrossMixedNepaliAndEnglishTextNeverSplitsClusters() {
        let sink = EditingMockDocumentSink(text: "Hi नमस्ते!")
        let composer = RomanComposer()

        // Step left across "!", "स्ते"(4), "म"(1), "न"(1), " "(1), "i"(1), "H"(1)
        XCTAssertEqual(TextEditingEngine.moveLeft(composer: composer, in: sink), -1)
        XCTAssertEqual(sink.documentContextBeforeInput, "Hi नमस्ते")
        XCTAssertEqual(sink.documentContextAfterInput, "!")

        XCTAssertEqual(TextEditingEngine.moveLeft(composer: composer, in: sink), -4)
        XCTAssertEqual(sink.documentContextBeforeInput, "Hi नम")
        XCTAssertEqual(sink.documentContextAfterInput, "स्ते!")

        XCTAssertEqual(TextEditingEngine.moveRight(composer: composer, in: sink), 4)
        XCTAssertEqual(sink.documentContextBeforeInput, "Hi नमस्ते")
        XCTAssertEqual(sink.documentContextAfterInput, "!")
    }

    // MARK: - Word & Line Boundary Jumps

    func testWordLeftAndWordRightInMixedDevanagariAndEnglish() {
        let sink = EditingMockDocumentSink(text: "Hello नमस्ते नेपाल world")
        let composer = RomanComposer()

        // Jump left across "world"
        XCTAssertEqual(TextEditingEngine.moveWordLeft(composer: composer, in: sink), -5)
        XCTAssertEqual(sink.documentContextBeforeInput, "Hello नमस्ते नेपाल ")
        XCTAssertEqual(sink.documentContextAfterInput, "world")

        // Jump left across " " + "नेपाल" (1 + 5 = 6 UTF-16 code units)
        XCTAssertEqual(TextEditingEngine.moveWordLeft(composer: composer, in: sink), -6)
        XCTAssertEqual(sink.documentContextBeforeInput, "Hello नमस्ते ")
        XCTAssertEqual(sink.documentContextAfterInput, "नेपाल world")

        // Jump left across " " + "नमस्ते" (1 + 6 = 7 UTF-16 code units)
        XCTAssertEqual(TextEditingEngine.moveWordLeft(composer: composer, in: sink), -7)
        XCTAssertEqual(sink.documentContextBeforeInput, "Hello ")
        XCTAssertEqual(sink.documentContextAfterInput, "नमस्ते नेपाल world")

        // Jump right across "नमस्ते" (6 UTF-16 code units)
        XCTAssertEqual(TextEditingEngine.moveWordRight(composer: composer, in: sink), 6)
        XCTAssertEqual(sink.documentContextBeforeInput, "Hello नमस्ते")
        XCTAssertEqual(sink.documentContextAfterInput, " नेपाल world")

        // Jump right across " " + "नेपाल" (6 UTF-16 code units)
        XCTAssertEqual(TextEditingEngine.moveWordRight(composer: composer, in: sink), 6)
        XCTAssertEqual(sink.documentContextBeforeInput, "Hello नमस्ते नेपाल")
        XCTAssertEqual(sink.documentContextAfterInput, " world")
    }

    func testWordNavigationHandlesPunctuationAndNewlines() {
        let sink = EditingMockDocumentSink(text: "घर।\nनेपाल")
        let composer = RomanComposer()

        // From end of line 2 -> start of "नेपाल"
        XCTAssertEqual(TextEditingEngine.moveWordLeft(composer: composer, in: sink), -5)
        XCTAssertEqual(sink.documentContextBeforeInput, "घर।\n")

        // Right after newline -> steps across newline only
        XCTAssertEqual(TextEditingEngine.moveWordLeft(composer: composer, in: sink), -1)
        XCTAssertEqual(sink.documentContextBeforeInput, "घर।")

        // Devanagari danda ("।") is treated as punctuation separate from "घर"
        XCTAssertEqual(TextEditingEngine.moveWordLeft(composer: composer, in: sink), -1)
        XCTAssertEqual(sink.documentContextBeforeInput, "घर")

        // Word right crosses danda first, then newline
        XCTAssertEqual(TextEditingEngine.moveWordRight(composer: composer, in: sink), 1)
        XCTAssertEqual(sink.documentContextBeforeInput, "घर।")
        XCTAssertEqual(TextEditingEngine.moveWordRight(composer: composer, in: sink), 1)
        XCTAssertEqual(sink.documentContextBeforeInput, "घर।\n")
    }

    func testLineStartAndLineEndBoundaries() {
        let text = "पहिलो लाइन\nHello नेपाल\nतेस्रो"
        // Place caret in the middle of line 2 ("Hello " | "नेपाल")
        let line1AndHelloLen = "पहिलो लाइन\nHello ".utf16.count
        let sink = EditingMockDocumentSink(text: text, utf16Cursor: line1AndHelloLen)
        let composer = RomanComposer()

        // Jump to line start (before "Hello ")
        XCTAssertEqual(TextEditingEngine.moveToLineStart(composer: composer, in: sink), -"Hello ".utf16.count)
        XCTAssertEqual(sink.documentContextBeforeInput, "पहिलो लाइन\n")
        XCTAssertEqual(sink.documentContextAfterInput, "Hello नेपाल\nतेस्रो")

        // Already at line start -> no-op
        XCTAssertEqual(TextEditingEngine.moveToLineStart(composer: composer, in: sink), 0)

        // Jump to line end (after "नेपाल", before "\nतेस्रो")
        XCTAssertEqual(TextEditingEngine.moveToLineEnd(composer: composer, in: sink), "Hello नेपाल".utf16.count)
        XCTAssertEqual(sink.documentContextBeforeInput, "पहिलो लाइन\nHello नेपाल")
        XCTAssertEqual(sink.documentContextAfterInput, "\nतेस्रो")

        // Already at line end -> no-op
        XCTAssertEqual(TextEditingEngine.moveToLineEnd(composer: composer, in: sink), 0)
    }

    // MARK: - Forward Delete & Backspace

    func testForwardDeleteMovesRightByClusterAndDeletesBackward() {
        let sink = EditingMockDocumentSink(text: "नमस्ते", utf16Cursor: 0)
        let composer = RomanComposer()

        // Forward-delete "न"
        XCTAssertTrue(TextEditingEngine.deleteForward(composer: composer, in: sink))
        XCTAssertEqual(sink.text, "मस्ते")
        XCTAssertEqual(sink.documentContextBeforeInput, "")
        XCTAssertEqual(sink.documentContextAfterInput, "मस्ते")

        // Forward-delete "म"
        XCTAssertTrue(TextEditingEngine.deleteForward(composer: composer, in: sink))
        XCTAssertEqual(sink.text, "स्ते")

        // Move to end: forward-delete with no trailing text is a no-op
        _ = TextEditingEngine.moveToLineEnd(composer: composer, in: sink)
        let deletesBefore = sink.deleteBackwardCount
        XCTAssertFalse(TextEditingEngine.deleteForward(composer: composer, in: sink))
        XCTAssertEqual(sink.deleteBackwardCount, deletesBefore)
    }

    func testForwardDeleteDeletesActiveSelectionWithoutMovingRight() {
        let sink = EditingMockDocumentSink(text: "Hello world")
        sink.select(utf16Start: 6, utf16Length: 5)
        let composer = RomanComposer()

        XCTAssertTrue(TextEditingEngine.deleteForward(composer: composer, in: sink))
        XCTAssertEqual(sink.text, "Hello ")
        XCTAssertTrue(sink.recordedOffsets.isEmpty)
    }

    // MARK: - Composition Flushing

    func testActiveRomanCompositionIsFlushedBeforeCursorMoveDeleteAndClipboard() {
        let sink = EditingMockDocumentSink(text: "")
        let composer = RomanComposer()
        composer.typeRomanLetter("n", into: sink)
        composer.typeRomanLetter("e", into: sink)
        composer.applySuggestion(
            TlmSuggestion(words: ["ने"], joins: [false]),
            keepsLatin: false,
            forBuffer: "ne",
            in: sink
        )
        XCTAssertTrue(composer.isComposing)
        XCTAssertEqual(sink.text, "ने")

        // Moving cursor left flushes composition first, then steps left by 2 UTF-16 units ("ने")
        let offset = TextEditingEngine.moveLeft(composer: composer, in: sink)
        XCTAssertFalse(composer.isComposing)
        XCTAssertEqual(offset, -2)
        XCTAssertEqual(sink.documentContextBeforeInput, "")
        XCTAssertEqual(sink.documentContextAfterInput, "ने")

        // Typing another composition and pasting flushes composition before inserting pasted text
        _ = TextEditingEngine.moveToLineEnd(composer: composer, in: sink)
        composer.typeRomanLetter("p", into: sink)
        XCTAssertTrue(composer.isComposing)
        let pasted = TextEditingEngine.pasteText(
            "ाल",
            composer: composer,
            in: sink,
            hasFullAccess: true,
            isSecureTextEntry: false
        )
        XCTAssertTrue(pasted)
        XCTAssertFalse(composer.isComposing)
        XCTAssertEqual(sink.text, "नेpाल")
    }

    // MARK: - Clipboard Actions & Permission / Secure-Field Guards

    func testCopyCutPasteRespectFullAccessSecureFieldAndSelection() {
        let sink = EditingMockDocumentSink(text: "Hello नेपाल")
        sink.select(utf16Start: 6, utf16Length: 5) // "नेपाल"
        let composer = RomanComposer()

        // Full Access OFF -> blocked
        XCTAssertEqual(
            TextEditingEngine.clipboardAvailability(hasFullAccess: false, isSecureTextEntry: false),
            .requiresFullAccess
        )
        XCTAssertNil(TextEditingEngine.copySelectedText(composer: composer, in: sink, hasFullAccess: false, isSecureTextEntry: false))
        XCTAssertNil(TextEditingEngine.cutSelectedText(composer: composer, in: sink, hasFullAccess: false, isSecureTextEntry: false))
        XCTAssertFalse(TextEditingEngine.pasteText("x", composer: composer, in: sink, hasFullAccess: false, isSecureTextEntry: false))
        XCTAssertEqual(sink.text, "Hello नेपाल")

        // Secure field (even with Full Access ON) -> disabled
        XCTAssertEqual(
            TextEditingEngine.clipboardAvailability(hasFullAccess: true, isSecureTextEntry: true),
            .disabledInSecureField
        )
        XCTAssertNil(TextEditingEngine.copySelectedText(composer: composer, in: sink, hasFullAccess: true, isSecureTextEntry: true))
        XCTAssertNil(TextEditingEngine.cutSelectedText(composer: composer, in: sink, hasFullAccess: true, isSecureTextEntry: true))
        XCTAssertFalse(TextEditingEngine.pasteText("x", composer: composer, in: sink, hasFullAccess: true, isSecureTextEntry: true))

        // Full Access ON, non-secure, active selection -> Copy succeeds without deleting
        XCTAssertEqual(
            TextEditingEngine.clipboardAvailability(hasFullAccess: true, isSecureTextEntry: false),
            .available
        )
        XCTAssertEqual(
            TextEditingEngine.copySelectedText(composer: composer, in: sink, hasFullAccess: true, isSecureTextEntry: false),
            "नेपाल"
        )
        XCTAssertEqual(sink.text, "Hello नेपाल")

        // Cut returns selected text and deletes selection
        XCTAssertEqual(
            TextEditingEngine.cutSelectedText(composer: composer, in: sink, hasFullAccess: true, isSecureTextEntry: false),
            "नेपाल"
        )
        XCTAssertEqual(sink.text, "Hello ")

        // With no active selection, Copy and Cut return nil
        XCTAssertNil(TextEditingEngine.copySelectedText(composer: composer, in: sink, hasFullAccess: true, isSecureTextEntry: false))
        XCTAssertNil(TextEditingEngine.cutSelectedText(composer: composer, in: sink, hasFullAccess: true, isSecureTextEntry: false))

        // Paste inserts at caret
        XCTAssertTrue(
            TextEditingEngine.pasteText("काठमाडौं", composer: composer, in: sink, hasFullAccess: true, isSecureTextEntry: false)
        )
        XCTAssertEqual(sink.text, "Hello काठमाडौं")
    }

    // MARK: - ClipboardChipGate

    func testClipboardChipGatePermissionsSecureFieldActiveChipsAndChangeCount() {
        var gate = ClipboardChipGate()

        // Full Access OFF -> never shows
        XCTAssertFalse(gate.shouldShowChip(
            hasFullAccess: false,
            isSecureTextEntry: false,
            hasActiveChips: false,
            hasStrings: true,
            changeCount: 1
        ))

        // Secure field -> never shows
        XCTAssertFalse(gate.shouldShowChip(
            hasFullAccess: true,
            isSecureTextEntry: true,
            hasActiveChips: false,
            hasStrings: true,
            changeCount: 1
        ))

        // Active candidate chips -> hidden
        XCTAssertFalse(gate.shouldShowChip(
            hasFullAccess: true,
            isSecureTextEntry: false,
            hasActiveChips: true,
            hasStrings: true,
            changeCount: 1
        ))

        // No strings on pasteboard -> hidden
        XCTAssertFalse(gate.shouldShowChip(
            hasFullAccess: true,
            isSecureTextEntry: false,
            hasActiveChips: false,
            hasStrings: false,
            changeCount: 1
        ))

        // All conditions met for unhandled changeCount 1 -> visible
        XCTAssertTrue(gate.shouldShowChip(
            hasFullAccess: true,
            isSecureTextEntry: false,
            hasActiveChips: false,
            hasStrings: true,
            changeCount: 1
        ))

        // After handling changeCount 1 -> hidden for changeCount 1
        gate.markHandled(changeCount: 1)
        XCTAssertFalse(gate.shouldShowChip(
            hasFullAccess: true,
            isSecureTextEntry: false,
            hasActiveChips: false,
            hasStrings: true,
            changeCount: 1
        ))

        // New copy bumps changeCount to 2 -> visible again
        XCTAssertTrue(gate.shouldShowChip(
            hasFullAccess: true,
            isSecureTextEntry: false,
            hasActiveChips: false,
            hasStrings: true,
            changeCount: 2
        ))

        // Reset clears handled history
        gate.reset()
        XCTAssertTrue(gate.shouldShowChip(
            hasFullAccess: true,
            isSecureTextEntry: false,
            hasActiveChips: false,
            hasStrings: true,
            changeCount: 1
        ))
    }

    func testClipboardChipGateCachedSnapshotRecomputesAcrossChipTransitionsWithoutIPC() {
        var gate = ClipboardChipGate()

        // No cached snapshot yet -> hidden in memory
        XCTAssertFalse(gate.shouldShowChipFromCache(
            hasFullAccess: true,
            isSecureTextEntry: false,
            hasActiveChips: false
        ))

        // Populate cached snapshot once
        var hasStringsQueries = 0
        XCTAssertTrue(gate.evaluate(
            hasFullAccess: true,
            isSecureTextEntry: false,
            hasActiveChips: false,
            changeCount: 10,
            readHasStrings: {
                hasStringsQueries += 1
                return true
            }
        ))
        XCTAssertEqual(hasStringsQueries, 1)
        XCTAssertEqual(gate.cachedChangeCount, 10)
        XCTAssertEqual(gate.cachedHasStrings, true)

        // Transition chips empty -> non-empty -> empty purely in memory
        XCTAssertFalse(gate.shouldShowChipFromCache(
            hasFullAccess: true,
            isSecureTextEntry: false,
            hasActiveChips: true
        ))
        XCTAssertTrue(gate.shouldShowChipFromCache(
            hasFullAccess: true,
            isSecureTextEntry: false,
            hasActiveChips: false
        ))

        // Eligibility flags still gate cached visibility
        XCTAssertFalse(gate.shouldShowChipFromCache(
            hasFullAccess: false,
            isSecureTextEntry: false,
            hasActiveChips: false
        ))
        XCTAssertFalse(gate.shouldShowChipFromCache(
            hasFullAccess: true,
            isSecureTextEntry: true,
            hasActiveChips: false
        ))

        // Reset clears both handled history and cached snapshot
        gate.reset()
        XCTAssertNil(gate.cachedChangeCount)
        XCTAssertNil(gate.cachedHasStrings)
        XCTAssertFalse(gate.shouldShowChipFromCache(
            hasFullAccess: true,
            isSecureTextEntry: false,
            hasActiveChips: false
        ))
    }

    func testClipboardChipGateSkipsHasStringsWhenChangeCountUnchangedOrHandled() {
        var gate = ClipboardChipGate()
        var hasStringsQueries = 0

        // First observation for changeCount 1 queries hasStrings
        XCTAssertTrue(gate.needsHasStringsQuery(for: 1))
        XCTAssertTrue(gate.evaluate(
            hasFullAccess: true,
            isSecureTextEntry: false,
            hasActiveChips: false,
            changeCount: 1,
            readHasStrings: {
                hasStringsQueries += 1
                return true
            }
        ))
        XCTAssertEqual(hasStringsQueries, 1)

        // Unchanged changeCount 1 skips hasStrings and reuses cached result
        XCTAssertFalse(gate.needsHasStringsQuery(for: 1))
        XCTAssertTrue(gate.evaluate(
            hasFullAccess: true,
            isSecureTextEntry: false,
            hasActiveChips: false,
            changeCount: 1,
            readHasStrings: {
                hasStringsQueries += 1
                return true
            }
        ))
        XCTAssertEqual(hasStringsQueries, 1)

        // Handled changeCount 1 skips hasStrings and stays hidden
        gate.markHandled(changeCount: 1)
        XCTAssertFalse(gate.needsHasStringsQuery(for: 1))
        XCTAssertFalse(gate.evaluate(
            hasFullAccess: true,
            isSecureTextEntry: false,
            hasActiveChips: false,
            changeCount: 1,
            readHasStrings: {
                hasStringsQueries += 1
                return true
            }
        ))
        XCTAssertEqual(hasStringsQueries, 1)
        XCTAssertFalse(gate.shouldShowChipFromCache(
            hasFullAccess: true,
            isSecureTextEntry: false,
            hasActiveChips: false
        ))

        // New changeCount 2 with non-string clipboard content queries hasStrings once
        XCTAssertTrue(gate.needsHasStringsQuery(for: 2))
        XCTAssertFalse(gate.evaluate(
            hasFullAccess: true,
            isSecureTextEntry: false,
            hasActiveChips: false,
            changeCount: 2,
            readHasStrings: {
                hasStringsQueries += 1
                return false
            }
        ))
        XCTAssertEqual(hasStringsQueries, 2)

        // Repeated check for changeCount 2 skips hasStrings
        XCTAssertFalse(gate.needsHasStringsQuery(for: 2))
        XCTAssertFalse(gate.evaluate(
            hasFullAccess: true,
            isSecureTextEntry: false,
            hasActiveChips: false,
            changeCount: 2,
            readHasStrings: {
                hasStringsQueries += 1
                return true
            }
        ))
        XCTAssertEqual(hasStringsQueries, 2)

        // New changeCount 3 with string content shows the chip again
        XCTAssertTrue(gate.needsHasStringsQuery(for: 3))
        XCTAssertTrue(gate.evaluate(
            hasFullAccess: true,
            isSecureTextEntry: false,
            hasActiveChips: false,
            changeCount: 3,
            readHasStrings: {
                hasStringsQueries += 1
                return true
            }
        ))
        XCTAssertEqual(hasStringsQueries, 3)
    }

    func testZeroPasteboardQueriesDuringKeystrokeAndRepeatLoops() {
        var gate = ClipboardChipGate()
        let lifecycle = KeyboardLifecycleCoordinator(showGlobeKey: true, hasFullAccess: true)
        let ergonomics = InputErgonomicsController(preferredLanguageMode: .romanizedNepali)
        let composer = RomanComposer()
        let sink = EditingMockDocumentSink(text: "")
        let profile = InputFieldProfile()

        var pasteboardQueryCount = 0
        var showPasteChip = false
        var previousChipsEmpty = true

        func performLifecyclePasteboardRefresh(changeCount: Int, hasStrings: Bool) {
            pasteboardQueryCount += 1
            showPasteChip = gate.evaluate(
                hasFullAccess: true,
                isSecureTextEntry: false,
                hasActiveChips: !composer.chips.isEmpty,
                changeCount: changeCount,
                readHasStrings: { hasStrings }
            )
        }

        func handleChipsChanged(_ newChips: [CandidateChip]) {
            let isNowEmpty = newChips.isEmpty
            guard previousChipsEmpty != isNowEmpty else { return }
            previousChipsEmpty = isNowEmpty
            if !isNowEmpty {
                showPasteChip = false
            } else {
                showPasteChip = gate.shouldShowChipFromCache(
                    hasFullAccess: true,
                    isSecureTextEntry: false,
                    hasActiveChips: false
                )
            }
        }

        // Initial lifecycle refresh observes pasteboard content once
        performLifecyclePasteboardRefresh(changeCount: 42, hasStrings: true)
        XCTAssertEqual(pasteboardQueryCount, 1)
        XCTAssertTrue(showPasteChip)

        // Simulated 50-keystroke typing loop with self-triggered textDidChange and commit cycles
        let letters = ["n", "e", "p", "a", "l"]
        for i in 0..<50 {
            if i % 6 == 5 {
                lifecycle.markSelfTriggeredTextChange()
                composer.commitPrimary(trailing: " ", in: sink)
                handleChipsChanged(composer.chips)
                XCTAssertTrue(showPasteChip)
            } else {
                lifecycle.markSelfTriggeredTextChange()
                composer.typeRomanLetter(letters[i % letters.count], into: sink)
                handleChipsChanged(composer.chips)
                XCTAssertFalse(showPasteChip)
            }

            let action = lifecycle.handleTextDidChange(
                showGlobeKey: true,
                hasFullAccess: true,
                profile: profile,
                ergonomics: ergonomics,
                refreshPreferences: { _ in },
                refreshPendingDictation: {}
            )
            XCTAssertFalse(action.shouldReconcileExternalText)
        }

        // Flush any remaining composition before editing repeat loop
        if composer.isComposing {
            lifecycle.markSelfTriggeredTextChange()
            composer.commitPrimary(trailing: "", in: sink)
            handleChipsChanged(composer.chips)
        }
        XCTAssertTrue(showPasteChip)

        // Simulated 20-tick backspace & cursor-move repeat loop with chips staying empty
        for tick in 0..<20 {
            lifecycle.markSelfTriggeredTextChange()
            if tick % 2 == 0 {
                _ = TextEditingEngine.moveLeft(composer: composer, in: sink)
            } else {
                _ = TextEditingEngine.deleteBackward(composer: composer, in: sink)
            }
            handleChipsChanged(composer.chips)
            let action = lifecycle.handleTextDidChange(
                showGlobeKey: true,
                hasFullAccess: true,
                profile: profile,
                ergonomics: ergonomics,
                refreshPreferences: { _ in },
                refreshPendingDictation: {}
            )
            XCTAssertFalse(action.shouldReconcileExternalText)
        }

        // Zero pasteboard queries during the entire 50-keystroke + 20-tick repeat workload
        XCTAssertEqual(pasteboardQueryCount, 1)
        XCTAssertTrue(showPasteChip)
    }
}
