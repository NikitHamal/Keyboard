import Foundation

/// Pure-Swift gate controlling when the permission-safe Paste chip should appear in the candidate strip.
///
/// Tracks the last handled `UIPasteboard.general.changeCount` so the chip appears once per new
/// clipboard entry (when Full Access is enabled, the field is not secure, the candidate strip is empty,
/// and the pasteboard contains strings) and stays hidden after insertion until `changeCount` changes.
public struct ClipboardChipGate: Equatable, Sendable {
    public private(set) var lastHandledChangeCount: Int?

    public init(lastHandledChangeCount: Int? = nil) {
        self.lastHandledChangeCount = lastHandledChangeCount
    }

    /// Returns `true` when the Paste chip should be surfaced in `candidateStrip`.
    public func shouldShowChip(
        hasFullAccess: Bool,
        isSecureTextEntry: Bool,
        hasActiveChips: Bool,
        hasStrings: Bool,
        changeCount: Int
    ) -> Bool {
        guard hasFullAccess, !isSecureTextEntry, !hasActiveChips, hasStrings else {
            return false
        }
        if let handled = lastHandledChangeCount, handled == changeCount {
            return false
        }
        return true
    }

    /// Marks the given pasteboard `changeCount` as handled so the Paste chip hides until new content is copied.
    public mutating func markHandled(changeCount: Int) {
        lastHandledChangeCount = changeCount
    }

    /// Clears the handled `changeCount` history.
    public mutating func reset() {
        lastHandledChangeCount = nil
    }
}
