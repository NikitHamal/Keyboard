package np.com.nepalikeyboard.asr

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.FloatBuffer

/**
 * SentencePiece vocabulary loaded from `assets/asr/tokenizer.json`.
 */
@Serializable
data class AsrTokenizerConfig(
    val blank: Int = 0,
    @SerialName("vocab_size") val vocabSize: Int = 512,
    val pieces: List<String>,
)

/**
 * Deterministic Nepali word-boundary post-processing rules loaded from
 * `assets/asr/boundary-rules.v1.json`.
 */
@Serializable
data class BoundaryRulesConfig(
    @SerialName("schema_version") val schemaVersion: String = "boundary-rules.v1",
    @SerialName("postpositions_attach") val postpositionsAttach: List<String> = emptyList(),
    @SerialName("postpositions_contextual") val postpositionsContextual: List<String> = emptyList(),
    @SerialName("no_attach_prev") val noAttachPrev: List<String> = emptyList(),
    @SerialName("aux_bare_chha_stems") val auxBareChhaStems: List<String> = emptyList(),
    @SerialName("keep_merged_aux") val keepMergedAux: List<String> = emptyList(),
    @SerialName("keep_split_postposition_pairs") val keepSplitPostpositionPairs: List<String> = emptyList(),
    @SerialName("merge_pairs") val mergePairs: List<String> = emptyList(),
)

/**
 * Compiled O(1)-lookup Nepali word-boundary rules.
 */
class CompiledBoundaryRules(config: BoundaryRulesConfig) {
    val schemaVersion: String = config.schemaVersion
    val postpositionsAttach: Set<String> = config.postpositionsAttach.toHashSet()
    val postpositionsContextual: Set<String> = config.postpositionsContextual.toHashSet()
    val noAttachPrev: Set<String> = config.noAttachPrev.toHashSet()
    val auxBareChhaStems: Set<String> = config.auxBareChhaStems.toHashSet()
    val keepMergedAux: Set<String> = config.keepMergedAux.toHashSet()
    val keepSplitPost: Set<String> = config.keepSplitPostpositionPairs.toHashSet()
    val mergePairs: Set<String> = config.mergePairs.toHashSet()

    companion object {
        val EMPTY = CompiledBoundaryRules(BoundaryRulesConfig())

        private val json = Json { ignoreUnknownKeys = true }

        fun parseJson(raw: String): CompiledBoundaryRules =
            CompiledBoundaryRules(json.decodeFromString(BoundaryRulesConfig.serializer(), raw))
    }
}

/**
 * Exact Kotlin port of `js/boundary.js` `postprocessBoundaries()`.
 * Splits mistakenly merged Nepali verbal auxiliaries (`पर्नेछ`, `नुपर्ने`, `<stem>छ`)
 * and attaches standalone Nepali postpositions / merges high-confidence compounds.
 */
object BoundaryPostprocessor {
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val DEVA_WORD_REGEX = Regex("^[\u0900-\u0963\u0971-\u097F]+$")
    private const val PARNECHHA = "पर्नेछ"
    private const val NUPARNE = "नुपर्ने"
    private const val PARNE = "पर्ने"
    private const val CHHA = "छ"

    fun isDevaWord(word: String): Boolean = word.isNotEmpty() && DEVA_WORD_REGEX.matches(word)

    fun postprocess(text: String, rules: CompiledBoundaryRules = CompiledBoundaryRules.EMPTY): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        val words = trimmed.split(WHITESPACE_REGEX)

        // Pass 1: Split mistakenly merged auxiliary/verbal sequences (1-to-3 and 1-to-2).
        val expanded = ArrayList<String>(words.size + 4)
        for (w in words) {
            when {
                w.endsWith(PARNECHHA) && w.length > PARNECHHA.length + 1 && w !in rules.keepMergedAux -> {
                    val stemLen = w.length - PARNECHHA.length
                    expanded.add(w.substring(0, stemLen))
                    expanded.add(PARNE)
                    expanded.add(CHHA)
                }
                w.endsWith(NUPARNE) && w.length > PARNE.length + 1 && w !in rules.keepMergedAux -> {
                    val stemLen = w.length - PARNE.length
                    expanded.add(w.substring(0, stemLen))
                    expanded.add(PARNE)
                }
                w.endsWith(CHHA) && w.length > 2 && w !in rules.keepMergedAux &&
                    w.substring(0, w.length - 1) in rules.auxBareChhaStems -> {
                    expanded.add(w.substring(0, w.length - 1))
                    expanded.add(CHHA)
                }
                else -> expanded.add(w)
            }
        }

        // Pass 2: Merge high-confidence compounds and attach standalone Nepali postpositions.
        val out = ArrayList<String>(expanded.size)
        for (w in expanded) {
            if (out.isNotEmpty()) {
                val prev = out[out.size - 1]
                val pair = "$prev $w"
                val shouldMerge = when {
                    pair in rules.mergePairs -> true
                    w in rules.postpositionsAttach &&
                        prev.length >= 2 &&
                        isDevaWord(prev) &&
                        prev !in rules.noAttachPrev &&
                        pair !in rules.keepSplitPost -> true
                    else -> false
                }
                if (shouldMerge) {
                    out[out.size - 1] = prev + w
                    continue
                }
            }
            out.add(w)
        }

        return out.joinToString(" ")
    }
}

/**
 * Stateful streaming greedy CTC decoder with Nepali word-boundary post-processing.
 * Matches `js/asr-worker.js` `feedStreamChunk` + `piecesToText` + `postprocessBoundaries`.
 */
class StreamingCtcDecoder(
    private val pieces: List<String>,
    private val blankId: Int = 0,
    private val boundaryRules: CompiledBoundaryRules = CompiledBoundaryRules.EMPTY,
) {
    private val vocabSize: Int = pieces.size
    private val emittedTokens = ArrayList<Int>(128)
    private var prevTok: Int = -1
    private var cachedText: String = ""

    fun reset() {
        emittedTokens.clear()
        prevTok = -1
        cachedText = ""
    }

    /**
     * Decodes [frames] x [vocabSize] log-probabilities from a contiguous [FloatBuffer].
     * Returns true if at least one new non-blank token was emitted.
     */
    fun decodeLogProbs(logProbs: FloatBuffer, frames: Int): Boolean {
        if (frames <= 0 || vocabSize <= 0) return false
        val basePos = logProbs.position()
        var emittedNew = false
        for (t in 0 until frames) {
            val rowOffset = basePos + t * vocabSize
            var bestIdx = 0
            var bestVal = logProbs.get(rowOffset)
            for (v in 1 until vocabSize) {
                val value = logProbs.get(rowOffset + v)
                if (value > bestVal) {
                    bestVal = value
                    bestIdx = v
                }
            }
            if (bestIdx != prevTok && bestIdx != blankId) {
                emittedTokens.add(bestIdx)
                emittedNew = true
            }
            prevTok = bestIdx
        }
        if (emittedNew) {
            cachedText = renderCurrentText()
        }
        return emittedNew
    }

    /**
     * Convenience overload for [FloatArray] (e.g. unit tests).
     */
    fun decodeLogProbs(logProbs: FloatArray, frames: Int): Boolean =
        decodeLogProbs(FloatBuffer.wrap(logProbs), frames)

    fun currentText(): String = cachedText

    fun rawText(): String = piecesToText(emittedTokens, pieces)

    private fun renderCurrentText(): String =
        BoundaryPostprocessor.postprocess(piecesToText(emittedTokens, pieces), boundaryRules)

    companion object {
        private const val SENTENCEPIECE_SPACE = '\u2581'
        private val MULTI_SPACE_REGEX = Regex("\\s+")

        fun piecesToText(tokenIds: List<Int>, pieces: List<String>): String {
            if (tokenIds.isEmpty()) return ""
            val sb = StringBuilder(tokenIds.size * 3)
            for (id in tokenIds) {
                if (id in pieces.indices) {
                    sb.append(pieces[id])
                }
            }
            return sb.toString()
                .replace(SENTENCEPIECE_SPACE, ' ')
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
        }
    }
}
