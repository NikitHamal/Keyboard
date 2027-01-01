import Foundation

/// Pure-Swift gate controlling when the permission-safe Paste chip should appear in the candidate strip.
///
/// Tracks the last handled `UIPasteboard.general.changeCount` so the chip appears once per new
/// clipboard entry (when Full Access is enabled, the field is not secure, the candidate strip is empty,
/// and the pasteboard contains strings) and stays hidden after insertion until `changeCount` changes.
public struct ClipboardChipGate: Equatable, Sendable {
    public private(set) var lastHandledChangeCount: Int?
    public private(set) var cachedChangeCount: Int?
    public private(set) var cachedHasStrings: Bool?

    public init(
        lastHandledChangeCount: Int? = nil,
        cachedChangeCount: Int? = nil,
        cachedHasStrings: Bool? = nil
    ) {
        self.lastHandledChangeCount = lastHandledChangeCount
        self.cachedChangeCount = cachedChangeCount
        self.cachedHasStrings = cachedHasStrings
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

    /// Records the latest observed pasteboard snapshot in memory so subsequent
    /// candidate-strip transitions can recompute visibility without IPC.
    public mutating func recordSnapshot(changeCount: Int, hasStrings: Bool) {
        cachedChangeCount = changeCount
        cachedHasStrings = hasStrings
    }

    /// Recomputes Paste chip visibility purely in memory using the last cached pasteboard snapshot.
    /// Returns `false` if no pasteboard snapshot has been recorded yet.
    public func shouldShowChipFromCache(
        hasFullAccess: Bool,
        isSecureTextEntry: Bool,
        hasActiveChips: Bool
    ) -> Bool {
        guard let changeCount = cachedChangeCount, let hasStrings = cachedHasStrings else {
            return false
        }
        return shouldShowChip(
            hasFullAccess: hasFullAccess,
            isSecureTextEntry: isSecureTextEntry,
            hasActiveChips: hasActiveChips,
            hasStrings: hasStrings,
            changeCount: changeCount
        )
    }

    /// Returns `true` when `hasStrings` must be queried for the given `changeCount`.
    /// Skips the `hasStrings` query when `changeCount` matches `lastHandledChangeCount`
    /// or the cached `changeCount`.
    public func needsHasStringsQuery(for changeCount: Int) -> Bool {
        if let handled = lastHandledChangeCount, handled == changeCount {
            return false
        }
        if let cached = cachedChangeCount, cached == changeCount, cachedHasStrings != nil {
            return false
        }
        return true
    }

    /// Evaluates Paste chip visibility for an observed `changeCount`, invoking `readHasStrings`
    /// only when `changeCount` is neither handled nor already cached, and updating the cached snapshot.
    public mutating func evaluate(
        hasFullAccess: Bool,
        isSecureTextEntry: Bool,
        hasActiveChips: Bool,
        changeCount: Int,
        readHasStrings: () -> Bool
    ) -> Bool {
        guard hasFullAccess, !isSecureTextEntry, !hasActiveChips else {
            return false
        }
        if let handled = lastHandledChangeCount, handled == changeCount {
            return false
        }
        let hasStrings: Bool
        if let cached = cachedChangeCount, cached == changeCount, let cachedStrings = cachedHasStrings {
            hasStrings = cachedStrings
        } else {
            hasStrings = readHasStrings()
            recordSnapshot(changeCount: changeCount, hasStrings: hasStrings)
        }
        return shouldShowChip(
            hasFullAccess: hasFullAccess,
            isSecureTextEntry: isSecureTextEntry,
            hasActiveChips: hasActiveChips,
            hasStrings: hasStrings,
            changeCount: changeCount
        )
    }

    /// Marks the given pasteboard `changeCount` as handled so the Paste chip hides until new content is copied.
    public mutating func markHandled(changeCount: Int) {
        lastHandledChangeCount = changeCount
    }

    /// Clears the handled `changeCount` history and cached pasteboard snapshot.
    public mutating func reset() {
        lastHandledChangeCount = nil
        cachedChangeCount = nil
        cachedHasStrings = nil
    }
}
