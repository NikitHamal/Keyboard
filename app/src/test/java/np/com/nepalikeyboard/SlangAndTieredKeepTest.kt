package np.com.nepalikeyboard

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import np.com.nepalikeyboard.engine.CandidateEngine
import np.com.nepalikeyboard.engine.CandidateKind
import np.com.nepalikeyboard.tlm.HybridEngine
import np.com.nepalikeyboard.tlm.Neural
import np.com.nepalikeyboard.tlm.Params
import np.com.nepalikeyboard.tlm.TlmLexicon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SlangAndTieredKeepTest {

    private class StubNeural : Neural {
        override fun encode(word: String, lang: String): Any = word
        override fun score(enc: Any, cands: List<String>): FloatArray = FloatArray(cands.size) { -0.5f }
        override fun beam(enc: Any, k: Int): List<Pair<String, Float>> = emptyList()
    }

    private fun assetFile(name: String): File {
        val candidates = listOf(
            File("src/main/assets/tlm/$name"),
            File("app/src/main/assets/tlm/$name"),
        )
        return candidates.first { it.exists() }
    }

    private fun buildEngine(stripKeepTiers: Boolean = false): Pair<HybridEngine, Map<String, List<String>>> {
        val cfg = Json.parseToJsonElement(assetFile("config.json").readText(Charsets.UTF_8)).jsonObject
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
        val keepTiers: Map<String, Set<String>> = if (stripKeepTiers) {
            emptyMap()
        } else {
            cfg["keep_tiers"]?.jsonObject?.mapValues { (_, v) ->
                v.jsonArray.map { it.jsonPrimitive.content }.toSet()
            }.orEmpty()
        }
        val suffixes = cfg["suffixes"]?.jsonObject?.map { (k, v) -> k to v.jsonPrimitive.content }.orEmpty()
        val join = cfg["join"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet().orEmpty()
        val engine = HybridEngine(
            neural = StubNeural(),
            lex = lex,
            direct = direct,
            keep = keep,
            suffixes = suffixes,
            join = join,
            p = Params(),
            ctx = null,
            keepTiers = keepTiers,
        )
        engine.definitive = definitive
        return engine to direct
    }

    @Test
    fun curatedNepaliSlangHitsLayer1Lookup() {
        val (engine, _) = buildEngine()
        val expected = mapOf(
            "lastai" to "लास्टै",
            "babal" to "बबाल",
            "dammi" to "दामी",
            "dami" to "दामी",
            "torpe" to "तोर्पे",
            "chwak" to "च्वाँक",
            "laligurase" to "लालीगुराँसे",
            "laligurasey" to "लालीगुराँसे",
            "rutine" to "रुटिने",
            "routiney" to "रुटिने",
            "gwaade" to "ग्वाँदे",
            "jholey" to "झोले",
            "guff" to "गफ",
            "solti" to "सोल्टी",
            "badda" to "बड्डा",
        )
        for ((rom, dev) in expected) {
            val cands = engine.candidates(rom, n = 12)
            assertTrue("Expected $dev in Layer-1 candidates for $rom, got $cands", dev in cands)
        }
        assertEquals("गफ", engine.candidates("guff", n = 3).first())
        assertEquals("झोले", engine.candidates("jholey", n = 3).first())
        assertEquals("दामी", engine.candidates("dammi", n = 3).first())
    }

    @Test
    fun baseKeepTierAndKeepDropConsistency() {
        val (engine, _) = buildEngine()
        val baseTech = listOf("preeti", "unicode", "gboard", "reddit", "iphone", "ipad", "keyboard", "font", "browser", "mac")
        for (tok in baseTech) {
            assertTrue("Expected base keep token $tok to stay Latin", engine.keepsLatin(tok))
            assertEquals(tok, engine.transliterate(tok))
        }
        // Everyday chat tech tokens are not in base keep (transliterate when chatKeepEnabled=false)
        engine.chatKeepEnabled = false
        for (dropped in listOf("app", "computer", "file", "internet", "password")) {
            assertFalse("Formal mode token $dropped must not be kept in Latin", engine.keepsLatin(dropped))
        }
        engine.chatKeepEnabled = true
    }

    @Test
    fun chatKeepTierTogglesInstantlyAndPreservesDevanagariChips() {
        val (engine, _) = buildEngine()
        val chatTokens = listOf("gng", "unc", "pfp", "lowkey", "ngl", "idk", "lmao", "dm", "wtf", "vibe", "cringe", "bro", "lol", "msg", "fr")

        // Enabled by default: all 15 chat tokens stay in Latin script
        assertTrue(engine.chatKeepEnabled)
        assertTrue(np.com.nepalikeyboard.data.SettingsSnapshot.Default.nepanglishChatKeep)
        for (tok in chatTokens) {
            assertTrue("Expected chat token $tok to stay Latin when chat tier enabled", engine.keepsLatin(tok))
            assertEquals(tok, engine.transliterate(tok))
        }

        // Secondary Devanagari chip still offered for bro/lol/msg when chat tier is active
        for ((rom, dev) in listOf("bro" to "ब्रो", "lol" to "लोल", "msg" to "म्यासेज")) {
            val words = engine.candidates(rom, n = 4)
            assertEquals(dev, words.first())
            val chips = CandidateEngine.buildTlmCandidates(
                buffer = rom,
                words = words,
                joins = BooleanArray(words.size),
                keepLatin = engine.keepsLatin(rom),
                personalWords = emptyList(),
            )
            assertEquals(rom, chips[0].text)
            assertEquals(CandidateKind.LITERAL, chips[0].kind)
            assertEquals(dev, chips[1].text)
            assertEquals(CandidateKind.LEXICAL, chips[1].kind)
        }

        // Disabling restores formal behavior immediately
        engine.chatKeepEnabled = false
        for ((rom, dev) in listOf("bro" to "ब्रो", "lol" to "लोल", "msg" to "म्यासेज")) {
            assertFalse(engine.keepsLatin(rom))
            assertEquals(dev, engine.transliterate(rom))
        }

        // Re-enabling takes effect immediately without reloading
        engine.chatKeepEnabled = true
        assertEquals("bro", engine.transliterate("bro"))
        assertEquals("lol", engine.transliterate("lol"))
        assertEquals("msg", engine.transliterate("msg"))
    }

    @Test
    fun loadsCleanlyWithoutKeepTiers() {
        val (engine, _) = buildEngine(stripKeepTiers = true)
        engine.chatKeepEnabled = true
        assertTrue(engine.keepsLatin("preeti"))
        assertFalse(engine.keepsLatin("bro"))
        assertEquals("ब्रो", engine.transliterate("bro"))
    }

    @Test
    fun redditMinedCasualTypingStylesHitLayer1Lookup() {
        val (engine, direct) = buildEngine()
        val expected = mapOf(
            "tmro" to "तिम्रो",
            "mro" to "मेरो",
            "molae" to "मलाई",
            "mlai" to "मलाई",
            "tme" to "तिमी",
            "tmi" to "तिमी",
            "moon" to "मन",
            "paro" to "पर्यो",
            "pryo" to "पर्यो",
            "hjr" to "हजुर",
            "ksto" to "कस्तो",
            "rw" to "र",
            "vayerw" to "भएर",
            "pugo" to "पुग्यो",
            "vakar" to "भर्खर",
            "baira" to "बाहिर",
            "esma" to "यसमा",
            "esto" to "यस्तो",
            "ettikai" to "यत्तिकै",
            "yei" to "यही",
            "rexa" to "रहेछ",
            "vanesi" to "भनेपछि",
            "garirako" to "गरिरहेको",
        )
        for ((rom, dev) in expected) {
            val cands = engine.candidates(rom, n = 8)
            assertTrue("Expected $dev in Layer-1 candidates for $rom, got $cands", dev in cands)
        }
        // Ambiguous words preserve both casual Nepali and loanword/standard candidates and remain unlocked
        assertTrue("मून" in engine.candidates("moon", n = 5))
        assertTrue("पारो" in engine.candidates("paro", n = 5))
        assertFalse("moon must remain unlocked", "moon" in engine.definitive)
        assertFalse("paro must remain unlocked", "paro" in engine.definitive)
        assertEquals(listOf("मन", "मून"), direct["moon"])
    }

    @Test
    fun englishContractionsPossessivesAndCurlyApostrophesStayLatin() {
        val (engine, _) = buildEngine()
        val keepCases = listOf(
            "can't", "wasn't", "i'm", "won't", "isn't", "there's",
            "girl's", "reader's", "y'alllll",
            "doesn\u2019t", "it\u2019s",
            "I'm", "Can't", "IT\u2019S",
        )
        for (tok in keepCases) {
            assertTrue("Expected $tok to stay Latin", engine.keepsLatin(tok))
            assertEquals(tok, engine.transliterate(tok))
        }
        assertEquals("doesn\u2019t घरमा it\u2019s", engine.transliterate("doesn\u2019t ghar ma it\u2019s"))
        assertEquals("'घर'", engine.transliterate("'ghar'"))
        assertEquals("\u2018घर\u2019", engine.transliterate("\u2018ghar\u2019"))
    }

    @Test
    fun run3XRedditVariantsAndGuardedAltRomanAndDigitSuffixes() {
        val (engine, direct) = buildEngine()
        val expected = mapOf(
            "batw" to "बाट",
            "jpt" to "जेपायोत्यही",
            "thaxaina" to "थाहा छैन",
            "thaxa" to "थाहा छ",
            "bhayepaxi" to "भएपछि",
            "raixan" to "रहेछन्",
            "rahexas" to "रहेछस्",
            "sabei" to "सबै",
            "parni" to "पर्ने",
            "lagni" to "लाग्ने",
            "leyedeko" to "लिइदिएको",
            "bujnuna" to "बुझ्नु न",
            "bhansinna" to "भन्सिन्न",
            "hoisinna" to "होइसिन्न",
            "haniraxan" to "हानिरहेछन्",
            "aaihalxan" to "आइहाल्छन्",
            "amuini" to "आम्मै नि",
            "patay" to "पठाए",
            "2tai" to "दुइटै",
            "2ta" to "दुइटा",
            "4jana" to "चारजना",
        )
        for ((rom, dev) in expected) {
            assertEquals("Expected direct top-1 $dev for $rom", dev, direct[rom]?.firstOrNull())
            val cands = engine.candidates(rom, n = 8)
            assertTrue("Expected $dev in Layer-1 candidates for $rom, got $cands", dev in cands)
        }
        assertEquals("bata", np.com.nepalikeyboard.tlm.altRoman("batw"))
        assertEquals("garera", np.com.nepalikeyboard.tlm.altRoman("garerw"))
        assertEquals("bhayera", np.com.nepalikeyboard.tlm.altRoman("vayerw"))
        assertEquals("new", np.com.nepalikeyboard.tlm.altRoman("new"))
        assertEquals("www", np.com.nepalikeyboard.tlm.altRoman("www"))
        assertEquals("btw", np.com.nepalikeyboard.tlm.altRoman("btw"))
        assertEquals("duitai", np.com.nepalikeyboard.tlm.altRoman("2tai"))
        assertEquals("duita", np.com.nepalikeyboard.tlm.altRoman("2ta"))
        assertEquals("charjana", np.com.nepalikeyboard.tlm.altRoman("4jana"))
        assertEquals("4k", np.com.nepalikeyboard.tlm.altRoman("4k"))
        assertEquals("mp3", np.com.nepalikeyboard.tlm.altRoman("mp3"))

        // English alphanumeric tokens must stay unconverted
        assertEquals("4k", engine.transliterate("4k"))
        assertEquals("mp3", engine.transliterate("mp3"))
    }

    @Test
    fun run4NepaliBrandsAcronymsSlangAndDirectMappings() {
        val (engine, direct) = buildEngine()
        val run4Base = listOf(
            "onlinekhabar", "imepay", "fonepay", "connectips", "meroshare", "vianet",
            "cgnet", "dishhome", "indrive", "foodmandu", "hamropatro", "pathao",
            "nettv", "nepse", "npl", "odi", "t20", "kyc", "ronb", "fsu", "csit",
            "rsp", "mbbs", "ctevt", "pm", "mbps", "gbps", "volte",
        )
        val run4Chat = listOf(
            "scam", "fs", "bf", "gf", "yt", "tho", "insta", "ik", "atp", "tbh",
            "imo", "fyi", "smh", "pov", "sus", "stfu", "vat", "hadnt", "kinda",
            "dunno", "yall", "lets", "arent", "havent", "hasnt", "whats", "theyre",
        )

        for (tok in run4Base + run4Chat) {
            assertTrue("Expected $tok to stay Latin when chatKeepEnabled=true", engine.keepsLatin(tok))
            assertEquals(tok, engine.transliterate(tok))
        }
        assertEquals("लोकसेवा", direct["loksewa"]?.firstOrNull())
        assertEquals("न्युरोड", direct["newroad"]?.firstOrNull())
        assertEquals("लोकसेवा", engine.transliterate("loksewa"))
        assertEquals("न्युरोड", engine.transliterate("newroad"))

        engine.chatKeepEnabled = false
        for (tok in run4Base) {
            assertTrue("Expected base token $tok to stay Latin when chatKeepEnabled=false", engine.keepsLatin(tok))
            assertEquals(tok, engine.transliterate(tok))
        }
        for (tok in run4Chat) {
            assertFalse("Expected chat token $tok to transliterate when chatKeepEnabled=false", engine.keepsLatin(tok))
        }
        assertEquals("भात", engine.transliterate("vat"))
    }

    @Test
    fun run4InformalVariantsTawLockAndVhNormalization() {
        val (engine, direct) = buildEngine()
        val expected = mapOf(
            "taw" to "त",
            "vay" to "भए",
            "vae" to "भए",
            "navan" to "नभन",
            "leko" to "लिएको",
            "sachai" to "साँच्चै",
            "nayaa" to "नयाँ",
            "mamu" to "मामु",
            "manxaina" to "मन छैन",
            "badxa" to "बढ्छ",
            "chodihaleu" to "छोडिहाल्यौ",
            "uthaisena" to "उठाइनस्",
            "rajniti" to "राजनीति",
            "bewastha" to "व्यवस्था",
            "banayera" to "बनाएर",
            "aaile" to "अहिले",
            "diyera" to "दिएर",
            "gardinu" to "गरिदिनु",
            "xainas" to "छैनस्",
            "padhesi" to "पढेपछि",
            "gayeb" to "गायब",
            "padirako" to "पढिरहेको",
            "gaisya" to "गइस्यो",
            "gaisinna" to "गइसिन्न",
            "vhanne" to "भन्ने",
            "vayeni" to "भए नि",
            "bhakhar" to "भर्खर",
            "denxu" to "दिन्छु",
        )
        for ((rom, dev) in expected) {
            assertEquals("Expected direct top-1 $dev for $rom", dev, direct[rom]?.firstOrNull())
            val cands = engine.candidates(rom, n = 8)
            assertTrue("Expected $dev in Layer-1 candidates for $rom, got $cands", dev in cands)
        }
        assertTrue("taw must be locked in definitive set", "taw" in engine.definitive)
        assertEquals("त", engine.candidates("taw", n = 4).first())
        assertEquals("bhanne", np.com.nepalikeyboard.tlm.altRoman("vhanne"))
        assertEquals("bhayo", np.com.nepalikeyboard.tlm.altRoman("vhayo"))
        assertEquals("van", np.com.nepalikeyboard.tlm.altRoman("van"))
        assertEquals("via", np.com.nepalikeyboard.tlm.altRoman("via"))
        assertEquals("vet", np.com.nepalikeyboard.tlm.altRoman("vet"))
        assertEquals("vip", np.com.nepalikeyboard.tlm.altRoman("vip"))
    }

    @Test
    fun run5PhoneticRulesAndChatDirectOverrides() {
        val (engine, direct) = buildEngine()
        assertEquals("garne", np.com.nepalikeyboard.tlm.altRoman("garnay"))
        assertEquals("gare", np.com.nepalikeyboard.tlm.altRoman("garay"))
        assertEquals("maile", np.com.nepalikeyboard.tlm.altRoman("mailay"))
        assertEquals("le", np.com.nepalikeyboard.tlm.altRoman("lay"))
        assertEquals("le", np.com.nepalikeyboard.tlm.altRoman("lae"))
        assertEquals("prachande", np.com.nepalikeyboard.tlm.altRoman("prachandae"))
        assertEquals("ay", np.com.nepalikeyboard.tlm.altRoman("ay"))
        assertEquals("ae", np.com.nepalikeyboard.tlm.altRoman("ae"))
        assertEquals("aay", np.com.nepalikeyboard.tlm.altRoman("aay"))

        val phoneticExpected = listOf(
            "lagya" to "लाग्या",
            "vagya" to "भाग्य",
            "hoo" to "हो",
            "thyoo" to "थ्यो",
            "garnay" to "गर्ने",
            "garay" to "गरे",
            "mailay" to "मैले",
            "lay" to "ले",
            "lae" to "ले",
            "gyan" to "ज्ञान",
            "bigyan" to "विज्ञान",
            "phool" to "फूल",
            "haroo" to "हरू",
        )
        for ((rom, dev) in phoneticExpected) {
            val cands = engine.candidates(rom, n = 8)
            assertTrue("Expected $dev in candidates for $rom, got $cands", dev in cands)
        }

        val directExpected = listOf(
            "basira" to "बसिरा",
            "gako" to "गएको",
            "khate" to "खाते",
            "buda" to "बुढा",
            "aauta" to "एउटा",
            "laaxa" to "लाछ",
            "aaxa" to "आछ",
            "hau" to "हौ",
            "navako" to "नभएको",
            "talai" to "तँलाई",
            "thapachaina" to "थाहा पाछैन",
            "bhandinu" to "भन्दिनु",
            "gareni" to "गरे नि",
            "gardinxu" to "गर्दिन्छु",
            "vayexa" to "भएछ",
            "tinaru" to "तिनीहरू",
            "unaru" to "उनीहरू",
            "sochira" to "सोचिरा",
            "lagira" to "लागिरा",
            "thacha" to "थाहा छ",
        )
        for ((rom, dev) in directExpected) {
            assertEquals("Expected direct top-1 $dev for $rom", dev, direct[rom]?.firstOrNull())
            val cands = engine.candidates(rom, n = 8)
            assertTrue("Expected $dev in candidates for $rom, got $cands", dev in cands)
        }
        for (ambig in listOf("buda", "hau", "gako")) {
            assertFalse("$ambig must remain unlocked", ambig in engine.definitive)
        }
    }

    @Test
    fun keepStemSuffixSplittingAndInformalSuffixes() {
        val scoredTargets = ArrayList<String>()
        val spyNeural = object : Neural {
            override fun encode(word: String, lang: String): Any = word
            override fun score(enc: Any, cands: List<String>): FloatArray {
                scoredTargets.addAll(cands)
                return FloatArray(cands.size) { -0.5f }
            }
            override fun beam(enc: Any, k: Int): List<Pair<String, Float>> = emptyList()
        }
        val cfg = Json.parseToJsonElement(assetFile("config.json").readText(Charsets.UTF_8)).jsonObject
        val lex = TlmLexicon(assetFile("lex_ne.tsv").readText(Charsets.UTF_8))
        val direct = HashMap<String, List<String>>()
        for (line in assetFile("direct_ne.tsv").readText(Charsets.UTF_8).lineSequence()) {
            val p = line.split('\t')
            if (p.size >= 2) {
                val v = p.drop(1).toMutableList()
                if (v[0].startsWith("!")) v[0] = v[0].substring(1)
                direct[p[0]] = v
            }
        }
        val keep = cfg["keep"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet()
        val keepTiers = cfg["keep_tiers"]?.jsonObject?.mapValues { (_, v) ->
            v.jsonArray.map { it.jsonPrimitive.content }.toSet()
        }.orEmpty()
        val suffixes = cfg["suffixes"]?.jsonObject?.map { (k, v) -> k to v.jsonPrimitive.content }.orEmpty()
        val join = cfg["join"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet().orEmpty()
        val engine = HybridEngine(
            neural = spyNeural,
            lex = lex,
            direct = direct,
            keep = keep,
            suffixes = suffixes,
            join = join,
            p = Params(),
            ctx = null,
            keepTiers = keepTiers,
        )

        val latinProbes = mapOf(
            "examko" to "examको",
            "internma" to "internमा",
            "salaryko" to "salaryको",
            "serverma" to "serverमा",
            "accountma" to "accountमा",
            "brokerle" to "brokerले",
            "facebookma" to "facebookमा",
            "youtubema" to "youtubeमा",
            "esewama" to "esewaमा",
            "darazma" to "darazमा",
        )
        for ((rom, want) in latinProbes) {
            assertEquals("Expected $want for $rom", want, engine.transliterate(rom))
        }
        assertFalse(
            "Neural target scorer must be bypassed for hybrid Latin+Devanagari candidates",
            scoredTargets.any { tgt -> tgt.any { it in 'a'..'z' } },
        )

        val devProbes = mapOf(
            "classma" to "क्लासमा",
            "bankma" to "बैंकमा",
            "roomma" to "रुममा",
            "appma" to "एपमा",
            "bikeko" to "बाइकको",
            "shareko" to "सेयरको",
        )
        for ((rom, want) in devProbes) {
            val cands = engine.candidates(rom, n = 12)
            assertTrue("Expected $want in candidates for $rom, got $cands", want in cands)
        }

        // chatKeepEnabled gates chat-tier keep-stem splitting and invalidates cache
        engine.chatKeepEnabled = false
        assertTrue(engine.keepStemSplit("esewama") == null)
        assertTrue(engine.keepStemSplit("darazma") == null)
        assertEquals("facebookमा", engine.transliterate("facebookma"))
        engine.chatKeepEnabled = true
        assertEquals("esewaमा", engine.transliterate("esewama"))
        assertEquals("darazमा", engine.transliterate("darazma"))

        // Informal suffixes
        for ((rom, want) in mapOf(
            "jhyammai" to "झ्याम्मै",
            "bhayepachi" to "भएपछि",
            "ayepachi" to "आएपछि",
            "sathihru" to "साथीहरू",
            "sathihrule" to "साथीहरूले",
            "sathihrulai" to "साथीहरूलाई",
            "sathihruko" to "साथीहरूको",
            "sathihruma" to "साथीहरूमा",
            "sathihrubata" to "साथीहरूबाट",
            "gharvanda" to "घरभन्दा",
            "sathisnga" to "साथीसँग",
            "gharbta" to "घरबाट",
        )) {
            val cands = engine.candidates(rom, n = 12)
            assertTrue("Expected $want in candidates for $rom, got $cands", want in cands)
        }

        // Negative probes must not falsely trigger keep-stem splitting
        for (neg in listOf("drama", "comma", "cinema", "karma", "gharma", "nepalma", "kamai", "aile", "hrma", "dmma")) {
            assertTrue("Negative probe $neg must not keepStemSplit", engine.keepStemSplit(neg) == null)
        }
    }

    @Test
    fun run5FintechAcronymsChatSlangAndAiIdRestoration() {
        val (engine, _) = buildEngine()
        val run5Base = listOf(
            "tms", "wacc", "edis", "ipo", "demat", "nrb", "mobank", "payoneer",
            "cg", "nic", "bbc", "ktm", "mba", "gmc", "nid", "gces", "erc",
            "indriver", "uae", "genz", "ceo", "cli", "macos", "claude", "xkb",
            "capcut", "excel", "wayland", "zwj",
            "ai", "id",
        )
        val run5Chat = listOf(
            "xd", "shi", "gngs", "istg", "wassup", "tuff", "werent", "sis",
            "vs", "pr", "acc", "sanima",
        )

        for (tok in run5Base + run5Chat) {
            assertTrue("Expected $tok to stay Latin when chatKeepEnabled=true", engine.keepsLatin(tok))
            assertEquals(tok, engine.transliterate(tok))
        }
        for (nonKeep in listOf("computer", "mobile", "see")) {
            assertFalse("Non-keep token $nonKeep must not be kept in Latin", engine.keepsLatin(nonKeep))
        }
        for (homo in listOf("can", "un", "wise", "peak")) {
            assertFalse("Homograph $homo must not be kept in lowercase Latin", engine.keepsLatin(homo))
        }

        engine.chatKeepEnabled = false
        for (tok in run5Base) {
            assertTrue("Expected base token $tok to stay Latin when chatKeepEnabled=false", engine.keepsLatin(tok))
            assertEquals(tok, engine.transliterate(tok))
        }
        for (tok in run5Chat) {
            assertFalse("Expected chat token $tok to transliterate when chatKeepEnabled=false", engine.keepsLatin(tok))
        }
        assertEquals("पार", engine.transliterate("pr"))
        assertEquals("अक्ष", engine.transliterate("acc"))
    }

    @Test
    fun hyphenatedKeepCompoundsAndNepaliReduplications() {
        val (engine, _) = buildEngine()
        val baseHyphen = listOf("gen-z", "wi-fi", "t-shirt", "pre-payment", "check-in", "e-commerce", "x-ray")

        for (tok in baseHyphen + listOf("e-sewa", "Gen-Z", "E-Sewa", "Wi-Fi", "T-Shirt", "X-Ray")) {
            assertTrue("Expected $tok to stay Latin when chatKeepEnabled=true", engine.keepsLatin(tok))
            assertEquals(tok, engine.transliterate(tok))
        }

        val reduplications = mapOf(
            "ram-ram" to "राम-राम",
            "ghar-ghar" to "घर-घर",
            "sano-sano" to "सानो-सानो",
            "aaja-bholi" to "आज-भोलि",
        )
        for ((rom, dev) in reduplications) {
            assertFalse("Expected Nepali reduplication $rom not to stay Latin", engine.keepsLatin(rom))
            assertEquals(dev, engine.transliterate(rom))
        }

        // Leading, trailing, and double hyphens remain separate punctuation tokens
        assertEquals("-घर", engine.transliterate("-ghar"))
        assertEquals("घर-", engine.transliterate("ghar-"))
        assertEquals("घर--घर", engine.transliterate("ghar--ghar"))

        // Disabling chatKeepEnabled respects active keep tier for e-sewa while base compounds stay Latin
        engine.chatKeepEnabled = false
        for (tok in baseHyphen) {
            assertTrue("Expected base compound $tok to stay Latin when chatKeepEnabled=false", engine.keepsLatin(tok))
            assertEquals(tok, engine.transliterate(tok))
        }
        assertFalse("Expected e-sewa not to stay Latin when chatKeepEnabled=false", engine.keepsLatin("e-sewa"))
        assertTrue(engine.transliterate("e-sewa") != "e-sewa")
    }

    @Test
    fun expandedDigit6AndNumeralCounterFiltersAndGuardrails() {
        val (engine, _) = buildEngine()

        // altRoman rewrites
        assertEquals("hunchha", np.com.nepalikeyboard.tlm.altRoman("hun6"))
        assertEquals("garchha", np.com.nepalikeyboard.tlm.altRoman("gar6"))
        assertEquals("parchha", np.com.nepalikeyboard.tlm.altRoman("par6"))
        assertEquals("lagchha", np.com.nepalikeyboard.tlm.altRoman("lag6"))
        assertEquals("chhan", np.com.nepalikeyboard.tlm.altRoman("6n"))
        assertEquals("hunchhan", np.com.nepalikeyboard.tlm.altRoman("hun6n"))
        assertEquals("v6", np.com.nepalikeyboard.tlm.altRoman("v6"))
        assertEquals("ipv6", np.com.nepalikeyboard.tlm.altRoman("ipv6"))
        assertEquals("duiwata", np.com.nepalikeyboard.tlm.altRoman("2wata"))
        assertEquals("duiwata", np.com.nepalikeyboard.tlm.altRoman("2wota"))
        assertEquals("duiwatai", np.com.nepalikeyboard.tlm.altRoman("2wotai"))
        assertEquals("10ta", np.com.nepalikeyboard.tlm.altRoman("10ta"))
        assertEquals("2din", np.com.nepalikeyboard.tlm.altRoman("2din"))
        assertEquals("5baje", np.com.nepalikeyboard.tlm.altRoman("5baje"))

        // Positive shorthand transliteration
        val positive = mapOf(
            "hun6" to "हुन्छ",
            "gar6" to "गर्छ",
            "par6" to "पर्छ",
            "lag6" to "लाग्छ",
            "6n" to "छन्",
            "hun6n" to "हुन्छन्",
            "2wata" to "दुईवटा",
            "2wota" to "दुईवटा",
            "10ta" to "१०टा",
            "12jana" to "१२जना",
            "20wata" to "२०वटा",
            "20wota" to "२०वटा",
            "2din" to "२दिन",
            "5baje" to "५बजे",
            "7arba" to "७अर्ब",
            "18khoka" to "१८खोका",
            "5lakh" to "५लाख",
            "50hajar" to "५०हजार",
            "3barsa" to "३वर्ष",
            "2082ma" to "२०८२मा",
            "100jana" to "१००जना",
        )
        for ((rom, want) in positive) {
            assertEquals("Expected $rom -> $want", want, engine.transliterate(rom))
        }

        // Negative guardrails stay in Latin
        val negative = listOf(
            "6am", "6AM", "6pm", "v6", "i6", "a6", "ipv6", "mp3", "4k", "50k", "15k", "300k",
            "12months", "5g", "100mb", "1st", "2nd", "3rd", "1080p", "0ta", "500mA",
        )
        for (tok in negative) {
            assertEquals("Expected $tok to remain Latin", tok, engine.transliterate(tok))
        }
        assertEquals("२०२६", engine.transliterate("2026"))
    }

    @Test
    fun uppercaseLatinGuardAcronymsVsNepaliWords() {
        val (engine, _) = buildEngine()
        val acronyms = listOf(
            "PM", "QR", "NPL", "AI", "CAN", "NTA", "RSP", "NEA", "IME",
            "OTP", "NEPSE", "COVID", "CCTV", "HTTP", "HTTPS", "JSON", "HTML", "USA",
        )
        for (tok in acronyms) {
            assertTrue("Expected acronym $tok to stay Latin", engine.keepsLatin(tok))
            assertEquals("Expected acronym $tok to remain Latin", tok, engine.transliterate(tok))
        }

        val nepaliCaps = listOf(
            "NAMASTE", "KATHMANDU", "NEPAL", "SAHAKARI", "GAJEDI",
            "NATAK", "CHEPARE", "DEUBA", "BALEN", "CHHA", "KO",
        )
        for (tok in nepaliCaps) {
            assertFalse("Expected uppercase Nepali word $tok not to stay Latin", engine.keepsLatin(tok))
        }
        val directExpected = mapOf(
            "NAMASTE" to "नमस्ते",
            "KATHMANDU" to "काठमाडौँ",
            "NEPAL" to "नेपाल",
            "NATAK" to "नाटक",
            "CHHA" to "छ",
            "KO" to "को",
        )
        for ((tok, want) in directExpected) {
            assertEquals("Expected $tok -> $want", want, engine.transliterate(tok))
        }

        // Short 2-4 letter uppercase words absent from direct_ne.tsv stay Latin; pure digits fail ASCII letter check
        assertTrue(engine.keepsLatin("ABA"))
        assertTrue(engine.keepsLatin("THUG"))
        assertFalse(engine.keepsLatin("2080"))

        // Chat-keep uppercase tokens check keep before direct
        assertTrue(engine.keepsLatin("BRO"))
        assertTrue(engine.keepsLatin("VAT"))
        engine.chatKeepEnabled = false
        assertFalse(engine.keepsLatin("BRO"))
        assertFalse(engine.keepsLatin("VAT"))
        assertEquals("ब्रो", engine.transliterate("BRO"))
        assertEquals("भात", engine.transliterate("VAT"))
    }

    @Test
    fun unifiedKeepPolicyChatTermsDirectStemPrecedenceAndOovGuards() {
        // altRoman v -> bh guard
        for (enV in listOf("live", "service", "active", "device", "server", "delivery", "level", "positive")) {
            assertEquals("English v-word $enV must skip v->bh", enV, np.com.nepalikeyboard.tlm.altRoman(enV))
        }
        assertFalse("survey must skip v->bh", "bh" in np.com.nepalikeyboard.tlm.altRoman("survey"))
        for ((neV, want) in listOf(
            "vanda" to "bhanda",
            "vayo" to "bhayo",
            "vannu" to "bhannu",
            "gharvanda" to "gharbhanda",
            "vayerw" to "bhayera",
        )) {
            assertEquals("Nepali v-word $neV should rewrite to $want", want, np.com.nepalikeyboard.tlm.altRoman(neV))
        }

        val (engine, _) = buildEngine()
        engine.chatKeepEnabled = true

        val chatTech = listOf("app", "link", "online", "offline", "internet", "password", "file", "video", "photo")
        val nepalSupport = listOf(
            "gen", "recharge", "offer", "technician", "service", "live",
            "complaint", "customer", "balance", "website", "subscription", "ime",
        )
        for (tok in chatTech + nepalSupport) {
            assertTrue("Expected $tok to stay Latin when chatKeepEnabled=true", engine.keepsLatin(tok))
            assertEquals(tok, engine.transliterate(tok))
        }

        // Inflected forms in chat mode
        assertEquals("app" to "मा", engine.keepStemSplit("appma"))
        assertEquals("link" to "को", engine.keepStemSplit("linkko"))
        assertEquals("appमा", engine.transliterate("appma"))
        assertEquals("linkको", engine.transliterate("linkko"))

        // Formal mode (chatKeepEnabled = false)
        engine.chatKeepEnabled = false
        for ((rom, want) in listOf(
            "file" to "फाइल",
            "app" to "एप",
            "link" to "लिङ्क",
            "internet" to "इन्टरनेट",
            "offline" to "अफलाइन",
            "password" to "पासवर्ड",
            "computer" to "कम्प्युटर",
            "appma" to "एपमा",
            "linkko" to "लिङ्कको",
            "fileko" to "फाइलको",
            "sitale" to "सीताले",
        )) {
            assertEquals("Formal mode $rom -> $want", want, engine.transliterate(rom))
        }
    }

    @Test
    fun nonDestructiveElongationAndNormalizedKeepsLatin() {
        val (engine, _) = buildEngine()

        // 1. normRoman2 and trailing doubled-vowel altRoman
        assertEquals("aako", np.com.nepalikeyboard.tlm.normRoman2("aaako"))
        assertEquals("pakka", np.com.nepalikeyboard.tlm.normRoman2("pakkka"))
        assertEquals("paako", np.com.nepalikeyboard.tlm.normRoman2("paaako"))
        assertEquals("chha", np.com.nepalikeyboard.tlm.normRoman2("chhhha"))
        assertEquals("meroo", np.com.nepalikeyboard.tlm.normRoman2("merooo"))
        assertEquals("phool", np.com.nepalikeyboard.tlm.normRoman2("phool"))

        assertEquals("ho", np.com.nepalikeyboard.tlm.altRoman("hoo"))
        assertEquals("yo", np.com.nepalikeyboard.tlm.altRoman("yoo"))
        assertEquals("kasto", np.com.nepalikeyboard.tlm.altRoman("kastoo"))
        assertEquals("esto", np.com.nepalikeyboard.tlm.altRoman("estoo"))
        assertEquals("chaiyo", np.com.nepalikeyboard.tlm.altRoman("chaiyoo"))
        assertEquals("hai", np.com.nepalikeyboard.tlm.altRoman("haii"))
        assertEquals("yei", np.com.nepalikeyboard.tlm.altRoman("yeii"))
        assertEquals("bhayena", np.com.nepalikeyboard.tlm.altRoman("vayenaa"))
        assertEquals("laagxa", np.com.nepalikeyboard.tlm.altRoman("laagxaa"))
        assertEquals("hunna", np.com.nepalikeyboard.tlm.altRoman("hunnaa"))
        assertEquals("aa", np.com.nepalikeyboard.tlm.altRoman("aa"))

        // 2. Normalized keepsLatin checks (1-char, 2-char, hyphenated, chatKeep toggle)
        for (tok in listOf("plzzz", "Plzzz", "thanksss", "zoooom", "goooogle", "whats-apppp", "brooo", "loool", "yallll")) {
            assertTrue("Expected $tok to stay Latin when chatKeepEnabled=true", engine.keepsLatin(tok))
            assertEquals(tok, engine.transliterate(tok))
        }
        engine.chatKeepEnabled = false
        for (tok in listOf("plzzz", "thanksss", "zoooom", "goooogle", "whats-apppp")) {
            assertTrue("Expected base keep token $tok to stay Latin when chatKeepEnabled=false", engine.keepsLatin(tok))
        }
        for (tok in listOf("brooo", "loool", "yallll")) {
            assertFalse("Expected chat keep token $tok to transliterate when chatKeepEnabled=false", engine.keepsLatin(tok))
        }
        engine.chatKeepEnabled = true

        // 3. Direct lookup on alt views & 3+ digraph preservation in candidates
        for ((rom, want) in listOf(
            "hoo" to "हो",
            "yoo" to "यो",
            "kastoo" to "कस्तो",
            "estoo" to "यस्तो",
            "haii" to "है",
            "yeii" to "यही",
            "vayenaa" to "भएन",
            "hunnaa" to "हुन्न",
            "aaako" to "आएको",
            "pakkka" to "पक्का",
            "chhhha" to "छ",
            "merooo" to "मेरो",
            "paani" to "पानी",
            "phool" to "फूल",
            "kuraa" to "कुरा",
            "maa" to "मा",
            "laai" to "लाई",
        )) {
            val cands = engine.candidates(rom, n = 5)
            assertTrue("Expected $want in candidates for $rom, got $cands", want in cands)
        }
    }

    @Test
    fun layer1VerbRulesAndSlangOverrides() {
        val (engine, _) = buildEngine()

        // altRoman verb normalization rules
        assertEquals("lagaera", np.com.nepalikeyboard.tlm.altRoman("lagayera"))
        assertEquals("dekhaera", np.com.nepalikeyboard.tlm.altRoman("dekhayera"))
        assertEquals("ghataera", np.com.nepalikeyboard.tlm.altRoman("ghatayera"))
        assertEquals("ayera", np.com.nepalikeyboard.tlm.altRoman("ayera"))
        assertEquals("thiena", np.com.nepalikeyboard.tlm.altRoman("thiyena"))
        assertEquals("thienan", np.com.nepalikeyboard.tlm.altRoman("thiyenan"))
        assertEquals("garnubhaeko", np.com.nepalikeyboard.tlm.altRoman("garnubhako"))
        assertEquals("garnubhaeko", np.com.nepalikeyboard.tlm.altRoman("garnuvako"))
        assertEquals("farkinubhaeko", np.com.nepalikeyboard.tlm.altRoman("farkinubhako"))
        assertEquals("khatinubhaeko", np.com.nepalikeyboard.tlm.altRoman("khatinubhako"))
        assertEquals("bitaunubhaeko", np.com.nepalikeyboard.tlm.altRoman("bitaunubhako"))
        assertEquals("garnubhaeka", np.com.nepalikeyboard.tlm.altRoman("garnubhaka"))
        assertEquals("garnubhaeki", np.com.nepalikeyboard.tlm.altRoman("garnubhaki"))

        // Layer-1 verb lookup coverage
        val verbCases = mapOf(
            "lagayera" to "लगाएर",
            "dekhayera" to "देखाएर",
            "ghatayera" to "घटाएर",
            "thiyena" to "थिएन",
            "garnubhako" to "गर्नुभएको",
            "farkinubhako" to "फर्किनुभएको",
            "khatinubhako" to "खटिनुभएको",
            "bitaunubhako" to "बिताउनुभएको",
            "bhetam" to "भेटौँ",
            "heram" to "हेरौँ",
            "basam" to "बसौँ",
            "bolam" to "बोलौँ",
            "sunam" to "सुनौँ",
            "garem" to "गर्यौँ",
            "bhanem" to "भन्यौँ",
            "lakhetem" to "लखेट्यौँ",
            "bhetnus" to "भेट्नुस्",
            "bolnus" to "बोल्नुस्",
            "hernus" to "हेर्नुस्",
        )
        for ((rom, dev) in verbCases) {
            val cands = engine.candidates(rom, n = 12)
            assertTrue("Expected $dev in candidates for $rom, got $cands", dev in cands)
        }

        // Top-1 slang and collision overrides
        val slangTop1 = mapOf(
            "muji" to "मुजी",
            "muzi" to "मुजी",
            "khatey" to "खाते",
            "vutro" to "भुत्रो",
            "bhutro" to "भुत्रो",
            "prachande" to "प्रचण्डे",
            "prachandey" to "प्रचण्डे",
            "hancy" to "ह्यान्सी",
            "dherei" to "धेरै",
            "guithe" to "गुइँठे",
            "jail" to "जेल",
            "badhai" to "बधाई",
        )
        for ((rom, want) in slangTop1) {
            assertEquals("Expected top-1 $rom -> $want", want, engine.candidates(rom, n = 3).first())
        }
    }
}

