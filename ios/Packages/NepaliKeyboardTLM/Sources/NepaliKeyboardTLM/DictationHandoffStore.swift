import Foundation

/// Lifecycle state shared between `NepaliKeyboardExtension` and `NepaliKeyboardApp`
/// through the App Group container (`group.np.com.nepalikeyboard.ios`).
public enum DictationSessionState: String, Codable, Equatable, Sendable {
    case idle
    case requested
    case recording
    case ready
    case cancelled
    case error
}

/// Finalized dictation transcript queued in the shared App Group container for insertion
/// into the active text field by `NepaliKeyboardExtension`.
public struct DictationPendingTranscript: Codable, Equatable, Sendable {
    public let id: String
    public let text: String
    public let originalDevanagariText: String
    public let englishKeepCount: Int
    public let createdAt: Date
    public let expiresAt: Date

    public init(
        id: String = UUID().uuidString,
        text: String,
        originalDevanagariText: String,
        englishKeepCount: Int = 0,
        createdAt: Date = Date(),
        expiresAt: Date
    ) {
        self.id = id
        self.text = text
        self.originalDevanagariText = originalDevanagariText
        self.englishKeepCount = englishKeepCount
        self.createdAt = createdAt
        self.expiresAt = expiresAt
    }

    public func isExpired(at date: Date) -> Bool {
        date >= expiresAt
    }
}

/// Coordinates dictation handoff state and ephemeral pending transcripts between
/// `NepaliKeyboardApp` and `NepaliKeyboardExtension` via `group.np.com.nepalikeyboard.ios`.
///
/// Privacy guardrail: pending transcripts are wiped immediately on insertion/dismissal
/// or automatically purged once their short TTL expires so private speech never lingers on disk.
public final class DictationHandoffStore {
    public static let appGroupIdentifier = "group.np.com.nepalikeyboard.ios"
    public static let urlScheme = "nepalikeyboard"
    public static let dictateHost = "dictate"
    public static let dictateURL = URL(string: "\(urlScheme)://\(dictateHost)")!
    public static let defaultTranscriptTTL: TimeInterval = 120

    private static let stateKey = "nepali_keyboard_dictation_state"
    private static let sessionIDKey = "nepali_keyboard_dictation_session_id"
    private static let transcriptKey = "nepali_keyboard_dictation_pending_transcript"
    private static let fullAccessVerifiedKey = "nepali_keyboard_full_access_verified"

    private let defaults: UserDefaults
    private let now: () -> Date

    public init(
        defaults: UserDefaults? = nil,
        now: @escaping () -> Date = Date.init
    ) {
        self.defaults = defaults ?? UserDefaults(suiteName: Self.appGroupIdentifier) ?? .standard
        self.now = now
    }

    public static func isDictationURL(_ url: URL) -> Bool {
        guard let scheme = url.scheme?.lowercased(), scheme == urlScheme else { return false }
        let host = url.host?.lowercased() ?? ""
        return host == dictateHost || url.path.lowercased().contains(dictateHost)
    }

    /// Indicates whether the keyboard extension has verified Full Access by writing a marker
    /// into the shared App Group container.
    public var isFullAccessVerified: Bool {
        defaults.bool(forKey: Self.fullAccessVerifiedKey)
    }

    /// Records that the keyboard extension has observed `hasFullAccess == true` and can read
    /// pending dictation transcripts from the shared App Group container.
    public func recordFullAccessVerified() {
        if !defaults.bool(forKey: Self.fullAccessVerifiedKey) {
            defaults.set(true, forKey: Self.fullAccessVerifiedKey)
        }
    }

    /// Clears the verified Full Access marker from the shared App Group container.
    public func clearFullAccessVerified() {
        defaults.removeObject(forKey: Self.fullAccessVerifiedKey)
    }

    public var sessionState: DictationSessionState {
        guard let raw = defaults.string(forKey: Self.stateKey),
              let state = DictationSessionState(rawValue: raw) else {
            return .idle
        }
        return state
    }

    public var activeSessionID: String? {
        defaults.string(forKey: Self.sessionIDKey)
    }

    @discardableResult
    public func markDictationRequested(sessionID: String = UUID().uuidString) -> String {
        defaults.set(sessionID, forKey: Self.sessionIDKey)
        defaults.set(DictationSessionState.requested.rawValue, forKey: Self.stateKey)
        return sessionID
    }

    public func updateSessionState(_ state: DictationSessionState) {
        defaults.set(state.rawValue, forKey: Self.stateKey)
    }

    @discardableResult
    public func saveFinalTranscript(
        text: String,
        originalDevanagariText: String? = nil,
        englishKeepCount: Int = 0,
        ttl: TimeInterval = DictationHandoffStore.defaultTranscriptTTL
    ) -> DictationPendingTranscript? {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            clearPendingTranscript()
            return nil
        }
        let created = now()
        let payload = DictationPendingTranscript(
            id: activeSessionID ?? UUID().uuidString,
            text: trimmed,
            originalDevanagariText: (originalDevanagariText ?? trimmed).trimmingCharacters(in: .whitespacesAndNewlines),
            englishKeepCount: englishKeepCount,
            createdAt: created,
            expiresAt: created.addingTimeInterval(max(1, ttl))
        )
        if let encoded = try? JSONEncoder().encode(payload) {
            defaults.set(encoded, forKey: Self.transcriptKey)
            defaults.set(DictationSessionState.ready.rawValue, forKey: Self.stateKey)
            return payload
        }
        return nil
    }

    /// Returns the pending transcript if present and unexpired; automatically wipes expired payloads.
    public func pendingTranscript() -> DictationPendingTranscript? {
        guard let data = defaults.data(forKey: Self.transcriptKey) else {
            return nil
        }
        guard let payload = try? JSONDecoder().decode(DictationPendingTranscript.self, from: data) else {
            clearPendingTranscript()
            return nil
        }
        if payload.isExpired(at: now()) {
            clearPendingTranscript()
            return nil
        }
        return payload
    }

    /// Returns and immediately wipes the pending transcript from shared App Group storage.
    public func consumePendingTranscript() -> DictationPendingTranscript? {
        let payload = pendingTranscript()
        clearPendingTranscript()
        return payload
    }

    /// Immediately removes any pending transcript and resets dictation state to `.idle`.
    public func clearPendingTranscript() {
        defaults.removeObject(forKey: Self.transcriptKey)
        defaults.removeObject(forKey: Self.sessionIDKey)
        defaults.set(DictationSessionState.idle.rawValue, forKey: Self.stateKey)
    }

    /// Purges expired transcript payloads without consuming valid ones.
    public func purgeExpiredIfNeeded() {
        _ = pendingTranscript()
    }
}
