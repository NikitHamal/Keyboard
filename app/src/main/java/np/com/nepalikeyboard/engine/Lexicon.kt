package np.com.nepalikeyboard.engine

import android.content.Context
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import np.com.nepalikeyboard.util.KeyboardLog
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One bundled dictionary entry. */
@Immutable
class LexiconEntry(
    val word: String,
    val roman: String,
    val frequency: Int,
    val altRoman: List<String> = emptyList(),
)

/**
 * Fully offline lexical model.
 *
 * Structure:
 *  - `entries`: the word list, indexed by payload id;
 *  - `romanTrie`: radix tree over roman keys  -> payload id (typing path);
 *  - `devanagariTrie`: radix tree over the words -> payload id (native path);
 *  - `frequencyIndex`: word -> frequency for O(1) scoring of arbitrary strings;
 *  - bigrams are held by [BiGramModel] in the same load pass.
 *
 * All four structures are built once, on `Dispatchers.Default`, and are
 * immutable afterwards; the candidate worker reads them without locking.
 */
class Lexicon private constructor(
    private val entries: Array<LexiconEntry>,
    private val romanTrie: CompactTrie,
    private val devanagariTrie: CompactTrie,
    private val frequencyIndex: HashMap<String, Int>,
    val bigrams: BiGramModel,
) {

    val size: Int get() = entries.size

    private val frequencyLookup = PayloadFrequencyLookup { entries[it].frequency }

    /**
     * Iterates all Romanized keys (primary [LexiconEntry.roman] and [LexiconEntry.altRoman], matching
     * the keys indexed in [romanTrie]) whose first and last ASCII letters match [startMask] and [endMask].
     */
    internal inline fun forEachRomanGlideCandidate(
        startMask: Int,
        endMask: Int,
        visitor: (romanKey: String, entry: LexiconEntry) -> Unit,
    ) {
        val count = entries.size
        for (i in 0 until count) {
            val entry = entries[i]
            if (matchesGlideMask(entry.roman, startMask, endMask)) {
                visitor(entry.roman, entry)
            }
            val alts = entry.altRoman
            for (j in 0 until alts.size) {
                val alt = alts[j]
                if (matchesGlideMask(alt, startMask, endMask)) {
                    visitor(alt, entry)
                }
            }
        }
    }

    internal fun matchesGlideMask(key: String, startMask: Int, endMask: Int): Boolean {
        if (key.length < 2) return false
        var firstIdx = -1
        for (i in 0 until key.length) {
            val c = key[i]
            if (c in 'a'..'z') {
                firstIdx = c - 'a'
                break
            }
        }
        if (firstIdx < 0 || (startMask and (1 shl firstIdx)) == 0) return false
        var lastIdx = -1
        for (i in key.length - 1 downTo 0) {
            val c = key[i]
            if (c in 'a'..'z') {
                lastIdx = c - 'a'
                break
            }
        }
        return lastIdx >= 0 && (endMask and (1 shl lastIdx)) != 0
    }

    // -----------------------------------------------------------------------
    // Lookups
    // -----------------------------------------------------------------------

    /**
     * Completions for a romanized prefix, best first. An exact match is always
     * ranked above its own descendants, because "nepal" should offer नेपाल
     * before नेपाली.
     */
    fun candidatesForRoman(prefix: CharSequence, limit: Int = DEFAULT_LIMIT): List<LexiconEntry> {
        if (prefix.isEmpty() || limit <= 0) return emptyList()
        val node = romanTrie.walk(prefix)
        if (node == CompactTrie.NONE) return emptyList()
        return romanTrie.collectCompletions(
            startNode = node,
            limit = limit,
            maxDepth = MAX_KEY_LENGTH,
            exactMatchBonus = EXACT_MATCH_BONUS,
            traversalBudget = TRAVERSAL_BUDGET,
            frequencyLookup = frequencyLookup,
        ).mapToList { entries[it] }
    }

    /** Completions for a Devanagari prefix (native layout path). */
    fun candidatesForDevanagari(prefix: CharSequence, limit: Int = DEFAULT_LIMIT): List<LexiconEntry> {
        if (prefix.isEmpty() || limit <= 0) return emptyList()
        val node = devanagariTrie.walk(prefix)
        if (node == CompactTrie.NONE) return emptyList()
        return devanagariTrie.collectCompletions(
            startNode = node,
            limit = limit,
            maxDepth = MAX_KEY_LENGTH,
            exactMatchBonus = EXACT_MATCH_BONUS,
            traversalBudget = TRAVERSAL_BUDGET,
            frequencyLookup = frequencyLookup,
        ).mapToList { entries[it] }
    }

    /** Exact roman key lookup, used by auto-correct. */
    fun entryForRoman(key: String): LexiconEntry? {
        val node = romanTrie.walk(key)
        if (node == CompactTrie.NONE) return null
        val payload = romanTrie.payloadOf(node)
        return if (payload == CompactTrie.NONE) null else entries[payload]
    }

    /** Exact Devanagari lookup, used to label bigram predictions. */
    fun entryForWord(word: String): LexiconEntry? {
        val node = devanagariTrie.walk(word)
        if (node == CompactTrie.NONE) return null
        val payload = devanagariTrie.payloadOf(node)
        return if (payload == CompactTrie.NONE) null else entries[payload]
    }

    fun frequencyOf(word: String): Int = frequencyIndex[word] ?: 0

    fun isKnownWord(word: String): Boolean = frequencyIndex.containsKey(word)

    /** Highest-frequency words, used as a cold-start prediction list. */
    fun topWords(limit: Int): List<LexiconEntry> = entries.asSequence()
        .sortedByDescending { it.frequency }
        .take(limit)
        .toList()

    // -----------------------------------------------------------------------
    // Asset loading
    // -----------------------------------------------------------------------

    @Serializable
    internal data class LexiconWordDto(
        /** Devanagari word. */
        val w: String,
        /** Primary roman key. */
        val k: String,
        /** Relative frequency (rank-derived, 1..100000). */
        val f: Int,
        /** Optional alternative roman spellings that map to the same word. */
        val alts: List<String> = emptyList(),
    )

    @Serializable
    internal data class LexiconBigramDto(
        val a: String,
        val b: String,
        val f: Int,
    )

    @Serializable
    internal data class LexiconAssetDto(
        val version: Int = 1,
        val source: String = "",
        val words: List<LexiconWordDto> = emptyList(),
        val bigrams: List<LexiconBigramDto> = emptyList(),
    )

    companion object {
        const val ASSET_PATH = "lexicon/nepali_lexicon.json"

        private const val DEFAULT_LIMIT = 8
        private const val EXACT_MATCH_BONUS = 4_000
        private const val TRAVERSAL_BUDGET = 4_000
        private const val MAX_KEY_LENGTH = 16

        private val assetJson: Json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
        }

        /**
         * Parses the bundled asset and builds every index. Must be called on a
         * background dispatcher: the JSON parse plus trie construction happens
         * once per process, and the result is cached by
         * [np.com.nepalikeyboard.ime.ImeRuntime].
         */
        suspend fun load(context: Context): Lexicon = withContext(Dispatchers.Default) {
            val startedAt = android.os.SystemClock.elapsedRealtime()
            val asset = try {
                val text = context.assets.open(ASSET_PATH).bufferedReader().use { it.readText() }
                assetJson.decodeFromString(LexiconAssetDto.serializer(), text)
            } catch (error: Exception) {
                KeyboardLog.e("Lexicon asset missing or corrupt: ${error.message}")
                LexiconAssetDto()
            }
            build(asset).also { lexicon ->
                KeyboardLog.d(
                    "Lexicon ready: ${lexicon.size} words in " +
                        "${android.os.SystemClock.elapsedRealtime() - startedAt} ms",
                )
            }
        }

        /** Synchronous builder, exposed for unit tests and the sandbox. */
        internal fun build(asset: LexiconAssetDto): Lexicon {
            val entryList = ArrayList<LexiconEntry>(asset.words.size)
            val romanKeys = LinkedHashMap<String, Int>(asset.words.size * 2)
            val devanagariKeys = LinkedHashMap<String, Int>(asset.words.size)
            val frequencyIndex = HashMap<String, Int>(asset.words.size * 2)

            for (dto in asset.words) {
                val word = dto.w.trim()
                val roman = dto.k.trim().lowercase()
                if (word.isEmpty() || roman.isEmpty()) continue
                if (!CompactTrie.isAsciiKey(roman)) continue
                val alts = dto.alts.asSequence()
                    .map { it.trim().lowercase() }
                    .filter { it.isNotEmpty() && CompactTrie.isAsciiKey(it) && it != roman }
                    .distinct()
                    .toList()
                val index = entryList.size
                entryList += LexiconEntry(
                    word = word,
                    roman = roman,
                    frequency = dto.f.coerceAtLeast(1),
                    altRoman = alts,
                )
                if (!romanKeys.containsKey(roman)) romanKeys[roman] = index
                for (alt in alts) {
                    if (!romanKeys.containsKey(alt)) romanKeys[alt] = index
                }
                if (!devanagariKeys.containsKey(word)) devanagariKeys[word] = index
                // Keep the strongest frequency if a word is declared twice.
                val existing = frequencyIndex[word]
                if (existing == null || existing < dto.f) frequencyIndex[word] = dto.f.coerceAtLeast(1)
            }

            val romanBuilder = CompactTrieBuilder(romanKeys.size)
            for ((key, payload) in romanKeys) romanBuilder.insert(key, payload)

            val devanagariBuilder = CompactTrieBuilder(devanagariKeys.size)
            for ((key, payload) in devanagariKeys) devanagariBuilder.insert(key, payload)

            val bigramTable = HashMap<String, HashMap<String, Int>>(asset.bigrams.size)
            for (dto in asset.bigrams) {
                val first = dto.a.trim()
                val second = dto.b.trim()
                if (first.isEmpty() || second.isEmpty()) continue
                bigramTable.getOrPut(first) { HashMap(4) }[second] = dto.f.coerceAtLeast(1)
            }

            return Lexicon(
                entries = entryList.toTypedArray(),
                romanTrie = romanBuilder.build(),
                devanagariTrie = devanagariBuilder.build(),
                frequencyIndex = frequencyIndex,
                bigrams = BiGramModel(bigramTable),
            )
        }
    }
}
