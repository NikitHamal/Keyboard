import Combine
import Foundation

/// Outcome of a `textDidChange` evaluation in `KeyboardLifecycleCoordinator`.
public struct KeyboardTextDidChangeAction: Equatable, Sendable {
    public let showGlobeKeyChanged: Bool
    public let hasFullAccessChanged: Bool
    public let profileChanged: Bool
    public let shouldRefreshStorage: Bool
    public let shouldReconcileExternalText: Bool

    public init(
        showGlobeKeyChanged: Bool,
        hasFullAccessChanged: Bool,
        profileChanged: Bool,
        shouldRefreshStorage: Bool,
        shouldReconcileExternalText: Bool
    ) {
        self.showGlobeKeyChanged = showGlobeKeyChanged
        self.hasFullAccessChanged = hasFullAccessChanged
        self.profileChanged = profileChanged
        self.shouldRefreshStorage = shouldRefreshStorage
        self.shouldReconcileExternalText = shouldReconcileExternalText
    }
}

/// Pure-Swift lifecycle and storage-refresh coordinator for the iOS keyboard extension.
///
/// Centralizes guarded `@Published` state writes for `showGlobeKey` and `hasFullAccess`,
/// self-triggered edit suppression (`ignoreNextTextChange`), and lifecycle-bounded storage
/// refreshes so keystroke callbacks avoid synchronous `UserDefaults` reads, dictation JSON
/// decoding, and redundant SwiftUI `objectWillChange` invalidations.
public final class KeyboardLifecycleCoordinator: ObservableObject {
    @Published public private(set) var showGlobeKey: Bool
    @Published public private(set) var hasFullAccess: Bool
    public private(set) var ignoreNextTextChange: Bool = false

    public init(showGlobeKey: Bool = true, hasFullAccess: Bool = false) {
        self.showGlobeKey = showGlobeKey
        self.hasFullAccess = hasFullAccess
    }

    /// Marks the next `textDidChange` callback as originating from a self-triggered keyboard edit.
    public func markSelfTriggeredTextChange() {
        ignoreNextTextChange = true
    }

    /// Clears any pending self-triggered text-change suppression flag.
    public func clearSelfTriggeredTextChange() {
        ignoreNextTextChange = false
    }

    /// Updates `showGlobeKey` only when the value changes, avoiding redundant `objectWillChange` emissions.
    @discardableResult
    public func updateShowGlobeKey(_ newValue: Bool) -> Bool {
        guard showGlobeKey != newValue else { return false }
        showGlobeKey = newValue
        return true
    }

    /// Updates `hasFullAccess` only when the value changes, avoiding redundant `objectWillChange` emissions.
    @discardableResult
    public func updateHasFullAccess(_ newValue: Bool) -> Bool {
        guard hasFullAccess != newValue else { return false }
        hasFullAccess = newValue
        return true
    }

    /// Handles `viewWillAppear`: guards state writes, resets self-edit suppression, applies the
    /// active field profile, and runs full preferences and pending dictation refreshes.
    public func handleViewWillAppear(
        showGlobeKey newShowGlobeKey: Bool,
        hasFullAccess newHasFullAccess: Bool,
        profile: InputFieldProfile,
        ergonomics: InputErgonomicsController,
        refreshPreferences: (Bool) -> Void,
        refreshPendingDictation: () -> Void
    ) {
        updateShowGlobeKey(newShowGlobeKey)
        updateHasFullAccess(newHasFullAccess)
        ignoreNextTextChange = false
        ergonomics.applyProfile(profile, isFocusTransition: true)
        refreshPreferences(newHasFullAccess)
        refreshPendingDictation()
    }

    /// Handles `textDidChange`: guards state writes, checks `profileChanged` and `ignoreNextTextChange`,
    /// and triggers preferences and pending dictation refreshes only when `hasFullAccess` or the input
    /// field profile changed.
    @discardableResult
    public func handleTextDidChange(
        showGlobeKey newShowGlobeKey: Bool,
        hasFullAccess newHasFullAccess: Bool,
        profile: InputFieldProfile,
        ergonomics: InputErgonomicsController,
        refreshPreferences: (Bool) -> Void,
        refreshPendingDictation: () -> Void
    ) -> KeyboardTextDidChangeAction {
        let showGlobeKeyChanged = updateShowGlobeKey(newShowGlobeKey)
        let hasFullAccessChanged = updateHasFullAccess(newHasFullAccess)
        let profileChanged = ergonomics.applyProfile(profile, isFocusTransition: false)

        let shouldReconcileExternalText: Bool
        if profileChanged {
            ignoreNextTextChange = false
            shouldReconcileExternalText = false
        } else if ignoreNextTextChange {
            ignoreNextTextChange = false
            shouldReconcileExternalText = false
        } else {
            shouldReconcileExternalText = true
        }

        let shouldRefreshStorage = hasFullAccessChanged || profileChanged
        if shouldRefreshStorage {
            refreshPreferences(newHasFullAccess)
            refreshPendingDictation()
        }

        return KeyboardTextDidChangeAction(
            showGlobeKeyChanged: showGlobeKeyChanged,
            hasFullAccessChanged: hasFullAccessChanged,
            profileChanged: profileChanged,
            shouldRefreshStorage: shouldRefreshStorage,
            shouldReconcileExternalText: shouldReconcileExternalText
        )
    }
}
