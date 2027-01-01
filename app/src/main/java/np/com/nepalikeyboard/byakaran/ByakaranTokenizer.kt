package np.com.nepalikeyboard.byakaran

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import java.io.ByteArrayOutputStream
import java.text.Normalizer

class TokenizerException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Pure-Kotlin HuggingFace `tokenizer.json` loader for Byakaran v0.1 (Consica-v11 32k).
 *
 * Supports Unigram (Viterbi DP over compact prefix trie, used by Consica-v11 32k with
 * `ByteLevel { use_regex: false, add_prefix_space: false }`) and BPE models.
 */
class ByakaranTokenizer private constructor(
    private val vocab: HashMap<String, Int>,
    private val idToToken: ArrayList<String>,
    private val model: TokenizerModel,
    private val addedTrie: ByteTrie<Int>,
    private val addedFirstBytes: BooleanArray,
    private val hasAddedTokens: Boolean,
    private val specialIds: HashSet<Int>,
    private val unkId: Int?,
    private val byteFallback: Boolean,
    private val normMode: NormMode,
    private val preTok: PreTokMode,
    private val decoder: DecoderMode,
    private val byteEncoder: CharArray,
    private val byteDecoder: HashMap<Char, Int>,
) {
    private class TrieNode<V> {
        var keys = IntArray(0)
        var children = IntArray(0)
        var size = 0
        var value: V? = null

        fun findChild(b: Int): Int {
            if (size <= 8) {
                for (i in 0 until size) {
                    val k = keys[i]
                    if (k == b) return children[i]
                    if (k > b) return -1
                }
                return -1
            }
            var lo = 0
            var hi = size - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val k = keys[mid]
                when {
                    k == b -> return children[mid]
                    k < b -> lo = mid + 1
                    else -> hi = mid - 1
                }
            }
            return -1
        }

        fun insertChild(b: Int, childIdx: Int) {
            var pos = 0
            while (pos < size && keys[pos] < b) pos++
            if (size == keys.size) {
                val nextCap = if (size == 0) 4 else size * 2
                keys = keys.copyOf(nextCap)
                children = children.copyOf(nextCap)
            }
            for (i in size downTo pos + 1) {
                keys[i] = keys[i - 1]
                children[i] = children[i - 1]
            }
            keys[pos] = b
            children[pos] = childIdx
            size++
        }
    }

    private class ByteTrie<V> {
        val nodes = ArrayList<TrieNode<V>>().apply { add(TrieNode()) }

        fun insert(key: ByteArray, value: V) {
            var nodeIdx = 0
            for (raw in key) {
                val b = raw.toInt() and 0xFF
                val next = nodes[nodeIdx].findChild(b)
                nodeIdx = if (next >= 0) {
                    next
                } else {
                    val id = nodes.size
                    nodes.add(TrieNode())
                    nodes[nodeIdx].insertChild(b, id)
                    id
                }
            }
            nodes[nodeIdx].value = value
        }

        fun insertIfBetter(key: ByteArray, value: V, isBetter: (V, V) -> Boolean) {
            var nodeIdx = 0
            for (raw in key) {
                val b = raw.toInt() and 0xFF
                val next = nodes[nodeIdx].findChild(b)
                nodeIdx = if (next >= 0) {
                    next
                } else {
                    val id = nodes.size
                    nodes.add(TrieNode())
                    nodes[nodeIdx].insertChild(b, id)
                    id
                }
            }
            val cur = nodes[nodeIdx].value
            if (cur == null || isBetter(value, cur)) {
                nodes[nodeIdx].value = value
            }
        }

        fun step(nodeIdx: Int, b: Int): Int = nodes[nodeIdx].findChild(b)
    }

    private data class UnigramEntry(val id: Int, val score: Double)

    private sealed class TokenizerModel {
        class Bpe(val merges: HashMap<Pair<String, String>, Int>) : TokenizerModel()
        class Unigram(val trie: ByteTrie<UnigramEntry>, val minScore: Double) : TokenizerModel()
    }

    private enum class NormMode { NONE, NFC, NFKC }

    private sealed class PreTokMode {
        data class ByteLevel(val addPrefixSpace: Boolean, val useRegex: Boolean) : PreTokMode()
        data class Metaspace(val replacement: Char, val addPrefixSpace: Boolean) : PreTokMode()
        data object Whitespace : PreTokMode()
        data object None : PreTokMode()
    }

    private sealed class DecoderMode {
        data object ByteLevel : DecoderMode()
        data class Metaspace(val replacement: Char, val addPrefixSpace: Boolean) : DecoderMode()
        data object Plain : DecoderMode()
    }

    val vocabSize: Int get() = idToToken.size

    fun tokenToId(token: String): Int? = vocab[token]

    fun idToToken(id: Int): String? = if (id in 0 until idToToken.size) idToToken[id] else null

    /** Encode text into raw content token IDs (without BOS/EOS). */
    fun encode(text: String): IntArray {
        if (text.isEmpty()) return IntArray(0)
        val out = ArrayList<Int>(text.length / 2 + 4)
        if (!hasAddedTokens) {
            encodePlainChunk(text, out)
            return out.toIntArray()
        }
        val bytes = text.toByteArray(Charsets.UTF_8)
        var chunkStart = 0
        var i = 0
        while (i < bytes.size) {
            val b = bytes[i].toInt() and 0xFF
            if (addedFirstBytes[b]) {
                val match = matchAddedAt(bytes, i)
                if (match != null) {
                    if (i > chunkStart) {
                        encodePlainChunk(String(bytes, chunkStart, i - chunkStart, Charsets.UTF_8), out)
                    }
                    out.add(match.second)
                    chunkStart = match.first
                    i = match.first
                    continue
                }
            }
            i++
        }
        if (chunkStart < bytes.size) {
            encodePlainChunk(String(bytes, chunkStart, bytes.size - chunkStart, Charsets.UTF_8), out)
        }
        return out.toIntArray()
    }

    private fun matchAddedAt(bytes: ByteArray, start: Int): Pair<Int, Int>? {
        var node = 0
        var best: Pair<Int, Int>? = null
        for (i in start until bytes.size) {
            val next = addedTrie.step(node, bytes[i].toInt() and 0xFF)
            if (next < 0) break
            node = next
            val id = addedTrie.nodes[node].value
            if (id != null) best = (i + 1) to id
        }
        return best
    }

    /** Wrap text as `[bosId] + encode(text)[:maxInputTokens] + [eosId]`. */
    fun encodeWrapped(
        text: String,
        bosId: Int = CONSICA_BOS_ID,
        eosId: Int = CONSICA_EOS_ID,
        maxInputTokens: Int = DEFAULT_MAX_INPUT_TOKENS,
    ): IntArray {
        val ids = encode(text)
        val take = minOf(ids.size, maxInputTokens)
        val wrapped = IntArray(take + 2)
        wrapped[0] = bosId
        System.arraycopy(ids, 0, wrapped, 1, take)
        wrapped[take + 1] = eosId
        return wrapped
    }

    fun decode(ids: IntArray, skipSpecial: Boolean = true): String =
        decodeWithSpans(ids, skipSpecial).first

    /**
     * Decode token IDs back to UTF-8 text and return `(utf8ByteStart, utf8ByteEnd)` spans in the
     * decoded string for each non-skipped token.
     */
    fun decodeWithSpans(ids: IntArray, skipSpecial: Boolean = true): Pair<String, List<Pair<Int, Int>>> {
        val pieces = StringBuilder()
        var piecesByteLen = 0
        val rawBytes = ByteArrayOutputStream()
        val rawSpans = ArrayList<Pair<Int, Int>>(ids.size)

        fun flushBytes() {
            if (rawBytes.size() > 0) {
                val flushed = rawBytes.toByteArray()
                val s = String(flushed, Charsets.UTF_8)
                pieces.append(s)
                piecesByteLen += s.toByteArray(Charsets.UTF_8).size
                rawBytes.reset()
            }
        }

        for (id in ids) {
            if (skipSpecial && id in specialIds) continue
            val tok = idToToken(id)
            if (tok == null) {
                val cur = piecesByteLen + rawBytes.size()
                rawSpans.add(cur to cur)
                continue
            }
            val start = piecesByteLen + rawBytes.size()
            when (decoder) {
                DecoderMode.ByteLevel -> {
                    for (ch in tok) {
                        val b = byteDecoder[ch]
                        if (b != null) {
                            rawBytes.write(b)
                        } else {
                            flushBytes()
                            pieces.append(ch)
                            piecesByteLen += ch.toString().toByteArray(Charsets.UTF_8).size
                        }
                    }
                }
                is DecoderMode.Metaspace, DecoderMode.Plain -> {
                    val bf = parseByteFallbackToken(tok)
                    if (bf != null) {
                        rawBytes.write(bf)
                    } else {
                        flushBytes()
                        pieces.append(tok)
                        piecesByteLen += tok.toByteArray(Charsets.UTF_8).size
                    }
                }
            }
            val end = piecesByteLen + rawBytes.size()
            rawSpans.add(start to end)
        }
        flushBytes()

        val rawStr = pieces.toString()
        return when (val dec = decoder) {
            is DecoderMode.Metaspace -> {
                val rawUtf8Len = rawStr.toByteArray(Charsets.UTF_8).size
                val mapOffset = IntArray(rawUtf8Len + 1)
                var inByte = 0
                var outByte = 0
                var i = 0
                while (i < rawStr.length) {
                    val cp = rawStr.codePointAt(i)
                    val chLen = Character.charCount(cp)
                    val inBytes = utf8CharLen(cp)
                    val newBytes = if (chLen == 1 && rawStr[i] == dec.replacement) 1 else inBytes
                    for (k in 0 until inBytes) mapOffset[inByte + k] = outByte
                    inByte += inBytes
                    outByte += newBytes
                    i += chLen
                }
                mapOffset[rawUtf8Len] = outByte
                val replaced = rawStr.replace(dec.replacement, ' ')
                val stripped = dec.addPrefixSpace && replaced.startsWith(' ')
                val finalText = if (stripped) replaced.substring(1) else replaced
                val maxLen = finalText.toByteArray(Charsets.UTF_8).size
                val spans = rawSpans.map { (a, b) ->
                    var sa = mapOffset[a.coerceIn(0, rawUtf8Len)]
                    var sb = mapOffset[b.coerceIn(0, rawUtf8Len)]
                    if (stripped) {
                        sa = (sa - 1).coerceAtLeast(0)
                        sb = (sb - 1).coerceAtLeast(0)
                    }
                    sa.coerceAtMost(maxLen) to sb.coerceAtMost(maxLen)
                }
                finalText to spans
            }
            DecoderMode.ByteLevel, DecoderMode.Plain -> {
                val maxLen = rawStr.toByteArray(Charsets.UTF_8).size
                val spans = rawSpans.map { (a, b) -> a.coerceAtMost(maxLen) to b.coerceAtMost(maxLen) }
                rawStr to spans
            }
        }
    }

    fun tokenByteSpansInText(text: String, contentIds: IntArray): List<Pair<Int, Int>> {
        val (decoded, spans) = decodeWithSpans(contentIds, skipSpecial = false)
        if (text == decoded || text.startsWith(decoded)) {
            return spans
        }
        val out = ArrayList<Pair<Int, Int>>(contentIds.size)
        var cursorChar = 0
        var cursorByte = 0
        for (id in contentIds) {
            val piece = decode(intArrayOf(id), skipSpecial = false)
            val pieceTrimmed = piece.trim()
            val target = when {
                piece.isNotEmpty() && text.indexOf(piece, cursorChar) >= 0 -> piece
                pieceTrimmed.isNotEmpty() && text.indexOf(pieceTrimmed, cursorChar) >= 0 -> pieceTrimmed
                else -> null
            }
            if (target != null) {
                val posChar = text.indexOf(target, cursorChar)
                val skipBytes = text.substring(cursorChar, posChar).toByteArray(Charsets.UTF_8).size
                val matchBytes = target.toByteArray(Charsets.UTF_8).size
                val s = cursorByte + skipBytes
                val e = s + matchBytes
                out.add(s to e)
                cursorChar = posChar + target.length
                cursorByte = e
            } else {
                out.add(cursorByte to cursorByte)
            }
        }
        return out
    }

    private fun normalize(s: String): String = when (normMode) {
        NormMode.NONE -> s
        NormMode.NFC -> Normalizer.normalize(s, Normalizer.Form.NFC)
        NormMode.NFKC -> Normalizer.normalize(s, Normalizer.Form.NFKC)
    }

    private fun encodePlainChunk(chunk: String, out: ArrayList<Int>) {
        if (chunk.isEmpty()) return
        val norm = normalize(chunk)
        when (val pt = preTok) {
            is PreTokMode.ByteLevel -> {
                val text = if (pt.addPrefixSpace && !norm.startsWith(' ')) " $norm" else norm
                if (pt.useRegex) {
                    for (piece in splitByteLevelPieces(text)) {
                        encodePiece(mapToByteLevel(piece), out)
                    }
                } else {
                    encodePiece(mapToByteLevel(text), out)
                }
            }
            is PreTokMode.Metaspace -> {
                var s = norm.replace(' ', pt.replacement)
                if (pt.addPrefixSpace && !s.startsWith(pt.replacement)) {
                    s = pt.replacement + s
                }
                var start = 0
                for (i in s.indices) {
                    if (s[i] == pt.replacement && i > start) {
                        encodePiece(s.substring(start, i), out)
                        start = i
                    }
                }
                if (start < s.length) encodePiece(s.substring(start), out)
            }
            PreTokMode.Whitespace -> {
                for (word in norm.split(Regex("\\s+"))) {
                    if (word.isNotEmpty()) encodePiece(word, out)
                }
            }
            PreTokMode.None -> encodePiece(norm, out)
        }
    }

    private fun mapToByteLevel(s: String): String {
        val bytes = s.toByteArray(Charsets.UTF_8)
        val chars = CharArray(bytes.size) { idx -> byteEncoder[bytes[idx].toInt() and 0xFF] }
        return String(chars)
    }

    private fun encodePiece(piece: String, out: ArrayList<Int>) {
        when (val m = model) {
            is TokenizerModel.Unigram -> unigramEncodePiece(piece, m.trie, m.minScore, out)
            is TokenizerModel.Bpe -> bpeEncodePiece(piece, m.merges, out)
        }
    }

    private fun unigramEncodePiece(
        piece: String,
        trie: ByteTrie<UnigramEntry>,
        minScore: Double,
        out: ArrayList<Int>,
    ) {
        val bytes = piece.toByteArray(Charsets.UTF_8)
        val n = bytes.size
        if (n == 0) return

        val bestScore = DoubleArray(n + 1) { Double.NEGATIVE_INFINITY }
        val bestPrev = IntArray(n + 1)
        val bestTok = IntArray(n + 1) { NO_TOK }
        bestScore[0] = 0.0
        val unkScore = minScore - 10.0

        var start = 0
        while (start < n) {
            val base = bestScore[start]
            val chLen = utf8LeadByteLen(bytes[start].toInt() and 0xFF).coerceAtMost(n - start)
            if (base.isFinite()) {
                var node = 0
                var matchedSingle = false
                for (offset in 0 until (n - start)) {
                    val next = trie.step(node, bytes[start + offset].toInt() and 0xFF)
                    if (next < 0) break
                    node = next
                    val entry = trie.nodes[node].value
                    if (entry != null) {
                        val end = start + offset + 1
                        if (end == start + chLen) matchedSingle = true
                        val cand = base + entry.score
                        if (cand > bestScore[end]) {
                            bestScore[end] = cand
                            bestPrev[end] = start
                            bestTok[end] = entry.id
                        }
                    }
                }
                if (!matchedSingle) {
                    val end = start + chLen
                    val cand = base + unkScore
                    if (cand > bestScore[end]) {
                        bestScore[end] = cand
                        bestPrev[end] = start
                        bestTok[end] = unkId ?: NO_TOK
                    }
                }
            }
            start += chLen
        }

        val revIds = ArrayList<Int>()
        var cur = n
        while (cur > 0) {
            val tok = bestTok[cur]
            if (tok != NO_TOK) revIds.add(tok)
            val prev = bestPrev[cur]
            if (prev >= cur) break
            cur = prev
        }
        for (i in revIds.size - 1 downTo 0) out.add(revIds[i])
    }

    private fun bpeEncodePiece(
        piece: String,
        merges: HashMap<Pair<String, String>, Int>,
        out: ArrayList<Int>,
    ) {
        if (piece.isEmpty()) return
        vocab[piece]?.let {
            out.add(it)
            return
        }
        val symbols = ArrayList<String>(piece.length)
        var i = 0
        while (i < piece.length) {
            val cp = piece.codePointAt(i)
            val len = Character.charCount(cp)
            symbols.add(piece.substring(i, i + len))
            i += len
        }
        while (symbols.size >= 2) {
            var bestRank = Int.MAX_VALUE
            var bestIdx = -1
            for (k in 0 until symbols.size - 1) {
                val rank = merges[symbols[k] to symbols[k + 1]]
                if (rank != null && rank < bestRank) {
                    bestRank = rank
                    bestIdx = k
                }
            }
            if (bestIdx < 0) break
            symbols[bestIdx] = symbols[bestIdx] + symbols[bestIdx + 1]
            symbols.removeAt(bestIdx + 1)
        }
        for (sym in symbols) {
            val id = vocab[sym]
            if (id != null) {
                out.add(id)
            } else if (byteFallback) {
                for (b in sym.toByteArray(Charsets.UTF_8)) {
                    val btok = "<0x%02X>".format(b.toInt() and 0xFF)
                    val bid = vocab[btok] ?: unkId
                    if (bid != null) out.add(bid)
                }
            } else if (unkId != null) {
                out.add(unkId)
            }
        }
    }

    companion object {
        const val CONSICA_ENDOFTEXT_ID = 31744
        const val CONSICA_PAD_ID = 31745
        const val CONSICA_BOS_ID = 31746
        const val CONSICA_EOS_ID = 31747
        const val DEFAULT_MAX_INPUT_TOKENS = 110
        private const val NO_TOK = -1

        private val json = Json { ignoreUnknownKeys = true }

        fun fromJsonString(jsonStr: String): ByakaranTokenizer {
            val root = try {
                json.parseToJsonElement(jsonStr) as? JsonObject
                    ?: throw TokenizerException("tokenizer.json root must be a JSON object")
            } catch (e: TokenizerException) {
                throw e
            } catch (e: Throwable) {
                throw TokenizerException("tokenizer.json parse error: ${e.message}", e)
            }

            val modelObj = root["model"] as? JsonObject
                ?: throw TokenizerException("tokenizer.json missing 'model' object")
            val modelType = (modelObj["type"] as? JsonPrimitive)?.contentOrNull
            val vocabEl = modelObj["vocab"]
                ?: throw TokenizerException("tokenizer.json missing 'model.vocab'")

            val isUnigram = when (modelType) {
                "Unigram" -> true
                "BPE" -> false
                null -> vocabEl is JsonArray
                else -> throw TokenizerException("Unsupported tokenizer model type '$modelType'")
            }

            val addedArr = root["added_tokens"] as? JsonArray
            val vocab: HashMap<String, Int>
            val idToToken: ArrayList<String>
            val model: TokenizerModel

            if (isUnigram) {
                val arr = vocabEl as? JsonArray
                    ?: throw TokenizerException("Unigram model.vocab must be an array of [piece, score] pairs")
                vocab = HashMap(arr.size + (addedArr?.size ?: 0))
                idToToken = ArrayList(arr.size + (addedArr?.size ?: 0))
                val trie = ByteTrie<UnigramEntry>()
                var minScore = 0.0
                for (idx in arr.indices) {
                    val pair = arr[idx] as? JsonArray
                        ?: throw TokenizerException("Unigram vocab entry $idx is not an array")
                    if (pair.size != 2) throw TokenizerException("Unigram vocab entry $idx must have length 2")
                    val piece = (pair[0] as? JsonPrimitive)?.contentOrNull
                        ?: throw TokenizerException("Unigram vocab entry $idx piece is not a string")
                    val score = (pair[1] as? JsonPrimitive)?.doubleOrNull
                        ?: throw TokenizerException("Unigram vocab entry $idx score is not a number")
                    idToToken.add(piece)
                    vocab.putIfAbsent(piece, idx)
                    if (piece.isNotEmpty()) {
                        trie.insertIfBetter(piece.toByteArray(Charsets.UTF_8), UnigramEntry(idx, score)) { n, c ->
                            n.score > c.score
                        }
                    }
                    if (score < minScore) minScore = score
                }
                model = TokenizerModel.Unigram(trie, minScore)
            } else {
                val obj = vocabEl as? JsonObject
                    ?: throw TokenizerException("BPE model.vocab must be an object")
                vocab = HashMap(obj.size * 2)
                var maxId = -1
                for ((k, v) in obj) {
                    val id = (v as? JsonPrimitive)?.intOrNull
                        ?: throw TokenizerException("BPE vocab value for '$k' is not an int")
                    vocab[k] = id
                    if (id > maxId) maxId = id
                }
                idToToken = ArrayList(maxOf(maxId + 1, 0))
                repeat(maxId + 1) { idToToken.add("") }
                for ((tok, id) in vocab) {
                    if (id in 0 until idToToken.size) idToToken[id] = tok
                }
                val mergesArr = modelObj["merges"] as? JsonArray
                val merges = HashMap<Pair<String, String>, Int>((mergesArr?.size ?: 0) * 2)
                mergesArr?.forEachIndexed { rank, entry ->
                    val pair = when (entry) {
                        is JsonPrimitive -> {
                            val s = entry.contentOrNull ?: throw TokenizerException("Invalid merge entry")
                            val sp = s.indexOf(' ')
                            if (sp <= 0 || sp >= s.length - 1) throw TokenizerException("Invalid merge '$s'")
                            s.substring(0, sp) to s.substring(sp + 1)
                        }
                        is JsonArray -> {
                            if (entry.size != 2) throw TokenizerException("Invalid merge array")
                            val l = (entry[0] as? JsonPrimitive)?.contentOrNull
                                ?: throw TokenizerException("Invalid merge left")
                            val r = (entry[1] as? JsonPrimitive)?.contentOrNull
                                ?: throw TokenizerException("Invalid merge right")
                            l to r
                        }
                        else -> throw TokenizerException("Invalid merge entry")
                    }
                    merges[pair] = rank
                }
                model = TokenizerModel.Bpe(merges)
            }

            val addedTrie = ByteTrie<Int>()
            val addedFirstBytes = BooleanArray(256)
            var hasAddedTokens = false
            val specialIds = HashSet<Int>()
            addedArr?.forEach { el ->
                val obj = el as? JsonObject ?: return@forEach
                val id = (obj["id"] as? JsonPrimitive)?.intOrNull ?: return@forEach
                val content = (obj["content"] as? JsonPrimitive)?.contentOrNull ?: ""
                val special = (obj["special"] as? JsonPrimitive)?.booleanOrNull ?: false
                while (idToToken.size <= id) idToToken.add("")
                idToToken[id] = content
                vocab.putIfAbsent(content, id)
                if (special || id >= CONSICA_ENDOFTEXT_ID) specialIds.add(id)
                if (content.isNotEmpty()) {
                    val bytes = content.toByteArray(Charsets.UTF_8)
                    addedFirstBytes[bytes[0].toInt() and 0xFF] = true
                    addedTrie.insert(bytes, id)
                    hasAddedTokens = true
                }
            }
            specialIds.add(CONSICA_ENDOFTEXT_ID)
            specialIds.add(CONSICA_PAD_ID)
            specialIds.add(CONSICA_BOS_ID)
            specialIds.add(CONSICA_EOS_ID)

            val unkId = (modelObj["unk_id"] as? JsonPrimitive)?.intOrNull
                ?: (modelObj["unk_token"] as? JsonPrimitive)?.contentOrNull?.let { vocab[it] }
            val byteFallback = (modelObj["byte_fallback"] as? JsonPrimitive)?.booleanOrNull ?: false
            val normMode = detectNormMode(root["normalizer"])
            val preTok = detectPreTok(root["pre_tokenizer"])
            val decoder = detectDecoder(root["decoder"])
            val (byteEncoder, byteDecoder) = buildGpt2ByteTables()

            return ByakaranTokenizer(
                vocab = vocab,
                idToToken = idToToken,
                model = model,
                addedTrie = addedTrie,
                addedFirstBytes = addedFirstBytes,
                hasAddedTokens = hasAddedTokens,
                specialIds = specialIds,
                unkId = unkId,
                byteFallback = byteFallback,
                normMode = normMode,
                preTok = preTok,
                decoder = decoder,
                byteEncoder = byteEncoder,
                byteDecoder = byteDecoder,
            )
        }

        internal fun buildGpt2ByteTables(): Pair<CharArray, HashMap<Char, Int>> {
            val bs = ArrayList<Int>(256)
            for (b in '!'.code..'~'.code) bs.add(b)
            for (b in 0xA1..0xAC) bs.add(b)
            for (b in 0xAE..0xFF) bs.add(b)
            val cs = ArrayList<Int>(bs)
            var n = 0
            for (b in 0..255) {
                if (b !in bs) {
                    bs.add(b)
                    cs.add(256 + n)
                    n++
                }
            }
            val enc = CharArray(256)
            val dec = HashMap<Char, Int>(512)
            for (i in bs.indices) {
                val ch = cs[i].toChar()
                enc[bs[i]] = ch
                dec[ch] = bs[i]
            }
            return enc to dec
        }

        private fun detectNormMode(el: JsonElement?): NormMode {
            val obj = el as? JsonObject ?: return NormMode.NONE
            return when ((obj["type"] as? JsonPrimitive)?.contentOrNull) {
                "NFC" -> NormMode.NFC
                "NFKC" -> NormMode.NFKC
                "Sequence" -> {
                    val arr = obj["normalizers"] as? JsonArray ?: return NormMode.NONE
                    for (item in arr) {
                        val m = detectNormMode(item)
                        if (m != NormMode.NONE) return m
                    }
                    NormMode.NONE
                }
                else -> NormMode.NONE
            }
        }

        private fun detectPreTok(el: JsonElement?): PreTokMode {
            val obj = el as? JsonObject ?: return PreTokMode.None
            return when ((obj["type"] as? JsonPrimitive)?.contentOrNull) {
                "ByteLevel" -> PreTokMode.ByteLevel(
                    addPrefixSpace = (obj["add_prefix_space"] as? JsonPrimitive)?.booleanOrNull ?: false,
                    useRegex = (obj["use_regex"] as? JsonPrimitive)?.booleanOrNull ?: true,
                )
                "Metaspace" -> PreTokMode.Metaspace(
                    replacement = (obj["replacement"] as? JsonPrimitive)?.contentOrNull?.firstOrNull() ?: '▁',
                    addPrefixSpace = (obj["add_prefix_space"] as? JsonPrimitive)?.booleanOrNull ?: true,
                )
                "Whitespace", "WhitespaceSplit" -> PreTokMode.Whitespace
                "Sequence" -> {
                    val arr = obj["pretokenizers"] as? JsonArray ?: return PreTokMode.None
                    for (item in arr) {
                        val m = detectPreTok(item)
                        if (m != PreTokMode.None) return m
                    }
                    PreTokMode.None
                }
                else -> PreTokMode.None
            }
        }

        private fun detectDecoder(el: JsonElement?): DecoderMode {
            if (el == null || el is JsonNull) return DecoderMode.Plain
            val obj = el as? JsonObject ?: return DecoderMode.Plain
            return when ((obj["type"] as? JsonPrimitive)?.contentOrNull) {
                "ByteLevel" -> DecoderMode.ByteLevel
                "Metaspace" -> DecoderMode.Metaspace(
                    replacement = (obj["replacement"] as? JsonPrimitive)?.contentOrNull?.firstOrNull() ?: '▁',
                    addPrefixSpace = (obj["add_prefix_space"] as? JsonPrimitive)?.booleanOrNull ?: true,
                )
                "Sequence" -> {
                    val arr = obj["decoders"] as? JsonArray ?: return DecoderMode.Plain
                    for (item in arr) {
                        val m = detectDecoder(item)
                        if (m != DecoderMode.Plain) return m
                    }
                    DecoderMode.Plain
                }
                else -> DecoderMode.Plain
            }
        }

        private fun parseByteFallbackToken(tok: String): Int? =
            if (tok.length == 6 && tok.startsWith("<0x") && tok.endsWith(">")) {
                tok.substring(3, 5).toIntOrNull(16)
            } else {
                null
            }

        private fun utf8LeadByteLen(b: Int): Int = when {
            (b and 0x80) == 0 -> 1
            (b and 0xE0) == 0xC0 -> 2
            (b and 0xF0) == 0xE0 -> 3
            (b and 0xF8) == 0xF0 -> 4
            else -> 1
        }

        private fun utf8CharLen(cp: Int): Int = when {
            cp <= 0x7F -> 1
            cp <= 0x7FF -> 2
            cp <= 0xFFFF -> 3
            else -> 4
        }

        private enum class CharClass { LETTER, DIGIT, PUNCT }

        private fun charClass(c: Char): CharClass = when {
            c.isLetter() || c in '\u0900'..'\u0963' || c in '\u0971'..'\u097F' -> CharClass.LETTER
            c.isDigit() -> CharClass.DIGIT
            else -> CharClass.PUNCT
        }

        private fun splitByteLevelPieces(s: String): List<String> {
            val pieces = ArrayList<String>()
            var i = 0
            val n = s.length
            while (i < n) {
                val start = i
                val ch = s[i]
                if (ch == ' ') {
                    i++
                    if (i < n && !s[i].isWhitespace()) {
                        val cls = charClass(s[i])
                        i++
                        while (i < n && !s[i].isWhitespace() && charClass(s[i]) == cls) i++
                        pieces.add(s.substring(start, i))
                        continue
                    }
                    while (i < n && s[i].isWhitespace()) i++
                    pieces.add(s.substring(start, i))
                } else if (ch.isWhitespace()) {
                    i++
                    while (i < n && s[i].isWhitespace()) i++
                    pieces.add(s.substring(start, i))
                } else {
                    val cls = charClass(ch)
                    i++
                    while (i < n && !s[i].isWhitespace() && charClass(s[i]) == cls) i++
                    pieces.add(s.substring(start, i))
                }
            }
            return pieces
        }
    }
}
