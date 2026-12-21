package np.com.nepalikeyboard.tlm

import java.text.Normalizer
import kotlin.math.min

/**
 * On-device Nepali writing tool for text that is already typed:
 *
 *  * [fix] - spelling (hrasva/dirgha, ब/व, dropped halanta, हरु), postpositions and honorific verbs written apart, danda and spacing
 *
 * Rules come from `assets/tlm/texttools.json`; word frequencies come from the transliteration lexicon already in memory.
 * Output is byte-identical to the reference engine (`model/texttools.py` in TransliterationLM), checked by
 * `tools/tlm_jvm_check/TextToolsCheck.kt` against the shared test vectors. Pure Kotlin, no Android types; thread-safe after construction.
 */
class TextTools(rulesJson: String, private val freq: Map<String, Int>) {

    @Suppress("UNCHECKED_CAST")
    private val rules = MiniJson.parse(rulesJson) as Map<String, Any?>

    private fun obj(m: Map<String, Any?>, k: String) = m[k] as Map<String, Any?>
    private fun strMap(m: Map<String, Any?>, k: String): Map<String, String> = obj(m, k).mapValues { it.value as String }
    private fun strList(m: Map<String, Any?>, k: String): List<String> = (m[k] as List<*>).map { it as String }
    private fun num(m: Map<String, Any?>, k: String): Double = (m[k] as Number).toDouble()

    // ---- fix tables
    private val X = obj(rules, "fix")
    private val postpositions = strList(X, "postpositions").toHashSet()
    private val honorificAux = strList(X, "honorific_aux").toHashSet()
    private val replace = strMap(X, "replace")
    private val suffixReplace = (X["suffix_replace"] as List<*>).map { val p = it as List<*>; (p[0] as String) to (p[1] as String) }
    private val snapMaxSrc = num(X, "snap_max_src_freq").toInt()
    private val snapMinTgt = num(X, "snap_min_tgt_freq").toInt()
    private val snapRatio = num(X, "snap_ratio")
    private val snapProtect = num(X, "snap_protect_freq").toInt()
    private val suffixMinStem = num(X, "suffix_min_stem_freq").toInt()
    private val halantaMin = num(X, "halanta_min_freq").toInt()
    private val spaceBeforePunct = strList(X, "space_before_punct").toHashSet()
    private val questionKo = strList(X, "question_ko").toHashSet()
    private val copulaAfterQuestion = strList(X, "copula_after_question").toHashSet()

    /**
     * fixkey -> most frequent spelling. Only words that can win a snap or out-rank a halanta candidate matter
     * (frequency >= min(snap_min_tgt_freq, halanta_min_freq)), which keeps the table small.
     */
    private val best: Map<String, String> = run {
        val floor = min(snapMinTgt, halantaMin)
        val rows = freq.entries.filter { it.value >= floor }.sortedWith(compareBy<Map.Entry<String, Int>>({ -it.value }, { it.key }))
        val m = HashMap<String, String>(rows.size * 2)
        for (e in rows) m.putIfAbsent(fixkey(e.key), e.key)
        m
    }

    private fun f(w: String?): Int = if (w == null) 0 else freq[w] ?: 0

    // ------------------------------------------------------------------ Fix

    private fun fixWord(w0: String): String {
        replace[w0]?.let { return it }
        var w = w0
        for ((a, b) in suffixReplace) {
            val j = w.indexOf(a)
            if (j > 0) {
                val rest = w.substring(j + a.length)
                // हरु is never right; संग only after a word that stands on its own: आफूसंग -> आफूसँग, but प्रसंग stays
                if ((rest.isEmpty() || rest in postpositions) && (a == "हरु" || (f(w) < suffixMinStem && f(w.substring(0, j)) >= suffixMinStem))) {
                    w = w.substring(0, j) + b + rest
                }
            }
        }
        val fw = f(w)
        if (fw < snapProtect && w.length >= 4) {
            val t = best[fixkey(w)]
            val h = w + "्"   // a dropped halanta: पढ्छन -> पढ्छन्
            val fh = f(h)
            if (w.last() in "नतदमक" && fh >= halantaMin && fh >= snapRatio * fw && fh > f(t)) return h
            val ft = f(t)
            // a rare spelling snaps to a far more common one with the same sounds; an anusvara/chandrabindu swap is a style choice and stays
            if (t != null && t != w && ft >= snapMinTgt && (fw <= snapMaxSrc || ft >= snapRatio * fw) &&
                t.replace("ँ", "ं") != w.replace("ँ", "ं")
            ) return t
        }
        return w
    }

    fun fix(text: String): String {
        val toks = tokens(norm(text))
        val n = toks.size
        val nw = toks.toTypedArray()
        for (i in 0 until n) {
            val w = toks[i]
            if (isWord(w)) nw[i] = fixWord(w)
            else if ((w == "|" || w == ".") && i > 0 && (i + 1 == n || isSpace(toks[i + 1]))) {
                // a pipe or full stop closing a Devanagari sentence is a danda
                val j = if (!isSpace(toks[i - 1]) || w == ".") i - 1 else i - 2
                if (j >= 0 && isWord(toks[j]) && !(w == "." && j != i - 1)) nw[i] = "।"
            }
        }
        // join postpositions and honorific auxiliaries written apart (नेपाल को -> नेपालको, गर्नु भयो -> गर्नुभयो)
        for (i in 2 until n) {
            val w = nw[i]
            if (!isWord(w) || nw[i - 1] != " ") continue
            var j = i - 2
            while (j >= 0 && nw[j].isEmpty()) j--
            if (j < 0 || !isWord(nw[j])) continue
            val pw = nw[j]
            var nx: String? = null
            for (k in i + 1 until n) if (nw[k].isNotEmpty() && !isSpace(nw[k])) { nx = nw[k]; break }
            if (w in questionKo && (nx == null || nx in copulaAfterQuestion || nx == "?" || nx == "।")) continue   // interrogative को
            if (w in postpositions && pw !in postpositions) {
                nw[i - 1] = ""; nw[i] = w.replace("हरु", "हरू").replace("संग", "सँग")
            } else if (w in honorificAux && pw.endsWith("नु") && pw.length > 3) {
                nw[i - 1] = ""
            }
        }
        // spacing around punctuation
        for (i in 0 until n) {
            val w = nw[i]
            if (w in spaceBeforePunct && i > 0 && isSpace(nw[i - 1]) && '\n' !in nw[i - 1]) nw[i - 1] = ""
            else if (isSpace(w) && '\n' !in w && w.length > 1) nw[i] = " "
            else if (w in AFTER_PUNCT && i + 1 < n && isWord(nw[i + 1])) nw[i] = "$w "
        }
        return nw.joinToString("")
    }

    companion object {
        private val TOKEN = Regex("[\\u0900-\\u0963\\u0971-\\u097F\\u200C\\u200D]+|[0-9\\u0966-\\u096F]+|(?U)\\s+|.", RegexOption.DOT_MATCHES_ALL)
        private val WORD = Regex("[\\u0900-\\u0963\\u0971-\\u097F]+")
        private val SPACE = Regex("(?U)\\s+")
        private val NASAL = Regex("[ङञणन]्")
        private val AFTER_PUNCT = setOf("।", "?", "!", ",")

        fun norm(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFC).replace("र्‍", "र्")

        fun tokens(s: String): List<String> = TOKEN.findAll(s).map { it.value }.toList()

        fun isWord(t: String) = t.isNotEmpty() && WORD.matches(t)

        fun isSpace(t: String) = t.isNotEmpty() && SPACE.matches(t)

        fun hdkey(w0: String): String {
            val w = Normalizer.normalize(w0, Normalizer.Form.NFC)
            val sb = StringBuilder(w.length)
            for (ch in w) sb.append(
                when (ch) {
                    'ी' -> 'ि'; 'ू' -> 'ु'; 'ई' -> 'इ'; 'ऊ' -> 'उ'; 'ँ' -> 'ं'; 'श', 'ष' -> 'स'
                    else -> ch
                },
            )
            return NASAL.replace(sb, "ं")
        }

        fun fixkey(w: String) = hdkey(w).replace('ब', 'व')
    }
}

/** Minimal JSON reader that keeps object key order. */
internal object MiniJson {
    fun parse(s: String): Any? {
        val p = P(s); p.ws(); val v = p.value(); p.ws()
        require(p.i == s.length) { "trailing JSON at ${p.i}" }
        return v
    }

    private class P(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i] <= ' ') i++ }
        fun value(): Any? = when (val c = s[i]) {
            '{' -> { i++; val m = LinkedHashMap<String, Any?>(); ws()
                if (s[i] == '}') { i++ } else while (true) {
                    ws(); val k = str(); ws(); require(s[i] == ':'); i++; ws(); m[k] = value(); ws()
                    if (s[i] == ',') { i++; continue }; require(s[i] == '}'); i++; break
                }
                m }
            '[' -> { i++; val l = ArrayList<Any?>(); ws()
                if (s[i] == ']') { i++ } else while (true) {
                    ws(); l.add(value()); ws()
                    if (s[i] == ',') { i++; continue }; require(s[i] == ']'); i++; break
                }
                l }
            '"' -> str()
            't' -> { i += 4; true }
            'f' -> { i += 5; false }
            'n' -> { i += 4; null }
            else -> { val st = i; while (i < s.length && (s[i] == '-' || s[i] == '+' || s[i] == '.' || s[i] == 'e' || s[i] == 'E' || s[i].isDigit())) i++
                require(i > st) { "bad JSON '$c' at $st" }; s.substring(st, i).toDouble() }
        }
        fun str(): String {
            require(s[i] == '"'); i++
            val sb = StringBuilder()
            while (s[i] != '"') {
                val c = s[i++]
                if (c != '\\') { sb.append(c); continue }
                when (val e = s[i++]) {
                    'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r'); 'b' -> sb.append('\b'); 'f' -> sb.append('\u000C')
                    'u' -> { sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                    else -> sb.append(e)
                }
            }
            i++
            return sb.toString()
        }
    }
}

/** JSON entry point for the JVM check harness. */
object MiniJsonAccess {
    fun parse(s: String): Any? = MiniJson.parse(s)
}
