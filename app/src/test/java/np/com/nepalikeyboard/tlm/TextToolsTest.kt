package np.com.nepalikeyboard.tlm

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import kotlin.math.ln

class TextToolsTest {

    companion object {
        private fun repoRoot(): File {
            var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
            repeat(4) {
                if (File(dir, "app/src/main/assets/tlm/texttools.json").isFile) return dir
                dir = dir.parentFile ?: return dir
            }
            return File(System.getProperty("user.dir") ?: ".").absoluteFile
        }

        private val root: File by lazy { repoRoot() }
        private val rulesJson: String by lazy {
            File(root, "app/src/main/assets/tlm/texttools.json").readText(Charsets.UTF_8)
        }
        private val lexiconFreq: Map<String, Int> by lazy {
            val freq = HashMap<String, Int>(200_000)
            File(root, "app/src/main/assets/tlm/lex_ne.tsv").forEachLine(Charsets.UTF_8) { line ->
                val p = line.split('\t')
                if (p.size >= 2) p[1].toIntOrNull()?.let { freq[p[0]] = it }
            }
            freq
        }
        private val realTools: TextTools by lazy { TextTools(rulesJson, lexiconFreq) }
    }

    // ------------------------------------------------------------------ Bundled vectors parity

    @Test
    fun bundledTextToolsFixVectorsPassWithZeroRegressions() {
        val vecFile = File(root, "tools/tlm_jvm_check/texttools_vectors.json")
        @Suppress("UNCHECKED_CAST")
        val parsed = MiniJsonAccess.parse(vecFile.readText(Charsets.UTF_8)) as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val cases = (parsed["cases"] as List<Map<String, String>>).filter { it["tool"] == "fix" }
        val mismatches = ArrayList<String>()
        for (c in cases) {
            val input = c.getValue("in")
            val expected = c.getValue("out")
            val got = realTools.fix(input)
            if (got != expected) {
                mismatches.add("in: $input\n  exp: $expected\n  got: $got")
            }
        }
        assertEquals(
            "Bundled fix vectors had ${mismatches.size} mismatch(es):\n${mismatches.take(10).joinToString("\n")}",
            0,
            mismatches.size,
        )
    }

    // ------------------------------------------------------------------ Pre-join कि / की disambiguation

    @Test
    fun preJoinKiDisambiguationConjunctionAndGenitive() {
        assertEquals("उसले भन्यो कि ऊ आउँछ।", realTools.fix("उसले भन्यो की ऊ आउँछ।"))
        assertEquals("तिमी आउँछौ कि आउँदैनौ?", realTools.fix("तिमी आउँछौ की आउँदैनौ?"))
        assertEquals("रामकी बहिनी आयो।", realTools.fix("राम कि बहिनी आयो।"))
        assertEquals("हरिकी आमा घरमा छिन्।", realTools.fix("हरि कि आमा घरमा छिन्।"))
        // Conjunction कि before a kinship noun after a verb stays unjoined conjunction कि
        assertEquals("उसले भन्यो कि बहिनी आयो।", realTools.fix("उसले भन्यो कि बहिनी आयो।"))
        // Institutional compound guard prevents joining/changing कि before आमा समूह
        assertEquals("नेपालको आमा समूह सक्रिय छ।", realTools.fix("नेपालको आमा समूह सक्रिय छ।"))
    }

    // ------------------------------------------------------------------ Genitive & possessive को / का / की

    @Test
    fun possessiveFeminineAgreementBeforeKinshipNouns() {
        val cases = listOf(
            "मेरो आमा" to "मेरी आमा",
            "तिम्रो दिदी" to "तिम्री दिदी",
            "तेरो बहिनी" to "तेरी बहिनी",
            "हाम्रो छोरी" to "हाम्री छोरी",
            "उसको श्रीमती" to "उसकी श्रीमती",
            "उनको पत्नी" to "उनकी पत्नी",
            "उहाँको बुहारी" to "उहाँकी बुहारी",
            "तपाईंको भाउजू" to "तपाईंकी भाउजू",
            "तपाईँको काकी" to "तपाईँकी काकी",
            "मेरो हजुरआमाले कथा सुनाउनुभयो।" to "मेरी हजुरआमाले कथा सुनाउनुभयो।",
            "उसको बहिनीलाई किताब देऊ।" to "उसकी बहिनीलाई किताब देऊ।",
            "उहाँको छोरीसँग भेट भयो।" to "उहाँकी छोरीसँग भेट भयो।",
            "तपाईंको सानीमाको घर नजिक छ।" to "तपाईंकी सानीमाको घर नजिक छ।",
            "मेरो फुपु गाउँमा बस्नुहुन्छ।" to "मेरी फुपु गाउँमा बस्नुहुन्छ।",
            "रामको आमा बजार जानुभयो।" to "रामकी आमा बजार जानुभयो।",
            "राम को आमा बजार जानुभयो।" to "रामकी आमा बजार जानुभयो।",
            "श्यामको नातिनी विद्यालय जान्छिन्।" to "श्यामकी नातिनी विद्यालय जान्छिन्।",
        )
        for ((input, expected) in cases) {
            assertEquals("Failed on: $input", expected, realTools.fix(input))
        }
    }

    @Test
    fun possessivePluralAgreementBeforeExplicitHaru() {
        val cases = listOf(
            "मेरो साथीहरू आए।" to "मेरा साथीहरू आए।",
            "उहाँको विचारहरू राम्रा छन्।" to "उहाँका विचारहरू राम्रा छन्।",
            "तिम्रो किताबहरू टेबलमा छन्।" to "तिम्रा किताबहरू टेबलमा छन्।",
            "हाम्रो विद्यार्थीहरूले राम्रो गरे।" to "हाम्रा विद्यार्थीहरूले राम्रो गरे।",
            "तपाईंको सुझावहरू उपयोगी छन्।" to "तपाईंका सुझावहरू उपयोगी छन्।",
            "मेरो साथी हरु आए।" to "मेरा साथीहरू आए।",
        )
        for ((input, expected) in cases) {
            assertEquals("Failed on: $input", expected, realTools.fix(input))
        }
    }

    @Test
    fun genitiveGuardsAgainstParticiplesAndInstitutionalCompounds() {
        val untouched = listOf(
            "नेपालको आमा समूहले कार्यक्रम गर्यो।",
            "गाउँको आमा समिति सक्रिय छ।",
            "मैले देखेको आमा मुस्कुराउनुभयो।",
            "उहाँले भेट्नुभएको दिदी शिक्षिका हुनुहुन्छ।",
            "बनाइएको छोरीको कोठा सफा छ।",
            "अर्को बहिनी भोलि आउँछिन्।",
        )
        for (s in untouched) {
            assertEquals("Should not falsely edit: $s", s, realTools.fix(s))
        }
    }

    // ------------------------------------------------------------------ Intra-clause subject-verb agreement

    @Test
    fun subjectVerbAgreementAcrossAllPersonHonorificClasses() {
        val cases = listOf(
            // 1s: म / मैले
            "म घर जान्छ।" to "म घर जान्छु।",
            "म भोलि आउँदैन।" to "म भोलि आउँदैनँ।",
            "मैले खाना खायो।" to "मैले खाना खाएँ।",
            "मैले काम गर्यो।" to "मैले काम गरें।",
            "म घरमा छ।" to "म घरमा छु।",
            // 1p: हामी / हामीले / हामीहरू / म र X / X र म
            "हामी घर जान्छु।" to "हामी घर जान्छौं।",
            "हामीले खाना खायो।" to "हामीले खाना खायौं।",
            "हामीहरू विद्यालय जान्छ।" to "हामीहरू विद्यालय जान्छौं।",
            "म र राम घर जान्छु।" to "म र राम घर जान्छौं।",
            "राम र म विद्यालय जान्छु।" to "राम र म विद्यालय जान्छौं।",
            "तिमी र म बजार जान्छौ।" to "तिमी र म बजार जान्छौं।",
            // 2m: तिमी / तिमीले / तिमीहरू
            "तिमी कहाँ जान्छ?" to "तिमी कहाँ जान्छौ?",
            "तिमीले खाना खायो?" to "तिमीले खाना खायौ?",
            "तिमीहरू भोलि आउँछ।" to "तिमीहरू भोलि आउँछौ।",
            // 2l: तँ / तैँले / तैंले / तँले
            "तँ कहाँ जान्छ?" to "तँ कहाँ जान्छस्?",
            "तँले काम गर्यो।" to "तँले काम गरिस्।",
            // 2h: तपाईं / तपाईंले / तपाईंहरू
            "तपाईं कहाँ जान्छौ?" to "तपाईं कहाँ जानुहुन्छ?",
            "तपाईंले खाना खायो?" to "तपाईंले खाना खानुभयो?",
            "तपाईं भोलि आउँदैन।" to "तपाईं भोलि आउनुहुन्न।",
            // 3s: ऊ / उसले
            "ऊ घर जान्छु।" to "ऊ घर जान्छ।",
            "उसले किताब पढें।" to "उसले किताब पढ्यो।",
            // 3p / 3pl: उनी / उनले / उनीहरू / तिनीहरू
            "उनीहरू विद्यालय जान्छ।" to "उनीहरू विद्यालय जान्छन्।",
            "उनले किताब पढ्यो।" to "उनले किताब पढे।",
            "तिनीहरू घरमा छ।" to "तिनीहरू घरमा छन्।",
            // 3h: उहाँ / उहाँले / उहाँहरू
            "उहाँ भोलि आउँछ।" to "उहाँ भोलि आउनुहुन्छ।",
            "उहाँले खाना खायो।" to "उहाँले खाना खानुभयो।",
            "उहाँ घरमा छ।" to "उहाँ घरमा हुनुहुन्छ।",
        )
        for ((input, expected) in cases) {
            assertEquals("Failed on: $input", expected, realTools.fix(input))
        }
    }

    @Test
    fun subjectVerbPrecisionGuardrailsLeaveCleanFormalNepaliUntouched() {
        val untouched = listOf(
            // Clause / sentence punctuation & subordinating conjunction resets
            "म घर गएँ, तर पानी पर्यो।",
            "म भोलि आउँछु किनभने काम छ।",
            "मैले भनें कि ऊ आउँछ।",
            "ऊ आयो अनि पानी पर्यो।",
            "हामीले प्रयास गर्यौं तापनि काम भएन।",
            "मैले पढेको छु त्यसैले उत्तर आउँछ।",
            // Relative / attributive participles modifying following non-auxiliary noun
            "मैले भनेको कुरा ठीक छ।",
            "हामीले बनाएको घर ठूलो छ।",
            "तिमीले लेखेको निबन्ध राम्रो छ।",
            "उहाँले दिनुभएको पुस्तक उपयोगी छ।",
            // Quoted text isolated via quote stack
            "मैले भनें \"ऊ आउँछ\"।",
            "उनले सोधे \"तिमी कहाँ जान्छौ?\"।",
            // Oblique pronouns skipped
            "मलाई यो किताब मन पर्छ।",
            "उहाँको घर काठमाडौंमा छ।",
            "तिमीलाई थाहा छ?",
            // Multi-subject clauses without म skipped
            "तिमी र ऊ बजार जान्छौ।",
            "ऊ र तिमी सँगै पढ्छौ।",
            // Conditional भए / ... भने skipped
            "यदि म गए भने खबर गर्छु।",
            "म भए त्यसो गर्दिनथें।",
            // Honorific perfect auxiliaries skipped
            "उहाँले काम गर्नुभएको छ।",
            "तपाईंले पुस्तक लेख्नुभएको छ।",
            "उहाँले निबन्ध लेख्नुभएको थियो।",
            // Feminine 3p forms preserved
            "उनी विद्यालय जान्छिन्।",
            "उनले काम गरिसकेकी छिन्।",
            // Invariant infinitive + हो preserved
            "म भोलि घर जाने हो।",
        )
        for (s in untouched) {
            assertEquals("Precision guardrail violated on: $s", s, realTools.fix(s))
        }
    }

    @Test
    fun quoteStackRestoresOuterSubjectAfterClosingQuote() {
        assertEquals("मैले \"ऊ आउँछ\" भनें।", realTools.fix("मैले \"ऊ आउँछ\" भन्यो।"))
    }

    // ------------------------------------------------------------------ Contextual fixkey scoring & unigram fallback

    @Test
    fun contextualFixkeyScoringOverridesUnigramWinnerAndFallsBackWhenNoLm() {
        // "विशाल", "बिसाल", and "बिषाल" all share the exact same fixkey ("विसाल") and length >= 4.
        val syntheticFreq = mapOf(
            "विशाल" to 1000,
            "बिसाल" to 600,
            "बिषाल" to 1,
            "राम्रो" to 5000,
            "पढ्छन्" to 800,
            "पढ्छन" to 2,
            "विद्यार्थी" to 4000,
        )
        val unigramTools = TextTools(rulesJson, syntheticFreq)
        // Without LM, exact unigram fallback picks highest-freq fixkey winner ("विशाल")
        assertEquals("राम्रो विशाल", unigramTools.fix("राम्रो बिषाल"))
        // Dropped halanta unigram fallback
        assertEquals("विद्यार्थी पढ्छन्", unigramTools.fix("विद्यार्थी पढ्छन"))

        // With contextual LM strongly favoring "बिसाल" after "राम्रो", contextual scoring overrides unigram winner
        val contextualLm = object : TextTools.ContextLm {
            override fun lp(prev: String?, cand: String, lam: Double): Double {
                assertEquals(0.85, lam, 1e-9)
                return when {
                    prev == "राम्रो" && cand == "बिसाल" -> -0.5
                    prev == "राम्रो" && cand == "विशाल" -> -5.0
                    prev == "राम्रो" && cand == "बिषाल" -> -8.0
                    prev == "विद्यार्थी" && cand == "पढ्छन्" -> -1.0
                    prev == "विद्यार्थी" && cand == "पढ्छन" -> -6.0
                    else -> -4.0
                }
            }
        }
        val contextualTools = TextTools(rulesJson, syntheticFreq, lm = contextualLm)
        assertEquals("राम्रो बिसाल", contextualTools.fix("राम्रो बिषाल"))
        assertEquals("विद्यार्थी पढ्छन्", contextualTools.fix("विद्यार्थी पढ्छन"))

        // Deterministic tie-breaking by (-freq(c), c) when scores and frequencies tie identically
        val tieFreq = mapOf(
            "विशाल" to 500,
            "बिसाल" to 500,
            "विसाल" to 500,
            "बिषाल" to 1,
        )
        val constantLm = object : TextTools.ContextLm {
            override fun lp(prev: String?, cand: String, lam: Double): Double = -2.0
        }
        val tieTools = TextTools(rulesJson, tieFreq, lm = constantLm)
        val expectedLexFirst = listOf("बिसाल", "विशाल", "विसाल").min()
        assertEquals(expectedLexFirst, tieTools.fix("बिषाल"))

        // Verify FreqTab prior is used when supplied
        val freqTab = TextTools.FreqTab { w ->
            when (w) {
                "बिसाल" -> ln(100_000.0)
                "विशाल" -> ln(10.0)
                else -> Double.NaN
            }
        }
        val flatLm = object : TextTools.ContextLm {
            override fun lp(prev: String?, cand: String, lam: Double): Double = -2.0
        }
        val freqTabTools = TextTools(rulesJson, syntheticFreq, lm = flatLm, freqTab = freqTab)
        assertEquals("राम्रो बिसाल", freqTabTools.fix("राम्रो बिषाल"))
    }
}
