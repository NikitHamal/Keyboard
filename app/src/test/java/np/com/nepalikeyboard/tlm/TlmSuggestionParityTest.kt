package np.com.nepalikeyboard.tlm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TlmSuggestionParityTest {

    private fun assetFile(name: String): File {
        val candidates = listOf(
            File("src/main/assets/tlm/$name"),
            File("app/src/main/assets/tlm/$name"),
        )
        return candidates.first { it.exists() }
    }

    private fun loadRealEngine(usePrefixes: Boolean = true, useCtx: Boolean = false): HybridEngine {
        val cfg = Json.parseToJsonElement(assetFile("config.json").readText(Charsets.UTF_8)).jsonObject
        val vocab = Json.parseToJsonElement(assetFile("vocab.json").readText(Charsets.UTF_8)).jsonObject
        val m = cfg["cfg"]!!.jsonObject
        val srcVocab = vocab["src"]!!.jsonArray.map { it.jsonPrimitive.content }
        val tgtVocab = vocab["tgt"]!!.jsonArray.map { it.jsonPrimitive.content }
        val maxSrc = cfg["max_src"]!!.jsonPrimitive.int
        val d = m["d"]!!.jsonPrimitive.int
        val h = m["h"]!!.jsonPrimitive.int
        val enc = m["enc"]!!.jsonPrimitive.int
        val dec = m["dec"]!!.jsonPrimitive.int
        val lower = srcVocab.size < 50
        val neural = KtNeural(
            assetFile("s2s.q8_0.gguf").readBytes(),
            srcVocab,
            tgtVocab,
            maxSrc,
            d,
            h,
            enc,
            dec,
            lower = lower,
        )
        val lex = TlmLexicon(assetFile("lex_ne.tsv").readText(Charsets.UTF_8))
        val direct = HashMap<String, List<String>>()
        val definitive = HashSet<String>()
        for (line in assetFile("direct_ne.tsv").readText(Charsets.UTF_8).lineSequence()) {
            val p = line.split('\t')
            if (p.size >= 2) {
                val v = p.drop(1).toMutableList()
                if (v[0].startsWith("!")) {
                    v[0] = v[0].substring(1)
                    definitive.add(p[0])
                }
                direct[p[0]] = v
            }
        }
        val keep = cfg["keep"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet()
        val keepTiers = cfg["keep_tiers"]?.jsonObject?.mapValues { (_, v) ->
            v.jsonArray.map { it.jsonPrimitive.content }.toSet()
        }.orEmpty()
        val suffixes = cfg["suffixes"]?.jsonObject?.map { (k, v) -> k to v.jsonPrimitive.content }.orEmpty()
        val join = cfg["join"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet().orEmpty()
        val ctx: CtxScorer? = if (useCtx && cfg["ctx"]?.jsonPrimitive?.content == "true") {
            val ctxHeads = cfg["ctx_heads"]?.jsonPrimitive?.int ?: 4
            val ctxWords = assetFile("ctx_vocab.txt").readText(Charsets.UTF_8).lines().dropLastWhile { it.isEmpty() }
            KtCtx(assetFile("ctx.q8_0.gguf").readBytes(), ctxWords, ctxHeads)
        } else {
            null
        }
        val engine = HybridEngine(
            neural = neural,
            lex = lex,
            direct = direct,
            keep = keep,
            suffixes = suffixes,
            join = join,
            p = Params(),
            ctx = ctx,
            keepTiers = keepTiers,
        )
        engine.definitive = definitive
        engine.freqTab = runCatching { TlmFreqTab(assetFile("freq_ne.bin").readBytes()) }.getOrNull()
        if (usePrefixes) {
            val prefFile = assetFile("prefixes.bin")
            if (prefFile.exists()) {
                val fp = TlmPrefixTable.Fingerprint()
                fp.add(assetFile("config.json").readBytes())
                fp.add(assetFile("vocab.json").readBytes())
                fp.add(assetFile("s2s.q8_0.gguf").readBytes())
                fp.add(assetFile("lex_ne.tsv").readBytes())
                fp.add(assetFile("direct_ne.tsv").readBytes())
                fp.add(assetFile("freq_ne.bin").readBytes())
                engine.prefixes = runCatching { TlmPrefixTable(prefFile.readBytes(), fp.value) }.getOrNull()
            }
        }
        return engine
    }

    @Test
    fun don_surfacesTopFiveSuggestionsIncludingBothDonAndDoonVariants() {
        val engine = loadRealEngine(usePrefixes = true)

        val suggestion = engine.suggest("", "don", 7, byakaran = true)
        assertTrue(
            "Expected at least 5 suggestions for 'don', got ${suggestion.words}",
            suggestion.words.size >= 5,
        )
        assertTrue(
            "Expected 'डोन' in suggestions for 'don', got ${suggestion.words}",
            "डोन" in suggestion.words,
        )
        assertTrue(
            "Expected 'दोन' in suggestions for 'don', got ${suggestion.words}",
            "दोन" in suggestion.words,
        )
    }

    @Test
    fun smallLexiconPool_triggersBeamSearchInSingleWordModeAndPreservesUnsnappedVariant() {
        var beamCalled = false
        val neural = object : Neural {
            override fun encode(word: String, lang: String): Any = word
            override fun score(enc: Any, cands: List<String>): FloatArray = FloatArray(cands.size) { -0.2f }
            override fun beam(enc: Any, k: Int): List<Pair<String, Float>> {
                beamCalled = true
                return listOf(
                    "डोन" to -0.3f,
                    "दोन" to -0.4f,
                    "डन" to -0.6f,
                    "दन" to -0.8f,
                    "डोने" to -1.1f,
                )
            }
        }
        // Small lexicon with only 1 phonetic hit for "don" so pool.size < 3 triggers beam search.
        val lex = TlmLexicon("दोन\t5\n")
        val engine = HybridEngine(
            neural = neural,
            lex = lex,
            direct = emptyMap(),
            keep = emptySet(),
            suffixes = emptyList(),
            join = emptySet(),
            p = Params(),
            ctx = null,
        )

        val words = engine.candidates("don", n = 5)
        assertTrue("Expected beam search to run when single-word pool has < 3 candidates", beamCalled)
        assertTrue("Expected both 'डोन' and 'दोन' to survive canon snapping, got $words", "डोन" in words && "दोन" in words)
        assertTrue("Expected at least 5 candidates, got $words", words.size >= 5)
    }

    @Test
    fun syncedChatKeepTokensAndDirectEntriesWorkWithPrefixes() {
        val engine = loadRealEngine(usePrefixes = true)
        assertNotNull("Expected prefixes.bin to match current config.json and direct_ne.tsv", engine.prefixes)

        val chatTokens = listOf(
            "bro", "lol", "coz", "esewa", "idc", "lowk", "omfg",
            "dont", "cant", "gonna", "khalti",
            "scam", "tbh", "imo", "sus", "vat", "kinda", "dunno", "lets", "whats", "theyre",
            "xd", "shi", "istg", "pr", "acc", "sanima",
        )
        for (tok in chatTokens) {
            assertTrue("Expected '$tok' to stay Latin by default", engine.keepsLatin(tok))
            assertEquals(tok, engine.transliterate(tok))
        }

        engine.chatKeepEnabled = false
        for (tok in chatTokens) {
            assertFalse("Expected '$tok' to transliterate when chatKeepEnabled=false", engine.keepsLatin(tok))
        }
        assertEquals("भात", engine.transliterate("vat"))
        for (baseTok in listOf("pdf", "ncell", "onlinekhabar", "imepay", "vianet", "nepse", "kyc", "fsu", "csit", "rsp", "t20", "tms", "wacc", "edis", "ipo", "demat", "mobank", "cg", "nic", "ai", "id")) {
            assertTrue("Expected base keep token '$baseTok' to stay Latin when chatKeepEnabled=false", engine.keepsLatin(baseTok))
        }

        engine.chatKeepEnabled = true
        val directCases = mapOf(
            "bhanichey" to "भनिछे",
            "gardiyo" to "गरिदियो",
            "garye" to "गरेँ",
            "garyeu" to "गर्यौ",
            "teini" to "त्यही नि",
            "thieyo" to "थियो",
            "tiyoo" to "थियो",
            "loksewa" to "लोकसेवा",
            "newroad" to "न्युरोड",
        )
        for ((roman, expected) in directCases) {
            assertEquals("Unexpected transliteration for '$roman'", expected, engine.transliterate(roman))
        }
    }

    @Test
    fun dandaDevlAndNepaliAbbreviationGuards() {
        val engine = loadRealEngine(usePrefixes = true)

        // Devanagari numbered lists
        assertEquals("१. पहिलो बुँदा २. दोस्रो बुँदा", engine.transliterate("१. पहिलो बुँदा २. दोस्रो बुँदा"))
        // ASCII numbered lists with Devanagari digits
        assertEquals("१. पहिलो कुरा २. दोस्रो कुरा", engine.transliterate("1. pahilo kura 2. dosro kura"))
        // Single-token Nepali abbreviations
        for (abbrev in listOf("डा.", "प्रा.", "ई.", "रू.", "रु.", "सं.", "पं.", "नं.", "पृ.", "स्व.")) {
            assertEquals("Expected abbreviation '$abbrev' to keep period", abbrev, engine.transliterate(abbrev))
        }
        assertEquals("डा. शर्मा", engine.transliterate("डा. शर्मा"))
        // Dotted Devanagari initialisms
        assertEquals("वि.सं.", engine.transliterate("वि.सं."))
        assertEquals("वि.सं. २०८०", engine.transliterate("वि.सं. २०८०"))
        assertEquals("ने.क.पा.", engine.transliterate("ने.क.पा."))
        // Standard sentence-final periods (including spaced period)
        assertEquals("म घर जान्छु।", engine.transliterate("म घर जान्छु."))
        assertEquals("घर ।", engine.transliterate("ghar ."))
        assertEquals("घर\n.", engine.transliterate("ghar\n."))
    }

    @Test
    fun directFloorAndDirectSent_curatedEntriesBeatFreqTabCompetitors() {
        // Default fallback dfloor must be -1.5 when omitted from config
        assertEquals(-1.5, Params().dfloor, 1e-9)

        val cfg = Json.parseToJsonElement(assetFile("config.json").readText(Charsets.UTF_8)).jsonObject
        val h = cfg["hybrid"]!!.jsonObject
        val d = Params()
        fun dbl(k: String, def: Double) = h[k]?.jsonPrimitive?.double ?: def
        fun intv(k: String, def: Int) = h[k]?.jsonPrimitive?.int ?: def
        val directVal = dbl("direct", d.direct)
        val params = Params(
            lam = dbl("lam", d.lam),
            mu = dbl("mu", d.mu),
            direct = directVal,
            directSent = dbl("direct_sent", directVal),
            directStep = dbl("direct_step", d.directStep),
            snapRatio = dbl("snap_ratio", d.snapRatio),
            comp2Pen = dbl("comp2_pen", d.comp2Pen),
            compPen = dbl("comp_pen", d.compPen),
            nnPen = dbl("nn_pen", d.nnPen),
            nFull = intv("n_full", d.nFull),
            nNn = intv("n_nn", d.nNn),
            nStem = intv("n_stem", d.nStem),
            k = intv("K", d.k),
            snapMin = intv("snap_min", d.snapMin),
            beamThr = dbl("beam_thr", d.beamThr),
            ctxBeta = dbl("ctx_beta", d.ctxBeta),
            ctxMargin = dbl("ctx_margin", d.ctxMargin),
            ctxUnk = dbl("ctx_unk", d.ctxUnk),
            ctxTemp = dbl("ctx_temp", d.ctxTemp),
            joinHon = h["join_hon"]?.jsonPrimitive?.boolean ?: d.joinHon,
            oov = dbl("oov", d.oov),
            oovConf = dbl("oov_conf", d.oovConf),
            confLp = dbl("conf_lp", d.confLp),
            fmin = intv("fmin", d.fmin),
            gateK = dbl("gate_k", d.gateK),
            gateD = dbl("gate_d", d.gateD),
            gateHm = dbl("gate_hm", d.gateHm),
            genMax = intv("gen_max", d.genMax),
            genPen = dbl("gen_pen", d.genPen),
            shTau = dbl("sh_tau", d.shTau),
            shAtt = dbl("sh_att", d.shAtt),
            shBeam = dbl("sh_beam", d.shBeam),
            shLock = dbl("sh_lock", d.shLock),
            altPen = dbl("alt_pen", d.altPen),
            dfloor = dbl("dfloor", d.dfloor),
            ftLam = dbl("ft_lam", d.ftLam),
            ftUnk = dbl("ft_unk", d.ftUnk),
            ftCmp = dbl("ft_cmp", d.ftCmp),
            ftCmin = intv("ft_cmin", d.ftCmin),
            ftLex = dbl("ft_lex", d.ftLex),
            ftOff = dbl("ft_off", d.ftOff),
            ftGate = dbl("ft_gate", d.ftGate),
            ftGap = dbl("ft_gap", d.ftGap),
        )
        assertEquals(-1.5, params.dfloor, 1e-9)
        assertEquals(7.0, params.directSent, 1e-9)
        assertEquals(8.0, params.direct, 1e-9)
        assertEquals(3.0, params.directStep, 1e-9)
        assertEquals(4.5, params.ctxMargin, 1e-9)

        val vocab = Json.parseToJsonElement(assetFile("vocab.json").readText(Charsets.UTF_8)).jsonObject
        val m = cfg["cfg"]!!.jsonObject
        val srcVocab = vocab["src"]!!.jsonArray.map { it.jsonPrimitive.content }
        val tgtVocab = vocab["tgt"]!!.jsonArray.map { it.jsonPrimitive.content }
        val neural = KtNeural(
            assetFile("s2s.q8_0.gguf").readBytes(),
            srcVocab,
            tgtVocab,
            cfg["max_src"]!!.jsonPrimitive.int,
            m["d"]!!.jsonPrimitive.int,
            m["h"]!!.jsonPrimitive.int,
            m["enc"]!!.jsonPrimitive.int,
            m["dec"]!!.jsonPrimitive.int,
            lower = srcVocab.size < 50,
        )
        val lex = TlmLexicon(assetFile("lex_ne.tsv").readText(Charsets.UTF_8))
        val direct = HashMap<String, List<String>>()
        val definitive = HashSet<String>()
        for (line in assetFile("direct_ne.tsv").readText(Charsets.UTF_8).lineSequence()) {
            val p = line.split('\t')
            if (p.size >= 2) {
                val v = p.drop(1).toMutableList()
                if (v[0].startsWith("!")) {
                    v[0] = v[0].substring(1)
                    definitive.add(p[0])
                }
                direct[p[0]] = v
            }
        }
        val engine = HybridEngine(
            neural = neural,
            lex = lex,
            direct = direct,
            keep = cfg["keep"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet(),
            suffixes = cfg["suffixes"]?.jsonObject?.map { (k, v) -> k to v.jsonPrimitive.content }.orEmpty(),
            join = cfg["join"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet().orEmpty(),
            p = params,
            ctx = null,
            keepTiers = cfg["keep_tiers"]?.jsonObject?.mapValues { (_, v) ->
                v.jsonArray.map { it.jsonPrimitive.content }.toSet()
            }.orEmpty(),
        )
        engine.definitive = definitive
        engine.freqTab = TlmFreqTab(assetFile("freq_ne.bin").readBytes())

        val cases = listOf(
            "timle" to "तिमीले",
            "tymley" to "तिमीले",
            "tmle" to "तिमीले",
            "sanchai" to "सन्चै",
            "kta" to "केटा",
            "kti" to "केटी",
            "aauta" to "एउटा",
            "ghato" to "घट्यो",
            "deko" to "दिएको",
            "esto" to "यस्तो",
            "garni" to "गर्ने",
        )
        for ((roman, expected) in cases) {
            assertEquals("Single-word mismatch for '$roman'", expected, engine.transliterate(roman))
            val sentTop = engine.rankWord(roman, 5, sent = true).first().first
            assertEquals("Sentence-mode mismatch for '$roman'", expected, sentTop)
        }
    }

    @Test
    fun layer3MaAndKiDisambiguation() {
        val engine = loadRealEngine(usePrefixes = false, useCtx = true)
        val cases = listOf(
            "thau haru ma gaye" to "ठाउँहरूमा गए",
            "kura haru ma dhyan deu" to "कुराहरूमा ध्यान देऊ",
            "2100 samma ma PM huna saknu hunchha" to "२१०० सम्म मा PM हुन सक्नुहुन्छ",
            "QR ma ki Cash ma?" to "QR मा कि क्यासमा?",
            "chiya ki coffee?" to "चिया कि कफी?",
            "aaja ki bholi?" to "आज कि भोलि?",
            "ramro ki naramro?" to "राम्रो कि नराम्रो?",
            "ram ki aama" to "रामकी आमा",
            "16 barsa ki thiin" to "१६ वर्षकी थिइन्",
            "uslai ma bhanchhu" to "उसलाई म भन्छु",
            "sathi haru ma lai" to "साथीहरू मलाई",
            "xas ki" to "छस् कि",
            "xas ki chhainas" to "छस् कि छैनस्",
            "xas ki xainas" to "छस् कि छैनस्",
            "xas ki didi" to "छस् कि दिदी",
        )
        for ((roman, expected) in cases) {
            assertEquals("Unexpected transliteration for '$roman'", expected, engine.transliterate(roman))
        }
        val sugg = engine.suggest(left = "छस् ", roman = "ki")
        assertEquals("कि", sugg.words.firstOrNull())
        assertFalse("Expected 'ki' after 'छस् ' not to join", sugg.joins.firstOrNull() ?: true)
    }

    @Test
    fun fsmOk_rejectsDuplicateIndependentVowelFamilies() {
        val badWords = listOf(
            // उ/ऊ duplicates
            "आउउँछु", "आउउँछौ", "आउउँछ", "गाउउँछु", "पाउउँछु",
            "आउउछु", "आउउउँछु", "आउऊँछु", "आउँउछु", "आउंउछु",
            // इ/ई duplicates
            "आइइरहेको", "आइइरहेछ", "खाइइरहेछु", "इइ", "इई", "ईइ", "ईई", "इँइ", "इंई",
            // ए/ऐ duplicates
            "आएएको", "ल्याएएको", "एए", "एऐ", "ऐए", "ऐऐ", "एँए",
            // अ, ऋ, ओ/औ duplicates
            "अअ", "अंअ", "ऋऋ", "ओओ", "ओऔ", "औओ", "औऔ", "ओंओ",
            // आ nasalized duplicate or triple आ
            "आँआफ्नो", "आंआफ्नो", "आआआफ्नो", "आँआ", "आंआ", "आआआ",
        )
        for (bad in badWords) {
            assertFalse("fsmOk should reject duplicate independent vowel in '$bad'", fsmOk(bad))
        }
        val goodWords = listOf(
            "आउँछु", "आउँछौ", "आउँछ", "आउँछन्", "आउँछिन्", "आउछु",
            "गाउँछु", "पाउँछु", "खाउँछु", "लाउँछु",
            "आआफ्नो", "आआफ्ना", "आआफ्नै",
            "आइरहेको", "आएको", "ल्याएको", "खाइए", "बनाइएका", "आए",
            "एउटा", "ओइरो", "ठाउँअनुसार", "गर्\u200dयो", "पर्\u200dयो", "उनी",
        )
        for (good in goodWords) {
            assertTrue("fsmOk should accept valid '$good'", fsmOk(good))
        }
    }

    @Test
    fun canon_unchhVariantsNormalizeWithoutDuplicatingU() {
        val neural = object : Neural {
            override fun encode(word: String, lang: String): Any = word
            override fun score(enc: Any, cands: List<String>): FloatArray = FloatArray(cands.size)
            override fun beam(enc: Any, k: Int): List<Pair<String, Float>> = emptyList()
        }
        val lex = TlmLexicon(
            listOf(
                "आउँछु\t400", "आउँछ\t2115", "आउँछौ\t200", "आउँछन्\t725", "आउँछिन्\t100",
                "आउँछस्\t50", "आउँछौं\t100", "आउँछौँ\t100",
                "पाउँछु\t400", "पाउँछ\t403", "खाउँछु\t100", "लाउँछु\t100", "गाउँछु\t100",
                "बनाउँछ\t1613", "धुन्छु\t50", "हुन्छ\t5000",
            ).joinToString("\n") + "\n",
        )
        val engine = HybridEngine(
            neural = neural,
            lex = lex,
            direct = emptyMap(),
            keep = emptySet(),
            suffixes = emptyList(),
            join = emptySet(),
            p = Params(),
            ctx = null,
        )
        val cases = listOf(
            "आउन्छ" to "आउँछ",
            "आउन्छु" to "आउँछु",
            "आउन्छौ" to "आउँछौ",
            "आउन्छन्" to "आउँछन्",
            "आउन्छिन्" to "आउँछिन्",
            "आउन्छस्" to "आउँछस्",
            "आउन्छौं" to "आउँछौं",
            "आउन्छौँ" to "आउँछौँ",
            "पाउन्छु" to "पाउँछु",
            "पाउन्छ" to "पाउँछ",
            "खाउन्छु" to "खाउँछु",
            "लाउन्छु" to "लाउँछु",
            "गाउन्छु" to "गाउँछु",
            "बनाउन्छ" to "बनाउँछ",
            // Matra ु (not independent उ) must stay unchanged
            "धुन्छु" to "धुन्छु",
            "हुन्छ" to "हुन्छ",
        )
        for ((input, expected) in cases) {
            assertEquals("canon('$input') should normalize cleanly", expected, engine.canon(input, "beam", "auxu"))
        }
    }

    @Test
    fun comp2Cands_guardsConcatenationsWithFsmOk() {
        val neural = object : Neural {
            override fun encode(word: String, lang: String): Any = word
            override fun score(enc: Any, cands: List<String>): FloatArray = FloatArray(cands.size)
            override fun beam(enc: Any, k: Int): List<Pair<String, Float>> = emptyList()
        }
        val lex = TlmLexicon("आइ\t200\nइरहेको\t200\nराम्रो\t500\nमान्छे\t500\n")
        val engine = HybridEngine(
            neural = neural,
            lex = lex,
            direct = emptyMap(),
            keep = emptySet(),
            suffixes = emptyList(),
            join = emptySet(),
            p = Params(),
            ctx = null,
        )
        assertFalse("comp2Cands should reject orthotactically invalid आइइरहेको", "आइइरहेको" in engine.comp2Cands("aaiiraheko"))
        assertTrue("comp2Cands should accept valid राम्रोमान्छे", "राम्रोमान्छे" in engine.comp2Cands("ramromanchhe"))
    }

    @Test
    fun lexCands_preventsDoubledCompoundSuffixesWhilePreservingRepeatedSyllables() {
        val neural = object : Neural {
            override fun encode(word: String, lang: String): Any = word
            override fun score(enc: Any, cands: List<String>): FloatArray = FloatArray(cands.size)
            override fun beam(enc: Any, k: Int): List<Pair<String, Float>> = emptyList()
        }
        val lex = TlmLexicon(
            listOf(
                "हेरिरहेको\t6", "लागिरहेको\t50", "बसिरहेको\t40", "सोचिरहेको\t30",
                "टाउको\t300", "अमेरिका\t500", "सीमा\t400", "गाउँले\t200",
                "तिनीहरू\t400", "उनीहरू\t800", "उनीहरु\t200",
            ).joinToString("\n") + "\n",
        )
        val direct = mapOf(
            "herira" to listOf("हेरिरहेको"),
            "lagira" to listOf("लागिरा", "लागिरहेको"),
            "basira" to listOf("बसिरा", "बसिरहेको"),
            "sochira" to listOf("सोचिरा", "सोचिरहेको"),
            "tinaru" to listOf("तिनीहरू"),
            "unaru" to listOf("उनीहरू"),
        )
        val suffixes = listOf(
            "harulai" to "हरूलाई",
            "haru" to "हरू",
            "ko" to "को",
            "ka" to "का",
            "ma" to "मा",
            "le" to "ले",
        )
        val engine = HybridEngine(
            neural = neural,
            lex = lex,
            direct = direct,
            keep = emptySet(),
            suffixes = suffixes,
            join = emptySet(),
            p = Params(),
            ctx = null,
        )

        // Clipped direct stems that already end in को must not get को appended again
        assertFalse("herirako should not produce हेरिरहेकोको", "हेरिरहेकोको" in engine.lexCands("herirako"))
        assertFalse("lagirako should not produce लागिरहेकोको", "लागिरहेकोको" in engine.lexCands("lagirako"))
        assertFalse("basirako should not produce बसिरहेकोको", "बसिरहेकोको" in engine.lexCands("basirako"))
        assertFalse("sochirako should not produce सोचिरहेकोको", "सोचिरहेकोको" in engine.lexCands("sochirako"))

        // Plural stems must not get हरू* appended again
        assertFalse("tinaruharu should not produce तिनीहरूहरू", "तिनीहरूहरू" in engine.lexCands("tinaruharu"))
        assertFalse("unaruharu should not produce उनीहरूहरू", "उनीहरूहरू" in engine.lexCands("unaruharu"))
        assertFalse("uniharuharu should not produce उनीहरूहरू", "उनीहरूहरू" in engine.lexCands("uniharuharu"))
        assertFalse("uniharuharu should not produce उनीहरुहरू", "उनीहरुहरू" in engine.lexCands("uniharuharu"))
        assertFalse("uniharuharulai should not produce उनीहरूहरूलाई", "उनीहरूहरूलाई" in engine.lexCands("uniharuharulai"))

        // Genuine noun stems ending in the same syllable where Roman also has it must be preserved
        assertTrue("taukoko should preserve टाउकोको", "टाउकोको" in engine.lexCands("taukoko"))
        assertTrue("amerikaka should preserve अमेरिकाका", "अमेरिकाका" in engine.lexCands("amerikaka"))
        assertTrue("simama should preserve सीमामा", "सीमामा" in engine.lexCands("simama"))
        assertTrue("gaunlele should preserve गाउँलेले", "गाउँलेले" in engine.lexCands("gaunlele"))
    }

    @Test
    fun auxuAndAuVerbForms_noDuplicateVowelsOrDoubledSuffixes() {
        val engine = loadRealEngine(usePrefixes = true)
        val dupVowel = Regex("([अइईउऊऋएऐओऔ])[ंँ]?\\1|[इई][ंँ]?[इई]|[उऊ][ंँ]?[उऊ]|[एऐ][ंँ]?[एऐ]|[ओऔ][ंँ]?[ओऔ]|आ[ंँ]आ|आआआ")
        val cases = listOf(
            "auxu" to "आउँछु",
            "aauxu" to "आउँछु",
            "auchhu" to "आउँछु",
            "aunchhu" to "आउँछु",
            "auxa" to "आउँछ",
            "auxan" to "आउँछन्",
            "auxau" to "आउँछौ",
            "auxin" to "आउँछिन्",
            "pauxu" to "पाउँछु",
            "khauxu" to "खाउँछु",
            "lauxu" to "लाउँछु",
            "gauxu" to "गाउँछु",
            "gauxau" to "गाउँछौ",
            "hauxu" to "हाउँछु",
        )
        for ((roman, expected) in cases) {
            val cands = engine.candidates(roman, n = 5)
            assertEquals("Expected first choice '$expected' for '$roman', got $cands", expected, cands.firstOrNull())
            for (cand in cands) {
                assertFalse("Candidate '$cand' for '$roman' contains duplicate independent vowel", dupVowel.containsMatchIn(cand))
            }
        }
        for (roman in listOf("aayeko", "lyaayeko", "aaiiraheko", "khaiirahexu")) {
            val cands = engine.candidates(roman, n = 5)
            for (cand in cands) {
                assertFalse("Candidate '$cand' for '$roman' contains duplicate independent vowel", dupVowel.containsMatchIn(cand))
            }
        }
        for (roman in listOf("herirako", "lagirako", "basirako", "sochirako")) {
            val cands = engine.candidates(roman, n = 5)
            for (cand in cands) {
                assertFalse("Candidate '$cand' for '$roman' has doubled कोको suffix", cand.endsWith("कोको"))
            }
        }
        assertEquals("हेरिरहेको", engine.candidates("herirako", n = 5).firstOrNull())
        assertEquals("टाउकोको", engine.candidates("taukoko", n = 5).firstOrNull())
        assertEquals("अमेरिकाका", engine.candidates("amerikaka", n = 5).firstOrNull())
        assertEquals("सीमामा", engine.candidates("simama", n = 5).firstOrNull())
        assertEquals("गाउँलेले", engine.candidates("gaunlele", n = 5).firstOrNull())

        assertEquals("म भोलि आउँछु", engine.transliterate("ma bholi auxu"))
        assertEquals("तिमी कहिले आउँछौ", engine.transliterate("timi kahile auxau"))
        assertEquals("तिमी गीत गाउँछौ", engine.transliterate("timi geet gauxau"))
    }
}
