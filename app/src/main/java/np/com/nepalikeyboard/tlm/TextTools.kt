package np.com.nepalikeyboard.tlm

import java.text.Normalizer
import kotlin.math.ln1p
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * On-device Nepali writing tools for text that is already typed:
 *
 *  * [fix]     - spelling (hrasva/dirgha, ब/व, dropped halanta, हरु), postpositions and honorific verbs written apart, danda and spacing
 *  * [formal]  - तिमी/तँ and ऊ/उनी speech raised to the तपाईं/उहाँ register, verbs conjugated to match
 *  * [summary] - extractive summary that keeps the sentences carrying the paragraph's main words
 *
 * Rules come from `assets/tlm/texttools.json`, the same file the web app, browser extension, npm package and desktop app read;
 * word frequencies come from the transliteration lexicon already in memory, so the tools add about 2 KB to the app.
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

    private class Ending(val suffix: String, val consonant: Boolean, val high: String)

    private fun endings(m: Map<String, Any?>, k: String): List<Ending> =
        (m[k] as List<*>).map { val e = it as List<*>; Ending(e[0] as String, e[1] == "c", e[2] as String) }
            .sortedByDescending { it.suffix.length }   // stable, like Python's sorted(key=-len)

    // ---- formal tables
    private val F = obj(rules, "formal")
    private val pron2 = strMap(F, "pron2")
    private val pron2Special = strMap(F, "pron2_special")
    private val pron3 = strMap(F, "pron3")
    private val pron3Special = strMap(F, "pron3_special")
    private val pronSuffixes = strList(F, "pron_suffixes").toHashSet()
    private val copula2 = strMap(F, "copula2")
    private val copula3 = strMap(F, "copula3")
    private val endings2 = endings(F, "endings2")
    private val endings3 = endings(F, "endings3")
    private val irregular2 = strMap(F, "irregular2")
    private val irregular3 = strMap(F, "irregular3")
    private val imperative = strMap(F, "imperative")
    private val perfectAux2 = strMap(F, "perfect_aux2")
    private val infMin = num(F, "infinitive_min_freq").toInt()
    private val firstPersonPlural = strList(F, "first_person_plural").toHashSet()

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

    // ---- summary tables
    private val S = obj(rules, "summary")
    private val stop = strList(S, "stop").toHashSet()
    private val stripSuffixes = strList(S, "strip_suffixes")
    private val sumRatio = num(S, "ratio")
    private val sumMax = num(S, "max_sentences").toInt()
    private val leadBonus = num(S, "lead_bonus")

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

    // ------------------------------------------------------------------ Formal

    private fun infOk(stem: String) = f(stem + "नु") >= infMin

    private fun conj(w: String, ends: List<Ending>): String? {
        for (e in ends) {
            if (w.length > e.suffix.length && w.endsWith(e.suffix)) {
                val pre = w.substring(0, w.length - e.suffix.length)
                val stem = if (e.consonant) pre + "्" else pre
                if (infOk(stem)) return stem + e.high
            }
        }
        return null
    }

    private fun pron(w: String, base: Map<String, String>, special: Map<String, String>): String? {
        special[w]?.let { return it }
        base[w]?.let { return it }
        for ((b, tgt) in base) {
            if (w.startsWith(b) && w.substring(b.length) in pronSuffixes) return tgt + w.substring(b.length).replace("हरु", "हरू")
        }
        return null
    }

    private fun participle(w: String): String? {
        for ((suf, c) in PARTICIPLES) {
            if (w.length > suf.length && w.endsWith(suf)) {
                val pre = w.substring(0, w.length - suf.length)
                val stem = if (c) pre + "्" else pre
                if (infOk(stem)) return stem + "नुभएको"
            }
        }
        return null
    }

    fun formal(text: String): String {
        val toks = tokens(norm(text))
        val nw = toks.toTypedArray()
        for ((a, b) in sentences(toks)) {
            val idx = (a until b).filter { isWord(toks[it]) }
            val p2 = HashMap<Int, String?>(); val p3 = HashMap<Int, String?>()
            for (i in idx) { p2[i] = pron(toks[i], pron2, pron2Special); p3[i] = pron(toks[i], pron3, pron3Special) }
            val has2 = idx.any { p2[it] != null }
            val has3 = idx.any { p3[it] != null && !SUBJ_EXCLUDE.any { s -> toks[it].endsWith(s) } }
            val has1pl = idx.any { toks[it] in firstPersonPlural }
            for (i in idx) { val v2 = p2[i]; val v3 = p3[i]; if (v2 != null) nw[i] = v2 else if (v3 != null) nw[i] = v3 }
            for ((k, i) in idx.withIndex()) {
                val w = toks[i]
                if (p2[i] != null || p3[i] != null) continue
                var nxt: String? = null
                for (j in i + 1 until b) if (!isSpace(toks[j])) { nxt = toks[j]; break }
                val final = nxt == null || nxt in SENT_END || nxt in FINAL_NEXT
                val prev = if (k > 0) idx[k - 1] else null
                if (prev != null && w in perfectAux2 && !has1pl && p2[prev] == null && p3[prev] == null) {
                    val part = participle(toks[prev])
                    if (part != null) { nw[prev] = part; nw[i] = perfectAux2.getValue(w); continue }
                }
                if (w in irregular2) { nw[i] = irregular2.getValue(w); continue }
                if (w in copula2 && !(has1pl && w.endsWith("ौ"))) { nw[i] = copula2.getValue(w); continue }
                if (!(has1pl && (w.endsWith("ौ") || w.endsWith("ौं")))) {
                    val c = conj(w, endings2)
                    if (c != null) { nw[i] = c; continue }
                }
                if (final) {
                    val neg = w.startsWith("न") && w.substring(1) in imperative
                    if (w in imperative || neg) {
                        nw[i] = if (neg && w !in imperative) "न" + imperative.getValue(w.substring(1)) else imperative.getValue(w)
                    }
                }
            }
            // third person: raise the clause-final verb when the subject is ऊ/उनी and no second-person subject
            if (has3 && !has2 && idx.isNotEmpty()) {
                val i = idx.last(); val w = toks[i]
                if (nw[i] == w) {
                    val k = idx.size - 1; val prev = if (k > 0) idx[k - 1] else null
                    val part = if (prev != null && w in PERFECT_AUX3 && nw[prev] == toks[prev]) participle(toks[prev]) else null
                    if (prev != null && part != null) {
                        nw[prev] = part; nw[i] = if (w == "छ" || w == "छन्") "छ" else "थियो"
                    } else if (w in irregular3) nw[i] = irregular3.getValue(w)
                    else if (w in copula3) nw[i] = copula3.getValue(w)
                    else conj(w, endings3)?.let { nw[i] = it }
                }
            }
        }
        return nw.joinToString("")
    }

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

    // ------------------------------------------------------------------ Summary (extractive)

    private fun stem(w: String): String {
        for (s in stripSuffixes) if (w.endsWith(s) && w.length > s.length + 1) return w.substring(0, w.length - s.length)
        return w
    }

    fun summary(text: String): String {
        val t = norm(text).trim()
        val parts = SPLIT.split(t).map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size <= 2) return t
        val bags = parts.map { p -> DEV_WORD.findAll(p).map { it.value }.filter { it !in stop && it.length > 1 }.map { stem(it) }.toList() }
        val tf = HashMap<String, Int>()
        for (bag in bags) for (w in bag.toSortedSet()) tf[w] = (tf[w] ?: 0) + 1
        val scores = DoubleArray(parts.size)
        for ((k, bag) in bags.withIndex()) {
            var s = 0.0
            for (w in bag.toSortedSet()) { val c = tf.getValue(w); if (c > 1) s += ln1p(c.toDouble()) }
            s /= sqrt(max(4, bag.size).toDouble())
            if (k == 0) s += leadBonus * (1 + s)
            scores[k] = s
        }
        val n = max(1, min(sumMax, Math.rint(parts.size * sumRatio).toInt()))
        val keep = parts.indices.sortedWith(compareBy<Int>({ -scores[it] }, { it })).take(n).sorted()
        return keep.joinToString(" ") { parts[it] }
    }

    companion object {
        private val TOKEN = Regex("[\\u0900-\\u0963\\u0971-\\u097F\\u200C\\u200D]+|[0-9\\u0966-\\u096F]+|(?U)\\s+|.", RegexOption.DOT_MATCHES_ALL)
        private val WORD = Regex("[\\u0900-\\u0963\\u0971-\\u097F]+")
        private val DEV_WORD = WORD
        private val SPACE = Regex("(?U)\\s+")
        private val SPLIT = Regex("(?U)(?<=[।?!॥])\\s+|\\n+")
        private val NASAL = Regex("[ङञणन]्")
        private val SENT_END = setOf("।", "?", "!", "\n", "॥")
        private val FINAL_NEXT = setOf("न", "है", "ल", "त", ",")
        private val AFTER_PUNCT = setOf("।", "?", "!", ",")
        private val SUBJ_EXCLUDE = listOf("को", "का", "की", "लाई", "सँग")
        private val PERFECT_AUX3 = setOf("छ", "छन्", "थियो", "थिए")
        private val PARTICIPLES = listOf("ेको" to true, "ेका" to true, "ेकी" to true, "एको" to false, "एका" to false, "एकी" to false)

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

        /** Sentence index ranges over a token list (the closing token stays in its sentence). */
        fun sentences(toks: List<String>): List<Pair<Int, Int>> {
            val out = ArrayList<Pair<Int, Int>>(); var start = 0
            for ((i, t) in toks.withIndex()) if (t in SENT_END || '\n' in t) { out.add(start to i + 1); start = i + 1 }
            if (start < toks.size) out.add(start to toks.size)
            return out
        }
    }
}

/** Minimal JSON reader that keeps object key order (the formal tables are matched in file order, like the reference engine). */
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
