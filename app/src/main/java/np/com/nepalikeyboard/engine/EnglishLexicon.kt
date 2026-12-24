package np.com.nepalikeyboard.engine

import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import np.com.nepalikeyboard.util.KeyboardLog

/**
 * Offline, read-only English lexicon backed by a flat primitive-array [CompactTrie].
 *
 * Built once off the main thread by [np.com.nepalikeyboard.ime.ImeRuntime.ensureEnglishLexicon]
 * and read lock-free by [CandidateEngine] and [np.com.nepalikeyboard.ime.KeyboardController].
 */
class EnglishLexicon private constructor(
    private val words: Array<String>,
    private val frequencies: IntArray,
    private val trie: CompactTrie,
) {

    /** A frequency-ranked English dictionary entry. */
    data class Entry(
        val word: String,
        val frequency: Int,
    )

    /** A bounded edit-distance spelling correction. */
    data class Correction(
        val word: String,
        val frequency: Int,
        val distance: Int,
        val score: Int,
    )

    val size: Int get() = words.size

    fun isKnownWord(word: String): Boolean {
        if (word.isEmpty()) return false
        val lower = asciiLowercase(word)
        val node = trie.walk(lower)
        return node != CompactTrie.NONE && trie.payloadOf(node) != CompactTrie.NONE
    }

    fun frequencyOf(word: String): Int {
        if (word.isEmpty()) return 0
        val lower = asciiLowercase(word)
        val node = trie.walk(lower)
        if (node == CompactTrie.NONE) return 0
        val payload = trie.payloadOf(node)
        return if (payload == CompactTrie.NONE) 0 else frequencies[payload]
    }

    /**
     * Frequency-ranked prefix completions for [prefix], best first.
     * An exact match is prioritized above its longer descendants.
     */
    fun prefixCompletions(prefix: CharSequence, limit: Int = DEFAULT_LIMIT): List<Entry> {
        if (prefix.isEmpty() || limit <= 0 || words.isEmpty()) return emptyList()
        val lower = asciiLowercase(prefix)
        val node = trie.walk(lower)
        if (node == CompactTrie.NONE) return emptyList()
        val collector = RankedCollector(limit)
        val exactPayload = trie.payloadOf(node)
        if (exactPayload != CompactTrie.NONE) {
            collector.offer(exactPayload, frequencies[exactPayload] + EXACT_MATCH_BONUS)
        }
        collectCompletions(node, 0, collector, intArrayOf(PREFIX_TRAVERSAL_BUDGET))
        return collector.toEntries(words, frequencies)
    }

    /**
     * Bounded Damerau-Levenshtein (insertions, deletions, substitutions, and adjacent
     * transpositions) search over [trie].
     *
     * Short words (<= 3 chars) are capped at distance 1 to avoid noisy over-correction;
     * 4+ char words allow up to [maxDistance] (capped at 2).
     */
    fun fuzzyCorrections(
        query: String,
        maxDistance: Int = MAX_EDIT_DISTANCE,
        limit: Int = DEFAULT_LIMIT,
    ): List<Correction> {
        if (query.length < MIN_FUZZY_LENGTH || limit <= 0 || words.isEmpty()) return emptyList()
        val lower = asciiLowercase(query)
        val effectiveMax = minOf(maxDistance, if (lower.length <= 3) 1 else MAX_EDIT_DISTANCE)
        if (effectiveMax <= 0) return emptyList()

        val m = lower.length
        val maxDepth = minOf(MAX_KEY_LENGTH, m + effectiveMax)
        val collector = CorrectionCollector(limit)
        val budget = intArrayOf(FUZZY_TRAVERSAL_BUDGET)

        // Pre-allocate DP rows by depth to keep traversal allocations minimal.
        val rows = Array(maxDepth + 1) { IntArray(m + 1) }
        for (j in 0..m) rows[0][j] = j

        val rootStart = trie.childStart[CompactTrie.ROOT]
        val rootEnd = rootStart + trie.childCount[CompactTrie.ROOT]
        for (idx in rootStart until rootEnd) {
            if (budget[0] <= 0) break
            val ch = trie.childChars[idx]
            val childNode = trie.childNodes[idx]
            searchFuzzy(
                node = childNode,
                ch = ch,
                parentChar = '\u0000',
                depth = 1,
                firstCharMatches = ch == lower[0],
                query = lower,
                maxDistance = effectiveMax,
                maxDepth = maxDepth,
                rows = rows,
                collector = collector,
                budget = budget,
            )
        }
        return collector.toCorrections(words, frequencies)
    }

    /**
     * Returns the best single autocorrect target for an unknown [rawWord], preserving
     * its original capitalization, or null when no confident correction exists.
     */
    fun bestAutoCorrection(rawWord: String): String? {
        if (rawWord.length < MIN_FUZZY_LENGTH || words.isEmpty()) return null
        val lower = asciiLowercase(rawWord)
        if (isKnownWord(lower)) return null
        val best = fuzzyCorrections(lower, maxDistance = MAX_EDIT_DISTANCE, limit = 1).firstOrNull()
            ?: return null
        return applyCase(rawWord, best.word)
    }

    // -----------------------------------------------------------------------
    // Internal trie traversal
    // -----------------------------------------------------------------------

    private fun collectCompletions(
        node: Int,
        depth: Int,
        collector: RankedCollector,
        budget: IntArray,
    ) {
        if (budget[0] <= 0 || depth > MAX_KEY_LENGTH) return
        val payload = trie.terminalPayload[node]
        if (payload != CompactTrie.NONE) {
            collector.offer(payload, frequencies[payload])
        }
        val start = trie.childStart[node]
        val end = start + trie.childCount[node]
        var index = start
        while (index < end) {
            budget[0]--
            if (budget[0] <= 0) return
            collectCompletions(trie.childNodes[index], depth + 1, collector, budget)
            index++
        }
    }

    private fun searchFuzzy(
        node: Int,
        ch: Char,
        parentChar: Char,
        depth: Int,
        firstCharMatches: Boolean,
        query: String,
        maxDistance: Int,
        maxDepth: Int,
        rows: Array<IntArray>,
        collector: CorrectionCollector,
        budget: IntArray,
    ) {
        budget[0]--
        if (budget[0] <= 0) return

        val m = query.length
        val prevRow = rows[depth - 1]
        val curRow = rows[depth]
        val prevPrevRow = if (depth >= 2) rows[depth - 2] else null

        curRow[0] = depth
        var rowMin = depth
        for (j in 1..m) {
            val cost = if (ch == query[j - 1]) 0 else 1
            var best = minOf(
                curRow[j - 1] + 1,       // insertion in query (deletion from word)
                prevRow[j] + 1,          // deletion from query (insertion in word)
                prevRow[j - 1] + cost,   // substitution
            )
            // Adjacent transposition (Damerau-Levenshtein)
            if (prevPrevRow != null &&
                j >= 2 &&
                ch == query[j - 2] &&
                parentChar == query[j - 1]
            ) {
                val trans = prevPrevRow[j - 2] + 1
                if (trans < best) best = trans
            }
            curRow[j] = best
            if (best < rowMin) rowMin = best
        }

        val dist = curRow[m]
        if (dist in 1..maxDistance) {
            val payload = trie.terminalPayload[node]
            if (payload != CompactTrie.NONE) {
                val score = scoreCorrection(
                    frequency = frequencies[payload],
                    distance = dist,
                    firstCharMatches = firstCharMatches,
                    lengthDelta = kotlin.math.abs(depth - m),
                )
                collector.offer(payload, dist, score)
            }
        }

        if (rowMin > maxDistance || depth >= maxDepth) return

        val start = trie.childStart[node]
        val end = start + trie.childCount[node]
        var index = start
        while (index < end) {
            if (budget[0] <= 0) return
            searchFuzzy(
                node = trie.childNodes[index],
                ch = trie.childChars[index],
                parentChar = ch,
                depth = depth + 1,
                firstCharMatches = firstCharMatches,
                query = query,
                maxDistance = maxDistance,
                maxDepth = maxDepth,
                rows = rows,
                collector = collector,
                budget = budget,
            )
            index++
        }
    }

    private fun scoreCorrection(
        frequency: Int,
        distance: Int,
        firstCharMatches: Boolean,
        lengthDelta: Int,
    ): Int {
        val distanceBase = when (distance) {
            1 -> DIST_1_BASE
            2 -> DIST_2_BASE
            else -> 0
        }
        val freqScore = if (frequency <= 0) 0 else (Math.log(frequency.toDouble() + 1.0) * FREQ_SCALE).toInt()
        val firstBonus = if (firstCharMatches) FIRST_CHAR_BONUS else 0
        val lengthPenalty = lengthDelta * LENGTH_DELTA_PENALTY
        return distanceBase + freqScore + firstBonus - lengthPenalty
    }

    private class RankedCollector(private val capacity: Int) {
        private val payloads = IntArray(capacity) { CompactTrie.NONE }
        private val scores = IntArray(capacity)
        private var size = 0

        fun offer(payload: Int, score: Int) {
            if (payload == CompactTrie.NONE) return
            for (index in 0 until size) {
                if (payloads[index] == payload) return
            }
            if (size == capacity && score <= scores[capacity - 1]) return
            var insertAt = size
            for (index in 0 until size) {
                if (score > scores[index]) {
                    insertAt = index
                    break
                }
            }
            if (insertAt >= capacity) return
            var cursor = if (size < capacity) size else capacity - 1
            while (cursor > insertAt) {
                payloads[cursor] = payloads[cursor - 1]
                scores[cursor] = scores[cursor - 1]
                cursor--
            }
            payloads[insertAt] = payload
            scores[insertAt] = score
            if (size < capacity) size++
        }

        fun toEntries(words: Array<String>, frequencies: IntArray): List<Entry> {
            if (size == 0) return emptyList()
            val result = ArrayList<Entry>(size)
            for (index in 0 until size) {
                val payload = payloads[index]
                if (payload != CompactTrie.NONE) {
                    result += Entry(words[payload], frequencies[payload])
                }
            }
            return result
        }
    }

    private class CorrectionCollector(private val capacity: Int) {
        private val payloads = IntArray(capacity) { CompactTrie.NONE }
        private val distances = IntArray(capacity)
        private val scores = IntArray(capacity)
        private var size = 0

        fun offer(payload: Int, distance: Int, score: Int) {
            if (payload == CompactTrie.NONE) return
            for (index in 0 until size) {
                if (payloads[index] == payload) {
                    if (score <= scores[index]) return
                    // Remove old slot and re-insert in sorted order.
                    for (j in index until size - 1) {
                        payloads[j] = payloads[j + 1]
                        distances[j] = distances[j + 1]
                        scores[j] = scores[j + 1]
                    }
                    size--
                    break
                }
            }
            if (size == capacity && score <= scores[capacity - 1]) return
            var insertAt = size
            for (index in 0 until size) {
                if (score > scores[index]) {
                    insertAt = index
                    break
                }
            }
            if (insertAt >= capacity) return
            var cursor = if (size < capacity) size else capacity - 1
            while (cursor > insertAt) {
                payloads[cursor] = payloads[cursor - 1]
                distances[cursor] = distances[cursor - 1]
                scores[cursor] = scores[cursor - 1]
                cursor--
            }
            payloads[insertAt] = payload
            distances[insertAt] = distance
            scores[insertAt] = score
            if (size < capacity) size++
        }

        fun toCorrections(words: Array<String>, frequencies: IntArray): List<Correction> {
            if (size == 0) return emptyList()
            val result = ArrayList<Correction>(size)
            for (index in 0 until size) {
                val payload = payloads[index]
                if (payload != CompactTrie.NONE) {
                    result += Correction(
                        word = words[payload],
                        frequency = frequencies[payload],
                        distance = distances[index],
                        score = scores[index],
                    )
                }
            }
            return result
        }
    }

    companion object {
        const val ASSET_PATH = "lexicon/english_lexicon.tsv"

        private const val DEFAULT_LIMIT = 8
        private const val MIN_FUZZY_LENGTH = 2
        private const val MAX_EDIT_DISTANCE = 2
        private const val MAX_KEY_LENGTH = 24
        private const val EXACT_MATCH_BONUS = 4_000
        private const val PREFIX_TRAVERSAL_BUDGET = 4_000
        private const val FUZZY_TRAVERSAL_BUDGET = 12_000
        private const val DIST_1_BASE = 20_000
        private const val DIST_2_BASE = 8_000
        private const val FREQ_SCALE = 800.0
        private const val FIRST_CHAR_BONUS = 450
        private const val LENGTH_DELTA_PENALTY = 150

        /**
         * Parses the bundled English TSV asset and builds the read-only [CompactTrie]
         * on [Dispatchers.Default]. Never throws: returns an empty lexicon on error.
         */
        suspend fun load(context: Context): EnglishLexicon = withContext(Dispatchers.Default) {
            val startedAt = android.os.SystemClock.elapsedRealtime()
            try {
                context.assets.open(ASSET_PATH).use { stream ->
                    BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                        parseTsv(reader)
                    }
                }.also { lexicon ->
                    KeyboardLog.d(
                        "English lexicon ready: ${lexicon.size} words in " +
                            "${android.os.SystemClock.elapsedRealtime() - startedAt} ms",
                    )
                }
            } catch (error: Exception) {
                KeyboardLog.e("English lexicon asset missing or corrupt: ${error.message}")
                build(emptyList())
            }
        }

        /** Parses `word<TAB>frequency` lines into an [EnglishLexicon]. Exposed for JVM tests. */
        internal fun parseTsv(reader: BufferedReader): EnglishLexicon {
            val entries = ArrayList<Pair<String, Int>>(8_500)
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty() || line[0] == '#') continue
                val tab = line.indexOf('\t')
                if (tab <= 0 || tab >= line.length - 1) continue
                val word = line.substring(0, tab).trim()
                val freq = line.substring(tab + 1).trim().toIntOrNull() ?: continue
                if (word.isNotEmpty() && freq > 0) {
                    entries += word to freq
                }
            }
            return build(entries)
        }

        /** Synchronous builder for unit tests and asset parsing. */
        internal fun build(entries: List<Pair<String, Int>>): EnglishLexicon {
            val dedup = LinkedHashMap<String, Int>(entries.size)
            for ((rawWord, rawFreq) in entries) {
                val word = asciiLowercase(rawWord.trim())
                if (word.isEmpty() || word.length > MAX_KEY_LENGTH || !isValidKey(word)) continue
                val freq = rawFreq.coerceAtLeast(1)
                val existing = dedup[word]
                if (existing == null || freq > existing) {
                    dedup[word] = freq
                }
            }
            val count = dedup.size
            val words = Array(count) { "" }
            val frequencies = IntArray(count)
            val builder = CompactTrieBuilder(count.coerceAtLeast(16))
            var idx = 0
            for ((word, freq) in dedup) {
                words[idx] = word
                frequencies[idx] = freq
                builder.insert(word, idx)
                idx++
            }
            return EnglishLexicon(
                words = words,
                frequencies = frequencies,
                trie = builder.build(),
            )
        }

        /**
         * Preserves original capitalization pattern of [source] onto [target]:
         * - ALL CAPS (when [source] has >= 2 letters and all letters are uppercase): `TEH` -> `THE`
         * - Title Case (first char uppercase, e.g. `Teh`, `Recieve`, or single capital `H`): `Teh` -> `The`, `H` -> `Hello`
         * - Otherwise returns [target] unchanged.
         */
        fun applyCase(source: String, target: String): String {
            if (source.isEmpty() || target.isEmpty()) return target
            var letterCount = 0
            var upperCount = 0
            var firstLetterUpper = false
            for (index in source.indices) {
                val c = source[index]
                if (c in 'A'..'Z') {
                    if (letterCount == 0) firstLetterUpper = true
                    letterCount++
                    upperCount++
                } else if (c in 'a'..'z') {
                    letterCount++
                }
            }
            if (letterCount == 0) return target
            if (letterCount >= 2 && upperCount == letterCount) {
                return asciiUppercase(target)
            }
            if (firstLetterUpper && (upperCount == 1 || letterCount == 1)) {
                val first = target[0]
                return if (first in 'a'..'z') {
                    (first - 32) + target.substring(1)
                } else {
                    target
                }
            }
            return target
        }

        internal fun asciiLowercase(text: CharSequence): String {
            var needsChange = false
            for (i in text.indices) {
                val c = text[i]
                if (c in 'A'..'Z') {
                    needsChange = true
                    break
                }
            }
            if (!needsChange) return text.toString()
            val chars = CharArray(text.length)
            for (i in text.indices) {
                val c = text[i]
                chars[i] = if (c in 'A'..'Z') (c.code + 32).toChar() else c
            }
            return String(chars)
        }

        private fun asciiUppercase(text: String): String {
            val chars = CharArray(text.length)
            for (i in text.indices) {
                val c = text[i]
                chars[i] = if (c in 'a'..'z') (c.code - 32).toChar() else c
            }
            return String(chars)
        }

        private fun isValidKey(key: String): Boolean {
            for (i in key.indices) {
                val c = key[i]
                if (c !in 'a'..'z' && c != '\'') return false
            }
            return true
        }
    }
}
