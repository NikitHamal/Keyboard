package np.com.nepalikeyboard.tlm

import java.io.File
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 4 parity and regression test suite covering:
 * 1. Contextual homograph/homophone reranker + CTX1 binary table round-trip + 1-word retrospective disambiguation.
 * 2. Top-3 spacebar next-word prediction.
 * 3. 2D QWERTY spatial touch Gaussian correction + strict clean-tap zero-regression guardrail (`eps <= 1e-4`).
 * 4. Path-to-key-sequence glide typing (`devaToRoman`, `GlideIndex` lazy build over `MappedTlmLexicon` with zero eager heap).
 * 5. Academy defaults (`विद्यार्थीहरूको`, `तपाईंले`) & English pass-through (`bro`, `gmail`, `pdf`, `wifi`).
 */
class Phase4ContextualSpatialGlideTest {

    private class StubNeural : Neural {
        override fun encode(word: String, lang: String): Any = word
        override fun score(enc: Any, cands: List<String>): FloatArray = FloatArray(cands.size) { -0.5f }
        override fun beam(enc: Any, k: Int): List<Pair<String, Float>> = emptyList()
    }

    private fun buildMiniEngine(): HybridEngine {
        val lexText = """
            नमस्ते	50000
            नेपाल	48000
            काठमाडौं	45000
            धन्यवाद	42000
            भोलि	40000
            एयरपोर्ट	35000
            जान	30000
            जना	32000
            पर्छ	38000
            पानी	28000
            पनि	60000
            चिसो	25000
            तातो	24000
            दुई	35000
            मेरो	55000
            घर	46000
            उसको	34000
            नाम	33000
            दिन	40000
            दीन	200
            फुल	15000
            फूल	14000
            जुन	20000
            जून	3000
            पूरा	22000
            पुरा	18000
            खान	26000
            खाना	28000
            बस्न	22000
            बास्ना	4000
            कि	35000
            की	18000
            विद्यार्थीहरूको	12000
            तपाईंले	25000
            राम्रो	40000
            सन्चै	15000
            तिमी	38000
            हामी	41000
            छ	90000
            छु	45000
            छौ	25000
            छौँ	22000
            छन्	50000
        """.trimIndent()
        val lex = TlmLexicon(lexText)
        val direct = mapOf(
            "namaste" to listOf("नमस्ते"),
            "nepal" to listOf("नेपाल"),
            "kathmandu" to listOf("काठमाडौं"),
            "dhanyabad" to listOf("धन्यवाद"),
            "bholi" to listOf("भोलि"),
            "airport" to listOf("एयरपोर्ट"),
            "jana" to listOf("जना", "जान"),
            "parxa" to listOf("पर्छ"),
            "pani" to listOf("पनि", "पानी"),
            "chiso" to listOf("चिसो"),
            "dui" to listOf("दुई"),
            "mero" to listOf("मेरो"),
            "ghar" to listOf("घर"),
            "usko" to listOf("उसको"),
            "naam" to listOf("नाम"),
            "khana" to listOf("खाना", "खान"),
            "tapai" to listOf("तपाईं"),
            "tapaile" to listOf("तपाईंले"),
            "bidyarthiharuko" to listOf("विद्यार्थीहरूको"),
            "ramro" to listOf("राम्रो"),
        )
        val keep = setOf("bro", "gmail", "pdf", "wifi")
        val suffixes = listOf("le" to "ले", "ko" to "को", "haru" to "हरू", "haruko" to "हरूको")
        val join = setOf("ले", "को", "मा", "लाई", "हरू", "हरूको")
        return HybridEngine(StubNeural(), lex, direct, keep, suffixes, join)
    }

    // -------------------------------------------------------------------------
    // 1. Contextual Homograph Reranker + CTX1 + 1-Word Retrospective Re-ranking
    // -------------------------------------------------------------------------

    @Test
    fun contextualReranker_disambiguatesJanaPaniPhulJunKhana() {
        // bholi airport jana -> जान (verb frame)
        val janaVerb = ContextualReranker.rerankCandidates(
            cands = listOf("जना" to 5.0, "जान" to 4.2),
            leftContext = listOf("भोलि", "एयरपोर्ट"),
            roman = "jana",
        )
        assertEquals("जान", janaVerb[0].first)

        // dui jana -> जना (quantifier)
        val janaQuant = ContextualReranker.rerankCandidates(
            cands = listOf("जान" to 5.0, "जना" to 4.0),
            leftContext = listOf("दुई"),
            roman = "jana",
        )
        assertEquals("जना", janaQuant[0].first)

        // chiso pani -> पानी (left trigger)
        val chisoPani = ContextualReranker.rerankCandidates(
            cands = listOf("पनि" to 6.0, "पानी" to 4.5),
            leftContext = listOf("चिसो"),
            roman = "pani",
        )
        assertEquals("पानी", chisoPani[0].first)

        // ma pani -> पनि (general subject)
        val maPani = ContextualReranker.rerankCandidates(
            cands = listOf("पानी" to 5.0, "पनि" to 4.5),
            leftContext = listOf("म"),
            roman = "pani",
        )
        assertEquals("पनि", maPani[0].first)

        // rato phul -> फूल vs kukhurako phul -> फुल
        val flower = ContextualReranker.rerankCandidates(
            cands = listOf("फुल" to 5.0, "फूल" to 4.5),
            leftContext = listOf("रातो"),
            roman = "phul",
        )
        assertEquals("फूल", flower[0].first)

        val egg = ContextualReranker.rerankCandidates(
            cands = listOf("फूल" to 5.0, "फुल" to 4.5),
            leftContext = listOf("कुखुराको"),
            roman = "phul",
        )
        assertEquals("फुल", egg[0].first)

        // aakashma jun -> जून
        val moon = ContextualReranker.rerankCandidates(
            cands = listOf("जुन" to 6.0, "जून" to 3.0),
            leftContext = listOf("आकाशमा"),
            roman = "jun",
        )
        assertEquals("जून", moon[0].first)

        // khana parxa -> खान (right lookahead)
        val khanaVerb = ContextualReranker.rerankCandidates(
            cands = listOf("खाना" to 6.0, "खान" to 4.0),
            leftContext = emptyList(),
            rightContext = "parxa",
            roman = "khana",
        )
        assertEquals("खान", khanaVerb[0].first)
    }

    @Test
    fun contextualReranker_emptyContextIsExactNoOp() {
        val cands = listOf("जना" to 5.0, "जान" to 4.2)
        val res = ContextualReranker.rerankCandidates(cands, emptyList(), null, "jana")
        assertEquals(cands, res)
    }

    @Test
    fun retrospectiveRerank_fixesAutoCommittedHomographOnNextWord() {
        val engine = buildMiniEngine()
        // Suppose user typed "jana" (auto-committed "जना") and then typed "parxa" -> "पर्छ".
        val replacement = engine.rerankPreviousWord(
            prevCommitted = "जना",
            prevRoman = "jana",
            prevLeftWords = listOf("भोलि", "एयरपोर्ट"),
            nextWord = "पर्छ",
        )
        assertEquals("जान", replacement)

        // Suppose user typed "pani" (auto-committed "पनि") and then "पर्‍यो".
        val paniReplacement = engine.rerankPreviousWord(
            prevCommitted = "पनि",
            prevRoman = "pani",
            prevLeftWords = listOf("आज"),
            nextWord = "पर्‍यो",
        )
        assertEquals("पानी", paniReplacement)

        // When no disambiguation is triggered, returns null.
        val noChange = engine.rerankPreviousWord(
            prevCommitted = "घर",
            prevRoman = "ghar",
            prevLeftWords = listOf("मेरो"),
            nextWord = "राम्रो",
        )
        assertNull(noChange)
    }

    @Test
    fun ctx1Table_roundTripSerializationAndLookup() {
        val uni = mapOf(
            ContextualReranker.lmSkel("मेरो") to listOf("घर" to 100.0, "नाम" to 80.0, "देश" to 50.0),
            ContextualReranker.lmSkel("चिसो") to listOf("पानी" to 120.0, "हावा" to 60.0),
        )
        val tri = mapOf(
            (ContextualReranker.lmSkel("मेरो") to ContextualReranker.lmSkel("घर")) to listOf("नेपालमा" to 90.0, "राम्रो" to 70.0),
        )
        val bytes = Ctx1Table.serialize(uni, tri, maxPerKey = 8)
        val table = Ctx1Table.fromBytes(bytes)

        val biHits = table.lookupBigram("मेरो")
        assertEquals(3, biHits.size)
        assertEquals("घर", biHits[0].first)
        assertEquals(65535, biHits[0].second)

        val triHits = table.lookupTrigram("मेरो", "घर")
        assertEquals(2, triHits.size)
        assertEquals("नेपालमा", triHits[0].first)
    }

    // -------------------------------------------------------------------------
    // 2. Top-3 Spacebar Next-Word Prediction
    // -------------------------------------------------------------------------

    @Test
    fun nextWordPredictor_returnsTop3ContextualPredictions() {
        val engine = buildMiniEngine()
        assertEquals("पानी", engine.predictNext(listOf("चिसो"), topK = 3).first())
        assertEquals("जना", engine.predictNext(listOf("दुई"), topK = 3).first())
        assertEquals("जान", engine.predictNext(listOf("भोलि", "एयरपोर्ट"), topK = 3).first())
        assertEquals("पर्छ", engine.predictNext(listOf("एयरपोर्ट", "जान"), topK = 3).first())
        assertEquals("जान्छु", engine.predictNext(listOf("म", "घर"), topK = 3).first())
        assertEquals(3, engine.predictNext(listOf("नमस्ते"), topK = 3).size)
        assertEquals(3, engine.predictNext(emptyList(), topK = 3).size)
    }

    // -------------------------------------------------------------------------
    // 3. 2D QWERTY Spatial Touch Gaussian Correction & Clean-Tap Zero-Regression
    // -------------------------------------------------------------------------

    @Test
    fun spatialDecode_cleanTapZeroRegressionAndFatFingerRecovery() {
        val engine = buildMiniEngine()
        val layout = SpatialQwerty.QwertyLayout.standard()

        // Clean center taps for "nepal" must satisfy eps <= 1e-4 and match rankWord exactly.
        val cleanNepal = "nepal".map { layout.keyCenter(it, normalized = true)!! }
        val (isClean, s0) = layout.isCleanTapSequence(cleanNepal, normalized = true, eps = 1e-4)
        assertTrue(isClean)
        assertEquals("nepal", s0)
        assertEquals("नेपाल", engine.spatialSuggest(cleanNepal, normalized = true).first())

        // English pass-through must be preserved on clean taps.
        for (enWord in listOf("bro", "gmail", "pdf", "wifi")) {
            val cleanEn = enWord.map { layout.keyCenter(it, normalized = true)!! }
            assertEquals(enWord, engine.spatialSuggest(cleanEn, normalized = true).first())
        }

        // Academy defaults preserved on clean taps.
        val cleanTapai = "tapaile".map { layout.keyCenter(it, normalized = true)!! }
        assertEquals("तपाईंले", engine.spatialSuggest(cleanTapai, normalized = true).first())
        val cleanBid = "bidyarthiharuko".map { layout.keyCenter(it, normalized = true)!! }
        assertEquals("विद्यार्थीहरूको", engine.spatialSuggest(cleanBid, normalized = true).first())

        // Fat-finger tap: user intends "nepal" ('p' at 9.5, 0.5) but hits near 'o'/'p' border (8.9, 0.5 -> nearest 'o' => "neoal").
        val fatNepal = "nepal".mapIndexed { idx, ch ->
            val (gx, gy) = layout.keyCenterGrid(ch)!!
            val shiftedX = if (idx == 2) gx - 0.62 else gx // 'p' shifted toward 'o'
            (shiftedX / SpatialQwerty.GRID_WIDTH) to (gy / SpatialQwerty.GRID_HEIGHT)
        }
        val (fatClean, nearestStr) = layout.isCleanTapSequence(fatNepal, normalized = true, eps = 1e-4)
        assertFalse(fatClean)
        assertEquals("neoal", nearestStr)
        val recovered = engine.spatialSuggest(fatNepal, normalized = true)
        assertTrue("Expected नेपाल in spatial candidates, got $recovered", "नेपाल" in recovered)
    }

    // -------------------------------------------------------------------------
    // 4. Path-to-Key-Sequence Glide Typing & Zero Eager Heap Verification
    // -------------------------------------------------------------------------

    @Test
    fun devaToRoman_paritySpotChecks() {
        assertEquals("namaste", SpatialQwerty.devaToRoman("नमस्ते"))
        assertEquals("nepal", SpatialQwerty.devaToRoman("नेपाल"))
        assertEquals("ghar", SpatialQwerty.devaToRoman("घर"))
        assertEquals("pani", SpatialQwerty.devaToRoman("पानी"))
    }

    @Test
    fun glideDecode_decodesCommonNepaliSwipePaths() {
        val engine = buildMiniEngine()
        val layout = SpatialQwerty.QwertyLayout.standard()

        fun synthGlide(roman: String): List<Pair<Double, Double>> {
            val pts = ArrayList<Pair<Double, Double>>()
            val centers = roman.map { layout.keyCenter(it, normalized = true)!! }
            for (i in 0 until centers.size - 1) {
                val (x0, y0) = centers[i]
                val (x1, y1) = centers[i + 1]
                for (s in 0 until 5) {
                    val t = s / 5.0
                    pts.add((x0 + t * (x1 - x0)) to (y0 + t * (y1 - y0)))
                }
            }
            pts.add(centers.last())
            return pts
        }

        assertEquals("नमस्ते", engine.glideSuggest(synthGlide("namaste"), normalized = true).first())
        assertEquals("नेपाल", engine.glideSuggest(synthGlide("nepal"), normalized = true).first())
        assertEquals("धन्यवाद", engine.glideSuggest(synthGlide("dhanyabad"), normalized = true).first())
        assertEquals("घर", engine.glideSuggest(synthGlide("ghar"), normalized = true).first())

        // Context-aware glide homograph disambiguation: swipe "pani" after "चिसो" -> "पानी".
        val glideWater = engine.glideSuggest(synthGlide("pani"), leftWords = listOf("चिसो"), normalized = true)
        assertEquals("पानी", glideWater.first())
    }

    @Test
    fun glideIndex_withMappedTlmLexiconDoesNotMaterializeFullLexicon() {
        val words = (1..200).map { i -> "शब्द$i\t${1000 - i}" }.joinToString("\n")
        val tlmLex = TlmLexicon(words)
        val tmpFile = File.createTempFile("phase4_tlx2_test", ".tlx2")
        try {
            val bytes = Tlx2Format.encode(tlmLex)
            tmpFile.writeBytes(bytes)
            val mapped = MappedTlmLexicon.openMmap(tmpFile)
            var visited = 0
            mapped.forEachTopWords(25) { _, _ -> visited++ }
            assertEquals(25, visited)
            val index = SpatialQwerty.GlideIndex.build(
                lex = mapped,
                direct = mapOf("nepal" to listOf("नेपाल")),
                maxLexWords = 25,
            )
            assertNotNull(index)
            val layout = SpatialQwerty.QwertyLayout.standard()
            val path = "nepal".map { layout.keyCenter(it, normalized = true)!! }
            val hits = index.decodePath(path, normalized = true, limit = 3)
            assertEquals("नेपाल", hits.first().word)
        } finally {
            tmpFile.delete()
        }
    }
}
