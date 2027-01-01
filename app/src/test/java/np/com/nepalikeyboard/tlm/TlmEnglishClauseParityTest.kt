package np.com.nepalikeyboard.tlm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TlmEnglishClauseParityTest {

    private fun assetFile(name: String): File {
        val candidates = listOf(
            File("src/main/assets/tlm/$name"),
            File("app/src/main/assets/tlm/$name"),
        )
        return candidates.first { it.exists() }
    }

    private fun fixtureFile(): File {
        val candidates = listOf(
            File("src/test/resources/english_clause_parity_cases.json"),
            File("app/src/test/resources/english_clause_parity_cases.json"),
        )
        return candidates.first { it.exists() }
    }

    private fun loadRealEngine(): HybridEngine {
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
        val neural = KtNeural(
            assetFile("s2s.q8_0.gguf").readBytes(),
            srcVocab,
            tgtVocab,
            maxSrc,
            d,
            h,
            enc,
            dec,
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
        val keep = cfg["keep"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet()
        val keepTiers = cfg["keep_tiers"]?.jsonObject?.mapValues { (_, v) ->
            v.jsonArray.map { it.jsonPrimitive.content }.toSet()
        }.orEmpty()
        val suffixes = cfg["suffixes"]?.jsonObject?.map { (k, v) -> k to v.jsonPrimitive.content }.orEmpty()
        val join = cfg["join"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet().orEmpty()
        val engine = HybridEngine(
            neural = neural,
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
        engine.freqTab = runCatching { TlmFreqTab(assetFile("freq_ne.bin").readBytes()) }.getOrNull()
        return engine
    }

    @Test
    fun wordSetsDisjointAndSized() {
        assertTrue(EN_CLAUSE_FUNC.size in 80..120)
        assertTrue(EN_CLAUSE_FUNC.intersect(EN_CLAUSE_VETO).isEmpty())
    }

    @Test
    fun sharedEnglishClauseParityFixture() {
        val root = Json.parseToJsonElement(fixtureFile().readText(Charsets.UTF_8)).jsonObject
        val keepSet = root["keep"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet()
        val engine = loadRealEngine()

        for (elem in root["cases"]!!.jsonArray) {
            val obj = elem.jsonObject
            val id = obj["id"]!!.jsonPrimitive.content
            val category = obj["category"]!!.jsonPrimitive.content
            val text = obj["text"]!!.jsonPrimitive.content
            val expectedPreserved = obj["expected_preserved"]!!.jsonArray.map { it.jsonPrimitive.content }

            val preserved = engine.englishClauseTokens(text, keepSet)
            assertEquals("Token span mismatch for $id", expectedPreserved, preserved)

            val out = engine.transliterate(text)
            val exact = obj["expected_latin_exact"]?.jsonPrimitive?.content
            if (exact != null) {
                assertEquals("Output mismatch for $id", exact, out)
            }
            if (obj["expect_ascii_period"]?.jsonPrimitive?.boolean == true) {
                assertTrue("Trailing period should stay ASCII '.' for $id: $out", out.endsWith("."))
                assertFalse("Unexpected danda for $id: $out", out.endsWith("।"))
            }
            if (category == "romanized_nepali_control") {
                assertTrue("Control sentence should transliterate to Devanagari for $id: $out", out.any { it in '\u0900'..'\u097F' })
            }
        }

        for (fnWord in listOf("the", "is", "are", "to", "a", "in", "you", "ready")) {
            assertFalse("Single function word '$fnWord' must not be in keepsLatin", engine.keepsLatin(fnWord))
        }
    }
}
