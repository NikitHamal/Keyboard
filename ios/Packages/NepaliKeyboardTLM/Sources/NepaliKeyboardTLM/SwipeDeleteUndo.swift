import Foundation

/// What kind of destructive edit can be reverted by the one-tap Undo chip.
public enum UndoKind: Equatable, Sendable {
    /// Whole words removed by swiping left on Backspace.
    case swipeDelete
    /// Immediately preceding Romanized Nepali commit.
    case commitRevert
}

/// Strictly in-memory snapshot for one-tap Undo in the candidate strip.
///
/// Never persisted to disk, App Group defaults, or logs, and never captured in secure fields.
public struct UndoSnapshot: Equatable, Sendable {
    public let kind: UndoKind
    /// Text to reinsert for `.swipeDelete`, or committed text context for `.commitRevert`.
    public let originalText: String

    public init(kind: UndoKind, originalText: String) {
        self.kind = kind
        self.originalText = originalText
    }
}

/// Pure-Swift horizontal drag quantizer for Backspace swipe-left whole-word deletion.
/// Accumulates fractional leftward drag points into discrete word deletion steps.
public struct SwipeDeleteStepper: Equatable, Sendable {
    public let pointsPerWord: Double
    private var residualLeftPoints: Double = 0

    public init(pointsPerWord: Double = 28.0) {
        self.pointsPerWord = max(1.0, pointsPerWord)
    }

    /// Consumes a horizontal drag delta in points (negative values move left) and returns
    /// the number of discrete whole-word deletions (`>= 0`) to perform.
    public mutating func consume(deltaX: Double) -> Int {
        guard deltaX < 0 else {
            if deltaX > 0 {
                residualLeftPoints = max(0, residualLeftPoints - deltaX)
            }
            return 0
        }
        residualLeftPoints += -deltaX
        let steps = Int((residualLeftPoints / pointsPerWord).rounded(.towardZero))
        if steps > 0 {
            residualLeftPoints -= Double(steps) * pointsPerWord
        }
        return steps
    }

    /// Clears any accumulated sub-word remainder when a swipe-delete gesture starts, ends, or cancels.
    public mutating func reset() {
        residualLeftPoints = 0
    }
}

/// Pure-Swift in-memory state machine for accumulating swipe-deleted words across a single
/// continuous Backspace swipe gesture and exposing a one-tap Undo snapshot.
public struct SwipeDeleteUndoSession: Equatable, Sendable {
    public private(set) var snapshot: UndoSnapshot? = nil
    public private(set) var isGestureActive: Bool = false

    public init() {}

    /// Prepends `deletedText` into the active gesture's `UndoSnapshot`, or starts a fresh snapshot
    /// for a new gesture. Never captures or retains text when `isSecureTextEntry` is `true`.
    public mutating func recordSwipeDeleted(_ deletedText: String, isSecureTextEntry: Bool) {
        guard !isSecureTextEntry else {
            clear()
            return
        }
        guard !deletedText.isEmpty else { return }
        if isGestureActive, let existing = snapshot, existing.kind == .swipeDelete {
            snapshot = UndoSnapshot(
                kind: .swipeDelete,
                originalText: deletedText + existing.originalText
            )
        } else {
            snapshot = UndoSnapshot(
                kind: .swipeDelete,
                originalText: deletedText
            )
        }
        isGestureActive = true
    }

    /// Ends the active swipe-delete gesture while keeping `snapshot` available for one-tap Undo.
    public mutating func finishGesture() {
        isGestureActive = false
    }

    /// Consumes and clears the active `UndoSnapshot`, returning `nil` in secure fields.
    @discardableResult
    public mutating func consumeSnapshot(isSecureTextEntry: Bool) -> UndoSnapshot? {
        let active = snapshot
        clear()
        guard !isSecureTextEntry else { return nil }
        return active
    }

    /// Clears any retained Undo snapshot and ends any active gesture.
    public mutating func clear() {
        snapshot = nil
        isGestureActive = false
    }
}
