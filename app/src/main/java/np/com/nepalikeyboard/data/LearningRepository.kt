package np.com.nepalikeyboard.data

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
 * Adaptive, entirely offline learning model.
 *
 * Two signals are maintained:
 *  - unigram counts: how often each Devanagari word was committed;
 *  - bigram counts: how often word B followed word A.
 *
 * Both feed the candidate ranking in [np.com.nepalikeyboard.engine.CandidateEngine].
 * Writes happen on the main thread (keystroke path) through `synchronized`
 * blocks and allocation-free `HashMap` updates; reads happen on
 * Dispatchers.Default from the candidate worker. Nothing here can block for
 * longer than a map lookup.
 *
 * Sensitive (password) fields never call into this class at all.
 */
class LearningRepository internal constructor(
    private val context: Context?,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxRomanOverrideKeys: Int = MAX_ROMAN_OVERRIDE_KEYS,
    private val readPayloadJson: (suspend () -> String?)? = null,
    private val writePayloadJson: (suspend (String) -> Unit)? = null,
) {
    constructor(
        context: Context?,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    ) : this(
        context = context,
        scope = scope,
        clock = System::currentTimeMillis,
        maxRomanOverrideKeys = MAX_ROMAN_OVERRIDE_KEYS,
        readPayloadJson = null,
        writePayloadJson = null,
    )

    internal data class RomanPickEntry(
        val word: String,
        val hits: Int,
        val lastUsed: Long,
    )

    private val lock = Any()
    private val wordCounts = HashMap<String, Int>(256)
    private val bigramsByFirst = HashMap<String, HashMap<String, Int>>(256)
    private val personalWords = LinkedHashMap<String, PersonalWord>(32)
    private val latinSelectionCounts = HashMap<String, Int>(32)
    private val keptLatinWords = HashSet<String>(32)
    private val romanOverrides = HashMap<String, HashMap<String, RomanPickEntry>>(64)

    @Volatile
    private var hasKeptLatinWords = false

    @Volatile
    private var hasRomanOverrides = false

    private val _personalState = MutableStateFlow<List<PersonalWord>>(emptyList())
    val personalState: StateFlow<List<PersonalWord>> = _personalState.asStateFlow()

    private val _learnedCountState = MutableStateFlow(0)
    val learnedCountState: StateFlow<Int> = _learnedCountState.asStateFlow()

    private val flushRequests = Channel<Unit>(Channel.CONFLATED)

    init {
        if (context != null) {
            scope.launch { restore() }
            scope.launch {
                for (ignored in flushRequests) {
                    delay(FLUSH_DEBOUNCE_MS)
                    flush()
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // Recording (main thread, allocation-light)
    // -----------------------------------------------------------------------

    /** Records a committed word. Returns the new hit count for that word. */
    fun recordWord(word: String): Int {
        if (word.isEmpty()) return 0
        val count: Int
        synchronized(lock) {
            count = (wordCounts[word] ?: 0) + 1
            wordCounts[word] = count
            if (wordCounts.size > MAX_LEARNED_WORDS) pruneLocked()
        }
        _learnedCountState.value = learnedCountLocked()
        requestFlush()
        return count
    }

    /** Records that [second] directly followed [first] in committed text. */
    fun recordBigram(first: String, second: String) {
        if (first.isEmpty() || second.isEmpty()) return
        synchronized(lock) {
            val bucket = bigramsByFirst.getOrPut(first) { HashMap(4) }
            val count = (bucket[second] ?: 0) + 1
            bucket[second] = count
            if (bigramsByFirst.size > MAX_BIGRAM_HEADS) {
                // Drop the least-connected head to stay bounded.
                val weakest = bigramsByFirst.minByOrNull { entry -> entry.value.values.sum() }
                if (weakest != null && weakest.key != first) bigramsByFirst.remove(weakest.key)
            }
        }
        requestFlush()
    }

    fun hitCount(word: String): Int = synchronized(lock) { wordCounts[word] ?: 0 }

    fun isPersonal(word: String): Boolean = synchronized(lock) { personalWords.containsKey(word) }

    /**
     * Returns true when [roman] has been promoted as a user-learned literal Latin word.
     *
     * Main-thread safe and allocation-light: returns immediately without allocating when
     * no Latin words have been promoted.
     */
    fun keepsLatin(roman: String): Boolean {
        if (!hasKeptLatinWords || roman.length < MIN_LATIN_LENGTH) return false
        val key = normalizeLatinKey(roman)
        if (key.isEmpty()) return false
        return synchronized(lock) { keptLatinWords.contains(key) }
    }

    /**
     * Records an explicit tap on a literal Latin candidate chip for [roman].
     *
     * Promotes [roman] to kept Latin once it reaches [LATIN_PROMOTION_HITS] selections.
     * Returns true when the word is promoted (now or previously).
     */
    fun recordLatinSelection(roman: String): Boolean {
        val key = normalizeLatinKey(roman)
        if (key.isEmpty()) return false
        var promotedNow = false
        val isKept: Boolean
        synchronized(lock) {
            if (keptLatinWords.contains(key)) {
                isKept = true
            } else {
                val next = (latinSelectionCounts[key] ?: 0) + 1
                latinSelectionCounts[key] = next
                if (next >= LATIN_PROMOTION_HITS) {
                    keptLatinWords.add(key)
                    hasKeptLatinWords = true
                    promotedNow = true
                    isKept = true
                } else {
                    isKept = false
                }
            }
        }
        if (promotedNow) requestFlush()
        return isKept
    }

    /**
     * Removes any learned Latin override for [roman] (e.g. when the user explicitly picks
     * a Devanagari candidate for that same roman key).
     */
    fun demoteLatinSelection(roman: String) {
        val key = normalizeLatinKey(roman)
        if (key.isEmpty()) return
        var changed = false
        var personalChanged = false
        synchronized(lock) {
            if (latinSelectionCounts.remove(key) != null) changed = true
            if (keptLatinWords.remove(key)) {
                hasKeptLatinWords = keptLatinWords.isNotEmpty()
                changed = true
            }
            if (changed && personalWords.isNotEmpty()) {
                val iterator = personalWords.entries.iterator()
                while (iterator.hasNext()) {
                    val entry = iterator.next().value
                    if (entry.word.equals(key, ignoreCase = true) &&
                        (entry.roman.isEmpty() || entry.roman.equals(key, ignoreCase = true))
                    ) {
                        iterator.remove()
                        personalChanged = true
                    }
                }
            }
        }
        if (personalChanged) publishPersonal()
        if (changed) requestFlush()
    }

    /**
     * Records an explicit suggestion-strip selection of [word] for the active [roman] buffer.
     *
     * Tracks hit counts and recency per normalized Romanized key while capping competing
     * entries at [MAX_COMPETITOR_HITS] so switching preference to a different candidate
     * overtakes an older override within two taps.
     */
    fun recordRomanPick(roman: String, word: String): Int {
        val key = normalizeRomanKey(roman)
        val trimmed = word.trim()
        if (key.isEmpty() || trimmed.isEmpty() || !hasLetter(trimmed) || trimmed.equals(key, ignoreCase = true)) {
            return 0
        }
        val nextHits: Int
        synchronized(lock) {
            val bucket = romanOverrides.getOrPut(key) { HashMap(4) }
            var maxTs = 0L
            for (entry in bucket.values) {
                if (entry.lastUsed > maxTs) maxTs = entry.lastUsed
            }
            val now = maxOf(clock(), maxTs + 1L)
            for ((otherWord, otherEntry) in bucket) {
                if (otherWord != trimmed && otherEntry.hits > MAX_COMPETITOR_HITS) {
                    bucket[otherWord] = otherEntry.copy(hits = MAX_COMPETITOR_HITS)
                }
            }
            val existing = bucket[trimmed]
            nextHits = (existing?.hits ?: 0) + 1
            bucket[trimmed] = RomanPickEntry(word = trimmed, hits = nextHits, lastUsed = now)
            if (bucket.size > MAX_OVERRIDES_PER_KEY) {
                pruneBucketLocked(bucket, keepWord = trimmed)
            }
            if (romanOverrides.size > maxRomanOverrideKeys) {
                pruneRomanOverridesLocked(keepKey = key)
            }
            hasRomanOverrides = romanOverrides.isNotEmpty()
        }
        requestFlush()
        return nextHits
    }

    /**
     * Returns the highest-priority learned override word for [roman], or null when none exists.
     *
     * Ranks by hit count descending, breaking ties by most recent selection timestamp.
     */
    fun preferredRomanOverride(roman: String): String? {
        if (!hasRomanOverrides || roman.length < MIN_LATIN_LENGTH) return null
        val key = normalizeRomanKey(roman)
        if (key.isEmpty()) return null
        return synchronized(lock) {
            val bucket = romanOverrides[key] ?: return@synchronized null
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
            best?.word
        }
    }

    internal fun romanOverrideKeyCount(): Int = synchronized(lock) { romanOverrides.size }

    /**
     * Ranking bonus for a candidate word, derived from personal dictionary
     * membership and observed usage. Bounded so that a heavily used word cannot
     * swamp a much more frequent dictionary word.
     */
    fun personalBoost(word: String): Int = synchronized(lock) {
        val personal = personalWords[word]
        if (personal != null) return@synchronized PERSONAL_BASE + personal.hits * 4
        val hits = wordCounts[word] ?: return@synchronized 0
        (hits * 3).coerceAtMost(MAX_LEARNED_BOOST)
    }

    /** Bigram score for `first -> second`, 0 when unseen. */
    fun bigramScore(first: String, second: String): Int = synchronized(lock) {
        bigramsByFirst[first]?.get(second) ?: 0
    }

    /** Most likely successors of [first], best first. */
    fun nextWords(first: String, limit: Int): List<PersonalWord> {
        val bucket = synchronized(lock) { bigramsByFirst[first]?.entries?.map { it.key to it.value } } ?: return emptyList()
        return bucket.asSequence()
            .sortedByDescending { it.second }
            .take(limit)
            .map { (word, count) -> PersonalWord(word = word, hits = count) }
            .toList()
    }

    /** Learned words ending with [suffixHint] are of no interest; kept for API symmetry. */
    fun learnedWordsSnapshot(limit: Int): List<PersonalWord> = synchronized(lock) {
        wordCounts.entries.asSequence()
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
        synchronized(lock) {
            val existing = personalWords[trimmed]
            personalWords[trimmed] = PersonalWord(
                word = trimmed,
                roman = roman.trim().ifEmpty { existing?.roman.orEmpty() },
                hits = (existing?.hits ?: 0) + 1,
                createdAt = existing?.createdAt ?: System.currentTimeMillis(),
            )
            wordCounts[trimmed] = (wordCounts[trimmed] ?: 0) + 1
        }
        publishPersonal()
        requestFlush()
    }

    fun removePersonalWord(word: String) {
        val latinKey = normalizeLatinKey(word)
        synchronized(lock) {
            personalWords.remove(word)
            if (latinKey.isNotEmpty()) {
                latinSelectionCounts.remove(latinKey)
                if (keptLatinWords.remove(latinKey)) {
                    hasKeptLatinWords = keptLatinWords.isNotEmpty()
                }
            }
            if (romanOverrides.isNotEmpty()) {
                val iterator = romanOverrides.entries.iterator()
                while (iterator.hasNext()) {
                    val bucket = iterator.next().value
                    bucket.remove(word)
                    if (bucket.isEmpty()) iterator.remove()
                }
                hasRomanOverrides = romanOverrides.isNotEmpty()
            }
        }
        publishPersonal()
        requestFlush()
    }

    /** Forgets everything learned and the personal dictionary. */
    fun clearLearning() {
        synchronized(lock) {
            wordCounts.clear()
            bigramsByFirst.clear()
            personalWords.clear()
            latinSelectionCounts.clear()
            keptLatinWords.clear()
            hasKeptLatinWords = false
            romanOverrides.clear()
            hasRomanOverrides = false
        }
        publishPersonal()
        _learnedCountState.value = 0
        requestFlush()
    }

    // -----------------------------------------------------------------------
    // Persistence
    // -----------------------------------------------------------------------

    private fun publishPersonal() {
        _personalState.value = synchronized(lock) {
            personalWords.values.sortedByDescending { it.hits }
        }
        _learnedCountState.value = learnedCountLocked()
    }

    private fun learnedCountLocked(): Int = synchronized(lock) { wordCounts.size }

    private fun requestFlush() {
        flushRequests.trySend(Unit)
    }

    suspend fun flush() = withContext(Dispatchers.IO) {
        val ctx = context
        val writer = writePayloadJson
        if (ctx == null && writer == null) return@withContext
        val payload = synchronized(lock) {
            val learned = wordCounts.entries.asSequence()
                .sortedByDescending { it.value }
                .take(MAX_PERSISTED_LEARNED)
                .map { PersonalWordDto(word = it.key, hits = it.value, personal = false) }
                .toList()
            val curated = personalWords.values.map { PersonalWordDto(it.word, it.roman, it.hits, it.createdAt, personal = true) }
            val pairs = ArrayList<BigramDto>(512)
            for ((first, bucket) in bigramsByFirst) {
                for ((second, count) in bucket) {
                    if (count >= MIN_PERSISTED_BIGRAM) pairs += BigramDto(first, second, count)
                }
            }
            val latin = keptLatinWords.toList()
            val overrides = romanOverrides.entries.asSequence()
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
            LearningPayloadDto(
                words = curated + learned,
                bigrams = pairs,
                latinWords = latin,
                romanOverrides = overrides,
            )
        }
        try {
            val encoded = KeyboardJson.encodeToString(LearningPayloadDto.serializer(), payload)
            if (writer != null) {
                writer(encoded)
            } else if (ctx != null) {
                ctx.learningDataStore.edit { prefs ->
                    prefs[PAYLOAD_KEY] = encoded
                }
            }
        } catch (error: Exception) {
            KeyboardLog.w("Learning persist failed: ${error.message}")
        }
    }

    internal suspend fun restore() = withContext(Dispatchers.IO) {
        val ctx = context
        val reader = readPayloadJson
        if (ctx == null && reader == null) return@withContext
        val payload = try {
            val raw = if (reader != null) {
                reader()
            } else {
                ctx!!.learningDataStore.data.first()[PAYLOAD_KEY]
            } ?: return@withContext
            KeyboardJson.decodeFromString(LearningPayloadDto.serializer(), raw)
        } catch (error: Exception) {
            KeyboardLog.w("Learning restore failed: ${error.message}")
            return@withContext
        }
        synchronized(lock) {
            for (dto in payload.words) {
                if (dto.word.isBlank()) continue
                wordCounts[dto.word] = dto.hits.coerceAtLeast(1)
                if (dto.personal) {
                    personalWords[dto.word] = PersonalWord(dto.word, dto.roman, dto.hits, dto.createdAt)
                }
            }
            for (dto in payload.bigrams) {
                if (dto.first.isBlank() || dto.second.isBlank()) continue
                bigramsByFirst.getOrPut(dto.first) { HashMap(4) }[dto.second] = dto.count
            }
            for (rawLatin in payload.latinWords) {
                val key = normalizeLatinKey(rawLatin)
                if (key.isEmpty()) continue
                keptLatinWords.add(key)
                latinSelectionCounts[key] = LATIN_PROMOTION_HITS
            }
            hasKeptLatinWords = keptLatinWords.isNotEmpty()
            for (dto in payload.romanOverrides) {
                val key = normalizeRomanKey(dto.roman)
                val word = dto.word.trim()
                if (key.isEmpty() || word.isEmpty() || !hasLetter(word) || word.equals(key, ignoreCase = true)) {
                    continue
                }
                val bucket = romanOverrides.getOrPut(key) { HashMap(4) }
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
                    pruneBucketLocked(bucket, keepWord = null)
                }
            }
            if (romanOverrides.size > maxRomanOverrideKeys) {
                pruneRomanOverridesLocked(keepKey = null)
            }
            hasRomanOverrides = romanOverrides.isNotEmpty()
        }
        publishPersonal()
    }

    /** Keeps the strongest [KEEP_RATIO] of learned words when the cap is hit. */
    private fun pruneLocked() {
        val survivors = wordCounts.entries
            .sortedByDescending { it.value }
            .take((MAX_LEARNED_WORDS * KEEP_RATIO).toInt())
            .map { it.key }
            .toHashSet()
        wordCounts.keys.retainAll(survivors)
        bigramsByFirst.keys.retainAll(survivors)
        for (bucket in bigramsByFirst.values) bucket.keys.retainAll(survivors)
        if (romanOverrides.size > maxRomanOverrideKeys) {
            pruneRomanOverridesLocked(keepKey = null)
        }
    }

    private fun pruneBucketLocked(bucket: HashMap<String, RomanPickEntry>, keepWord: String?) {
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

    private fun pruneRomanOverridesLocked(keepKey: String?) {
        val targetSize = (maxRomanOverrideKeys * KEEP_RATIO).toInt().coerceAtLeast(1)
        val rankedKeys = romanOverrides.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, HashMap<String, RomanPickEntry>>> { entry ->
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
        hasRomanOverrides = romanOverrides.isNotEmpty()
    }

    companion object {
        private const val MAX_LEARNED_WORDS = 4_000
        private const val MAX_BIGRAM_HEADS = 3_000
        private const val MAX_PERSISTED_LEARNED = 2_500
        private const val MAX_ROMAN_OVERRIDE_KEYS = 500
        private const val MAX_OVERRIDES_PER_KEY = 4
        private const val MAX_PERSISTED_OVERRIDES = 1_000
        private const val OVERRIDE_MIN_HITS = 1
        private const val MAX_COMPETITOR_HITS = 2
        private const val MIN_PERSISTED_BIGRAM = 2
        private const val KEEP_RATIO = 0.75f
        private const val PERSONAL_BASE = 900
        private const val MAX_LEARNED_BOOST = 600
        private const val FLUSH_DEBOUNCE_MS = 1_500L
        internal const val LATIN_PROMOTION_HITS = 2
        private const val MIN_LATIN_LENGTH = 2
        private val PAYLOAD_KEY = stringPreferencesKey("learning_json")

        internal fun normalizeRomanKey(roman: String): String = normalizeLatinKey(roman)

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
