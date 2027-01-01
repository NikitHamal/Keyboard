import Foundation

/// Lock-protected latest-generation counter so newer keystrokes can cancel in-flight neural scoring immediately.
public final class TlmGenerationCounter: @unchecked Sendable {
    private let lock = NSLock()
    private var current: UInt64 = 0

    public init() {}

    /// Advances and returns a new monotonically increasing generation token.
    public func next() -> UInt64 {
        lock.lock()
        current &+= 1
        let value = current
        lock.unlock()
        return value
    }

    /// Returns `true` when `generation` has been superseded by a newer keystroke.
    public func isStale(_ generation: UInt64) -> Bool {
        lock.lock()
        let stale = generation != current
        lock.unlock()
        return stale
    }
}

/// Explicit lifecycle state for background model asset loading in the iOS keyboard extension.
public enum EngineLoadState: Equatable, Sendable {
    case loading
    case ready
    case failed(String)
}

/// Dedicated Swift concurrency `actor` owning `HybridEngine` off the main thread.
/// Supports immediate cooperative cancellation when newer keystrokes arrive.
public actor TlmInferenceActor {
    private var engine: HybridEngine?
    private var loadError: Error?
    private var chatKeepEnabled: Bool
    private let generationCounter = TlmGenerationCounter()

    public init(chatKeepEnabled: Bool = true) {
        self.chatKeepEnabled = chatKeepEnabled
    }

    public init(engine: HybridEngine) {
        self.engine = engine
        self.chatKeepEnabled = engine.chatKeepEnabled
    }

    /// Loads model assets from `directoryURL` concurrently off the main thread.
    @discardableResult
    public func load(
        from directoryURL: URL,
        usePrefixes: Bool = true,
        chatKeepEnabled: Bool? = nil,
        lexiconCacheURL: URL? = nil,
        bundleStamp: String? = nil
    ) async throws -> [String] {
        if let chatKeepEnabled {
            self.chatKeepEnabled = chatKeepEnabled
        }
        let effectiveChatKeep = self.chatKeepEnabled
        do {
            let result = try await TlmLoader.load(
                from: directoryURL,
                usePrefixes: usePrefixes,
                chatKeepEnabled: effectiveChatKeep,
                lexiconCacheURL: lexiconCacheURL,
                bundleStamp: bundleStamp
            )
            self.engine = result.engine
            self.loadError = nil
            return result.notes
        } catch {
            self.loadError = error
            throw error
        }
    }

    public func setChatKeepEnabled(_ enabled: Bool) {
        self.chatKeepEnabled = enabled
        self.engine?.chatKeepEnabled = enabled
    }

    public var isLoaded: Bool {
        engine != nil
    }

    public var lastLoadError: Error? {
        loadError
    }

    /// Reserves a new generation token synchronously on any thread; immediately marks older in-flight work stale.
    public nonisolated func beginKeystrokeGeneration() -> UInt64 {
        generationCounter.next()
    }

    /// Runs context-aware suggestions for `(left, roman)` on the actor's executor.
    /// Aborts with `TlmStaleError` or `CancellationError` if superseded by a newer keystroke.
    public func suggest(
        left: String,
        roman: String,
        generation: UInt64,
        limit: Int = 6,
        byakaran: Bool = true
    ) throws -> TlmSuggestion? {
        if generationCounter.isStale(generation) || Task.isCancelled {
            throw TlmStaleError()
        }
        guard let engine = engine else { return nil }
        let counter = generationCounter
        return try engine.suggest(
            left: left,
            roman: roman,
            n: limit,
            byakaran: byakaran,
            deep: true,
            stale: { counter.isStale(generation) || Task.isCancelled }
        )
    }

    public func keepsLatin(_ word: String) -> Bool {
        engine?.keepsLatin(word) ?? false
    }

    public func transliterate(_ text: String, byakaran: Bool = true) throws -> String? {
        try engine?.transliterate(text, byakaran: byakaran)
    }
}
