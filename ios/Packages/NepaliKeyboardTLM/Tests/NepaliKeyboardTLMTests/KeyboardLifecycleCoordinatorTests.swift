import Combine
import Foundation
import XCTest
@testable import NepaliKeyboardTLM

final class KeyboardLifecycleCoordinatorTests: XCTestCase {
    private var suiteName: String!
    private var defaults: UserDefaults!
    private var cancellables: Set<AnyCancellable> = []

    override func setUp() {
        super.setUp()
        suiteName = "np.com.nepalikeyboard.lifecycle.tests.\(UUID().uuidString)"
        defaults = UserDefaults(suiteName: suiteName)!
        defaults.removePersistentDomain(forName: suiteName)
        cancellables = []
    }

    override func tearDown() {
        cancellables.removeAll()
        if let suiteName {
            defaults?.removePersistentDomain(forName: suiteName)
        }
        defaults = nil
        suiteName = nil
        super.tearDown()
    }

    func testTypingConsecutiveCharactersTriggersZeroStorageReadsAndZeroRedundantStateEmissions() {
        let coordinator = KeyboardLifecycleCoordinator(showGlobeKey: true, hasFullAccess: false)
        let ergonomics = InputErgonomicsController()
        let prefs = KeyboardPreferences(defaults: defaults)
        let dictationStore = DictationHandoffStore(defaults: defaults)
        _ = dictationStore.saveFinalTranscript(text: "नमस्ते", ttl: 120)

        var objectWillChangeCount = 0
        coordinator.objectWillChange
            .sink { objectWillChangeCount += 1 }
            .store(in: &cancellables)

        var preferencesReloadCount = 0
        var dictationReadCount = 0
        var displayedTranscript: DictationPendingTranscript?

        // Lifecycle appearance performs O(1) storage reads.
        coordinator.handleViewWillAppear(
            showGlobeKey: true,
            hasFullAccess: false,
            profile: .default,
            ergonomics: ergonomics,
            refreshPreferences: { fullAccess in
                preferencesReloadCount += 1
                prefs.reload(hasFullAccess: fullAccess)
            },
            refreshPendingDictation: {
                dictationReadCount += 1
                displayedTranscript = dictationStore.pendingTranscript()
            }
        )

        XCTAssertEqual(preferencesReloadCount, 1)
        XCTAssertEqual(dictationReadCount, 1)
        XCTAssertEqual(displayedTranscript?.text, "नमस्ते")
        XCTAssertEqual(objectWillChangeCount, 0)

        // Simulate typing N consecutive characters: each keystroke sets ignoreNextTextChange
        // and triggers textDidChange with unchanged showGlobeKey, hasFullAccess, and profile.
        let keystrokeCount = 50
        for _ in 0..<keystrokeCount {
            coordinator.markSelfTriggeredTextChange()
            let action = coordinator.handleTextDidChange(
                showGlobeKey: true,
                hasFullAccess: false,
                profile: .default,
                ergonomics: ergonomics,
                refreshPreferences: { fullAccess in
                    preferencesReloadCount += 1
                    prefs.reload(hasFullAccess: fullAccess)
                },
                refreshPendingDictation: {
                    dictationReadCount += 1
                    displayedTranscript = dictationStore.pendingTranscript()
                }
            )
            XCTAssertFalse(action.showGlobeKeyChanged)
            XCTAssertFalse(action.hasFullAccessChanged)
            XCTAssertFalse(action.profileChanged)
            XCTAssertFalse(action.shouldRefreshStorage)
            XCTAssertFalse(action.shouldReconcileExternalText)
        }

        // O(1) lifecycle reads total, 0 per-keystroke reads, 0 redundant objectWillChange emissions.
        XCTAssertEqual(preferencesReloadCount, 1)
        XCTAssertEqual(dictationReadCount, 1)
        XCTAssertEqual(objectWillChangeCount, 0)
        XCTAssertFalse(coordinator.ignoreNextTextChange)
    }

    func testViewWillAppearDisplaysPendingDictationAndPurgesExpiredTranscripts() {
        var clock = Date(timeIntervalSince1970: 1_700_000_000)
        let dictationStore = DictationHandoffStore(defaults: defaults, now: { clock })
        let coordinator = KeyboardLifecycleCoordinator(showGlobeKey: true, hasFullAccess: true)
        let ergonomics = InputErgonomicsController()

        // Simulate NepaliKeyboardApp saving a finalized dictation transcript.
        _ = dictationStore.saveFinalTranscript(text: "मेरो WiFi चलिरहेको छ", ttl: 60)

        var displayedTranscript: DictationPendingTranscript?
        coordinator.handleViewWillAppear(
            showGlobeKey: true,
            hasFullAccess: true,
            profile: .default,
            ergonomics: ergonomics,
            refreshPreferences: { _ in },
            refreshPendingDictation: {
                displayedTranscript = dictationStore.pendingTranscript()
            }
        )
        XCTAssertEqual(displayedTranscript?.text, "मेरो WiFi चलिरहेको छ")

        // Advance past TTL: privacy guardrail purges expired transcript on next lifecycle refresh.
        clock = clock.addingTimeInterval(61)
        coordinator.handleViewWillAppear(
            showGlobeKey: true,
            hasFullAccess: true,
            profile: .default,
            ergonomics: ergonomics,
            refreshPreferences: { _ in },
            refreshPendingDictation: {
                displayedTranscript = dictationStore.pendingTranscript()
            }
        )
        XCTAssertNil(displayedTranscript)
        XCTAssertEqual(dictationStore.sessionState, .idle)
    }

    func testTextDidChangeRefreshesStorageOnlyWhenHasFullAccessChanges() {
        let coordinator = KeyboardLifecycleCoordinator(showGlobeKey: true, hasFullAccess: false)
        let ergonomics = InputErgonomicsController()

        var objectWillChangeCount = 0
        coordinator.objectWillChange
            .sink { objectWillChangeCount += 1 }
            .store(in: &cancellables)

        var preferencesReloadCount = 0
        var dictationReadCount = 0

        // Flip hasFullAccess from false -> true.
        let changeAction = coordinator.handleTextDidChange(
            showGlobeKey: true,
            hasFullAccess: true,
            profile: .default,
            ergonomics: ergonomics,
            refreshPreferences: { _ in preferencesReloadCount += 1 },
            refreshPendingDictation: { dictationReadCount += 1 }
        )

        XCTAssertFalse(changeAction.showGlobeKeyChanged)
        XCTAssertTrue(changeAction.hasFullAccessChanged)
        XCTAssertFalse(changeAction.profileChanged)
        XCTAssertTrue(changeAction.shouldRefreshStorage)
        XCTAssertEqual(objectWillChangeCount, 1)
        XCTAssertEqual(preferencesReloadCount, 1)
        XCTAssertEqual(dictationReadCount, 1)
        XCTAssertTrue(coordinator.hasFullAccess)

        // Repeat with unchanged hasFullAccess == true: no objectWillChange, no storage refresh.
        coordinator.markSelfTriggeredTextChange()
        let steadyAction = coordinator.handleTextDidChange(
            showGlobeKey: true,
            hasFullAccess: true,
            profile: .default,
            ergonomics: ergonomics,
            refreshPreferences: { _ in preferencesReloadCount += 1 },
            refreshPendingDictation: { dictationReadCount += 1 }
        )

        XCTAssertFalse(steadyAction.hasFullAccessChanged)
        XCTAssertFalse(steadyAction.shouldRefreshStorage)
        XCTAssertEqual(objectWillChangeCount, 1)
        XCTAssertEqual(preferencesReloadCount, 1)
        XCTAssertEqual(dictationReadCount, 1)
    }

    func testTextDidChangeRefreshesStorageOnProfileChangeEvenWhenIgnoreNextTextChangeIsSet() {
        let coordinator = KeyboardLifecycleCoordinator(showGlobeKey: true, hasFullAccess: false)
        let ergonomics = InputErgonomicsController()

        var preferencesReloadCount = 0
        var dictationReadCount = 0

        coordinator.handleViewWillAppear(
            showGlobeKey: true,
            hasFullAccess: false,
            profile: .default,
            ergonomics: ergonomics,
            refreshPreferences: { _ in preferencesReloadCount += 1 },
            refreshPendingDictation: { dictationReadCount += 1 }
        )
        XCTAssertEqual(preferencesReloadCount, 1)
        XCTAssertEqual(dictationReadCount, 1)

        // Focus transitions from default chat field to a password field while ignoreNextTextChange is armed.
        coordinator.markSelfTriggeredTextChange()
        let passwordProfile = InputFieldProfile(isSecureTextEntry: true)
        let action = coordinator.handleTextDidChange(
            showGlobeKey: true,
            hasFullAccess: false,
            profile: passwordProfile,
            ergonomics: ergonomics,
            refreshPreferences: { _ in preferencesReloadCount += 1 },
            refreshPendingDictation: { dictationReadCount += 1 }
        )

        XCTAssertTrue(action.profileChanged)
        XCTAssertTrue(action.shouldRefreshStorage)
        XCTAssertFalse(action.shouldReconcileExternalText)
        XCTAssertFalse(coordinator.ignoreNextTextChange)
        XCTAssertEqual(ergonomics.fieldProfile, passwordProfile)
        XCTAssertEqual(preferencesReloadCount, 2)
        XCTAssertEqual(dictationReadCount, 2)
    }

    func testShowGlobeKeyChangeEmitsObjectWillChangeWithoutStorageRefresh() {
        let coordinator = KeyboardLifecycleCoordinator(showGlobeKey: true, hasFullAccess: false)
        let ergonomics = InputErgonomicsController()

        var objectWillChangeCount = 0
        coordinator.objectWillChange
            .sink { objectWillChangeCount += 1 }
            .store(in: &cancellables)

        var preferencesReloadCount = 0
        var dictationReadCount = 0

        let action = coordinator.handleTextDidChange(
            showGlobeKey: false,
            hasFullAccess: false,
            profile: .default,
            ergonomics: ergonomics,
            refreshPreferences: { _ in preferencesReloadCount += 1 },
            refreshPendingDictation: { dictationReadCount += 1 }
        )

        XCTAssertTrue(action.showGlobeKeyChanged)
        XCTAssertFalse(action.hasFullAccessChanged)
        XCTAssertFalse(action.shouldRefreshStorage)
        XCTAssertFalse(coordinator.showGlobeKey)
        XCTAssertEqual(objectWillChangeCount, 1)
        XCTAssertEqual(preferencesReloadCount, 0)
        XCTAssertEqual(dictationReadCount, 0)
    }

    func testExternalTextChangeReconcilesWithoutStorageRefresh() {
        let coordinator = KeyboardLifecycleCoordinator(showGlobeKey: true, hasFullAccess: false)
        let ergonomics = InputErgonomicsController()

        var preferencesReloadCount = 0
        var dictationReadCount = 0

        // No markSelfTriggeredTextChange() call -> genuine external text/cursor change in same field.
        let action = coordinator.handleTextDidChange(
            showGlobeKey: true,
            hasFullAccess: false,
            profile: .default,
            ergonomics: ergonomics,
            refreshPreferences: { _ in preferencesReloadCount += 1 },
            refreshPendingDictation: { dictationReadCount += 1 }
        )

        XCTAssertFalse(action.profileChanged)
        XCTAssertFalse(action.shouldRefreshStorage)
        XCTAssertTrue(action.shouldReconcileExternalText)
        XCTAssertEqual(preferencesReloadCount, 0)
        XCTAssertEqual(dictationReadCount, 0)
    }
}
