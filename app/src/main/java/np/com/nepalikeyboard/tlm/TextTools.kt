package np.com.nepalikeyboard.tlm

import java.text.Normalizer
import kotlin.math.ln
import kotlin.math.min

/**
 * On-device Nepali writing tool for text that is already typed:
 *
 *  * [fix] - spelling (hrasva/dirgha, ब/व, dropped halanta, हरु), contextual `fixkey` scoring (with unigram fallback),
 *    standalone `कि`/`की` disambiguation, postpositions and honorific verbs written apart, genitive/possessive
 *    `को`/`का`/`की` agreement, intra-clause subject-verb agreement, danda and spacing.
 *
 * Rules come from `assets/tlm/texttools.json`; word frequencies come from the transliteration lexicon already in memory.
 * Pure Kotlin, no Android types; thread-safe after construction.
 */
class TextTools private constructor(
    rulesJson: String,
    private val freqLookup: (String) -> Int,
    visitHighFreq: (minFreq: Int, action: (String, Int) -> Unit) -> Unit,
    private val lm: ContextLm? = null,
    private val freqTab: FreqTab? = null,
) {

    @JvmOverloads
    constructor(
        rulesJson: String,
        freq: Map<String, Int>,
        lm: ContextLm? = null,
        freqTab: FreqTab? = null,
    ) : this(
        rulesJson = rulesJson,
        freqLookup = { w -> freq[w] ?: 0 },
        visitHighFreq = { floor, action ->
            val rows = freq.entries
                .filter { it.value >= floor }
                .sortedWith(compareBy<Map.Entry<String, Int>>({ -it.value }, { it.key }))
            for (e in rows) action(e.key, e.value)
        },
        lm = lm,
        freqTab = freqTab,
    )

    @JvmOverloads
    constructor(
        rulesJson: String,
        lexicon: TlmLexiconLookup,
        lm: ContextLm? = null,
        freqTab: FreqTab? = null,
    ) : this(
        rulesJson = rulesJson,
        freqLookup = { w -> lexicon.frequency(w) ?: 0 },
        visitHighFreq = { floor, action -> lexicon.forEachHighFreq(floor, action) },
        lm = lm,
        freqTab = freqTab,
    )

    /** Optional contextual language model for scoring `fixkey` candidates in sentence context. */
    interface ContextLm {
        /** Natural log probability of [cand] given [prev] (null at clause/sentence start), with smoothing weight [lam]. */
        fun lp(prev: String?, cand: String, lam: Double = 0.85): Double
    }

    /** Optional external spelling log-frequency table (e.g. adapted from `TlmFreqTab`). */
    fun interface FreqTab {
        /** Natural log frequency of [w], or `Double.NaN` when unseen. */
        fun logf(w: String): Double
    }

    @Suppress("UNCHECKED_CAST")
    private val rules = MiniJson.parse(rulesJson) as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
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
    private val best: Map<String, String>
    private val topByFixkey: Map<String, List<String>>

    init {
        val floor = min(snapMinTgt, halantaMin)
        val b = HashMap<String, String>(16384)
        val top = if (lm != null) HashMap<String, ArrayList<String>>(16384) else null
        visitHighFreq(floor) { word, _ ->
            val fk = fixkey(word)
            b.putIfAbsent(fk, word)
            if (top != null) {
                val list = top.getOrPut(fk) { ArrayList(5) }
                if (list.size < MAX_FIXKEY_CANDS) list.add(word)
            }
        }
        best = b
        topByFixkey = top ?: emptyMap()
    }

    private fun f(w: String?): Int = if (w == null) 0 else freqLookup(w)

    private fun prior(w: String): Double {
        freqTab?.logf(w)?.let { if (!it.isNaN()) return it }
        return ln(f(w).toDouble() + 1.0)
    }

    // ------------------------------------------------------------------ Fix

    private fun fixWord(w0: String, prevWord: String? = null, nextWord: String? = null): String {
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
            val ctxLm = lm
            if (ctxLm == null) {
                val t = best[fixkey(w)]
                val h = w + "्"   // a dropped halanta: पढ्छन -> पढ्छन्
                val fh = f(h)
                if (w.last() in "नतदमक" && fh >= halantaMin && fh >= snapRatio * fw && fh > f(t)) return h
                val ft = f(t)
                // a rare spelling snaps to a far more common one with the same sounds; an anusvara/chandrabindu swap is a style choice and stays
                if (t != null && t != w && ft >= snapMinTgt && (fw <= snapMaxSrc || ft >= snapRatio * fw) &&
                    t.replace("ँ", "ं") != w.replace("ँ", "ं")
                ) return t
            } else {
                val cands = ArrayList<String>(MAX_FIXKEY_CANDS)
                cands.add(w)
                val h = w + "्"
                val fh = f(h)
                if (w.last() in "नतदमक" && fh >= halantaMin && fh >= snapRatio * fw && h !in cands) {
                    cands.add(h)
                }
                val fkList = topByFixkey[fixkey(w)]
                if (fkList != null) {
                    for (c in fkList) {
                        if (cands.size >= MAX_FIXKEY_CANDS) break
                        if (c == w || c in cands) continue
                        val fc = f(c)
                        if (fc >= snapMinTgt && (fw <= snapMaxSrc || fc >= snapRatio * fw) &&
                            c.replace("ँ", "ं") != w.replace("ँ", "ं")
                        ) {
                            cands.add(c)
                        }
                    }
                }
                if (cands.size > 1) {
                    var bestCand = cands[0]
                    var bestScore = Double.NEGATIVE_INFINITY
                    var bestFreq = -1
                    for (c in cands) {
                        val lpPrev = ctxLm.lp(prevWord, c, CTX_LM_LAM)
                        val lpNext = if (nextWord != null) ctxLm.lp(c, nextWord, CTX_LM_LAM) else 0.0
                        val score = prior(c) + CTX_LM_WEIGHT * (lpPrev + lpNext)
                        val fc = f(c)
                        if (score > bestScore ||
                            (score == bestScore && (fc > bestFreq || (fc == bestFreq && c < bestCand)))
                        ) {
                            bestScore = score
                            bestCand = c
                            bestFreq = fc
                        }
                    }
                    return bestCand
                }
            }
        }
        return w
    }

    private fun prevWordInClause(arr: Array<String>, idx: Int): String? {
        var j = idx - 1
        while (j >= 0) {
            val t = arr[j]
            if (t.isEmpty() || isSpace(t)) {
                if ('\n' in t) return null
                j--
                continue
            }
            return if (isWord(t)) t else null
        }
        return null
    }

    private fun nextWordInClause(list: List<String>, idx: Int): String? {
        var j = idx + 1
        while (j < list.size) {
            val t = list[j]
            if (t.isEmpty() || isSpace(t)) {
                if ('\n' in t) return null
                j++
                continue
            }
            return if (isWord(t)) t else null
        }
        return null
    }

    private fun nextNonSpaceToken(arr: Array<String>, idx: Int): String? {
        for (k in idx + 1 until arr.size) {
            val t = arr[k]
            if (t.isNotEmpty() && !isSpace(t)) return t
        }
        return null
    }

    private fun prevNonSpaceToken(arr: Array<String>, idx: Int): String? {
        for (k in idx - 1 downTo 0) {
            val t = arr[k]
            if (t.isNotEmpty() && !isSpace(t)) return t
        }
        return null
    }

    private fun nextNonSpaceIndex(arr: Array<String>, idx: Int): Int {
        for (k in idx + 1 until arr.size) {
            val t = arr[k]
            if (t.isNotEmpty() && !isSpace(t)) return k
        }
        return -1
    }

    /**
     * Pre-join standalone `कि` / `की` disambiguation:
     *  - Conjunction `की` after verbs/particles/clause breaks becomes `कि` (and is not joined).
     *  - Feminine genitive `कि` before feminine kinship nouns becomes `की` (and joins cleanly).
     */
    private fun disambiguateKi(nw: Array<String>) {
        val n = nw.size
        for (i in 0 until n) {
            val w = nw[i]
            if (w != "कि" && w != "की") continue
            val prev = prevNonSpaceToken(nw, i)
            val nextIdx = nextNonSpaceIndex(nw, i)
            val next = if (nextIdx >= 0) nw[nextIdx] else null
            val next2Idx = if (nextIdx >= 0) nextNonSpaceIndex(nw, nextIdx) else -1
            val next2 = if (next2Idx >= 0) nw[next2Idx] else null
            val nextIsKinship = next != null && isFeminineKinshipNoun(next) && !isInstitutionalHead(next2)
            if (w == "की") {
                if (nextIsKinship) continue
                val prevIsBreak = prev == null || !isWord(prev) || prev in KI_CONJ_PREV_WORDS || isLikelyVerbForKi(prev)
                if (prevIsBreak) {
                    nw[i] = "कि"
                }
            } else { // w == "कि"
                if (nextIsKinship &&
                    i >= 2 &&
                    nw[i - 1] == " " &&
                    prev != null &&
                    isWord(prev) &&
                    prev !in postpositions &&
                    prev !in KI_CONJ_PREV_WORDS &&
                    prev !in SUBORD_CONJUNCTIONS &&
                    !isLikelyVerbForKi(prev)
                ) {
                    nw[i] = "की"
                }
            }
        }
    }

    /**
     * Post-join genitive & possessive `को` / `का` / `की` agreement:
     *  - Feminine agreement for closed-set possessive pronouns and noun+`को` before feminine kinship nouns.
     *  - Plural agreement for closed-set possessive pronouns before explicit `...हरू` plural nouns.
     */
    private fun applyGenitiveAgreement(nw: Array<String>) {
        val n = nw.size
        for (i in 0 until n) {
            val w = nw[i]
            if (!isWord(w)) continue
            // Next token must be separated only by horizontal whitespace (no punctuation/newline).
            val nextIdx = nextSpaceOnlyWordIndex(nw, i)
            if (nextIdx < 0) continue
            val next = nw[nextIdx]
            val next2Idx = nextSpaceOnlyWordIndex(nw, nextIdx)
            val next2 = if (next2Idx >= 0) nw[next2Idx] else null

            val femPoss = POSS_TO_FEM[w]
            if (femPoss != null) {
                if (isFeminineKinshipNoun(next) && !isInstitutionalHead(next2)) {
                    nw[i] = femPoss
                } else if (isExplicitPluralHaru(next)) {
                    nw[i] = POSS_TO_PLURAL[w] ?: w
                }
                continue
            }

            if (w.endsWith("को") && w.length >= 4 &&
                isFeminineKinshipNoun(next) &&
                !isInstitutionalHead(next2) &&
                !isParticipleKo(w) &&
                w !in NON_GENITIVE_KO_WORDS
            ) {
                nw[i] = w.dropLast(2) + "की"
            }
        }
    }

    private fun nextSpaceOnlyWordIndex(nw: Array<String>, idx: Int): Int {
        var k = idx + 1
        var sawSpace = false
        while (k < nw.size) {
            val t = nw[k]
            if (t.isEmpty()) {
                k++
                continue
            }
            if (isSpace(t)) {
                if ('\n' in t) return -1
                sawSpace = true
                k++
                continue
            }
            return if (sawSpace && isWord(t)) k else -1
        }
        return -1
    }

    // ------------------------------------------------------------------ Subject-verb agreement

    private enum class Subj { S1S, S1P, S2M, S2L, S2H, S3S, S3P, S3H }

    private data class QuoteFrame(val openQuote: String, val subj: Subj?, val skipClause: Boolean)

    /**
     * Intra-clause subject-verb agreement with strong precision guardrails so clean formal Nepali
     * is never falsely edited.
     */
    private fun applySubjectVerbAgreement(nw: Array<String>) {
        val n = nw.size
        var subj: Subj? = null
        var skipClause = false
        val quoteStack = ArrayDeque<QuoteFrame>()
        var prevWord: String? = null
        var i = 0
        while (i < n) {
            val t = nw[i]
            if (t.isEmpty()) {
                i++
                continue
            }
            if (isSpace(t)) {
                if ('\n' in t) {
                    subj = null
                    skipClause = false
                    prevWord = null
                }
                i++
                continue
            }
            // Quote stack handling
            if (t in QUOTE_CHARS) {
                if (t == "”" || t == "’") {
                    val expected = if (t == "”") "“" else "‘"
                    if (quoteStack.isNotEmpty() && quoteStack.last().openQuote == expected) {
                        val frame = quoteStack.removeLast()
                        subj = frame.subj
                        skipClause = frame.skipClause
                    } else {
                        subj = null
                        skipClause = false
                    }
                } else if ((t == "\"" || t == "'") && quoteStack.isNotEmpty() && quoteStack.last().openQuote == t) {
                    val frame = quoteStack.removeLast()
                    subj = frame.subj
                    skipClause = frame.skipClause
                } else {
                    quoteStack.addLast(QuoteFrame(t, subj, skipClause))
                    subj = null
                    skipClause = false
                }
                prevWord = null
                i++
                continue
            }
            // Clause / sentence punctuation resets active subject
            if (!isWord(t)) {
                if (t in CLAUSE_RESET_PUNCT) {
                    subj = null
                    skipClause = false
                }
                prevWord = null
                i++
                continue
            }

            // Subordinating conjunctions reset active subject
            if (t in SUBORD_CONJUNCTIONS) {
                subj = null
                skipClause = false
                prevWord = t
                i++
                continue
            }

            // Coordinated subject detection: `म र X` / `X र म` -> S1P; other `X र Y` with subject pronoun -> skipClause
            val nextIdx = nextSpaceOnlyWordIndex(nw, i)
            if (nextIdx >= 0 && nw[nextIdx] == "र") {
                val afterRaIdx = nextSpaceOnlyWordIndex(nw, nextIdx)
                if (afterRaIdx >= 0) {
                    val rhs = nw[afterRaIdx]
                    val lhsSubj = SUBJ_MAP[t]
                    val rhsSubj = SUBJ_MAP[rhs]
                    if ((lhsSubj == Subj.S1S && !isObliquePronoun(rhs)) ||
                        (rhsSubj == Subj.S1S && !isObliquePronoun(t) && t !in SUBORD_CONJUNCTIONS)
                    ) {
                        subj = Subj.S1P
                        skipClause = false
                        prevWord = rhs
                        i = afterRaIdx + 1
                        continue
                    } else if (lhsSubj != null || rhsSubj != null) {
                        subj = null
                        skipClause = true
                        prevWord = rhs
                        i = afterRaIdx + 1
                        continue
                    }
                }
            }

            // Subject pronoun detection (nominative/ergative only; oblique pronouns are not in SUBJ_MAP)
            val detected = SUBJ_MAP[t]
            if (detected != null) {
                if (!skipClause) subj = detected
                prevWord = t
                i++
                continue
            }

            val nextNonSpace = nextNonSpaceToken(nw, i)

            // Relative / attributive participle modifying a following non-auxiliary word resets subject
            if (subj != null && isAttributiveParticiple(t) && nextNonSpace != null && isWord(nextNonSpace) &&
                nextNonSpace !in PERFECT_AUX_WORDS && nextNonSpace !in CLAUSE_FINAL_PARTICLES &&
                nextNonSpace !in SUBORD_CONJUNCTIONS && nextNonSpace != "र"
            ) {
                subj = null
                skipClause = false
                prevWord = t
                i++
                continue
            }

            // Verb agreement at clause-final (or pre-particle / pre-conjunction / pre-र) position
            val activeSubj = subj
            if (activeSubj != null && !skipClause && isClauseFinalPosition(nextNonSpace)) {
                val isConditional = t == "भए" || nextNonSpace == "भने" || nextNonSpace == "तापनि" || nextNonSpace == "तैपनि"
                val isHonorificOrPassivePerfectAux = prevWord != null && (
                    prevWord.endsWith("नुभएको") || prevWord.endsWith("नुभएका") || prevWord.endsWith("नुभएकी") ||
                        prevWord.endsWith("िएको") || prevWord.endsWith("िएका") || prevWord.endsWith("िएकी")
                    ) && t in PERFECT_AUX_WORDS
                val isInfinitiveHo = prevWord != null && prevWord.endsWith("ने") && t in HO_PARADIGM_WORDS
                if (!isConditional && !isHonorificOrPassivePerfectAux && !isInfinitiveHo) {
                    val fixed = agreeVerb(t, activeSubj)
                    if (fixed != null && fixed != t) {
                        nw[i] = fixed
                    }
                }
            }

            prevWord = nw[i]
            i++
        }
    }

    private fun isClauseFinalPosition(nextNonSpace: String?): Boolean {
        if (nextNonSpace == null) return true
        if (nextNonSpace in CLAUSE_RESET_PUNCT || nextNonSpace in QUOTE_CHARS) return true
        if (nextNonSpace in SUBORD_CONJUNCTIONS || nextNonSpace in CLAUSE_FINAL_PARTICLES || nextNonSpace == "र") return true
        return false
    }

    private fun agreeVerb(w: String, subj: Subj): String? {
        // 1. Standalone copula / auxiliary paradigms
        if (w in CHA_PARADIGM_WORDS) {
            return when (subj) {
                Subj.S1S -> if (w == "छु") w else "छु"
                Subj.S1P -> if (w == "छौं" || w == "छौँ") w else "छौं"
                Subj.S2M -> if (w == "छौ") w else "छौ"
                Subj.S2L -> if (w == "छस्" || w == "छेस्") w else "छस्"
                Subj.S2H, Subj.S3H -> if (w == "हुनुहुन्छ") w else "हुनुहुन्छ"
                Subj.S3S -> if (w == "छ" || w == "छिन्") w else "छ"
                Subj.S3P -> if (w == "छन्" || w == "छिन्") w else "छन्"
            }
        }
        if (w in THIYO_PARADIGM_WORDS) {
            return when (subj) {
                Subj.S1S -> if (w == "थिएँ" || w == "थें" || w == "थेँ") w else "थिएँ"
                Subj.S1P -> if (w == "थियौं" || w == "थियौँ" || w == "थ्यौं" || w == "थ्यौँ") w else "थियौं"
                Subj.S2M -> if (w == "थियौ" || w == "थ्यौ") w else "थियौ"
                Subj.S2L -> if (w == "थिएस्" || w == "थिइस्" || w == "थिस्") w else "थिएस्"
                Subj.S2H, Subj.S3H -> if (w == "हुनुहुन्थ्यो") w else "हुनुहुन्थ्यो"
                Subj.S3S -> if (w == "थियो" || w == "थ्यो" || w == "थिइन्") w else "थियो"
                Subj.S3P -> if (w == "थिए" || w == "थ्ये" || w == "थिइन्") w else "थिए"
            }
        }
        if (w in HO_PARADIGM_WORDS) {
            return when (subj) {
                Subj.S1S -> if (w == "हुँ") w else "हुँ"
                Subj.S1P -> if (w == "हौं" || w == "हौँ") w else "हौं"
                Subj.S2M -> if (w == "हौ") w else "हौ"
                Subj.S2L -> if (w == "होस्") w else "होस्"
                Subj.S2H, Subj.S3H -> if (w == "हुनुहुन्छ") w else "हुनुहुन्छ"
                Subj.S3S -> if (w == "हो") w else "हो"
                Subj.S3P -> if (w == "हुन्") w else "हुन्"
            }
        }

        // 2. Irregular simple past paradigms (गयो, भयो, आयो, खायो, दियो, लियो)
        for (p in IRREGULAR_PAST_PARADIGMS) {
            if (w in p.allForms) {
                val allowed = p.allowedFor(subj)
                return if (w in allowed) w else p.canonicalFor(subj)
            }
        }

        // 3. Honorific present / negative present / past -> downgrade if subject is non-honorific
        if (w.endsWith("नुहुन्छ") && w.length > 7) {
            if (subj == Subj.S2H || subj == Subj.S3H) return w
            val infStem = w.dropLast(7)
            val presStem = infStemToPresentStem(infStem) ?: return null
            val cand = presStem + presentEndingFor(subj)
            return if (isKnownOrValidVerb(cand, infStem)) cand else null
        }
        if (w.endsWith("नुहुन्न") && w.length > 7) {
            if (subj == Subj.S2H || subj == Subj.S3H) return w
            val infStem = w.dropLast(7)
            val presStem = infStemToNegPresentStem(infStem) ?: return null
            val cand = presStem + negPresentEndingFor(subj)
            return if (isKnownOrValidVerb(cand, infStem)) cand else null
        }
        if (w.endsWith("नुभयो") && w.length > 6) {
            if (subj == Subj.S2H || subj == Subj.S3H) return w
            val infStem = w.dropLast(6)
            return infStemToSimplePast(infStem, subj)
        }

        // 4. Negative present tense: <stem> + दैनँ/दैनौं/दैनौँ/दैनौ/दैनस्/दैनेस्/दैनन्/दैनिन्/दैन
        for (end in NEG_PRESENT_ENDINGS) {
            if (w.length > end.length + 1 && w.endsWith(end)) {
                if (isValidNegPresentEnding(end, subj)) return w
                val stem = w.dropLast(end.length)
                if (subj == Subj.S2H || subj == Subj.S3H) {
                    val infStem = negPresentStemToInfStem(stem) ?: return null
                    val cand = infStem + "नुहुन्न"
                    return if (isKnownOrValidVerb(cand, infStem)) cand else null
                }
                val cand = stem + negPresentEndingFor(subj)
                val infStem = negPresentStemToInfStem(stem)
                return if (isKnownOrValidVerb(cand, infStem)) cand else null
            }
        }

        // 5. Regular present tense: <stem> + छु/छौं/छौँ/छौ/छस्/छेस्/छन्/छिन्/छ
        for (end in PRESENT_ENDINGS) {
            if (w.length > end.length + 1 && w.endsWith(end)) {
                val stem = w.dropLast(end.length)
                // Guard: present stems end with halanta (्), chandrabindu+u (उँ/उ), or द (गर्दछ)
                if (!(stem.endsWith("्") || stem.endsWith("उँ") || stem.endsWith("उ") || stem.endsWith("द"))) continue
                val infStem = presentStemToInfStem(stem) ?: continue
                if (isValidPresentEnding(end, subj)) return w
                if (subj == Subj.S2H || subj == Subj.S3H) {
                    val cand = infStem + "नुहुन्छ"
                    return if (isKnownOrValidVerb(cand, infStem)) cand else null
                }
                val cand = stem + presentEndingFor(subj)
                return if (isKnownOrValidVerb(cand, infStem)) cand else null
            }
        }

        // 6. Regular consonant-stem & vowel-stem simple past (e.g. गर्यो/गरें, पढ्यो/पढें, बनायो/बनाएँ)
        return agreeRegularPast(w, subj)
    }

    private fun isKnownOrValidVerb(cand: String, infStem: String?): Boolean {
        if (f(cand) > 0) return true
        if (infStem != null && f(infStem + "नु") >= VERB_INF_MIN_FREQ) return true
        return false
    }

    private fun presentEndingFor(subj: Subj): String = when (subj) {
        Subj.S1S -> "छु"
        Subj.S1P -> "छौं"
        Subj.S2M -> "छौ"
        Subj.S2L -> "छस्"
        Subj.S3S -> "छ"
        Subj.S3P -> "छन्"
        Subj.S2H, Subj.S3H -> "नुहुन्छ"
    }

    private fun isValidPresentEnding(end: String, subj: Subj): Boolean = when (subj) {
        Subj.S1S -> end == "छु"
        Subj.S1P -> end == "छौं" || end == "छौँ"
        Subj.S2M -> end == "छौ"
        Subj.S2L -> end == "छस्" || end == "छेस्"
        Subj.S3S -> end == "छ" || end == "छिन्"
        Subj.S3P -> end == "छन्" || end == "छिन्"
        Subj.S2H, Subj.S3H -> false
    }

    private fun negPresentEndingFor(subj: Subj): String = when (subj) {
        Subj.S1S -> "दैनँ"
        Subj.S1P -> "दैनौं"
        Subj.S2M -> "दैनौ"
        Subj.S2L -> "दैनस्"
        Subj.S3S -> "दैन"
        Subj.S3P -> "दैनन्"
        Subj.S2H, Subj.S3H -> "नुहुन्न"
    }

    private fun isValidNegPresentEnding(end: String, subj: Subj): Boolean = when (subj) {
        Subj.S1S -> end == "दैनँ" || end == "दिनँ"
        Subj.S1P -> end == "दैनौं" || end == "दैनौँ"
        Subj.S2M -> end == "दैनौ"
        Subj.S2L -> end == "दैनस्" || end == "दैनेस्" || end == "दिनस्"
        Subj.S3S -> end == "दैन" || end == "दैनिन्" || end == "दिनन्"
        Subj.S3P -> end == "दैनन्" || end == "दैनिन्"
        Subj.S2H, Subj.S3H -> false
    }

    private fun presentStemToInfStem(stem: String): String? {
        // e.g. गर् -> गर्नु, पढ् -> पढ्नु, लेख् -> लेख्नु; जान् -> जानु (not जान्नु), खान् -> खानु, दिन् -> दिनु, लिन् -> लिनु, हुन् -> हुनु
        if (stem.endsWith("्")) {
            val cFreq = f(stem + "नु")
            if (stem.endsWith("न्") && stem.length > 2) {
                val vStem = stem.dropLast(2)
                val vFreq = f(vStem + "नु")
                if (vFreq >= VERB_INF_MIN_FREQ && vFreq >= cFreq) return vStem
            }
            if (cFreq >= VERB_INF_MIN_FREQ) return stem
            return null
        }
        if (stem.endsWith("द") && stem.length > 2 && stem[stem.length - 2] == '्') {
            val cStem = stem.dropLast(1)
            if (f(cStem + "नु") >= VERB_INF_MIN_FREQ) return cStem
        }
        // e.g. आउँ -> आउनु, पाउँ -> पाउनु, गाउँ -> गाउनु
        if (stem.endsWith("उँ") && stem.length > 2) {
            val vStem = stem.dropLast(2) + "उ"
            if (f(vStem + "नु") >= VERB_INF_MIN_FREQ) return vStem
        }
        if (stem.endsWith("उ") && stem.length > 1) {
            if (f(stem + "नु") >= VERB_INF_MIN_FREQ) return stem
        }
        return null
    }

    private fun infStemToPresentStem(infStem: String): String? {
        if (infStem.endsWith("्")) return infStem
        if (infStem.endsWith("उ") && infStem.length > 1) return infStem.dropLast(1) + "उँ"
        if (infStem.isNotEmpty()) return infStem + "न्"
        return null
    }

    private fun negPresentStemToInfStem(stem: String): String? {
        if (stem.endsWith("्") && f(stem + "नु") >= VERB_INF_MIN_FREQ) return stem
        if (stem.endsWith("उँ") && stem.length > 2) {
            val vStem = stem.dropLast(2) + "उ"
            if (f(vStem + "नु") >= VERB_INF_MIN_FREQ) return vStem
        }
        if (stem.endsWith("ँ") && stem.length > 1) {
            val vStem = stem.dropLast(1)
            if (f(vStem + "नु") >= VERB_INF_MIN_FREQ) return vStem
        }
        if (f(stem + "नु") >= VERB_INF_MIN_FREQ) return stem
        return null
    }

    private fun infStemToNegPresentStem(infStem: String): String? {
        if (infStem.endsWith("्")) return infStem
        if (infStem.endsWith("उ") && infStem.length > 1) return infStem.dropLast(1) + "उँ"
        if (infStem.isNotEmpty()) return infStem + "ँ"
        return null
    }

    private fun infStemToSimplePast(infStem: String, subj: Subj): String? {
        for (p in IRREGULAR_PAST_PARADIGMS) {
            if (p.infStem == infStem) return p.canonicalFor(subj)
        }
        if (infStem.endsWith("्") && infStem.length >= 2) {
            val base = infStem.dropLast(1)
            val cand = when (subj) {
                Subj.S1S -> base + "ें"
                Subj.S1P -> base + "्यौं"
                Subj.S2M -> base + "्यौ"
                Subj.S2L -> base + "िस्"
                Subj.S3S -> base + "्यो"
                Subj.S3P -> base + "े"
                Subj.S2H, Subj.S3H -> infStem + "नुभयो"
            }
            return if (isKnownOrValidVerb(cand, infStem)) cand else null
        }
        if (infStem.endsWith("उ") && infStem.length >= 2) {
            val base = infStem.dropLast(1)
            val cand = when (subj) {
                Subj.S1S -> base + "एँ"
                Subj.S1P -> base + "यौं"
                Subj.S2M -> base + "यौ"
                Subj.S2L -> base + "इस्"
                Subj.S3S -> base + "यो"
                Subj.S3P -> base + "ए"
                Subj.S2H, Subj.S3H -> infStem + "नुभयो"
            }
            return if (isKnownOrValidVerb(cand, infStem)) cand else null
        }
        return null
    }

    private fun agreeRegularPast(w: String, subj: Subj): String? {
        // Consonant-stem past (e.g. गर्यो/गरें/गर्यौं/गर्यौ/गरिस्/गरे/गरिन्/गर्नुभयो, पढ्यो/पढें, भन्यो/भनें)
        for ((end, allowedSubjs) in CONS_PAST_ENDINGS) {
            if (w.length > end.length + 1 && w.endsWith(end)) {
                val base = w.dropLast(end.length)
                val infStem = base + "्"
                if (f(infStem + "नु") < VERB_INF_MIN_FREQ) continue
                if (subj in allowedSubjs) return w
                return infStemToSimplePast(infStem, subj)
            }
        }
        // Vowel-stem past (e.g. बनायो/बनाएँ/बनायौं/बनायौ/बनाइस्/बनाए/बनाइन्/बनाउनुभयो)
        for ((end, allowedSubjs) in VOWEL_PAST_ENDINGS) {
            if (w.length > end.length + 1 && w.endsWith(end)) {
                val base = w.dropLast(end.length)
                val infStem = base + "उ"
                if (f(infStem + "नु") < VERB_INF_MIN_FREQ) continue
                if (subj in allowedSubjs) return w
                return infStemToSimplePast(infStem, subj)
            }
        }
        return null
    }

    fun fix(text: String): String {
        val toks = tokens(norm(text))
        val n = toks.size
        val nw = toks.toTypedArray()
        for (i in 0 until n) {
            val w = toks[i]
            if (isWord(w)) {
                if (lm != null) {
                    val prev = prevWordInClause(nw, i)
                    val next = nextWordInClause(toks, i)
                    nw[i] = fixWord(w, prev, next)
                } else {
                    nw[i] = fixWord(w)
                }
            } else if ((w == "|" || w == ".") && i > 0 && (i + 1 == n || isSpace(toks[i + 1]))) {
                // a pipe or full stop closing a Devanagari sentence is a danda
                val j = if (!isSpace(toks[i - 1]) || w == ".") i - 1 else i - 2
                if (j >= 0 && isWord(toks[j]) && !(w == "." && j != i - 1)) nw[i] = "।"
            }
        }
        // pre-join standalone कि / की disambiguation
        disambiguateKi(nw)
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
        // Re-tokenize joined output so post-join Byakaran passes see merged words (e.g. रामको, तपाईंको, हामीहरू, गर्नुभयो)
        val merged = tokens(nw.joinToString("")).toTypedArray()
        applyGenitiveAgreement(merged)
        applySubjectVerbAgreement(merged)
        // spacing around punctuation
        val mn = merged.size
        for (i in 0 until mn) {
            val w = merged[i]
            if (w in spaceBeforePunct && i > 0 && isSpace(merged[i - 1]) && '\n' !in merged[i - 1]) merged[i - 1] = ""
            else if (isSpace(w) && '\n' !in w && w.length > 1) merged[i] = " "
            else if (w in AFTER_PUNCT && i + 1 < mn && isWord(merged[i + 1])) merged[i] = "$w "
        }
        return merged.joinToString("")
    }

    private data class IrregularPast(
        val infStem: String,
        val s1s: Set<String>,
        val s1p: Set<String>,
        val s2m: Set<String>,
        val s2l: Set<String>,
        val s2h3h: Set<String>,
        val s3s: Set<String>,
        val s3p: Set<String>,
    ) {
        val allForms: Set<String> = s1s + s1p + s2m + s2l + s2h3h + s3s + s3p
        fun allowedFor(subj: Subj): Set<String> = when (subj) {
            Subj.S1S -> s1s
            Subj.S1P -> s1p
            Subj.S2M -> s2m
            Subj.S2L -> s2l
            Subj.S2H, Subj.S3H -> s2h3h
            Subj.S3S -> s3s
            Subj.S3P -> s3p
        }
        fun canonicalFor(subj: Subj): String = allowedFor(subj).first()
    }

    companion object {
        private const val MAX_FIXKEY_CANDS = 5
        private const val CTX_LM_WEIGHT = 0.6
        private const val CTX_LM_LAM = 0.85
        private const val VERB_INF_MIN_FREQ = 20

        private val TOKEN = Regex("[\\u0900-\\u0963\\u0971-\\u097F\\u200C\\u200D]+|[0-9\\u0966-\\u096F]+|(?U)\\s+|.", RegexOption.DOT_MATCHES_ALL)
        private val WORD = Regex("[\\u0900-\\u0963\\u0971-\\u097F]+")
        private val SPACE = Regex("(?U)\\s+")
        private val NASAL = Regex("[ङञणन]्")
        private val AFTER_PUNCT = setOf("।", "?", "!", ",")

        // Feminine kinship nouns (optionally followed by case suffixes)
        private val FEMININE_KINSHIP_BASES = setOf(
            "आमा", "दिदी", "बहिनी", "छोरी", "श्रीमती", "पत्नी", "बुहारी",
            "भाउजू", "भाउजु", "काकी", "माइजू", "माइजु", "फुपू", "फुपु",
            "सानीमा", "ठूलीआमा", "ठुलीआमा", "हजुरआमा", "नातिनी", "भतिजी",
            "भान्जी", "साली", "सासू", "सासु", "नन्द", "आमाजू", "आमाजु",
            "प्रेमिका", "दुलही", "बेहुली",
        )
        private val KINSHIP_CASE_SUFFIXES = listOf("लाई", "सँग", "संग", "बाट", "ले", "को", "का", "की", "मा")
        private val INSTITUTIONAL_HEADS = setOf(
            "समूह", "समुह", "समिति", "संघ", "सङ्घ", "संस्था", "संगठन", "सङ्गठन",
            "परिषद्", "परिषद", "महासंघ", "महासङ्घ", "मञ्च", "मंच", "क्लब",
            "सञ्जाल", "सन्जाल", "अभियान", "कोष", "कार्यक्रम", "प्रतिष्ठान", "ट्रस्ट",
            "आश्रम", "दिवस",
        )
        private val INSTITUTIONAL_SUFFIXES = listOf("हरूलाई", "हरूसँग", "हरूबाट", "हरूले", "हरूको", "हरूका", "हरूकी", "हरूमा", "हरू", "लाई", "सँग", "संग", "बाट", "ले", "को", "का", "की", "मा")

        private val POSS_TO_FEM = mapOf(
            "मेरो" to "मेरी",
            "तिम्रो" to "तिम्री",
            "तेरो" to "तेरी",
            "हाम्रो" to "हाम्री",
            "उसको" to "उसकी",
            "उनको" to "उनकी",
            "उहाँको" to "उहाँकी",
            "तपाईंको" to "तपाईंकी",
            "तपाईँको" to "तपाईँकी",
        )
        private val POSS_TO_PLURAL = mapOf(
            "मेरो" to "मेरा",
            "तिम्रो" to "तिम्रा",
            "तेरो" to "तेरा",
            "हाम्रो" to "हाम्रा",
            "उसको" to "उसका",
            "उनको" to "उनका",
            "उहाँको" to "उहाँका",
            "तपाईंको" to "तपाईंका",
            "तपाईँको" to "तपाईँका",
        )
        private val HARU_CASE_SUFFIXES = listOf("हरूलाई", "हरूसँग", "हरूबाट", "हरूदेखि", "हरूसम्म", "हरूले", "हरूको", "हरूका", "हरूकी", "हरूमा", "हरू")
        private val NON_GENITIVE_KO_WORDS = setOf(
            "अर्को", "यसको", "त्यसको", "जसको", "जस्को", "सोको", "कोको", "भोको", "पाको", "डाको",
            "पोको", "डोको", "धोको", "बोको", "छोको", "लोको", "रोको", "टोको",
        )

        private val KI_CONJ_PREV_WORDS = setOf(
            "छ", "हो", "हुन्", "हौ", "हौँ", "हौं", "हुँ", "भो", "होइन", "हैन", "होला", "होलान्",
            "रहेछ", "रहेछन्", "छैन", "छैनन्", "छैनौ", "छैनौँ", "छैनौं", "पनि", "त", "नि", "नै",
            "न", "र", "वा", "अथवा", "के", "कहाँ", "कहिले", "किन", "कसरी", "कति", "कुन", "को",
            "मात्र", "मात्रै", "सायद", "अझ", "अझै", "फेरि", "अब", "तब", "थाहा", "निश्चित", "स्पष्ट", "सम्भव",
            "भने", "भन्ने", "भनेर", "भनी", "जस्तो", "जस्तै", "यस्तो", "त्यस्तो",
        )
        private val KI_VERB_ENDINGS = listOf(
            "नुहुन्छ", "नुहुन्थ्यो", "नुहुन्न", "नुभयो", "नुभएन", "नुहोस्", "नुस्",
            "हुन्छन्", "हुन्छौं", "हुन्छौँ", "हुन्छौ", "हुन्छु", "हुन्छ", "हुन्न", "हुन्थ्यो", "हुनेछ",
            "थियौं", "थियौँ", "थियौ", "थिएँ", "थियो", "थिए", "थिइन्", "थिएस्", "थिइस्", "थ्यौं", "थ्यौँ", "थ्यौ", "थ्यो", "थ्ये",
            "छौं", "छौँ", "छौ", "छु", "छन्", "छिन्", "छस्", "छेस्",
            "दैनौं", "दैनौँ", "दैनौ", "दैनन्", "दैनिन्", "दैनँ", "दैनस्", "दैन",
            "नेछन्", "नेछौं", "नेछौँ", "नेछौ", "नेछु", "नेछिन्", "नेछ",
            "भएनन्", "भएनौ", "भएन", "भयो", "भए", "भएँ", "भयौ", "भयौं", "भयौँ", "भइन्",
            "पर्दैन", "पर्‍यो", "पर्यो", "पर्थ्यो", "पर्छ", "पर्ने",
            "सक्दैन", "सक्यो", "सक्छ",
            "गर्दैन", "गर्‍यो", "गर्यो", "गरे", "गरें", "गरेँ", "गर्छ",
            "भन्यो", "भने", "भनें", "भनेँ", "भनिन्", "सोध्यो", "सोधे", "बतायो", "देखियो", "लाग्यो", "लाग्छ",
            "गयो", "गए", "गएँ", "गयौ", "गयौं", "गयौँ", "गइन्",
            "आयो", "आए", "आएँ", "आयौ", "आयौं", "आयौँ", "आइन्",
            "दियो", "दिए", "दिएँ", "लियो", "लिए", "लिएँ", "खायो", "खाए", "खाएँ",
            "पढ्यो", "लेख्यो", "बस्यो", "सुन्यो", "हेर्यो", "जान्यो", "बुझ्यो",
            "एको", "एका", "एकी", "ेको", "ेका", "ेकी", "दै", "ेर", "ें", "ेँ", "एँ", "यौ", "यौँ", "यौं",
        )

        private val SUBJ_MAP = mapOf(
            "म" to Subj.S1S, "मैले" to Subj.S1S,
            "हामी" to Subj.S1P, "हामीले" to Subj.S1P, "हामीहरू" to Subj.S1P, "हामीहरूले" to Subj.S1P,
            "तिमी" to Subj.S2M, "तिमीले" to Subj.S2M, "तिमीहरू" to Subj.S2M, "तिमीहरूले" to Subj.S2M,
            "तँ" to Subj.S2L, "तैँले" to Subj.S2L, "तैंले" to Subj.S2L, "तँले" to Subj.S2L,
            "तपाईं" to Subj.S2H, "तपाईँ" to Subj.S2H, "तपाईंले" to Subj.S2H, "तपाईँले" to Subj.S2H,
            "तपाईंहरू" to Subj.S2H, "तपाईँहरू" to Subj.S2H, "तपाईंहरूले" to Subj.S2H, "तपाईँहरूले" to Subj.S2H,
            "ऊ" to Subj.S3S, "उसले" to Subj.S3S,
            "उनी" to Subj.S3P, "उनले" to Subj.S3P, "उनीहरू" to Subj.S3P, "उनीहरूले" to Subj.S3P,
            "तिनी" to Subj.S3P, "तिनले" to Subj.S3P, "तिनीहरू" to Subj.S3P, "तिनीहरूले" to Subj.S3P,
            "उहाँ" to Subj.S3H, "उहाँले" to Subj.S3H, "उहाँहरू" to Subj.S3H, "उहाँहरूले" to Subj.S3H,
        )

        private val OBLIQUE_PRONOUN_SUFFIXES = listOf("लाई", "सँग", "संग", "बाट", "देखि", "सम्म", "मा", "को", "का", "की", "रो", "री", "रा")
        private val OBLIQUE_PRONOUN_STEMS = setOf("म", "मे", "हामी", "हाम", "तिमी", "तिम", "तँ", "ते", "तपाईं", "तपाईँ", "उस", "उन", "उनी", "तिन", "तिनी", "उहाँ")

        private val SUBORD_CONJUNCTIONS = setOf(
            "कि", "तर", "किनभने", "किनकि", "अनि", "त्यसैले", "भने", "जब", "जसले", "जुन",
            "जसको", "जसमा", "जहाँ", "तैपनि", "तापनि", "अर्थात्", "वा", "अथवा", "नत्र",
            "यद्यपि", "जबकि", "भन्ने", "भनेर", "भनी",
        )
        private val CLAUSE_RESET_PUNCT = setOf("।", "॥", "?", "!", ",", ";", ":", "—", "–", "(", ")", "[", "]")
        private val QUOTE_CHARS = setOf("\"", "'", "“", "”", "‘", "’")
        private val CLAUSE_FINAL_PARTICLES = setOf("न", "है", "ल", "त", "नि", "रे", "क्यारे", "होला")

        private val PERFECT_AUX_WORDS = setOf(
            "छ", "छु", "छौ", "छौं", "छौँ", "छन्", "छिन्", "छस्", "छेस्",
            "छैन", "छैनन्", "छैनौ", "छैनौं", "छैनौँ", "छैनँ", "छुइनँ",
            "थियो", "थिए", "थिएँ", "थियौ", "थियौं", "थियौँ", "थिइन्", "थिएस्", "थिइस्", "थ्यो", "थ्ये", "थ्यौ", "थ्यौं", "थ्यौँ",
            "हो", "हुन्", "हौ", "हौं", "हौँ", "हुँ", "होस्", "होइन", "होइनन्", "होला", "होलान्",
            "हुनुहुन्छ", "हुनुहुन्थ्यो", "हुनुहुन्न", "हुनेछ", "रहेछ", "रहेछन्", "रहेछु", "रहेछौ", "रहेछौं",
        )

        private val CHA_PARADIGM_WORDS = setOf("छ", "छु", "छौ", "छौं", "छौँ", "छन्", "छिन्", "छस्", "छेस्")
        private val THIYO_PARADIGM_WORDS = setOf("थियो", "थिए", "थिएँ", "थें", "थेँ", "थियौ", "थियौं", "थियौँ", "थिइन्", "थिएस्", "थिइस्", "थिस्", "थ्यो", "थ्ये", "थ्यौ", "थ्यौं", "थ्यौँ")
        private val HO_PARADIGM_WORDS = setOf("हो", "हुँ", "हौं", "हौँ", "हौ", "होस्", "हुन्")

        private val PRESENT_ENDINGS = listOf("छौं", "छौँ", "छिन्", "छन्", "छस्", "छेस्", "छौ", "छु", "छ")
        private val NEG_PRESENT_ENDINGS = listOf("दैनौं", "दैनौँ", "दैनन्", "दैनिन्", "दैनँ", "दैनस्", "दैनेस्", "दैनौ", "दैन")

        private val CONS_PAST_ENDINGS = listOf(
            "्यौं" to setOf(Subj.S1P),
            "्यौँ" to setOf(Subj.S1P),
            "्यौ" to setOf(Subj.S2M),
            "्यो" to setOf(Subj.S3S),
            "िस्" to setOf(Subj.S2L),
            "िन्" to setOf(Subj.S3S, Subj.S3P),
            "ें" to setOf(Subj.S1S),
            "ेँ" to setOf(Subj.S1S),
            "े" to setOf(Subj.S3P),
        )
        private val VOWEL_PAST_ENDINGS = listOf(
            "यौं" to setOf(Subj.S1P),
            "यौँ" to setOf(Subj.S1P),
            "यौ" to setOf(Subj.S2M),
            "यो" to setOf(Subj.S3S),
            "इस्" to setOf(Subj.S2L),
            "इन्" to setOf(Subj.S3S, Subj.S3P),
            "एँ" to setOf(Subj.S1S),
            "ए" to setOf(Subj.S3P),
        )

        private val IRREGULAR_PAST_PARADIGMS = listOf(
            IrregularPast(
                infStem = "जा",
                s1s = setOf("गएँ"),
                s1p = setOf("गयौं", "गयौँ"),
                s2m = setOf("गयौ"),
                s2l = setOf("गइस्", "गएस्"),
                s2h3h = setOf("जानुभयो"),
                s3s = setOf("गयो", "गइन्"),
                s3p = setOf("गए", "गइन्"),
            ),
            IrregularPast(
                infStem = "हु",
                s1s = setOf("भएँ"),
                s1p = setOf("भयौं", "भयौँ"),
                s2m = setOf("भयौ"),
                s2l = setOf("भइस्", "भएस्"),
                s2h3h = setOf("हुनुभयो"),
                s3s = setOf("भयो", "भइन्"),
                s3p = setOf("भए", "भइन्"),
            ),
            IrregularPast(
                infStem = "आउ",
                s1s = setOf("आएँ"),
                s1p = setOf("आयौं", "आयौँ"),
                s2m = setOf("आयौ"),
                s2l = setOf("आइस्", "आएस्"),
                s2h3h = setOf("आउनुभयो"),
                s3s = setOf("आयो", "आइन्"),
                s3p = setOf("आए", "आइन्"),
            ),
            IrregularPast(
                infStem = "खा",
                s1s = setOf("खाएँ"),
                s1p = setOf("खायौं", "खायौँ"),
                s2m = setOf("खायौ"),
                s2l = setOf("खाइस्", "खाएस्"),
                s2h3h = setOf("खानुभयो"),
                s3s = setOf("खायो", "खाइन्"),
                s3p = setOf("खाए", "खाइन्"),
            ),
            IrregularPast(
                infStem = "दि",
                s1s = setOf("दिएँ"),
                s1p = setOf("दियौं", "दियौँ"),
                s2m = setOf("दियौ"),
                s2l = setOf("दिइस्", "दिएस्"),
                s2h3h = setOf("दिनुभयो"),
                s3s = setOf("दियो", "दिइन्"),
                s3p = setOf("दिए", "दिइन्"),
            ),
            IrregularPast(
                infStem = "लि",
                s1s = setOf("लिएँ"),
                s1p = setOf("लियौं", "लियौँ"),
                s2m = setOf("लियौ"),
                s2l = setOf("लिइस्", "लिएस्"),
                s2h3h = setOf("लिनुभयो"),
                s3s = setOf("लियो", "लिइन्"),
                s3p = setOf("लिए", "लिइन्"),
            ),
        )

        private fun isFeminineKinshipNoun(w: String): Boolean {
            if (w in FEMININE_KINSHIP_BASES) return true
            for (suf in KINSHIP_CASE_SUFFIXES) {
                if (w.length > suf.length && w.endsWith(suf) && w.dropLast(suf.length) in FEMININE_KINSHIP_BASES) {
                    return true
                }
            }
            return false
        }

        private fun isInstitutionalHead(w: String?): Boolean {
            if (w == null) return false
            if (w in INSTITUTIONAL_HEADS) return true
            for (suf in INSTITUTIONAL_SUFFIXES) {
                if (w.length > suf.length && w.endsWith(suf) && w.dropLast(suf.length) in INSTITUTIONAL_HEADS) {
                    return true
                }
            }
            return false
        }

        private fun isExplicitPluralHaru(w: String): Boolean {
            for (suf in HARU_CASE_SUFFIXES) {
                if (w.length > suf.length && w.endsWith(suf)) return true
            }
            return false
        }

        private fun isParticipleKo(w: String): Boolean =
            w.endsWith("नुभएको") || w.endsWith("िएको") || w.endsWith("एको") || w.endsWith("ेको")

        private fun isAttributiveParticiple(w: String): Boolean =
            w.length >= 4 && (
                w.endsWith("नुभएको") || w.endsWith("नुभएका") || w.endsWith("नुभएकी") ||
                    w.endsWith("िएको") || w.endsWith("िएका") || w.endsWith("िएकी") ||
                    w.endsWith("एको") || w.endsWith("एका") || w.endsWith("एकी") ||
                    w.endsWith("ेको") || w.endsWith("ेका") || w.endsWith("ेकी")
                )

        private fun isObliquePronoun(w: String): Boolean {
            for (suf in OBLIQUE_PRONOUN_SUFFIXES) {
                if (w.length > suf.length && w.endsWith(suf) && w.dropLast(suf.length) in OBLIQUE_PRONOUN_STEMS) {
                    return true
                }
            }
            return false
        }

        private fun isLikelyVerbForKi(w: String): Boolean {
            if (w == "यो" || w == "त्यो") return false
            if (w.endsWith("्छ") || w.endsWith("उँछ") || w.endsWith("उछ") || w.endsWith("दछ")) return true
            for (end in KI_VERB_ENDINGS) {
                if (w.length >= end.length && w.endsWith(end)) return true
            }
            return false
        }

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
