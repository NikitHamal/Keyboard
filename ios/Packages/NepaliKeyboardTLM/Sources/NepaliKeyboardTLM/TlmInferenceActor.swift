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

    /// Runs context-aware suggestions for `(left, roman)` on the actor's executor,
    /// optionally incorporating 2D QWERTY normalized tap coordinates for spatial typo recovery.
    /// Aborts with `TlmStaleError` or `CancellationError` if superseded by a newer keystroke.
    public func suggest(
        left: String,
        roman: String,
        generation: UInt64,
        limit: Int = 6,
        byakaran: Bool = true,
        taps: [SpatialPoint]? = nil
    ) throws -> TlmSuggestion? {
        if generationCounter.isStale(generation) || Task.isCancelled {
            throw TlmStaleError()
        }
        guard let engine = engine else { return nil }
        let counter = generationCounter
        let base = try engine.suggest(
            left: left,
            roman: roman,
            n: limit,
            byakaran: byakaran,
            deep: true,
            stale: { counter.isStale(generation) || Task.isCancelled }
        )
        if let taps, taps.count == roman.count, roman.count >= 2, !engine.keepsLatin(roman) {
            let layout = SpatialQwerty.QwertyLayout.standard
            let (isClean, _) = layout.isCleanTapSequence(taps, normalized: true, eps: 1e-4)
            if !isClean {
                if generationCounter.isStale(generation) || Task.isCancelled {
                    throw TlmStaleError()
                }
                let leftWords = ContextualReranker.extractLeftWords(left, maxWords: 4)
                let spatial = try engine.spatialSuggest(
                    taps: taps,
                    leftWords: leftWords,
                    limit: limit,
                    normalized: true,
                    layout: layout
                )
                if !spatial.isEmpty {
                    var joinMap: [String: Bool] = [:]
                    for (idx, w) in base.words.enumerated() {
                        joinMap[w] = idx < base.joins.count ? base.joins[idx] : false
                    }
                    var mergedWords: [String] = []
                    mergedWords.reserveCapacity(limit)
                    var seen = Set<String>()
                    for w in spatial where seen.insert(w).inserted {
                        mergedWords.append(w)
                        if mergedWords.count >= limit { break }
                    }
                    if mergedWords.count < limit {
                        for w in base.words where seen.insert(w).inserted {
                            mergedWords.append(w)
                            if mergedWords.count >= limit { break }
                        }
                    }
                    let mergedJoins = mergedWords.map { joinMap[$0] ?? false }
                    return TlmSuggestion(words: mergedWords, joins: mergedJoins, pending: base.pending)
                }
            }
        }
        return base
    }

    /// Top-`limit` spacebar next-word predictions for committed left Devanagari words.
    public func predictNext(leftWords: [String], limit: Int = 3) -> [String] {
        guard let engine = engine else { return [] }
        return engine.predictNext(leftWords: leftWords, topK: limit)
    }

    /// 1-word retrospective disambiguation for an auto-committed previous word when `nextWord` is committed.
    public func rerankPreviousWord(
        prevCommitted: String,
        prevRoman: String,
        prevLeftWords: [String],
        nextWord: String
    ) throws -> String? {
        guard let engine = engine else { return nil }
        return try engine.rerankPreviousWord(
            prevCommitted: prevCommitted,
            prevRoman: prevRoman,
            prevLeftWords: prevLeftWords,
            nextWord: nextWord
        )
    }

    /// Decode a 2D QWERTY glide/swipe polyline into ranked Devanagari candidates.
    public func glideSuggest(
        path: [SpatialPoint],
        leftWords: [String] = [],
        limit: Int = 6,
        normalized: Bool = true
    ) -> [String] {
        guard let engine = engine else { return [] }
        return engine.glideSuggest(
            path: path,
            leftWords: leftWords,
            limit: limit,
            normalized: normalized
        )
    }

    public func keepsLatin(_ word: String) -> Bool {
        engine?.keepsLatin(word) ?? false
    }

    public func transliterate(_ text: String, byakaran: Bool = true) throws -> String? {
        try engine?.transliterate(text, byakaran: byakaran)
    }
}
