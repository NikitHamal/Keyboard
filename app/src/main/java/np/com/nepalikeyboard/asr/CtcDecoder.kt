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
 * Deterministic spoken punctuation mapper applied after [BoundaryPostprocessor] at
 * utterance finalization. Converts spoken Nepali and English punctuation commands into
 * Devanagari punctuation (`।`, `,`, `?`) or newlines (`\n`) with clean surrounding spacing.
 */
object SpokenPunctuationMapper {
    private val WHITESPACE_REGEX = Regex("\\s+")

    private val TWO_WORD_COMMANDS: Map<String, String> = mapOf(
        "पूर्ण विराम" to "।",
        "पुर्ण विराम" to "।",
        "अल्प विराम" to ",",
        "प्रश्न चिन्ह" to "?",
        "प्रश्नवाचक चिन्ह" to "?",
        "नयाँ लाइन" to "\n",
        "नया लाइन" to "\n",
        "अर्को लाइन" to "\n",
        "full stop" to "।",
        "question mark" to "?",
        "new line" to "\n",
    )

    private val ONE_WORD_COMMANDS: Map<String, String> = mapOf(
        "पूर्णविराम" to "।",
        "पुर्णविराम" to "।",
        "अल्पविराम" to ",",
        "कमा" to ",",
        "प्रश्नचिन्ह" to "?",
        "प्रश्नवाचक" to "?",
        "नयाँलाइन" to "\n",
        "fullstop" to "।",
        "period" to "।",
        "comma" to ",",
        "newline" to "\n",
    )

    fun apply(text: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        val words = trimmed.split(WHITESPACE_REGEX)
        val sb = StringBuilder(trimmed.length)
        var i = 0
        while (i < words.size) {
            val w1 = words[i]
            val norm1 = normalizeToken(w1)
            val twoWordSymbol = if (i + 1 < words.size) {
                TWO_WORD_COMMANDS["$norm1 ${normalizeToken(words[i + 1])}"]
            } else {
                null
            }
            if (twoWordSymbol != null) {
                appendPunctuation(sb, twoWordSymbol)
                i += 2
                continue
            }
            val oneWordSymbol = ONE_WORD_COMMANDS[norm1]
            if (oneWordSymbol != null) {
                appendPunctuation(sb, oneWordSymbol)
                i += 1
                continue
            }
            if (sb.isNotEmpty() && sb[sb.length - 1] != '\n') {
                sb.append(' ')
            }
            sb.append(w1)
            i += 1
        }
        return sb.toString()
    }

    private fun appendPunctuation(sb: StringBuilder, symbol: String) {
        while (sb.isNotEmpty() && sb[sb.length - 1] == ' ') {
            sb.setLength(sb.length - 1)
        }
        sb.append(symbol)
    }

    private fun normalizeToken(token: String): String {
        var hasUpperAscii = false
        for (idx in token.indices) {
            val c = token[idx]
            if (c in 'A'..'Z') {
                hasUpperAscii = true
                break
            }
        }
        return if (hasUpperAscii) token.lowercase() else token
    }
}

/**
 * Single CTC prefix beam search hypothesis produced at utterance end.
 */
data class CtcHypothesis(
    val tokenIds: List<Int>,
    val rawText: String,
    val text: String,
    val ctcScore: Float,
)

/**
 * Stateful streaming CTC decoder with Nepali word-boundary post-processing.
 *
 * Uses fast greedy argmax decoding on every 320 ms chunk for live partials, while
 * recording sparse top-K per-frame log-probabilities so [beamSearch] can produce
 * top-N (`aed_nbest = 8`) CTC prefix beam hypotheses at utterance end.
 */
class StreamingCtcDecoder(
    private val pieces: List<String>,
    private val blankId: Int = 0,
    private val boundaryRules: CompiledBoundaryRules = CompiledBoundaryRules.EMPTY,
) {
    private class SparseFrame(
        val blankLogP: Float,
        val tokenIds: IntArray,
        val tokenLogPs: FloatArray,
        val count: Int,
    )

    private class PrefixTrie(initialNodeCapacity: Int) {
        var parent: IntArray
        var token: IntArray
        var length: IntArray
        var candGen: IntArray
        var candSlot: IntArray
        var size: Int = 1 // node 0 = empty root prefix

        private var edgeKeys: LongArray
        private var edgeVals: IntArray
        private var edgeMask: Int
        private var edgeCount: Int = 0

        init {
            val nodeCap = maxOf(16, initialNodeCapacity)
            parent = IntArray(nodeCap)
            token = IntArray(nodeCap)
            length = IntArray(nodeCap)
            candGen = IntArray(nodeCap)
            candSlot = IntArray(nodeCap)
            parent[0] = -1
            token[0] = -1
            length[0] = 0

            val edgeCap = nextPowerOfTwo(maxOf(64, nodeCap * 2))
            edgeKeys = LongArray(edgeCap) { EMPTY_EDGE_KEY }
            edgeVals = IntArray(edgeCap)
            edgeMask = edgeCap - 1
        }

        fun findChild(parentId: Int, tokenId: Int): Int {
            val key = packEdge(parentId, tokenId)
            var idx = hashEdge(key) and edgeMask
            while (true) {
                val k = edgeKeys[idx]
                if (k == key) return edgeVals[idx]
                if (k == EMPTY_EDGE_KEY) return -1
                idx = (idx + 1) and edgeMask
            }
        }

        fun addChild(parentId: Int, tokenId: Int): Int {
            if (size == parent.size) {
                growNodes()
            }
            val id = size++
            parent[id] = parentId
            token[id] = tokenId
            length[id] = length[parentId] + 1
            candGen[id] = 0
            putEdge(packEdge(parentId, tokenId), id)
            return id
        }

        fun materializeTokens(nodeId: Int): List<Int> {
            val len = length[nodeId]
            if (len == 0) return emptyList()
            val arr = IntArray(len)
            var cur = nodeId
            var idx = len - 1
            while (cur > 0) {
                arr[idx--] = token[cur]
                cur = parent[cur]
            }
            return arr.asList()
        }

        private fun growNodes() {
            val newCap = parent.size * 2
            parent = parent.copyOf(newCap)
            token = token.copyOf(newCap)
            length = length.copyOf(newCap)
            candGen = candGen.copyOf(newCap)
            candSlot = candSlot.copyOf(newCap)
        }

        private fun putEdge(key: Long, childId: Int) {
            if ((edgeCount + 1) * 2 > edgeKeys.size) {
                rehashEdges(edgeKeys.size * 2)
            }
            var idx = hashEdge(key) and edgeMask
            while (edgeKeys[idx] != EMPTY_EDGE_KEY) {
                idx = (idx + 1) and edgeMask
            }
            edgeKeys[idx] = key
            edgeVals[idx] = childId
            edgeCount++
        }

        private fun rehashEdges(newCap: Int) {
            val oldKeys = edgeKeys
            val oldVals = edgeVals
            val newKeys = LongArray(newCap) { EMPTY_EDGE_KEY }
            val newVals = IntArray(newCap)
            val newMask = newCap - 1
            for (i in oldKeys.indices) {
                val k = oldKeys[i]
                if (k != EMPTY_EDGE_KEY) {
                    var idx = hashEdge(k) and newMask
                    while (newKeys[idx] != EMPTY_EDGE_KEY) {
                        idx = (idx + 1) and newMask
                    }
                    newKeys[idx] = k
                    newVals[idx] = oldVals[i]
                }
            }
            edgeKeys = newKeys
            edgeVals = newVals
            edgeMask = newMask
        }

        private fun packEdge(parentId: Int, tokenId: Int): Long =
            (parentId.toLong() shl 32) or (tokenId.toLong() and 0xFFFF_FFFFL)

        private fun hashEdge(key: Long): Int {
            val mixed = (key xor (key ushr 32)) * -0x61c8864680b583ebL
            return (mixed xor (mixed ushr 32)).toInt()
        }

        companion object {
            private const val EMPTY_EDGE_KEY = -1L

            private fun nextPowerOfTwo(v: Int): Int {
                var n = v - 1
                n = n or (n ushr 1)
                n = n or (n ushr 2)
                n = n or (n ushr 4)
                n = n or (n ushr 8)
                n = n or (n ushr 16)
                return n + 1
            }
        }
    }

    private val vocabSize: Int = pieces.size
    private val emittedTokens = ArrayList<Int>(128)
    private val sparseFrames = ArrayList<SparseFrame>(256)
    private var prevTok: Int = -1
    private var cachedText: String = ""

    fun reset() {
        emittedTokens.clear()
        sparseFrames.clear()
        prevTok = -1
        cachedText = ""
    }

    /**
     * Decodes [frames] x [vocabSize] log-probabilities from a contiguous [FloatBuffer].
     * Updates greedy live partial text immediately and records sparse top-K frame scores
     * for utterance-end CTC prefix beam search.
     * Returns true if at least one new non-blank token was emitted greedily.
     */
    fun decodeLogProbs(logProbs: FloatBuffer, frames: Int): Boolean {
        if (frames <= 0 || vocabSize <= 0) return false
        val basePos = logProbs.position()
        var emittedNew = false
        val maxK = minOf(FRAME_TOP_K, vocabSize)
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

            if (sparseFrames.size < MAX_RECORDED_FRAMES) {
                recordSparseFrame(logProbs, rowOffset, maxK)
            }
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

    /**
     * Runs log-domain CTC prefix beam search over all recorded frames and returns up to
     * [nbest] hypotheses sorted by descending [CtcHypothesis.ctcScore].
     */
    fun beamSearch(nbest: Int = DEFAULT_NBEST, beamWidth: Int = maxOf(DEFAULT_BEAM_WIDTH, nbest * 2)): List<CtcHypothesis> {
        if (nbest <= 0 || sparseFrames.isEmpty()) return emptyList()
        val effectiveBeamWidth = maxOf(beamWidth, nbest)

        var maxFrameK = 0
        for (i in 0 until sparseFrames.size) {
            val c = sparseFrames[i].count
            if (c > maxFrameK) maxFrameK = c
        }

        val initialNodeCap = maxOf(64, minOf(sparseFrames.size * 4, 4096))
        val trie = PrefixTrie(initialNodeCap)

        val currNodes = IntArray(effectiveBeamWidth)
        val currPBlank = DoubleArray(effectiveBeamWidth)
        val currPNonBlank = DoubleArray(effectiveBeamWidth)
        val currTotal = DoubleArray(effectiveBeamWidth)
        currNodes[0] = 0
        currPBlank[0] = 0.0
        currPNonBlank[0] = Double.NEGATIVE_INFINITY
        currTotal[0] = 0.0
        var currSize = 1

        val maxCandidates = effectiveBeamWidth * (maxFrameK + 1)
        val candNodeId = IntArray(maxCandidates)
        val candParent = IntArray(maxCandidates)
        val candToken = IntArray(maxCandidates)
        val candPBlank = DoubleArray(maxCandidates)
        val candPNonBlank = DoubleArray(maxCandidates)
        val candTotal = DoubleArray(maxCandidates)
        val topSlots = IntArray(effectiveBeamWidth)

        for (frameIdx in 0 until sparseFrames.size) {
            val frame = sparseFrames[frameIdx]
            val frameGen = frameIdx + 1
            val blankLogP = frame.blankLogP.toDouble()
            val frameTokenIds = frame.tokenIds
            val frameTokenLogPs = frame.tokenLogPs
            val frameCount = frame.count
            var candCount = 0

            val trieGen = trie.candGen
            val trieSlot = trie.candSlot
            val trieLen = trie.length
            val trieTok = trie.token

            for (i in 0 until currSize) {
                val nodeId = currNodes[i]
                val pBlank = currPBlank[i]
                val pNonBlank = currPNonBlank[i]
                val totalP = currTotal[i]
                val hasLastTok = trieLen[nodeId] > 0
                val lastTok = trieTok[nodeId]

                // 1. Blank transition keeps the same prefix.
                val sameSlot: Int
                if (trieGen[nodeId] == frameGen) {
                    sameSlot = trieSlot[nodeId]
                } else {
                    sameSlot = candCount++
                    trieGen[nodeId] = frameGen
                    trieSlot[nodeId] = sameSlot
                    candNodeId[sameSlot] = nodeId
                    candPBlank[sameSlot] = Double.NEGATIVE_INFINITY
                    candPNonBlank[sameSlot] = Double.NEGATIVE_INFINITY
                }
                candPBlank[sameSlot] = logSumExp(candPBlank[sameSlot], totalP + blankLogP)

                // 2. Non-blank transitions over top-K candidate tokens for this frame.
                for (k in 0 until frameCount) {
                    val tok = frameTokenIds[k]
                    val tokLogP = frameTokenLogPs[k].toDouble()
                    if (hasLastTok && lastTok == tok) {
                        // Repeat same token without intervening blank collapses onto same prefix.
                        if (pNonBlank > Double.NEGATIVE_INFINITY) {
                            candPNonBlank[sameSlot] = logSumExp(candPNonBlank[sameSlot], pNonBlank + tokLogP)
                        }
                        // Same token after a blank extends the prefix.
                        if (pBlank > Double.NEGATIVE_INFINITY) {
                            val extScore = pBlank + tokLogP
                            val childId = trie.findChild(nodeId, tok)
                            if (childId >= 0) {
                                val extSlot: Int
                                if (trieGen[childId] == frameGen) {
                                    extSlot = trieSlot[childId]
                                } else {
                                    extSlot = candCount++
                                    trieGen[childId] = frameGen
                                    trieSlot[childId] = extSlot
                                    candNodeId[extSlot] = childId
                                    candPBlank[extSlot] = Double.NEGATIVE_INFINITY
                                    candPNonBlank[extSlot] = Double.NEGATIVE_INFINITY
                                }
                                candPNonBlank[extSlot] = logSumExp(candPNonBlank[extSlot], extScore)
                            } else {
                                val extSlot = candCount++
                                candNodeId[extSlot] = -1
                                candParent[extSlot] = nodeId
                                candToken[extSlot] = tok
                                candPBlank[extSlot] = Double.NEGATIVE_INFINITY
                                candPNonBlank[extSlot] = extScore
                            }
                        }
                    } else {
                        val extScore = totalP + tokLogP
                        val childId = trie.findChild(nodeId, tok)
                        if (childId >= 0) {
                            val extSlot: Int
                            if (trieGen[childId] == frameGen) {
                                extSlot = trieSlot[childId]
                            } else {
                                extSlot = candCount++
                                trieGen[childId] = frameGen
                                trieSlot[childId] = extSlot
                                candNodeId[extSlot] = childId
                                candPBlank[extSlot] = Double.NEGATIVE_INFINITY
                                candPNonBlank[extSlot] = Double.NEGATIVE_INFINITY
                            }
                            candPNonBlank[extSlot] = logSumExp(candPNonBlank[extSlot], extScore)
                        } else {
                            val extSlot = candCount++
                            candNodeId[extSlot] = -1
                            candParent[extSlot] = nodeId
                            candToken[extSlot] = tok
                            candPBlank[extSlot] = Double.NEGATIVE_INFINITY
                            candPNonBlank[extSlot] = extScore
                        }
                    }
                }
            }

            // Cache combined logSumExp(pBlank, pNonBlank) total score once per candidate.
            for (s in 0 until candCount) {
                candTotal[s] = logSumExp(candPBlank[s], candPNonBlank[s])
            }

            // Bounded top-B selection; materialize new trie nodes only for surviving beams.
            if (candCount <= effectiveBeamWidth) {
                for (s in 0 until candCount) {
                    val existingId = candNodeId[s]
                    currNodes[s] = if (existingId >= 0) {
                        existingId
                    } else {
                        trie.addChild(candParent[s], candToken[s])
                    }
                    currPBlank[s] = candPBlank[s]
                    currPNonBlank[s] = candPNonBlank[s]
                    currTotal[s] = candTotal[s]
                }
                currSize = candCount
            } else {
                for (s in 0 until effectiveBeamWidth) {
                    topSlots[s] = s
                }
                for (i in (effectiveBeamWidth ushr 1) - 1 downTo 0) {
                    siftDownMinHeap(topSlots, candTotal, i, effectiveBeamWidth)
                }
                var minScore = candTotal[topSlots[0]]
                for (s in effectiveBeamWidth until candCount) {
                    if (candTotal[s] > minScore) {
                        topSlots[0] = s
                        siftDownMinHeap(topSlots, candTotal, 0, effectiveBeamWidth)
                        minScore = candTotal[topSlots[0]]
                    }
                }
                for (i in 0 until effectiveBeamWidth) {
                    val s = topSlots[i]
                    val existingId = candNodeId[s]
                    currNodes[i] = if (existingId >= 0) {
                        existingId
                    } else {
                        trie.addChild(candParent[s], candToken[s])
                    }
                    currPBlank[i] = candPBlank[s]
                    currPNonBlank[i] = candPNonBlank[s]
                    currTotal[i] = candTotal[s]
                }
                currSize = effectiveBeamWidth
            }
        }

        // Sort surviving beams (at most effectiveBeamWidth) by descending cached total score.
        val order = IntArray(currSize) { it }
        for (i in 1 until currSize) {
            val keyIdx = order[i]
            val keyScore = currTotal[keyIdx]
            var j = i - 1
            while (j >= 0 && currTotal[order[j]] < keyScore) {
                order[j + 1] = order[j]
                j--
            }
            order[j + 1] = keyIdx
        }

        val resultCount = minOf(nbest, currSize)
        val results = ArrayList<CtcHypothesis>(resultCount)
        for (r in 0 until resultCount) {
            val idx = order[r]
            val tokens = trie.materializeTokens(currNodes[idx])
            val raw = piecesToText(tokens, pieces)
            val post = BoundaryPostprocessor.postprocess(raw, boundaryRules)
            results.add(
                CtcHypothesis(
                    tokenIds = tokens,
                    rawText = raw,
                    text = post,
                    ctcScore = currTotal[idx].toFloat(),
                ),
            )
        }
        return results
    }

    private fun siftDownMinHeap(heap: IntArray, scores: DoubleArray, startIdx: Int, size: Int) {
        var idx = startIdx
        val slot = heap[idx]
        val score = scores[slot]
        val half = size ushr 1
        while (idx < half) {
            var child = (idx shl 1) + 1
            var childSlot = heap[child]
            var childScore = scores[childSlot]
            val right = child + 1
            if (right < size) {
                val rightSlot = heap[right]
                val rightScore = scores[rightSlot]
                if (rightScore < childScore) {
                    child = right
                    childSlot = rightSlot
                    childScore = rightScore
                }
            }
            if (score <= childScore) break
            heap[idx] = childSlot
            idx = child
        }
        heap[idx] = slot
    }

    /**
     * Convenience finalizer returning the top CTC beam hypothesis with spoken punctuation
     * and optional English-keep restoration applied.
     */
    fun finalizeText(
        nbest: Int = DEFAULT_NBEST,
        beamWidth: Int = maxOf(DEFAULT_BEAM_WIDTH, nbest * 2),
        englishKeep: AsrEnglishKeepPostprocessor? = null,
    ): String {
        val hyps = beamSearch(nbest = nbest, beamWidth = beamWidth)
        val top = if (englishKeep != null && hyps.isNotEmpty()) {
            rescoreHypotheses(
                hypotheses = hyps,
                aedScores = null,
                englishKeep = englishKeep,
            )?.text ?: cachedText
        } else {
            hyps.firstOrNull()?.text ?: cachedText
        }
        return SpokenPunctuationMapper.apply(top)
    }

    private fun recordSparseFrame(logProbs: FloatBuffer, rowOffset: Int, maxK: Int) {
        val blankLogP = if (blankId in 0 until vocabSize) {
            logProbs.get(rowOffset + blankId)
        } else {
            Float.NEGATIVE_INFINITY
        }
        val topIds = IntArray(maxK)
        val topVals = FloatArray(maxK) { Float.NEGATIVE_INFINITY }
        var count = 0
        for (v in 0 until vocabSize) {
            if (v == blankId) continue
            val value = logProbs.get(rowOffset + v)
            if (count < maxK) {
                var pos = count
                while (pos > 0 && value > topVals[pos - 1]) {
                    topVals[pos] = topVals[pos - 1]
                    topIds[pos] = topIds[pos - 1]
                    pos--
                }
                topVals[pos] = value
                topIds[pos] = v
                count++
            } else if (value > topVals[maxK - 1]) {
                var pos = maxK - 1
                while (pos > 0 && value > topVals[pos - 1]) {
                    topVals[pos] = topVals[pos - 1]
                    topIds[pos] = topIds[pos - 1]
                    pos--
                }
                topVals[pos] = value
                topIds[pos] = v
            }
        }
        sparseFrames.add(SparseFrame(blankLogP, topIds, topVals, count))
    }

    private fun renderCurrentText(): String =
        BoundaryPostprocessor.postprocess(piecesToText(emittedTokens, pieces), boundaryRules)

    companion object {
        private const val SENTENCEPIECE_SPACE = '\u2581'
        private val MULTI_SPACE_REGEX = Regex("\\s+")
        private const val FRAME_TOP_K = 12
        private const val DEFAULT_NBEST = 8
        private const val DEFAULT_BEAM_WIDTH = 16
        private const val MAX_RECORDED_FRAMES = 2000 // ~80 seconds per utterance

        internal fun logSumExp(a: Double, b: Double): Double {
            if (a == Double.NEGATIVE_INFINITY) return b
            if (b == Double.NEGATIVE_INFINITY) return a
            return if (a >= b) {
                a + kotlin.math.ln(1.0 + kotlin.math.exp(b - a))
            } else {
                b + kotlin.math.ln(1.0 + kotlin.math.exp(a - b))
            }
        }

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
