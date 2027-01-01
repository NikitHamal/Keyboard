package np.com.nepalikeyboard.byakaran

import java.text.Normalizer
import kotlin.math.min

/**
 * Word-level diff verification, per-word protection rules, and per-span confidence/margin gating
 * for Byakaran v0.1.
 */
enum class RevertReason {
    PROTECTED_URL,
    PROTECTED_NUMBER,
    PROTECTED_LATIN,
    PROTECTED_REGIONAL_SPELLING,
    PROTECTED_PROPER_NOUN,
    LOW_SPAN_ERR_PROB,
    LOW_EDIT_MARGIN,
    HIGH_COPY_PROB,
    PRESERVED_PUNCTUATION_SPACING,
}

sealed class EditAction {
    data object Kept : EditAction()
    data class Reverted(val reason: RevertReason) : EditAction()
}

data class WordEdit(
    val srcSpan: String,
    val dstSpan: String,
    val srcWordRange: Pair<Int, Int>,
    val dstWordRange: Pair<Int, Int>,
    val action: EditAction,
)

data class WordDiffReport(
    val verifiedText: String,
    val edits: List<WordEdit>,
    val keptCount: Int,
    val revertedCount: Int,
) {
    companion object {
        fun unchanged(text: String) = WordDiffReport(
            verifiedText = text,
            edits = emptyList(),
            keptCount = 0,
            revertedCount = 0,
        )
    }
}

data class DiffVerifyOptions(
    val protectedWords: List<String> = emptyList(),
    val minSpanErrProb: Float? = null,
    val minEditMargin: Float? = null,
    val maxSpanCopyProb: Float? = null,
)

/** Per-token model confidence signals aligned by UTF-8 byte spans into `srcText` and `dstText`. */
data class SpanSignals(
    val srcTokenSpans: List<Pair<Int, Int>> = emptyList(),
    val tokErrProbs: FloatArray = FloatArray(0),
    val dstTokenSpans: List<Pair<Int, Int>> = emptyList(),
    val stepPCopy: FloatArray = FloatArray(0),
    val stepTop1Margin: FloatArray = FloatArray(0),
)

object ByakaranDiffVerify {
    private val TRAILING_PUNCT = charArrayOf('।', ',', '?', '!', ';', ':')
    private val SURROUNDING_PUNCT = charArrayOf(
        '।', ',', '?', '!', ';', ':', '(', ')', '[', ']', '{', '}', '<', '>', '"', '\'',
        '\u201C', '\u201D', '\u2018', '\u2019',
    )

    val KATHMANDU_VARIANTS: Set<String> = setOf(
        "काठमाण्डौ",
        "काठमाण्डौं",
        "काठमाण्डू",
        "काठमाडौँ",
        "काठमाडौं",
        "काठमाडौ",
    )

    private data class WordToken(
        val text: String,
        val charStart: Int,
        val charEnd: Int,
        val byteStart: Int,
        val byteEnd: Int,
        val leadingWs: String,
    )

    private fun utf8ByteLength(s: String, start: Int, end: Int): Int {
        var bytes = 0
        var i = start
        while (i < end) {
            val cp = s.codePointAt(i)
            bytes += when {
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
            i += Character.charCount(cp)
        }
        return bytes
    }

    private fun splitWordsPreservingWs(text: String): Pair<List<WordToken>, String> {
        val words = ArrayList<WordToken>()
        var wsStart = 0
        var wordStart = -1
        var bytePos = 0
        var wordByteStart = 0

        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charLen = Character.charCount(cp)
            val cpBytes = when {
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
            if (Character.isWhitespace(cp)) {
                if (wordStart >= 0) {
                    words.add(
                        WordToken(
                            text = text.substring(wordStart, i),
                            charStart = wordStart,
                            charEnd = i,
                            byteStart = wordByteStart,
                            byteEnd = bytePos,
                            leadingWs = text.substring(wsStart, wordStart),
                        ),
                    )
                    wordStart = -1
                    wsStart = i
                }
            } else if (wordStart < 0) {
                wordStart = i
                wordByteStart = bytePos
            }
            bytePos += cpBytes
            i += charLen
        }

        return if (wordStart >= 0) {
            words.add(
                WordToken(
                    text = text.substring(wordStart),
                    charStart = wordStart,
                    charEnd = text.length,
                    byteStart = wordByteStart,
                    byteEnd = bytePos,
                    leadingWs = text.substring(wsStart, wordStart),
                ),
            )
            words to ""
        } else {
            words to text.substring(wsStart)
        }
    }

    private sealed class AlignOp {
        data class Match(val si: Int, val dj: Int) : AlignOp()
        data class Sub(val si: Int, val dj: Int) : AlignOp()
        data class Del(val si: Int) : AlignOp()
        data class Ins(val dj: Int) : AlignOp()
    }

    private fun alignWords(src: List<WordToken>, dst: List<WordToken>): List<AlignOp> {
        val m = src.size
        val n = dst.size
        val cols = n + 1
        val dp = IntArray((m + 1) * cols)
        for (i in 0..m) dp[i * cols] = i
        for (j in 0..n) dp[j] = j

        for (i in 1..m) {
            for (j in 1..n) {
                val subCost = if (src[i - 1].text == dst[j - 1].text) 0 else 1
                val diag = dp[(i - 1) * cols + (j - 1)] + subCost
                val del = dp[(i - 1) * cols + j] + 1
                val ins = dp[i * cols + (j - 1)] + 1
                dp[i * cols + j] = min(diag, min(del, ins))
            }
        }

        val ops = ArrayList<AlignOp>(maxOf(m, n))
        var i = m
        var j = n
        while (i > 0 || j > 0) {
            if (i > 0 && j > 0) {
                val isEq = src[i - 1].text == dst[j - 1].text
                val subCost = if (isEq) 0 else 1
                if (dp[i * cols + j] == dp[(i - 1) * cols + (j - 1)] + subCost) {
                    ops.add(if (isEq) AlignOp.Match(i - 1, j - 1) else AlignOp.Sub(i - 1, j - 1))
                    i--
                    j--
                    continue
                }
            }
            if (i > 0 && dp[i * cols + j] == dp[(i - 1) * cols + j] + 1) {
                ops.add(AlignOp.Del(i - 1))
                i--
            } else {
                ops.add(AlignOp.Ins(j - 1))
                j--
            }
        }
        ops.reverse()
        return ops
    }

    private sealed class Segment {
        data class Match(val si: Int, val dj: Int) : Segment()
        data class Edit(val srcStart: Int, val srcEnd: Int, val dstStart: Int, val dstEnd: Int) : Segment()
    }

    private fun buildSegments(ops: List<AlignOp>): List<Segment> {
        val segments = ArrayList<Segment>()
        var idx = 0
        var srcCursor = 0
        var dstCursor = 0
        while (idx < ops.size) {
            val op = ops[idx]
            if (op is AlignOp.Match) {
                segments.add(Segment.Match(op.si, op.dj))
                srcCursor = op.si + 1
                dstCursor = op.dj + 1
                idx++
            } else {
                val runStart = idx
                while (idx < ops.size && ops[idx] !is AlignOp.Match) idx++
                val allSubs = (runStart until idx).all { ops[it] is AlignOp.Sub }
                if (allSubs) {
                    for (k in runStart until idx) {
                        val sub = ops[k] as AlignOp.Sub
                        segments.add(Segment.Edit(sub.si, sub.si + 1, sub.dj, sub.dj + 1))
                        srcCursor = sub.si + 1
                        dstCursor = sub.dj + 1
                    }
                } else {
                    val segSrcStart = srcCursor
                    val segDstStart = dstCursor
                    for (k in runStart until idx) {
                        when (val cur = ops[k]) {
                            is AlignOp.Sub -> {
                                srcCursor = cur.si + 1
                                dstCursor = cur.dj + 1
                            }
                            is AlignOp.Del -> srcCursor = cur.si + 1
                            is AlignOp.Ins -> dstCursor = cur.dj + 1
                            is AlignOp.Match -> Unit
                        }
                    }
                    segments.add(Segment.Edit(segSrcStart, srcCursor, segDstStart, dstCursor))
                }
            }
        }
        return segments
    }

    private fun stripSurroundingPunct(tok: String): String = tok.trim(*SURROUNDING_PUNCT)

    private fun stripTrailingPunct(tok: String): Pair<String, String> {
        val bare = tok.trimEnd(*TRAILING_PUNCT)
        return bare to tok.substring(bare.length)
    }

    fun isProtectedUrl(tok: String): Boolean {
        val trimmed = stripSurroundingPunct(tok)
        if (trimmed.isEmpty()) return false
        val lower = trimmed.lowercase()
        if ("://" in lower || lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("www.")) {
            return true
        }
        if (trimmed.startsWith("@") && trimmed.length > 1 && trimmed.substring(1).any { it.isLetterOrDigit() || it == '_' }) {
            return true
        }
        if (trimmed.startsWith("#") && trimmed.length > 1 && trimmed.substring(1).any { it.isLetterOrDigit() || it == '_' }) {
            return true
        }
        val atIdx = trimmed.indexOf('@')
        if (atIdx > 0 && atIdx == trimmed.lastIndexOf('@')) {
            val domain = trimmed.substring(atIdx + 1)
            if (domain.isNotEmpty() && '.' in domain && !domain.startsWith('.') && !domain.endsWith('.')) {
                return true
            }
        }
        return false
    }

    fun isProtectedNumber(tok: String): Boolean =
        tok.any { it in '0'..'9' || it in '\u0966'..'\u096F' }

    fun isProtectedLatin(tok: String): Boolean {
        val trimmed = stripSurroundingPunct(tok)
        if (trimmed.isEmpty()) return false
        return trimmed.all { it.code < 128 } && trimmed.any { it in 'a'..'z' || it in 'A'..'Z' }
    }

    fun isProtectedRegionalSpelling(srcWord: String, dstWord: String): Boolean {
        val (srcBareRaw, srcPunct) = stripTrailingPunct(srcWord)
        val (dstBareRaw, dstPunct) = stripTrailingPunct(dstWord)
        if (srcPunct != dstPunct) return false
        val srcBare = Normalizer.normalize(srcBareRaw, Normalizer.Form.NFC)
        val dstBare = Normalizer.normalize(dstBareRaw, Normalizer.Form.NFC)
        if (srcBare == dstBare) return false

        if ((srcBare == "शहर" && dstBare == "सहर") || (srcBare == "सहर" && dstBare == "शहर")) {
            return true
        }

        if (srcBare in KATHMANDU_VARIANTS && dstBare in KATHMANDU_VARIANTS) return true
        for (sv in KATHMANDU_VARIANTS) {
            if (srcBare.startsWith(sv) && srcBare.length > sv.length) {
                val sSuf = srcBare.substring(sv.length)
                for (dv in KATHMANDU_VARIANTS) {
                    if (dstBare.startsWith(dv) && dstBare.substring(dv.length) == sSuf) {
                        return true
                    }
                }
            }
        }

        if ((srcBare.endsWith("हरु") && dstBare.endsWith("हरू") && srcBare.dropLast(3).isNotEmpty() && srcBare.dropLast(3) == dstBare.dropLast(3)) ||
            (dstBare.endsWith("हरु") && srcBare.endsWith("हरू") && dstBare.dropLast(3).isNotEmpty() && dstBare.dropLast(3) == srcBare.dropLast(3))
        ) {
            return true
        }

        if ((srcBare.contains("हरु") && dstBare.contains("हरू")) || (srcBare.contains("हरू") && dstBare.contains("हरु"))) {
            if (srcBare.replace("हरु", "हरू") == dstBare.replace("हरु", "हरू")) {
                return true
            }
        }
        return false
    }

    private fun isProtectedProperNoun(tok: String, protectedWords: List<String>): Boolean {
        if (protectedWords.isEmpty()) return false
        val bareNfc = Normalizer.normalize(stripTrailingPunct(tok).first, Normalizer.Form.NFC)
        val trimmedNfc = Normalizer.normalize(stripSurroundingPunct(tok), Normalizer.Form.NFC)
        return protectedWords.any { w ->
            val wbNfc = Normalizer.normalize(stripTrailingPunct(w).first, Normalizer.Form.NFC)
            wbNfc.isNotEmpty() && (bareNfc == wbNfc || trimmedNfc == wbNfc)
        }
    }

    private fun isDandaSpacingOnly(srcSpan: String, dstSpan: String): Boolean {
        if (" ।" !in srcSpan && "\t।" !in srcSpan) return false
        fun collapseDanda(s: String): String {
            val sb = StringBuilder(s.length)
            var i = 0
            while (i < s.length) {
                if (s[i].isWhitespace() && i + 1 < s.length && s[i + 1] == '।') {
                    i++
                    continue
                }
                sb.append(s[i])
                i++
            }
            return sb.toString()
        }
        return collapseDanda(srcSpan) == collapseDanda(dstSpan)
    }

    private fun checkSpanProtection(
        srcWords: List<WordToken>,
        dstWords: List<WordToken>,
        srcSpan: String,
        dstSpan: String,
        protectedWords: List<String>,
    ): RevertReason? {
        if (isDandaSpacingOnly(srcSpan, dstSpan)) return RevertReason.PRESERVED_PUNCTUATION_SPACING
        if (srcWords.any { isProtectedUrl(it.text) }) return RevertReason.PROTECTED_URL
        if (srcWords.any { isProtectedNumber(it.text) }) return RevertReason.PROTECTED_NUMBER
        if (srcWords.any { isProtectedLatin(it.text) }) return RevertReason.PROTECTED_LATIN
        if (srcWords.any { isProtectedProperNoun(it.text, protectedWords) }) return RevertReason.PROTECTED_PROPER_NOUN
        if (srcWords.size == 1 && dstWords.size == 1 && isProtectedRegionalSpelling(srcWords[0].text, dstWords[0].text)) {
            return RevertReason.PROTECTED_REGIONAL_SPELLING
        }
        return null
    }

    private fun checkSpanConfidence(
        srcByteRange: Pair<Int, Int>?,
        dstByteRange: Pair<Int, Int>?,
        opts: DiffVerifyOptions,
        signals: SpanSignals,
    ): RevertReason? {
        val minErr = opts.minSpanErrProb
        if (minErr != null && srcByteRange != null) {
            val (sStart, sEnd) = srcByteRange
            val len = min(signals.srcTokenSpans.size, signals.tokErrProbs.size)
            var found = false
            var maxP = 0.0f
            for (i in 0 until len) {
                val (ts, te) = signals.srcTokenSpans[i]
                if (ts < sEnd && te > sStart) {
                    found = true
                    if (signals.tokErrProbs[i] > maxP) maxP = signals.tokErrProbs[i]
                }
            }
            if (found && maxP < minErr) return RevertReason.LOW_SPAN_ERR_PROB
        }

        val minMargin = opts.minEditMargin
        if (minMargin != null && dstByteRange != null) {
            val (dStart, dEnd) = dstByteRange
            val len = min(signals.dstTokenSpans.size, signals.stepTop1Margin.size)
            var sum = 0.0f
            var count = 0
            for (i in 0 until len) {
                val (ts, te) = signals.dstTokenSpans[i]
                if (ts < dEnd && te > dStart) {
                    sum += signals.stepTop1Margin[i]
                    count++
                }
            }
            if (count > 0 && (sum / count.toFloat()) < minMargin) return RevertReason.LOW_EDIT_MARGIN
        }

        val maxCopy = opts.maxSpanCopyProb
        if (maxCopy != null && dstByteRange != null) {
            val (dStart, dEnd) = dstByteRange
            val len = min(signals.dstTokenSpans.size, signals.stepPCopy.size)
            var sum = 0.0f
            var count = 0
            for (i in 0 until len) {
                val (ts, te) = signals.dstTokenSpans[i]
                if (ts < dEnd && te > dStart) {
                    sum += signals.stepPCopy[i]
                    count++
                }
            }
            if (count > 0 && (sum / count.toFloat()) > maxCopy) return RevertReason.HIGH_COPY_PROB
        }

        return null
    }

    fun verifyWordDiffs(
        srcText: String,
        dstText: String,
        opts: DiffVerifyOptions = DiffVerifyOptions(),
        signals: SpanSignals? = null,
    ): WordDiffReport {
        if (srcText == dstText) return WordDiffReport.unchanged(srcText)
        val (srcWords, srcTrailingWs) = splitWordsPreservingWs(srcText)
        val (dstWords, _) = splitWordsPreservingWs(dstText)
        if (srcWords.isEmpty() && dstWords.isEmpty()) return WordDiffReport.unchanged(srcText)

        val ops = alignWords(srcWords, dstWords)
        val segments = buildSegments(ops)

        val out = StringBuilder(maxOf(srcText.length, dstText.length))
        val edits = ArrayList<WordEdit>()
        var keptCount = 0
        var revertedCount = 0

        fun pushWithWs(ws: String, text: String) {
            if (out.isNotEmpty()) {
                if (ws.isEmpty()) out.append(' ') else out.append(ws)
            } else {
                out.append(ws)
            }
            out.append(text)
        }

        for (seg in segments) {
            when (seg) {
                is Segment.Match -> {
                    val sw = srcWords[seg.si]
                    pushWithWs(sw.leadingWs, sw.text)
                }
                is Segment.Edit -> {
                    val srcSlice = srcWords.subList(seg.srcStart, seg.srcEnd)
                    val dstSlice = dstWords.subList(seg.dstStart, seg.dstEnd)
                    val srcByteRange = if (seg.srcStart < seg.srcEnd) {
                        srcWords[seg.srcStart].byteStart to srcWords[seg.srcEnd - 1].byteEnd
                    } else null
                    val dstByteRange = if (seg.dstStart < seg.dstEnd) {
                        dstWords[seg.dstStart].byteStart to dstWords[seg.dstEnd - 1].byteEnd
                    } else null

                    val srcSpan = if (seg.srcStart < seg.srcEnd) {
                        srcText.substring(srcWords[seg.srcStart].charStart, srcWords[seg.srcEnd - 1].charEnd)
                    } else ""
                    val dstSpan = if (seg.dstStart < seg.dstEnd) {
                        dstText.substring(dstWords[seg.dstStart].charStart, dstWords[seg.dstEnd - 1].charEnd)
                    } else ""

                    val revertReason = checkSpanProtection(srcSlice, dstSlice, srcSpan, dstSpan, opts.protectedWords)
                        ?: signals?.let { checkSpanConfidence(srcByteRange, dstByteRange, opts, it) }

                    val action = if (revertReason != null) {
                        revertedCount++
                        if (seg.srcStart < seg.srcEnd) {
                            pushWithWs(srcWords[seg.srcStart].leadingWs, srcSpan)
                        }
                        EditAction.Reverted(revertReason)
                    } else {
                        keptCount++
                        if (seg.dstStart < seg.dstEnd) {
                            val ws = if (seg.srcStart < seg.srcEnd) {
                                srcWords[seg.srcStart].leadingWs
                            } else {
                                dstWords[seg.dstStart].leadingWs
                            }
                            pushWithWs(ws, dstSpan)
                        }
                        EditAction.Kept
                    }

                    edits.add(
                        WordEdit(
                            srcSpan = srcSpan,
                            dstSpan = dstSpan,
                            srcWordRange = seg.srcStart to seg.srcEnd,
                            dstWordRange = seg.dstStart to seg.dstEnd,
                            action = action,
                        ),
                    )
                }
            }
        }

        if (out.isNotEmpty()) out.append(srcTrailingWs)
        return WordDiffReport(
            verifiedText = out.toString(),
            edits = edits,
            keptCount = keptCount,
            revertedCount = revertedCount,
        )
    }
}
