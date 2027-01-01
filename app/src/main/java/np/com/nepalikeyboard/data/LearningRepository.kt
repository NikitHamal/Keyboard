package np.com.nepalikeyboard.data

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import np.com.nepalikeyboard.engine.unicode.Devanagari
import np.com.nepalikeyboard.util.KeyboardLog

private val Context.learningDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "nepali_keyboard_learning",
)

/** A user-curated dictionary entry. */
@Immutable
data class PersonalWord(
    val word: String,
    val roman: String = "",
    val hits: Int = 1,
    val createdAt: Long = 0L,
)

/**
 * Immutable point-in-time snapshot of all learned state.
 *
 * Published atomically by the single-writer background actor and read wait-free
 * from candidate ranking and persistence paths with zero locking.
 *
 * Unchanged maps are structurally shared across consecutive snapshots; inner
 * bigram successor buckets are treated as immutable maps and replaced on write.
 */
internal data class RomanPickEntry(
    val word: String,
    val hits: Int,
    val lastUsed: Long,
)

internal data class LearningSnapshot(
    val version: Long = 0L,
    val wordCounts: Map<String, Int> = emptyMap(),
    val bigramsByFirst: Map<String, Map<String, Int>> = emptyMap(),
    val personalWords: Map<String, PersonalWord> = emptyMap(),
    val keptLatinWords: Set<String> = emptySet(),
    val romanOverrides: Map<String, Map<String, RomanPickEntry>> = emptyMap(),
    val suppressedWords: Set<String> = emptySet(),
)

internal interface LearningStorage {
    suspend fun readPayload(): String?
    suspend fun writePayload(encoded: String)
}

private class DataStoreLearningStorage(private val context: Context) : LearningStorage {
    override suspend fun readPayload(): String? {
        val prefs = context.learningDataStore.data.first()
        return prefs[PAYLOAD_KEY]
    }

    override suspend fun writePayload(encoded: String) {
        context.learningDataStore.edit { prefs ->
            prefs[PAYLOAD_KEY] = encoded
        }
    }

    private companion object {
        val PAYLOAD_KEY = stringPreferencesKey("learning_json")
    }
}

/**
 * Adaptive, entirely offline learning model.
 *
 * Two signals are maintained:
 *  - unigram counts: how often each Devanagari word was committed;
 *  - bigram counts: how often word B followed word A.
 *
 * Both feed the candidate ranking in [np.com.nepalikeyboard.engine.CandidateEngine].
 *
 * Concurrency model:
 *  - All mutable collections are owned exclusively by a single-threaded coroutine
 *    actor running on `Dispatchers.IO.limitedParallelism(1)`.
 *  - Main-thread mutations (`recordWord`, `recordBigram`, etc.) enqueue commands
 *    onto an unbounded channel without blocking or scanning maps.
 *  - The actor drains burst commands together and publishes an immutable
 *    [LearningSnapshot] via [AtomicReference].
 *  - All read methods and background [flush] read the immutable snapshot with
 *    zero locking.
 *
 * Sensitive (password) fields never call into this class at all.
 */
class LearningRepository internal constructor(
    private val storage: LearningStorage?,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    actorDispatcher: CoroutineDispatcher = defaultActorDispatcher(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val flushDebounceMs: Long = FLUSH_DEBOUNCE_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxRomanOverrideKeys: Int = MAX_ROMAN_OVERRIDE_KEYS,
) {
    constructor(
        context: Context?,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    ) : this(
        storage = context?.let(::DataStoreLearningStorage),
        scope = scope,
    )

    private sealed interface Command {
        data class RecordWord(val word: String, val roman: String) : Command
        data class RecordBigram(val first: String, val second: String) : Command
        data class RecordLatinSelection(val key: String) : Command
        data class DemoteLatinSelection(val key: String) : Command
        data class RecordRomanPick(val key: String, val word: String) : Command
        data class AddPersonalWord(val word: String, val roman: String) : Command
        data class RemovePersonalWord(val word: String, val latinKey: String) : Command
        data class ForgetWord(val word: String, val suppressedKey: String, val latinKey: String) : Command
        data object ClearLearning : Command
        data class Restore(val payload: LearningPayloadDto) : Command
        data class Barrier(val completed: CompletableDeferred<LearningSnapshot>) : Command
    }

    private val snapshotRef = AtomicReference(LearningSnapshot())
    private val pendingSuppressed: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val _personalState = MutableStateFlow<List<PersonalWord>>(emptyList())
    val personalState: StateFlow<List<PersonalWord>> = _personalState.asStateFlow()

    private val _learnedCountState = MutableStateFlow(0)
    val learnedCountState: StateFlow<Int> = _learnedCountState.asStateFlow()

    private val _keptLatinWordsState = MutableStateFlow<Set<String>>(emptySet())
    val keptLatinWordsState: StateFlow<Set<String>> = _keptLatinWordsState.asStateFlow()

    private val commands = Channel<Command>(Channel.UNLIMITED)
    private val flushRequests = Channel<Unit>(Channel.CONFLATED)
    private val flushMutex = Mutex()
    private var lastFlushedVersion: Long = 0L

    private val actorJob = scope.launch(actorDispatcher) {
        val wordCounts = HashMap<String, Int>(256)
        val bigramsByFirst = object : LinkedHashMap<String, Map<String, Int>>(
            256,
            0.75f,
            true,
        ) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, Map<String, Int>>?,
            ): Boolean = size > MAX_BIGRAM_HEADS
        }
        val personalWords = LinkedHashMap<String, PersonalWord>(32)
        val latinSelectionCounts = HashMap<String, Int>(32)
        val keptLatinWords = HashSet<String>(32)
        val romanOverrides = HashMap<String, Map<String, RomanPickEntry>>(64)
        val suppressedWords = LinkedHashSet<String>(32)

        fun trimSuppressedWords(limit: Int) {
            if (suppressedWords.size <= limit) return
            val iterator = suppressedWords.iterator()
            while (suppressedWords.size > limit && iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }

        fun pruneBucket(bucket: HashMap<String, RomanPickEntry>, keepWord: String?) {
            while (bucket.size > MAX_OVERRIDES_PER_KEY) {
                var weakestWord: String? = null
                var weakestEntry: RomanPickEntry? = null
                for ((word, entry) in bucket) {
                    if (word == keepWord) continue
                    if (weakestEntry == null ||
                        entry.hits < weakestEntry.hits ||
                        (entry.hits == weakestEntry.hits && entry.lastUsed < weakestEntry.lastUsed)
                    ) {
                        weakestWord = word
                        weakestEntry = entry
                    }
                }
                if (weakestWord == null) break
                bucket.remove(weakestWord)
            }
        }

        fun pruneRomanOverrides(keepKey: String?) {
            val targetSize = (maxRomanOverrideKeys * KEEP_RATIO).toInt().coerceAtLeast(1)
            val rankedKeys = romanOverrides.entries
                .sortedWith(
                    compareByDescending<Map.Entry<String, Map<String, RomanPickEntry>>> { entry ->
                        entry.value.values.maxOfOrNull { it.hits } ?: 0
                    }.thenByDescending { entry ->
                        entry.value.values.maxOfOrNull { it.lastUsed } ?: 0L
                    },
                )
                .map { it.key }
            val survivors = HashSet<String>(targetSize + 1)
            if (keepKey != null && romanOverrides.containsKey(keepKey)) {
                survivors.add(keepKey)
            }
            for (key in rankedKeys) {
                if (survivors.size >= targetSize) break
                survivors.add(key)
            }
            romanOverrides.keys.retainAll(survivors)
        }

        fun prune() {
            val survivors = wordCounts.entries
                .sortedByDescending { it.value }
                .take((MAX_LEARNED_WORDS * KEEP_RATIO).toInt())
                .map { it.key }
                .toHashSet()
            wordCounts.keys.retainAll(survivors)
            bigramsByFirst.keys.retainAll(survivors)
            val iterator = bigramsByFirst.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                val bucket = entry.value
                var needsFilter = false
                for (second in bucket.keys) {
                    if (second !in survivors) {
                        needsFilter = true
                        break
                    }
                }
                if (needsFilter) {
                    val filtered = HashMap<String, Int>(bucket.size)
                    for ((k, v) in bucket) {
                        if (k in survivors) filtered[k] = v
                    }
                    if (filtered.isEmpty()) {
                        iterator.remove()
                    } else {
                        entry.setValue(filtered)
                    }
                }
            }
            if (romanOverrides.size > maxRomanOverrideKeys) {
                pruneRomanOverrides(keepKey = null)
            }
            if (suppressedWords.size > MAX_SUPPRESSED_WORDS) {
                trimSuppressedWords((MAX_SUPPRESSED_WORDS * KEEP_RATIO).toInt().coerceAtLeast(1))
            }
        }

        fun publishSnapshot(dirtyMask: Int, bumpVersion: Boolean) {
            val prev = snapshotRef.get()
            val nextWords = if ((dirtyMask and DIRTY_WORDS) != 0) HashMap(wordCounts) else prev.wordCounts
            val nextBigrams = if ((dirtyMask and DIRTY_BIGRAMS) != 0) HashMap(bigramsByFirst) else prev.bigramsByFirst
            val nextPersonal = if ((dirtyMask and DIRTY_PERSONAL) != 0) LinkedHashMap(personalWords) else prev.personalWords
            val nextLatin = if ((dirtyMask and DIRTY_LATIN) != 0) HashSet(keptLatinWords) else prev.keptLatinWords
            val nextRomanOverrides = if ((dirtyMask and DIRTY_ROMAN_OVERRIDES) != 0) {
                HashMap(romanOverrides)
            } else {
                prev.romanOverrides
            }
            val nextSuppressed = if ((dirtyMask and DIRTY_SUPPRESSED) != 0) {
                LinkedHashSet(suppressedWords)
            } else {
                prev.suppressedWords
            }
            val nextVersion = if (bumpVersion) prev.version + 1L else prev.version

            snapshotRef.set(
                LearningSnapshot(
                    version = nextVersion,
                    wordCounts = nextWords,
                    bigramsByFirst = nextBigrams,
                    personalWords = nextPersonal,
                    keptLatinWords = nextLatin,
                    romanOverrides = nextRomanOverrides,
                    suppressedWords = nextSuppressed,
                ),
            )
            if ((dirtyMask and DIRTY_SUPPRESSED) != 0 && pendingSuppressed.isNotEmpty()) {
                pendingSuppressed.removeAll(nextSuppressed)
            }

            if ((dirtyMask and DIRTY_PERSONAL) != 0) {
                _personalState.value = nextPersonal.values.sortedByDescending { it.hits }
            }
            if ((dirtyMask and DIRTY_WORDS) != 0) {
                _learnedCountState.value = nextWords.size
            }
            if ((dirtyMask and DIRTY_LATIN) != 0) {
                _keptLatinWordsState.value = nextLatin
            }
        }

        fun applyMutation(cmd: Command): Int {
            var dirty = 0
            when (cmd) {
                is Command.RecordWord -> {
                    val count = (wordCounts[cmd.word] ?: 0) + 1
                    wordCounts[cmd.word] = count
                    dirty = dirty or DIRTY_WORDS
                    if (count == PROMOTION_HITS) {
                        val trimmed = cmd.word.trim()
                        if (trimmed.isNotEmpty()) {
                            val existing = personalWords[trimmed]
                            personalWords[trimmed] = PersonalWord(
                                word = trimmed,
                                roman = cmd.roman.trim().ifEmpty { existing?.roman.orEmpty() },
                                hits = (existing?.hits ?: 0) + 1,
                                createdAt = existing?.createdAt ?: System.currentTimeMillis(),
                            )
                            dirty = dirty or DIRTY_PERSONAL
                        }
                    }
                    if (wordCounts.size > MAX_LEARNED_WORDS) {
                        prune()
                        dirty = dirty or DIRTY_BIGRAMS or DIRTY_ROMAN_OVERRIDES or DIRTY_SUPPRESSED
                    }
                }

                is Command.RecordBigram -> {
                    val existing = bigramsByFirst[cmd.first]
                    val updated = if (existing == null) {
                        HashMap<String, Int>(4).apply { put(cmd.second, 1) }
                    } else {
                        HashMap<String, Int>(existing.size + 1).apply {
                            putAll(existing)
                            put(cmd.second, (existing[cmd.second] ?: 0) + 1)
                        }
                    }
                    bigramsByFirst[cmd.first] = updated
                    dirty = dirty or DIRTY_BIGRAMS
                }

                is Command.RecordLatinSelection -> {
                    if (!keptLatinWords.contains(cmd.key)) {
                        val next = (latinSelectionCounts[cmd.key] ?: 0) + 1
                        latinSelectionCounts[cmd.key] = next
                        if (next >= LATIN_PROMOTION_HITS) {
                            keptLatinWords.add(cmd.key)
                            dirty = dirty or DIRTY_LATIN
                        }
                    }
                }

                is Command.DemoteLatinSelection -> {
                    var changed = false
                    if (latinSelectionCounts.remove(cmd.key) != null) changed = true
                    if (keptLatinWords.remove(cmd.key)) {
                        dirty = dirty or DIRTY_LATIN
                        changed = true
                    }
                    if (changed && personalWords.isNotEmpty()) {
                        val iterator = personalWords.entries.iterator()
                        while (iterator.hasNext()) {
                            val entry = iterator.next().value
                            if (entry.word.equals(cmd.key, ignoreCase = true) &&
                                (entry.roman.isEmpty() || entry.roman.equals(cmd.key, ignoreCase = true))
                            ) {
                                iterator.remove()
                                dirty = dirty or DIRTY_PERSONAL
                            }
                        }
                    }
                }

                is Command.RecordRomanPick -> {
                    val existingBucket = romanOverrides[cmd.key]
                    val updated = HashMap<String, RomanPickEntry>((existingBucket?.size ?: 0) + 1)
                    var maxTs = 0L
                    if (existingBucket != null) {
                        for ((otherWord, otherEntry) in existingBucket) {
                            if (otherEntry.lastUsed > maxTs) maxTs = otherEntry.lastUsed
                            updated[otherWord] = if (otherWord != cmd.word && otherEntry.hits > MAX_COMPETITOR_HITS) {
                                otherEntry.copy(hits = MAX_COMPETITOR_HITS)
                            } else {
                                otherEntry
                            }
                        }
                    }
                    val now = maxOf(clock(), maxTs + 1L)
                    val nextHits = (updated[cmd.word]?.hits ?: 0) + 1
                    updated[cmd.word] = RomanPickEntry(word = cmd.word, hits = nextHits, lastUsed = now)
                    if (updated.size > MAX_OVERRIDES_PER_KEY) {
                        pruneBucket(updated, keepWord = cmd.word)
                    }
                    romanOverrides[cmd.key] = updated
                    if (romanOverrides.size > maxRomanOverrideKeys) {
                        pruneRomanOverrides(keepKey = cmd.key)
                    }
                    dirty = dirty or DIRTY_ROMAN_OVERRIDES
                }

                is Command.AddPersonalWord -> {
                    val existing = personalWords[cmd.word]
                    personalWords[cmd.word] = PersonalWord(
                        word = cmd.word,
                        roman = cmd.roman.ifEmpty { existing?.roman.orEmpty() },
                        hits = (existing?.hits ?: 0) + 1,
                        createdAt = existing?.createdAt ?: System.currentTimeMillis(),
                    )
                    wordCounts[cmd.word] = (wordCounts[cmd.word] ?: 0) + 1
                    dirty = dirty or DIRTY_PERSONAL or DIRTY_WORDS
                    val suppressedKey = normalizeSuppressedKey(cmd.word)
                    if (suppressedKey.isNotEmpty() && suppressedWords.remove(suppressedKey)) {
                        dirty = dirty or DIRTY_SUPPRESSED
                    }
                    if (wordCounts.size > MAX_LEARNED_WORDS) {
                        prune()
                        dirty = dirty or DIRTY_BIGRAMS or DIRTY_ROMAN_OVERRIDES or DIRTY_SUPPRESSED
                    }
                }

                is Command.RemovePersonalWord -> {
                    if (personalWords.remove(cmd.word) != null) {
                        dirty = dirty or DIRTY_PERSONAL
                    }
                    if (cmd.latinKey.isNotEmpty()) {
                        latinSelectionCounts.remove(cmd.latinKey)
                        if (keptLatinWords.remove(cmd.latinKey)) {
                            dirty = dirty or DIRTY_LATIN
                        }
                    }
                    if (romanOverrides.isNotEmpty()) {
                        val iterator = romanOverrides.entries.iterator()
                        while (iterator.hasNext()) {
                            val entry = iterator.next()
                            val bucket = entry.value
                            if (cmd.word in bucket) {
                                if (bucket.size == 1) {
                                    iterator.remove()
                                } else {
                                    val copy = HashMap(bucket)
                                    copy.remove(cmd.word)
                                    entry.setValue(copy)
                                }
                                dirty = dirty or DIRTY_ROMAN_OVERRIDES
                            }
                        }
                    }
                }

                is Command.ForgetWord -> {
                    fun matchesTarget(candidate: String): Boolean =
                        candidate == cmd.word || normalizeSuppressedKey(candidate) == cmd.suppressedKey

                    if (wordCounts.isNotEmpty()) {
                        val iterator = wordCounts.keys.iterator()
                        while (iterator.hasNext()) {
                            if (matchesTarget(iterator.next())) {
                                iterator.remove()
                                dirty = dirty or DIRTY_WORDS
                            }
                        }
                    }
                    if (personalWords.isNotEmpty()) {
                        val iterator = personalWords.keys.iterator()
                        while (iterator.hasNext()) {
                            if (matchesTarget(iterator.next())) {
                                iterator.remove()
                                dirty = dirty or DIRTY_PERSONAL
                            }
                        }
                    }
                    if (bigramsByFirst.isNotEmpty()) {
                        val iterator = bigramsByFirst.entries.iterator()
                        while (iterator.hasNext()) {
                            val entry = iterator.next()
                            if (matchesTarget(entry.key)) {
                                iterator.remove()
                                dirty = dirty or DIRTY_BIGRAMS
                                continue
                            }
                            val bucket = entry.value
                            var needsFilter = false
                            for (second in bucket.keys) {
                                if (matchesTarget(second)) {
                                    needsFilter = true
                                    break
                                }
                            }
                            if (needsFilter) {
                                val filtered = HashMap<String, Int>(bucket.size)
                                for ((k, v) in bucket) {
                                    if (!matchesTarget(k)) filtered[k] = v
                                }
                                if (filtered.isEmpty()) {
                                    iterator.remove()
                                } else {
                                    entry.setValue(filtered)
                                }
                                dirty = dirty or DIRTY_BIGRAMS
                            }
                        }
                    }
                    if (cmd.latinKey.isNotEmpty()) {
                        latinSelectionCounts.remove(cmd.latinKey)
                        if (keptLatinWords.remove(cmd.latinKey)) {
                            dirty = dirty or DIRTY_LATIN
                        }
                    }
                    if (romanOverrides.isNotEmpty()) {
                        val iterator = romanOverrides.entries.iterator()
                        while (iterator.hasNext()) {
                            val entry = iterator.next()
                            val bucket = entry.value
                            var needsFilter = false
                            for (word in bucket.keys) {
                                if (matchesTarget(word)) {
                                    needsFilter = true
                                    break
                                }
                            }
                            if (needsFilter) {
                                val copy = HashMap<String, RomanPickEntry>(bucket.size)
                                for ((k, v) in bucket) {
                                    if (!matchesTarget(k)) copy[k] = v
                                }
                                if (copy.isEmpty()) {
                                    iterator.remove()
                                } else {
                                    entry.setValue(copy)
                                }
                                dirty = dirty or DIRTY_ROMAN_OVERRIDES
                            }
                        }
                    }
                    if (cmd.suppressedKey.isNotEmpty()) {
                        // Refresh insertion order so most recently suppressed words survive capping.
                        val existed = suppressedWords.remove(cmd.suppressedKey)
                        suppressedWords.add(cmd.suppressedKey)
                        if (suppressedWords.size > MAX_SUPPRESSED_WORDS) {
                            trimSuppressedWords(MAX_SUPPRESSED_WORDS)
                        }
                        if (!existed) {
                            dirty = dirty or DIRTY_SUPPRESSED
                        }
                    }
                }

                Command.ClearLearning -> {
                    wordCounts.clear()
                    bigramsByFirst.clear()
                    personalWords.clear()
                    latinSelectionCounts.clear()
                    keptLatinWords.clear()
                    romanOverrides.clear()
                    suppressedWords.clear()
                    dirty = DIRTY_ALL
                }

                is Command.Restore -> {
                    val payload = cmd.payload
                    for (dto in payload.words) {
                        if (dto.word.isBlank()) continue
                        wordCounts[dto.word] = (wordCounts[dto.word] ?: 0) + dto.hits.coerceAtLeast(1)
                        dirty = dirty or DIRTY_WORDS
                        if (dto.personal && !personalWords.containsKey(dto.word)) {
                            personalWords[dto.word] = PersonalWord(dto.word, dto.roman, dto.hits, dto.createdAt)
                            dirty = dirty or DIRTY_PERSONAL
                        }
                    }
                    if (payload.bigrams.isNotEmpty()) {
                        val grouped = LinkedHashMap<String, HashMap<String, Int>>()
                        for (dto in payload.bigrams) {
                            if (dto.first.isBlank() || dto.second.isBlank()) continue
                            val bucket = grouped.getOrPut(dto.first) { HashMap(4) }
                            bucket[dto.second] = (bucket[dto.second] ?: 0) + dto.count
                        }
                        for ((first, restoredBucket) in grouped) {
                            val existing = bigramsByFirst[first]
                            val merged = if (existing == null) {
                                restoredBucket
                            } else {
                                HashMap<String, Int>(existing.size + restoredBucket.size).apply {
                                    putAll(existing)
                                    for ((k, v) in restoredBucket) {
                                        put(k, (this[k] ?: 0) + v)
                                    }
                                }
                            }
                            bigramsByFirst[first] = merged
                            dirty = dirty or DIRTY_BIGRAMS
                        }
                    }
                    for (rawLatin in payload.latinWords) {
                        val key = normalizeLatinKey(rawLatin)
                        if (key.isEmpty()) continue
                        keptLatinWords.add(key)
                        latinSelectionCounts[key] = maxOf(latinSelectionCounts[key] ?: 0, LATIN_PROMOTION_HITS)
                        dirty = dirty or DIRTY_LATIN
                    }
                    if (payload.romanOverrides.isNotEmpty()) {
                        val grouped = LinkedHashMap<String, HashMap<String, RomanPickEntry>>()
                        for (dto in payload.romanOverrides) {
                            val key = normalizeRomanKey(dto.roman)
                            val word = dto.word.trim()
                            if (key.isEmpty() || word.isEmpty() || !hasLetter(word) || word.equals(key, ignoreCase = true)) {
                                continue
                            }
                            val bucket = grouped.getOrPut(key) {
                                val existing = romanOverrides[key]
                                if (existing != null) HashMap(existing) else HashMap(4)
                            }
                            val hits = dto.hits.coerceAtLeast(1)
                            val lastUsed = dto.lastUsed.coerceAtLeast(0L)
                            val existing = bucket[word]
                            if (existing == null ||
                                hits > existing.hits ||
                                (hits == existing.hits && lastUsed > existing.lastUsed)
                            ) {
                                bucket[word] = RomanPickEntry(word = word, hits = hits, lastUsed = lastUsed)
                            }
                            if (bucket.size > MAX_OVERRIDES_PER_KEY) {
                                pruneBucket(bucket, keepWord = null)
                            }
                        }
                        for ((key, bucket) in grouped) {
                            romanOverrides[key] = bucket
                            dirty = dirty or DIRTY_ROMAN_OVERRIDES
                        }
                        if (romanOverrides.size > maxRomanOverrideKeys) {
                            pruneRomanOverrides(keepKey = null)
                        }
                    }
                    for (rawSuppressed in payload.suppressedWords) {
                        val key = normalizeSuppressedKey(rawSuppressed)
                        if (key.isEmpty()) continue
                        if (suppressedWords.add(key)) {
                            dirty = dirty or DIRTY_SUPPRESSED
                        }
                    }
                    if (suppressedWords.size > MAX_SUPPRESSED_WORDS) {
                        trimSuppressedWords(MAX_SUPPRESSED_WORDS)
                    }
                }

                is Command.Barrier -> {
                    // Handled directly in the receive loop.
                }
            }
            return dirty
        }

        try {
            for (first in commands) {
                var dirty = 0
                var hasUserMutation = false

                fun processOne(cmd: Command) {
                    if (cmd is Command.Barrier) {
                        if (dirty != 0) {
                            publishSnapshot(dirty, bumpVersion = hasUserMutation)
                            if (hasUserMutation) requestFlush()
                            dirty = 0
                            hasUserMutation = false
                        }
                        cmd.completed.complete(snapshotRef.get())
                    } else {
                        val cmdDirty = applyMutation(cmd)
                        if (cmdDirty != 0) {
                            dirty = dirty or cmdDirty
                            if (cmd !is Command.Restore) {
                                hasUserMutation = true
                            }
                        }
                    }
                }

                processOne(first)
                // Coalesce any commands already queued in the channel into a single snapshot publication.
                while (true) {
                    val next = commands.tryReceive().getOrNull() ?: break
                    processOne(next)
                }
                if (dirty != 0) {
                    publishSnapshot(dirty, bumpVersion = hasUserMutation)
                    if (hasUserMutation) requestFlush()
                }
            }
        } finally {
            while (true) {
                val cmd = commands.tryReceive().getOrNull() ?: break
                if (cmd is Command.Barrier) {
                    cmd.completed.complete(snapshotRef.get())
                }
            }
        }
    }

    private val restoreJob: kotlinx.coroutines.Job?

    init {
        if (storage != null) {
            restoreJob = scope.launch(ioDispatcher) { restore() }
            scope.launch(ioDispatcher) {
                for (ignored in flushRequests) {
                    delay(flushDebounceMs)
                    while (flushRequests.tryReceive().isSuccess) {
                        // Drain coalesced flush signals that arrived during the debounce window.
                    }
                    flush()
                }
            }
        } else {
            restoreJob = null
        }
    }

    internal suspend fun awaitRestore(): LearningSnapshot {
        restoreJob?.join()
        return awaitSnapshot()
    }

    // -----------------------------------------------------------------------
    // Recording (main thread, non-blocking enqueue)
    // -----------------------------------------------------------------------

    /**
     * Records a committed word asynchronously on the background actor.
     *
     * Automatically promotes the word to the personal dictionary when it reaches
     * [PROMOTION_HITS].
     */
    fun recordWord(word: String, roman: String = "") {
        if (word.isEmpty()) return
        commands.trySend(Command.RecordWord(word, roman))
    }

    /** Records that [second] directly followed [first] in committed text. */
    fun recordBigram(first: String, second: String) {
        if (first.isEmpty() || second.isEmpty()) return
        commands.trySend(Command.RecordBigram(first, second))
    }

    // -----------------------------------------------------------------------
    // Wait-free reads (immutable snapshot, zero locking)
    // -----------------------------------------------------------------------

    fun hitCount(word: String): Int = snapshotRef.get().wordCounts[word] ?: 0

    fun isPersonal(word: String): Boolean = snapshotRef.get().personalWords.containsKey(word)

    /**
     * Returns true when [word] has been explicitly forgotten/suppressed by the user.
     *
     * Wait-free and main-thread safe: returns immediately when no words are suppressed.
     */
    fun isSuppressed(word: String): Boolean {
        val snap = snapshotRef.get().suppressedWords
        if (snap.isEmpty() && pendingSuppressed.isEmpty()) return false
        val key = normalizeSuppressedKey(word)
        if (key.isEmpty()) return false
        return snap.contains(key) || pendingSuppressed.contains(key)
    }

    /**
     * Returns a read-only point-in-time snapshot of all promoted user-learned Latin words.
     * Wait-free and main-thread safe.
     */
    fun keptLatinWordsSnapshot(): Set<String> = snapshotRef.get().keptLatinWords

    /**
     * Returns true when [roman] has been promoted as a user-learned literal Latin word.
     *
     * Main-thread safe and allocation-light: returns immediately without allocating when
     * no Latin words have been promoted.
     */
    fun keepsLatin(roman: String): Boolean {
        val kept = snapshotRef.get().keptLatinWords
        if (kept.isEmpty() || roman.length < MIN_LATIN_LENGTH) return false
        val key = normalizeLatinKey(roman)
        if (key.isEmpty()) return false
        return kept.contains(key)
    }

    /**
     * Records an explicit tap on a literal Latin candidate chip for [roman].
     *
     * Promotes [roman] to kept Latin once it reaches [LATIN_PROMOTION_HITS] selections.
     */
    fun recordLatinSelection(roman: String) {
        val key = normalizeLatinKey(roman)
        if (key.isEmpty()) return
        commands.trySend(Command.RecordLatinSelection(key))
    }

    /**
     * Removes any learned Latin override for [roman] (e.g. when the user explicitly picks
     * a Devanagari candidate for that same roman key).
     */
    fun demoteLatinSelection(roman: String) {
        val key = normalizeLatinKey(roman)
        if (key.isEmpty()) return
        commands.trySend(Command.DemoteLatinSelection(key))
    }

    /**
     * Records an explicit suggestion-strip selection of [word] for the active [roman] buffer.
     *
     * Tracks hit counts and recency per normalized Romanized key while capping competing
     * entries at [MAX_COMPETITOR_HITS] so switching preference to a different candidate
     * overtakes an older override within two taps.
     */
    fun recordRomanPick(roman: String, word: String): Boolean {
        val key = normalizeRomanKey(roman)
        val trimmed = word.trim()
        if (key.isEmpty() || trimmed.isEmpty() || !hasLetter(trimmed) || trimmed.equals(key, ignoreCase = true)) {
            return false
        }
        commands.trySend(Command.RecordRomanPick(key, trimmed))
        return true
    }

    /**
     * Returns the highest-priority learned override word for [roman], or null when none exists.
     *
     * Ranks by hit count descending, breaking ties by most recent selection timestamp.
     */
    fun preferredRomanOverride(roman: String): String? {
        val overrides = snapshotRef.get().romanOverrides
        if (overrides.isEmpty() || roman.length < MIN_LATIN_LENGTH) return null
        val key = normalizeRomanKey(roman)
        if (key.isEmpty()) return null
        val bucket = overrides[key] ?: return null
        var best: RomanPickEntry? = null
        for (entry in bucket.values) {
            if (entry.hits < OVERRIDE_MIN_HITS) continue
            if (best == null ||
                entry.hits > best.hits ||
                (entry.hits == best.hits && entry.lastUsed > best.lastUsed)
            ) {
                best = entry
            }
        }
        return best?.word
    }

    internal fun romanOverrideKeyCount(): Int = snapshotRef.get().romanOverrides.size

    /**
     * Ranking bonus for a candidate word, derived from personal dictionary
     * membership and observed usage. Bounded so that a heavily used word cannot
     * swamp a much more frequent dictionary word.
     */
    fun personalBoost(word: String): Int {
        val snap = snapshotRef.get()
        val personal = snap.personalWords[word]
        if (personal != null) return PERSONAL_BASE + personal.hits * 4
        val hits = snap.wordCounts[word] ?: return 0
        return (hits * 3).coerceAtMost(MAX_LEARNED_BOOST)
    }

    /** Bigram score for `first -> second`, 0 when unseen. */
    fun bigramScore(first: String, second: String): Int =
        snapshotRef.get().bigramsByFirst[first]?.get(second) ?: 0

    /** Most likely successors of [first], best first. */
    fun nextWords(first: String, limit: Int): List<PersonalWord> {
        if (limit <= 0) return emptyList()
        val bucket = snapshotRef.get().bigramsByFirst[first] ?: return emptyList()
        if (bucket.isEmpty()) return emptyList()
        return bucket.entries.asSequence()
            .sortedByDescending { it.value }
            .take(limit)
            .map { (word, count) -> PersonalWord(word = word, hits = count) }
            .toList()
    }

    /** Learned words snapshot, most frequent first. */
    fun learnedWordsSnapshot(limit: Int): List<PersonalWord> {
        if (limit <= 0) return emptyList()
        return snapshotRef.get().wordCounts.entries.asSequence()
            .sortedByDescending { it.value }
            .take(limit)
            .map { PersonalWord(word = it.key, hits = it.value) }
            .toList()
    }
    // -----------------------------------------------------------------------
    // Personal dictionary
    // -----------------------------------------------------------------------

    fun addPersonalWord(word: String, roman: String = "") {
        val trimmed = word.trim()
        if (trimmed.isEmpty()) return
        val suppressedKey = normalizeSuppressedKey(trimmed)
        if (suppressedKey.isNotEmpty()) {
            pendingSuppressed.remove(suppressedKey)
        }
        commands.trySend(Command.AddPersonalWord(trimmed, roman.trim()))
    }

    fun removePersonalWord(word: String) {
        commands.trySend(Command.RemovePersonalWord(word, normalizeLatinKey(word)))
    }

    /**
     * Forgets all learned signals for [word] and suppresses it from future suggestions
     * without clearing other learned vocabulary.
     */
    fun forgetWord(word: String) {
        val trimmed = word.trim()
        val suppressedKey = normalizeSuppressedKey(trimmed)
        if (suppressedKey.isEmpty()) return
        pendingSuppressed.add(suppressedKey)
        commands.trySend(Command.ForgetWord(trimmed, suppressedKey, normalizeLatinKey(trimmed)))
    }

    /** Forgets everything learned and the personal dictionary. */
    fun clearLearning() {
        pendingSuppressed.clear()
        commands.trySend(Command.ClearLearning)
    }

    // -----------------------------------------------------------------------
    // Persistence
    // -----------------------------------------------------------------------

    private fun requestFlush() {
        flushRequests.trySend(Unit)
    }

    internal suspend fun awaitSnapshot(): LearningSnapshot {
        if (!actorJob.isActive) return snapshotRef.get()
        val deferred = CompletableDeferred<LearningSnapshot>()
        if (commands.trySend(Command.Barrier(deferred)).isFailure) {
            return snapshotRef.get()
        }
        val handle = actorJob.invokeOnCompletion { deferred.complete(snapshotRef.get()) }
        return try {
            deferred.await()
        } finally {
            handle.dispose()
        }
    }

    internal fun currentSnapshot(): LearningSnapshot = snapshotRef.get()

    suspend fun flush() = withContext(ioDispatcher) {
        flushMutex.withLock {
            val snapshot = awaitSnapshot()
            val store = storage ?: return@withContext
            if (snapshot.version == lastFlushedVersion) return@withContext
            val payload = buildPayload(snapshot)
            try {
                store.writePayload(KeyboardJson.encodeToString(LearningPayloadDto.serializer(), payload))
                lastFlushedVersion = snapshot.version
            } catch (error: Exception) {
                KeyboardLog.w("Learning persist failed: ${error.message}")
            }
        }
    }

    private fun buildPayload(snapshot: LearningSnapshot): LearningPayloadDto {
        val learned = snapshot.wordCounts.entries.asSequence()
            .sortedByDescending { it.value }
            .take(MAX_PERSISTED_LEARNED)
            .map { PersonalWordDto(word = it.key, hits = it.value, personal = false) }
            .toList()
        val curated = snapshot.personalWords.values.map {
            PersonalWordDto(it.word, it.roman, it.hits, it.createdAt, personal = true)
        }
        val pairs = ArrayList<BigramDto>(512)
        for ((first, bucket) in snapshot.bigramsByFirst) {
            for ((second, count) in bucket) {
                if (count >= MIN_PERSISTED_BIGRAM) pairs += BigramDto(first, second, count)
            }
        }
        val latin = snapshot.keptLatinWords.toList()
        val overrides = snapshot.romanOverrides.entries.asSequence()
            .flatMap { (roman, bucket) ->
                bucket.values.asSequence().map { entry ->
                    RomanPickOverrideDto(
                        roman = roman,
                        word = entry.word,
                        hits = entry.hits,
                        lastUsed = entry.lastUsed,
                    )
                }
            }
            .sortedWith(compareByDescending<RomanPickOverrideDto> { it.hits }.thenByDescending { it.lastUsed })
            .take(MAX_PERSISTED_OVERRIDES)
            .toList()
        return LearningPayloadDto(
            words = curated + learned,
            bigrams = pairs,
            latinWords = latin,
            romanOverrides = overrides,
            suppressedWords = snapshot.suppressedWords.take(MAX_SUPPRESSED_WORDS),
        )
    }

    internal suspend fun restore() = withContext(ioDispatcher) {
        val store = storage ?: return@withContext
        val payload = try {
            val raw = store.readPayload() ?: return@withContext
            KeyboardJson.decodeFromString(LearningPayloadDto.serializer(), raw)
        } catch (error: Exception) {
            KeyboardLog.w("Learning restore failed: ${error.message}")
            return@withContext
        }
        commands.trySend(Command.Restore(payload))
    }

    companion object {
        internal const val MAX_LEARNED_WORDS = 4_000
        internal const val MAX_BIGRAM_HEADS = 3_000
        internal const val MAX_PERSISTED_LEARNED = 2_500
        internal const val MAX_ROMAN_OVERRIDE_KEYS = 500
        internal const val MAX_OVERRIDES_PER_KEY = 4
        internal const val MAX_PERSISTED_OVERRIDES = 1_000
        internal const val MAX_SUPPRESSED_WORDS = 1_000
        internal const val OVERRIDE_MIN_HITS = 1
        internal const val MAX_COMPETITOR_HITS = 2
        internal const val MIN_PERSISTED_BIGRAM = 2
        internal const val KEEP_RATIO = 0.75f
        internal const val PERSONAL_BASE = 900
        internal const val MAX_LEARNED_BOOST = 600
        internal const val FLUSH_DEBOUNCE_MS = 1_500L
        internal const val PROMOTION_HITS = 2
        internal const val LATIN_PROMOTION_HITS = 2
        private const val MIN_LATIN_LENGTH = 2

        private const val DIRTY_WORDS = 1 shl 0
        private const val DIRTY_BIGRAMS = 1 shl 1
        private const val DIRTY_PERSONAL = 1 shl 2
        private const val DIRTY_LATIN = 1 shl 3
        private const val DIRTY_ROMAN_OVERRIDES = 1 shl 4
        private const val DIRTY_SUPPRESSED = 1 shl 5
        private const val DIRTY_ALL =
            DIRTY_WORDS or DIRTY_BIGRAMS or DIRTY_PERSONAL or DIRTY_LATIN or DIRTY_ROMAN_OVERRIDES or DIRTY_SUPPRESSED

        @OptIn(ExperimentalCoroutinesApi::class)
        private fun defaultActorDispatcher(): CoroutineDispatcher =
            Dispatchers.IO.limitedParallelism(1)

        internal fun normalizeRomanKey(roman: String): String = normalizeLatinKey(roman)

        internal fun normalizeSuppressedKey(word: String): String {
            val trimmed = word.trim()
            if (trimmed.isEmpty()) return ""
            return trimmed.lowercase(Locale.ROOT)
        }

        private fun hasLetter(text: String): Boolean {
            for (index in text.indices) {
                val c = text[index]
                if (c in 'a'..'z' || c in 'A'..'Z' || Devanagari.isDevanagariBlock(c)) return true
            }
            return false
        }

        internal fun normalizeLatinKey(roman: String): String {
            var start = 0
            var end = roman.length
            while (start < end && roman[start] <= ' ') start++
            while (end > start && (roman[end - 1] <= ' ' || roman[end - 1] == '\'')) end--
            val len = end - start
            if (len < MIN_LATIN_LENGTH) return ""
            var hasLetter = false
            val out = CharArray(len)
            for (i in 0 until len) {
                val c = roman[start + i]
                when {
                    c in 'a'..'z' -> {
                        hasLetter = true
                        out[i] = c
                    }
                    c in 'A'..'Z' -> {
                        hasLetter = true
                        out[i] = (c.code + 32).toChar()
                    }
                    c == '\'' -> out[i] = c
                    else -> return ""
                }
            }
            return if (hasLetter) String(out) else ""
        }

        @Volatile
        private var instance: LearningRepository? = null

        fun get(context: Context): LearningRepository {
            val existing = instance
            if (existing != null) return existing
            return synchronized(this) {
                instance ?: LearningRepository(context.applicationContext).also { instance = it }
            }
        }
    }
}
