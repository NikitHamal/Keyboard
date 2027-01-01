import Foundation

/// A user-curated personal dictionary entry (mirroring Android's `PersonalWord`).
public struct PersonalWordEntry: Codable, Equatable, Hashable, Identifiable, Sendable {
    public var id: String { word }
    public let word: String
    public let roman: String
    public let hits: Int
    public let createdAt: TimeInterval

    public init(word: String, roman: String = "", hits: Int = 1, createdAt: TimeInterval = 0) {
        self.word = word
        self.roman = roman
        self.hits = hits
        self.createdAt = createdAt
    }
}

/// A learned word frequency entry persisted with last-used timestamp for LRU eviction.
public struct LearnedWordEntry: Codable, Equatable, Hashable, Identifiable, Sendable {
    public var id: String { word }
    public let word: String
    public let hits: Int
    public let lastUsed: TimeInterval

    public init(word: String, hits: Int, lastUsed: TimeInterval) {
        self.word = word
        self.hits = hits
        self.lastUsed = lastUsed
    }
}

/// A learned Romanized-input candidate pick entry (mirroring Android's `RomanPickEntry`).
public struct RomanPickEntry: Codable, Equatable, Hashable, Sendable {
    public let word: String
    public let hits: Int
    public let lastUsed: TimeInterval

    public init(word: String, hits: Int, lastUsed: TimeInterval) {
        self.word = word
        self.hits = hits
        self.lastUsed = lastUsed
    }
}

/// Immutable point-in-time snapshot of all personal dictionary and adaptive learning state.
public struct PersonalDictionarySnapshot: Codable, Equatable, Sendable {
    public static let currentSchemaVersion = 1

    public var version: Int
    public var personalWords: [String: PersonalWordEntry]
    public var learnedWords: [String: LearnedWordEntry]
    public var keptLatinWords: Set<String>
    public var latinSelectionCounts: [String: Int]
    public var romanOverrides: [String: [String: RomanPickEntry]]

    public init(
        version: Int = currentSchemaVersion,
        personalWords: [String: PersonalWordEntry] = [:],
        learnedWords: [String: LearnedWordEntry] = [:],
        keptLatinWords: Set<String> = [],
        latinSelectionCounts: [String: Int] = [:],
        romanOverrides: [String: [String: RomanPickEntry]] = [:]
    ) {
        self.version = version
        self.personalWords = personalWords
        self.learnedWords = learnedWords
        self.keptLatinWords = keptLatinWords
        self.latinSelectionCounts = latinSelectionCounts
        self.romanOverrides = romanOverrides
    }
}

/// Offline personal dictionary and adaptive learning store for iOS (`NepaliKeyboardTLM`).
///
/// Mirrors Android's `LearningRepository.kt`:
/// - User-added personal words with optional Romanized triggers
/// - Learned word hit counts with LRU eviction
/// - Learned Romanized chip pick overrides with competitor capping and LRU eviction
/// - Promoted kept-Latin words
///
/// Persistence follows `KeyboardPreferences.resolvedDefaults(hasFullAccess:)`:
/// - Uses the shared App Group container (`group.np.com.nepalikeyboard.ios`) when `hasFullAccess` is `true`
/// - Falls back to the extension's local sandbox container when `hasFullAccess` is `false`
/// - Performs all JSON disk writes off the main thread on a dedicated serial background queue.
public final class PersonalDictionaryStore: @unchecked Sendable {
    public static let storageDirectoryName = "NepaliKeyboard"
    public static let storageFileName = "personal_dictionary.json"

    public static let maxPersonalWords = 1_000
    public static let maxLearnedWords = 2_000
    public static let maxRomanOverrideKeys = 500
    public static let maxOverridesPerKey = 4
    public static let maxKeptLatinWords = 500
    public static let keepRatio: Double = 0.75

    public static let overrideMinHits = 1
    public static let maxCompetitorHits = 2
    public static let latinPromotionHits = 2
    public static let minLatinLength = 2

    public static let personalBaseBoost = 900
    public static let maxLearnedBoost = 600

    private static let posixLocale = Locale(identifier: "en_US_POSIX")

    /// Resolves the JSON storage URL for the current Full Access state.
    /// When `hasFullAccess` is `false`, always returns a path inside the local sandbox container
    /// because iOS denies App Group writes without Full Access.
    public static func resolvedStorageURL(
        hasFullAccess: Bool,
        fileManager: FileManager = .default
    ) -> URL {
        #if canImport(Darwin)
        if hasFullAccess,
           let groupURL = fileManager.containerURL(
               forSecurityApplicationGroupIdentifier: KeyboardPreferences.appGroupIdentifier
           ) {
            return groupURL
                .appendingPathComponent("Library", isDirectory: true)
                .appendingPathComponent("Application Support", isDirectory: true)
                .appendingPathComponent(storageDirectoryName, isDirectory: true)
                .appendingPathComponent(storageFileName, isDirectory: false)
        }
        #endif
        let baseURL = fileManager.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? fileManager.urls(for: .cachesDirectory, in: .userDomainMask).first
            ?? fileManager.temporaryDirectory
        return baseURL
            .appendingPathComponent(storageDirectoryName, isDirectory: true)
            .appendingPathComponent(storageFileName, isDirectory: false)
    }

    private let lock = NSLock()
    private let ioQueue = DispatchQueue(label: "np.com.nepalikeyboard.personal-dictionary.io", qos: .utility)
    private let usesExplicitFileURL: Bool
    private let storageURLResolver: (Bool) -> URL
    private let debounceInterval: TimeInterval
    private let clock: () -> TimeInterval
    private let maxLearnedWordsLimit: Int
    private let maxRomanOverrideKeysLimit: Int

    private var activeURL: URL
    private var resolvedFullAccess: Bool?
    private var state: PersonalDictionarySnapshot
    private var learnedHitsByLowercased: [String: Int] = [:]
    private var pendingWriteWorkItem: DispatchWorkItem?
    private var dirtyVersion: UInt64 = 0

    public var currentStorageURL: URL {
        lock.lock()
        defer { lock.unlock() }
        return activeURL
    }

    public init(
        hasFullAccess: Bool = false,
        storageURLResolver: ((Bool) -> URL)? = nil,
        debounceInterval: TimeInterval = 0.75,
        maxLearnedWords: Int = PersonalDictionaryStore.maxLearnedWords,
        maxRomanOverrideKeys: Int = PersonalDictionaryStore.maxRomanOverrideKeys,
        now: @escaping () -> TimeInterval = { Date().timeIntervalSince1970 }
    ) {
        let resolver = storageURLResolver ?? { Self.resolvedStorageURL(hasFullAccess: $0) }
        let url = resolver(hasFullAccess)
        self.usesExplicitFileURL = false
        self.storageURLResolver = resolver
        self.debounceInterval = max(0, debounceInterval)
        self.clock = now
        self.maxLearnedWordsLimit = max(4, maxLearnedWords)
        self.maxRomanOverrideKeysLimit = max(4, maxRomanOverrideKeys)
        self.activeURL = url
        self.resolvedFullAccess = hasFullAccess
        self.state = Self.loadSnapshot(from: url)
        self.learnedHitsByLowercased = Self.buildLowercasedHitsIndex(from: self.state.learnedWords)
    }

    public init(
        fileURL: URL,
        debounceInterval: TimeInterval = 0.0,
        maxLearnedWords: Int = PersonalDictionaryStore.maxLearnedWords,
        maxRomanOverrideKeys: Int = PersonalDictionaryStore.maxRomanOverrideKeys,
        now: @escaping () -> TimeInterval = { Date().timeIntervalSince1970 }
    ) {
        self.usesExplicitFileURL = true
        self.storageURLResolver = { _ in fileURL }
        self.debounceInterval = max(0, debounceInterval)
        self.clock = now
        self.maxLearnedWordsLimit = max(4, maxLearnedWords)
        self.maxRomanOverrideKeysLimit = max(4, maxRomanOverrideKeys)
        self.activeURL = fileURL
        self.resolvedFullAccess = nil
        self.state = Self.loadSnapshot(from: fileURL)
        self.learnedHitsByLowercased = Self.buildLowercasedHitsIndex(from: self.state.learnedWords)
    }

    // MARK: - Reload & Persistence

    /// Reloads persisted dictionary data from disk, switching between App Group and local sandbox
    /// if `hasFullAccess` changed.
    public func reload(hasFullAccess: Bool? = nil) {
        // Ensure any queued writes complete before reloading.
        ioQueue.sync {}
        lock.lock()
        if !usesExplicitFileURL, let hasFullAccess, resolvedFullAccess != hasFullAccess {
            activeURL = storageURLResolver(hasFullAccess)
            resolvedFullAccess = hasFullAccess
        }
        let url = activeURL
        lock.unlock()

        let loaded = Self.loadSnapshot(from: url)
        lock.lock()
        state = loaded
        learnedHitsByLowercased = Self.buildLowercasedHitsIndex(from: loaded.learnedWords)
        lock.unlock()
    }

    /// Synchronously flushes any pending debounced disk write (primarily for tests and teardown).
    public func flushSync() {
        var snapshotToWrite: PersonalDictionarySnapshot?
        var targetURL: URL?

        lock.lock()
        pendingWriteWorkItem?.cancel()
        pendingWriteWorkItem = nil
        snapshotToWrite = state
        targetURL = activeURL
        lock.unlock()

        guard let snapshot = snapshotToWrite, let url = targetURL else { return }
        ioQueue.sync {
            Self.writeSnapshot(snapshot, to: url)
        }
    }

    /// Waits for all already-enqueued asynchronous disk writes to complete.
    public func waitForPendingWrites() {
        ioQueue.sync {}
    }

    // MARK: - Snapshots & Lists

    public func snapshot() -> PersonalDictionarySnapshot {
        lock.lock()
        defer { lock.unlock() }
        return state
    }

    public func personalWordsList() -> [PersonalWordEntry] {
        lock.lock()
        let entries = Array(state.personalWords.values)
        lock.unlock()
        return entries.sorted { lhs, rhs in
            if lhs.hits != rhs.hits { return lhs.hits > rhs.hits }
            if lhs.createdAt != rhs.createdAt { return lhs.createdAt > rhs.createdAt }
            return lhs.word < rhs.word
        }
    }

    public func learnedWordsList(limit: Int = 200) -> [LearnedWordEntry] {
        guard limit > 0 else { return [] }
        lock.lock()
        let entries = Array(state.learnedWords.values)
        lock.unlock()
        return Array(
            entries.sorted { lhs, rhs in
                if lhs.hits != rhs.hits { return lhs.hits > rhs.hits }
                if lhs.lastUsed != rhs.lastUsed { return lhs.lastUsed > rhs.lastUsed }
                return lhs.word < rhs.word
            }.prefix(limit)
        )
    }

    public var learnedWordCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return state.learnedWords.count
    }

    public var keptLatinWordCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return state.keptLatinWords.count
    }

    public var romanOverrideKeyCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return state.romanOverrides.count
    }

    // MARK: - Personal Dictionary CRUD

    @discardableResult
    public func addPersonalWord(_ word: String, roman: String = "") -> Bool {
        let trimmedWord = word.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedWord.isEmpty else { return false }
        let normalizedRoman = Self.normalizeTrigger(roman)
        let now = clock()

        lock.lock()
        let existing = state.personalWords[trimmedWord]
        let effectiveRoman = normalizedRoman.isEmpty ? (existing?.roman ?? "") : normalizedRoman
        state.personalWords[trimmedWord] = PersonalWordEntry(
            word: trimmedWord,
            roman: effectiveRoman,
            hits: (existing?.hits ?? 0) + 1,
            createdAt: existing?.createdAt ?? now
        )
        let prevLearned = state.learnedWords[trimmedWord]
        let nextHits = (prevLearned?.hits ?? 0) + 1
        state.learnedWords[trimmedWord] = LearnedWordEntry(
            word: trimmedWord,
            hits: nextHits,
            lastUsed: now
        )
        let lowered = trimmedWord.lowercased(with: Self.posixLocale)
        learnedHitsByLowercased[lowered] = max(learnedHitsByLowercased[lowered] ?? 0, nextHits)
        prunePersonalWordsIfNeededLocked()
        pruneLearnedWordsIfNeededLocked()
        scheduleWriteLocked(immediate: true)
        lock.unlock()
        return true
    }

    @discardableResult
    public func updatePersonalWord(oldWord: String, newWord: String, roman: String) -> Bool {
        let trimmedOld = oldWord.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedNew = newWord.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedNew.isEmpty else { return false }
        let normalizedRoman = Self.normalizeTrigger(roman)
        let now = clock()

        lock.lock()
        let existing = state.personalWords[trimmedOld] ?? state.personalWords[trimmedNew]
        if trimmedOld != trimmedNew {
            state.personalWords.removeValue(forKey: trimmedOld)
        }
        state.personalWords[trimmedNew] = PersonalWordEntry(
            word: trimmedNew,
            roman: normalizedRoman,
            hits: max(1, existing?.hits ?? 1),
            createdAt: existing?.createdAt ?? now
        )
        prunePersonalWordsIfNeededLocked()
        scheduleWriteLocked(immediate: true)
        lock.unlock()
        return true
    }

    public func removePersonalWord(_ word: String) {
        let trimmed = word.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        let latinKey = Self.normalizeLatinKey(trimmed)

        lock.lock()
        var changed = state.personalWords.removeValue(forKey: trimmed) != nil
        if !latinKey.isEmpty {
            if state.latinSelectionCounts.removeValue(forKey: latinKey) != nil {
                changed = true
            }
            if state.keptLatinWords.remove(latinKey) != nil {
                changed = true
            }
        }
        if !state.romanOverrides.isEmpty {
            var emptyKeys: [String] = []
            for (key, var bucket) in state.romanOverrides {
                if bucket.removeValue(forKey: trimmed) != nil {
                    changed = true
                    if bucket.isEmpty {
                        emptyKeys.append(key)
                    } else {
                        state.romanOverrides[key] = bucket
                    }
                }
            }
            for key in emptyKeys {
                state.romanOverrides.removeValue(forKey: key)
            }
        }
        if changed {
            scheduleWriteLocked(immediate: true)
        }
        lock.unlock()
    }

    /// Clears all learned counts, Romanized pick overrides, and kept-Latin promotions while keeping
    /// user-curated personal words intact.
    public func clearLearnedWords() {
        lock.lock()
        let hadData = !state.learnedWords.isEmpty
            || !state.keptLatinWords.isEmpty
            || !state.latinSelectionCounts.isEmpty
            || !state.romanOverrides.isEmpty
        state.learnedWords.removeAll()
        learnedHitsByLowercased.removeAll()
        state.keptLatinWords.removeAll()
        state.latinSelectionCounts.removeAll()
        state.romanOverrides.removeAll()
        if hadData {
            scheduleWriteLocked(immediate: true)
        }
        lock.unlock()
    }

    /// Clears both user-curated personal words and all learned vocabulary data.
    public func clearAll() {
        lock.lock()
        let hadData = !state.personalWords.isEmpty
            || !state.learnedWords.isEmpty
            || !state.keptLatinWords.isEmpty
            || !state.latinSelectionCounts.isEmpty
            || !state.romanOverrides.isEmpty
        state = PersonalDictionarySnapshot()
        learnedHitsByLowercased.removeAll()
        if hadData {
            scheduleWriteLocked(immediate: true)
        }
        lock.unlock()
    }

    // MARK: - Learning Mutations (Non-blocking on Main Thread)

    public func recordWord(_ word: String, roman: String = "") {
        let trimmed = word.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, Self.hasLetter(trimmed) else { return }
        let now = clock()

        lock.lock()
        let existing = state.learnedWords[trimmed]
        let nextHits = (existing?.hits ?? 0) + 1
        state.learnedWords[trimmed] = LearnedWordEntry(
            word: trimmed,
            hits: nextHits,
            lastUsed: now
        )
        let lowered = trimmed.lowercased(with: Self.posixLocale)
        learnedHitsByLowercased[lowered] = max(learnedHitsByLowercased[lowered] ?? 0, nextHits)
        if let personal = state.personalWords[trimmed] {
            let normalizedRoman = Self.normalizeTrigger(roman)
            state.personalWords[trimmed] = PersonalWordEntry(
                word: personal.word,
                roman: personal.roman.isEmpty ? normalizedRoman : personal.roman,
                hits: personal.hits + 1,
                createdAt: personal.createdAt
            )
        }
        pruneLearnedWordsIfNeededLocked()
        scheduleWriteLocked(immediate: false)
        lock.unlock()
    }

    @discardableResult
    public func recordRomanPick(roman: String, word: String) -> Bool {
        let key = Self.normalizeRomanKey(roman)
        let trimmedWord = word.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !key.isEmpty,
              !trimmedWord.isEmpty,
              Self.hasLetter(trimmedWord),
              trimmedWord.lowercased(with: Self.posixLocale) != key else {
            return false
        }
        let now = clock()

        lock.lock()
        var bucket = state.romanOverrides[key] ?? [:]
        var maxTs: TimeInterval = 0
        for (otherWord, otherEntry) in bucket {
            if otherEntry.lastUsed > maxTs { maxTs = otherEntry.lastUsed }
            if otherWord != trimmedWord && otherEntry.hits > Self.maxCompetitorHits {
                bucket[otherWord] = RomanPickEntry(
                    word: otherEntry.word,
                    hits: Self.maxCompetitorHits,
                    lastUsed: otherEntry.lastUsed
                )
            }
        }
        let ts = max(now, maxTs + 0.001)
        let nextHits = (bucket[trimmedWord]?.hits ?? 0) + 1
        bucket[trimmedWord] = RomanPickEntry(word: trimmedWord, hits: nextHits, lastUsed: ts)
        if bucket.count > Self.maxOverridesPerKey {
            Self.pruneBucket(&bucket, keepWord: trimmedWord)
        }
        state.romanOverrides[key] = bucket
        if state.romanOverrides.count > maxRomanOverrideKeysLimit {
            pruneRomanOverridesLocked(keepKey: key)
        }
        scheduleWriteLocked(immediate: false)
        lock.unlock()
        return true
    }

    public func recordLatinSelection(_ roman: String) {
        let key = Self.normalizeLatinKey(roman)
        guard !key.isEmpty else { return }

        lock.lock()
        if !state.keptLatinWords.contains(key) {
            let next = (state.latinSelectionCounts[key] ?? 0) + 1
            state.latinSelectionCounts[key] = next
            if next >= Self.latinPromotionHits {
                state.keptLatinWords.insert(key)
                pruneKeptLatinIfNeededLocked()
            }
            scheduleWriteLocked(immediate: false)
        }
        lock.unlock()
    }

    public func demoteLatinSelection(_ roman: String) {
        let key = Self.normalizeLatinKey(roman)
        guard !key.isEmpty else { return }

        lock.lock()
        var changed = false
        if state.latinSelectionCounts.removeValue(forKey: key) != nil {
            changed = true
        }
        if state.keptLatinWords.remove(key) != nil {
            changed = true
        }
        if changed {
            scheduleWriteLocked(immediate: false)
        }
        lock.unlock()
    }

    // MARK: - Queries & Ranking Boosts

    public func hitCount(for word: String) -> Int {
        lock.lock()
        defer { lock.unlock() }
        return state.learnedWords[word]?.hits ?? 0
    }

    public func isPersonalWord(_ word: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return state.personalWords[word] != nil
    }

    public func isKnownWord(_ word: String) -> Bool {
        let trimmed = word.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return false }
        let lowered = trimmed.lowercased(with: Self.posixLocale)
        lock.lock()
        defer { lock.unlock() }
        if state.personalWords[trimmed] != nil || state.learnedWords[trimmed] != nil {
            return true
        }
        if learnedHitsByLowercased[lowered] != nil {
            return true
        }
        if state.keptLatinWords.contains(lowered) {
            return true
        }
        for key in state.personalWords.keys where key.lowercased(with: Self.posixLocale) == lowered {
            return true
        }
        return false
    }

    public func keepsLatin(_ roman: String) -> Bool {
        let key = Self.normalizeLatinKey(roman)
        guard !key.isEmpty else { return false }
        lock.lock()
        defer { lock.unlock() }
        return state.keptLatinWords.contains(key)
    }

    public func preferredRomanOverride(for roman: String) -> String? {
        let key = Self.normalizeRomanKey(roman)
        guard !key.isEmpty else { return nil }
        lock.lock()
        let bucket = state.romanOverrides[key]
        lock.unlock()
        guard let bucket, !bucket.isEmpty else { return nil }

        var best: RomanPickEntry?
        for entry in bucket.values where entry.hits >= Self.overrideMinHits {
            if let current = best {
                if entry.hits > current.hits || (entry.hits == current.hits && entry.lastUsed > current.lastUsed) {
                    best = entry
                }
            } else {
                best = entry
            }
        }
        return best?.word
    }

    public func personalBoost(for word: String) -> Int {
        lock.lock()
        defer { lock.unlock() }
        if let personal = state.personalWords[word] {
            return Self.personalBaseBoost + personal.hits * 4
        }
        if let learned = state.learnedWords[word] {
            return min(learned.hits * 3, Self.maxLearnedBoost)
        }
        let lowered = word.lowercased(with: Self.posixLocale)
        if let hits = learnedHitsByLowercased[lowered] {
            return min(hits * 3, Self.maxLearnedBoost)
        }
        return 0
    }

    /// Returns personal dictionary entries whose Romanized trigger or word matches `query` (exact match first).
    public func personalMatches(forRoman roman: String, limit: Int = 4) -> [PersonalWordEntry] {
        let key = Self.normalizeTrigger(roman)
        guard !key.isEmpty, limit > 0 else { return [] }
        lock.lock()
        let all = Array(state.personalWords.values)
        lock.unlock()

        var exact: [PersonalWordEntry] = []
        var prefix: [PersonalWordEntry] = []
        for entry in all {
            let trigger = entry.roman.lowercased(with: Self.posixLocale)
            let wordLower = entry.word.lowercased(with: Self.posixLocale)
            if (!trigger.isEmpty && trigger == key) || wordLower == key {
                exact.append(entry)
            } else if (!trigger.isEmpty && trigger.hasPrefix(key)) || wordLower.hasPrefix(key) {
                prefix.append(entry)
            }
        }
        let sortRule: (PersonalWordEntry, PersonalWordEntry) -> Bool = { lhs, rhs in
            if lhs.hits != rhs.hits { return lhs.hits > rhs.hits }
            return lhs.createdAt > rhs.createdAt
        }
        exact.sort(by: sortRule)
        prefix.sort(by: sortRule)
        return Array((exact + prefix).prefix(limit))
    }

    /// Applies `SupplementaryLexiconIndex` shortcuts/Contact names and `PersonalDictionaryStore`
    /// overrides/boosts to a Romanized Nepali `TlmSuggestion`.
    public func applyBoosts(
        to suggestion: TlmSuggestion,
        forRoman roman: String,
        baseKeepsLatin: Bool,
        lexicon: SupplementaryLexiconIndex = .empty,
        limit: Int = 6
    ) -> (suggestion: TlmSuggestion, keepsLatin: Bool, shortcutExpansion: String?) {
        let trimmedRoman = roman.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedRoman.isEmpty else {
            return (suggestion, baseKeepsLatin, nil)
        }

        let shortcutExpansion = lexicon.shortcutExpansion(for: trimmedRoman)
        let normalizedKey = Self.normalizeTrigger(trimmedRoman)

        // Gather personal trigger matches, learned override, kept-Latin, and Contact names.
        let personalHits = personalMatches(forRoman: trimmedRoman, limit: 4)
        let exactPersonalTrigger = personalHits.first {
            !$0.roman.isEmpty && $0.roman.lowercased(with: Self.posixLocale) == normalizedKey
        }
        let learnedOverride = preferredRomanOverride(for: trimmedRoman)
        let userKeepsLatin = keepsLatin(trimmedRoman)
        let exactContact = lexicon.exactVocabularyMatch(for: trimmedRoman)
        let prefixContacts = lexicon.vocabularyCompletions(forPrefix: trimmedRoman, limit: 3)

        // Build candidate list preserving joinPrev flags from TLM.
        var joinByWord: [String: Bool] = [:]
        for (idx, word) in suggestion.words.enumerated() {
            let join = idx < suggestion.joins.count ? suggestion.joins[idx] : false
            if joinByWord[word] == nil {
                joinByWord[word] = join
            }
        }

        var orderedWords: [String] = []
        var seen: Set<String> = []
        func appendUnique(_ word: String) {
            guard !word.isEmpty, seen.insert(word).inserted else { return }
            orderedWords.append(word)
        }

        // 1. Exact personal dictionary Roman trigger takes highest non-shortcut priority.
        if let personal = exactPersonalTrigger {
            appendUnique(personal.word)
        }

        // 2. Learned Roman pick override (from explicit chip taps).
        if let override = learnedOverride {
            appendUnique(override)
        }

        // 3. Exact Contact name from UILexicon: avoid unwanted Devanagari transliteration
        //    unless the user explicitly trained a personal trigger or Devanagari override.
        let contactWinsPrimary = exactContact != nil && exactPersonalTrigger == nil && learnedOverride == nil
        if contactWinsPrimary, let contact = exactContact {
            appendUnique(contact)
        }

        // 4. Boost TLM candidates by personal/learned frequency while keeping unboosted order stable.
        let indexedTlm = suggestion.words.enumerated().map { (index: $0.offset, word: $0.element, boost: personalBoost(for: $0.element)) }
        let sortedTlm = indexedTlm.sorted { lhs, rhs in
            if lhs.boost != rhs.boost {
                return lhs.boost > rhs.boost
            }
            return lhs.index < rhs.index
        }
        for item in sortedTlm {
            appendUnique(item.word)
        }

        // 5. Append remaining personal matches and Contact name completions.
        for entry in personalHits {
            appendUnique(entry.word)
        }
        for contact in prefixContacts {
            appendUnique(contact)
        }

        if orderedWords.count > limit {
            orderedWords = Array(orderedWords.prefix(limit))
        }

        let orderedJoins = orderedWords.map { joinByWord[$0] ?? false }
        let effectiveKeepsLatin: Bool
        if shortcutExpansion != nil || exactPersonalTrigger != nil || learnedOverride != nil || contactWinsPrimary {
            effectiveKeepsLatin = false
        } else {
            effectiveKeepsLatin = baseKeepsLatin || userKeepsLatin
        }

        return (
            suggestion: TlmSuggestion(words: orderedWords, joins: orderedJoins),
            keepsLatin: effectiveKeepsLatin,
            shortcutExpansion: shortcutExpansion
        )
    }

    /// Builds ranked English candidate chips combining `UILexicon` shortcuts/Contact names,
    /// personal dictionary entries, learned word boosts, and `UITextChecker` completions/guesses.
    public func rankEnglishCandidates(
        for typedWord: String,
        completions: [String],
        guesses: [String],
        isMisspelled: Bool = false,
        autoCorrectionEnabled: Bool = true,
        lexicon: SupplementaryLexiconIndex = .empty,
        maxChips: Int = EnglishWordPredictor.defaultMaxChips
    ) -> [CandidateChip] {
        let shortcutExpansion = lexicon.shortcutExpansion(for: typedWord)
        let contactCompletions = lexicon.vocabularyCompletions(forPrefix: typedWord, limit: 3)
        let personalCompletions = personalMatches(forRoman: typedWord, limit: 3).map(\.word)

        let preserveCaseCandidates = contactCompletions + personalCompletions
        let suppressGuesses = lexicon.isKnownVocabulary(typedWord) || isKnownWord(typedWord)

        return EnglishWordPredictor.buildChips(
            for: typedWord,
            completions: completions,
            guesses: guesses,
            isMisspelled: isMisspelled,
            autoCorrectionEnabled: autoCorrectionEnabled,
            maxChips: maxChips,
            shortcutExpansion: shortcutExpansion,
            preserveCaseCandidates: preserveCaseCandidates,
            suppressGuesses: suppressGuesses,
            wordBoost: { [weak self] candidate in
                self?.personalBoost(for: candidate) ?? 0
            }
        )
    }

    // MARK: - Pruning & Normalization Helpers

    private func prunePersonalWordsIfNeededLocked() {
        guard state.personalWords.count > Self.maxPersonalWords else { return }
        let target = max(1, Int(Double(Self.maxPersonalWords) * Self.keepRatio))
        let survivors = state.personalWords.values
            .sorted { lhs, rhs in
                if lhs.hits != rhs.hits { return lhs.hits > rhs.hits }
                return lhs.createdAt > rhs.createdAt
            }
            .prefix(target)
        var next: [String: PersonalWordEntry] = [:]
        next.reserveCapacity(target)
        for entry in survivors {
            next[entry.word] = entry
        }
        state.personalWords = next
    }

    private func pruneLearnedWordsIfNeededLocked() {
        guard state.learnedWords.count > maxLearnedWordsLimit else { return }
        let target = max(1, Int(Double(maxLearnedWordsLimit) * Self.keepRatio))
        let survivors = state.learnedWords.values
            .sorted { lhs, rhs in
                if lhs.hits != rhs.hits { return lhs.hits > rhs.hits }
                return lhs.lastUsed > rhs.lastUsed
            }
            .prefix(target)
        var next: [String: LearnedWordEntry] = [:]
        next.reserveCapacity(target)
        for entry in survivors {
            next[entry.word] = entry
        }
        state.learnedWords = next
        learnedHitsByLowercased = Self.buildLowercasedHitsIndex(from: next)
    }

    private static func buildLowercasedHitsIndex(from learnedWords: [String: LearnedWordEntry]) -> [String: Int] {
        var index: [String: Int] = [:]
        index.reserveCapacity(learnedWords.count)
        for (word, entry) in learnedWords {
            let lowered = word.lowercased(with: posixLocale)
            index[lowered] = max(index[lowered] ?? 0, entry.hits)
        }
        return index
    }

    private func pruneKeptLatinIfNeededLocked() {
        guard state.keptLatinWords.count > Self.maxKeptLatinWords else { return }
        let target = max(1, Int(Double(Self.maxKeptLatinWords) * Self.keepRatio))
        let sorted = state.keptLatinWords.sorted { lhs, rhs in
            let lHits = state.latinSelectionCounts[lhs] ?? 0
            let rHits = state.latinSelectionCounts[rhs] ?? 0
            if lHits != rHits { return lHits > rHits }
            return lhs < rhs
        }
        state.keptLatinWords = Set(sorted.prefix(target))
    }

    private static func pruneBucket(_ bucket: inout [String: RomanPickEntry], keepWord: String?) {
        while bucket.count > maxOverridesPerKey {
            var weakestWord: String?
            var weakestEntry: RomanPickEntry?
            for (word, entry) in bucket {
                if word == keepWord { continue }
                if let current = weakestEntry {
                    if entry.hits < current.hits || (entry.hits == current.hits && entry.lastUsed < current.lastUsed) {
                        weakestWord = word
                        weakestEntry = entry
                    }
                } else {
                    weakestWord = word
                    weakestEntry = entry
                }
            }
            guard let toRemove = weakestWord else { break }
            bucket.removeValue(forKey: toRemove)
        }
    }

    private func pruneRomanOverridesLocked(keepKey: String?) {
        let target = max(1, Int(Double(maxRomanOverrideKeysLimit) * Self.keepRatio))
        let rankedKeys = state.romanOverrides
            .sorted { lhs, rhs in
                let lHits = lhs.value.values.map(\.hits).max() ?? 0
                let rHits = rhs.value.values.map(\.hits).max() ?? 0
                if lHits != rHits { return lHits > rHits }
                let lTs = lhs.value.values.map(\.lastUsed).max() ?? 0
                let rTs = rhs.value.values.map(\.lastUsed).max() ?? 0
                return lTs > rTs
            }
            .map(\.key)

        var survivors = Set<String>()
        survivors.reserveCapacity(target + 1)
        if let keepKey, state.romanOverrides[keepKey] != nil {
            survivors.insert(keepKey)
        }
        for key in rankedKeys {
            if survivors.count >= target { break }
            survivors.insert(key)
        }
        state.romanOverrides = state.romanOverrides.filter { survivors.contains($0.key) }
    }

    private func scheduleWriteLocked(immediate: Bool) {
        dirtyVersion &+= 1
        let version = dirtyVersion
        let url = activeURL
        pendingWriteWorkItem?.cancel()

        let work = DispatchWorkItem { [weak self] in
            guard let self else { return }
            self.lock.lock()
            guard self.dirtyVersion == version else {
                self.lock.unlock()
                return
            }
            let snapshotCopy = self.state
            self.pendingWriteWorkItem = nil
            self.lock.unlock()
            Self.writeSnapshot(snapshotCopy, to: url)
        }
        pendingWriteWorkItem = work

        if immediate || debounceInterval <= 0 {
            ioQueue.async(execute: work)
        } else {
            ioQueue.asyncAfter(deadline: .now() + debounceInterval, execute: work)
        }
    }

    private static func loadSnapshot(from url: URL) -> PersonalDictionarySnapshot {
        guard let data = try? Data(contentsOf: url) else {
            return PersonalDictionarySnapshot()
        }
        guard let decoded = try? JSONDecoder().decode(PersonalDictionarySnapshot.self, from: data) else {
            return PersonalDictionarySnapshot()
        }
        return decoded
    }

    private static func writeSnapshot(_ snapshot: PersonalDictionarySnapshot, to url: URL) {
        let fm = FileManager.default
        let dir = url.deletingLastPathComponent()
        if !fm.fileExists(atPath: dir.path) {
            try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
        }
        guard let data = try? JSONEncoder().encode(snapshot) else { return }
        try? data.write(to: url, options: .atomic)
    }

    internal static func normalizeTrigger(_ raw: String) -> String {
        raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased(with: posixLocale)
    }

    internal static func normalizeRomanKey(_ roman: String) -> String {
        normalizeLatinKey(roman)
    }

    internal static func normalizeLatinKey(_ roman: String) -> String {
        let trimmed = roman.trimmingCharacters(in: .whitespacesAndNewlines)
            .trimmingCharacters(in: CharacterSet(charactersIn: "'"))
        guard trimmed.count >= minLatinLength else { return "" }
        var hasLetter = false
        var out = ""
        out.reserveCapacity(trimmed.count)
        for scalar in trimmed.unicodeScalars {
            let v = scalar.value
            if v >= 0x61 && v <= 0x7A {
                hasLetter = true
                out.unicodeScalars.append(scalar)
            } else if v >= 0x41 && v <= 0x5A {
                hasLetter = true
                if let lowered = UnicodeScalar(v + 32) {
                    out.unicodeScalars.append(lowered)
                }
            } else if v == 0x27 {
                out.unicodeScalars.append(scalar)
            } else {
                return ""
            }
        }
        return hasLetter ? out : ""
    }

    private static func hasLetter(_ text: String) -> Bool {
        text.unicodeScalars.contains { scalar in
            let v = scalar.value
            return (v >= 0x41 && v <= 0x5A)
                || (v >= 0x61 && v <= 0x7A)
                || (v >= 0x0900 && v <= 0x097F)
        }
    }
}
