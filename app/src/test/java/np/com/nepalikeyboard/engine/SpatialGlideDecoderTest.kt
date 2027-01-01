package np.com.nepalikeyboard.engine

import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import np.com.nepalikeyboard.data.LearningRepository
import np.com.nepalikeyboard.keyboard.KeyboardGeometry
import np.com.nepalikeyboard.keyboard.LayoutCatalog
import np.com.nepalikeyboard.keyboard.LayoutId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpatialGlideDecoderTest {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private fun loadEnglishLexicon(): EnglishLexicon {
        val file = listOf(
            File("src/main/assets/${EnglishLexicon.ASSET_PATH}"),
            File("app/src/main/assets/${EnglishLexicon.ASSET_PATH}"),
        ).firstOrNull { it.exists() }
            ?: error("Bundled English lexicon not found")
        return BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8)).use {
            EnglishLexicon.parseTsv(it)
        }
    }

    private fun loadNepaliLexicon(): Lexicon {
        val file = listOf(
            File("src/main/assets/${Lexicon.ASSET_PATH}"),
            File("app/src/main/assets/${Lexicon.ASSET_PATH}"),
        ).firstOrNull { it.exists() }
            ?: error("Bundled Nepali lexicon not found")
        val text = file.readText(Charsets.UTF_8)
        val dto = json.decodeFromString(Lexicon.LexiconAssetDto.serializer(), text)
        return Lexicon.build(dto)
    }

    private fun geometryFor(layoutId: LayoutId, width: Int = 1080, height: Int = 640): Pair<KeyboardGeometry, np.com.nepalikeyboard.keyboard.KeyboardLayout> {
        val layout = LayoutCatalog.resolve(layoutId, numberRow = false)
        val geometry = KeyboardGeometry()
        geometry.update(layout, width = width, height = height)
        return geometry to layout
    }

    /**
     * Generates a synthetic finger trajectory across the centers of [word]'s letters on [layout],
     * with optional sinusoidal jitter (in pixels) to simulate real touch noise.
     */
    private fun synthesizePath(
        word: String,
        layoutId: LayoutId,
        samplesPerSegment: Int = 8,
        jitterPx: Float = 0f,
    ): GlidePath {
        val (geometry, layout) = geometryFor(layoutId)
        val keyCenters = ArrayList<Pair<Float, Float>>(word.length)
        var prevChar = '\u0000'
        for (ch in word.lowercase()) {
            if (ch !in 'a'..'z' || ch == prevChar) continue
            val idx = layout.keys.indexOfFirst { it.output.length == 1 && it.output[0].lowercaseChar() == ch }
            assertTrue("Letter '$ch' not found on $layoutId", idx >= 0)
            keyCenters += geometry.centerX(idx) to geometry.centerY(idx)
            prevChar = ch
        }
        assertTrue("Word '$word' must span at least 2 distinct keys", keyCenters.size >= 2)

        val totalPoints = (keyCenters.size - 1) * samplesPerSegment + 1
        val xs = FloatArray(totalPoints)
        val ys = FloatArray(totalPoints)
        var out = 0
        for (seg in 0 until keyCenters.size - 1) {
            val (x0, y0) = keyCenters[seg]
            val (x1, y1) = keyCenters[seg + 1]
            val steps = if (seg == keyCenters.size - 2) samplesPerSegment else samplesPerSegment - 1
            for (s in 0..steps) {
                val t = s.toFloat() / samplesPerSegment.toFloat()
                val jitterX = if (jitterPx > 0f && out > 0 && out < totalPoints - 1) {
                    (sin(out * 1.7) * jitterPx).toFloat()
                } else {
                    0f
                }
                val jitterY = if (jitterPx > 0f && out > 0 && out < totalPoints - 1) {
                    (sin(out * 2.3) * jitterPx).toFloat()
                } else {
                    0f
                }
                xs[out] = x0 + (x1 - x0) * t + jitterX
                ys[out] = y0 + (y1 - y0) * t + jitterY
                out++
            }
        }
        val path = geometry.buildGlidePath(layout, xs, ys, out)
        assertNotNull("Expected valid GlidePath for '$word'", path)
        return path!!
    }

    @Test
    fun decodeEnglish_ranksCommonWordsAtTop1OrTop3() {
        val lexicon = loadEnglishLexicon()
        val words = listOf(
            "hello",
            "world",
            "the",
            "good",
            "morning",
            "thanks",
            "please",
            "keyboard",
            "water",
            "friend",
            "people",
            "happy",
            "time",
        )
        var top1Hits = 0
        for (word in words) {
            val path = synthesizePath(word, LayoutId.ENGLISH)
            val matches = SpatialGlideDecoder.decodeEnglish(path, lexicon, limit = 5)
            val ranked = matches.map { it.word }
            assertTrue(
                "Expected '$word' in top-3 English glide matches, got $ranked",
                word in ranked.take(3),
            )
            if (ranked.firstOrNull() == word) top1Hits++
        }
        assertTrue(
            "Expected high top-1 accuracy on clean English paths, got $top1Hits/${words.size}",
            top1Hits >= words.size - 2,
        )
    }

    @Test
    fun decodeEnglish_toleratesTouchJitterAndDoubleLetters() {
        val lexicon = loadEnglishLexicon()
        for (word in listOf("hello", "good", "morning", "thanks", "keyboard")) {
            val noisyPath = synthesizePath(word, LayoutId.ENGLISH, jitterPx = 18f)
            val matches = SpatialGlideDecoder.decodeEnglish(noisyPath, lexicon, limit = 5)
            val ranked = matches.map { it.word }
            assertTrue(
                "Expected '$word' in top-3 under touch jitter, got $ranked",
                word in ranked.take(3),
            )
        }
    }

    @Test
    fun decodeRomanNepali_ranksCommonNepaliWordsAtTop1OrTop3() {
        val lexicon = loadNepaliLexicon()
        val cases = listOf(
            "namaste" to "नमस्ते",
            "nepal" to "नेपाल",
            "mero" to "मेरो",
            "khana" to "खाना",
            "sathi" to "साथी",
            "ramro" to "राम्रो",
            "dhanyabad" to "धन्यवाद",
            "paani" to "पानी",
        )
        var top1Hits = 0
        for ((roman, expectedDevanagari) in cases) {
            val path = synthesizePath(roman, LayoutId.ROMAN)
            val matches = SpatialGlideDecoder.decodeRoman(path, lexicon, limit = 5)
            val top3Words = matches.take(3).map { it.word }
            assertTrue(
                "Expected '$expectedDevanagari' ($roman) in top-3 Roman glide matches, got ${matches.map { "${it.key}->${it.word}" }}",
                expectedDevanagari in top3Words,
            )
            if (matches.firstOrNull()?.word == expectedDevanagari) top1Hits++
        }
        assertTrue(
            "Expected high top-1 accuracy on clean Romanized Nepali paths, got $top1Hits/${cases.size}",
            top1Hits >= cases.size - 2,
        )
    }

    @Test
    fun decode_returnsEmptyForTooShortPath() {
        val lexicon = loadEnglishLexicon()
        val (geometry, layout) = geometryFor(LayoutId.ENGLISH)
        val hIdx = layout.keys.indexOfFirst { it.output == "h" }
        val hx = geometry.centerX(hIdx)
        val hy = geometry.centerY(hIdx)
        val xs = floatArrayOf(hx, hx + 2f, hx + 4f)
        val ys = floatArrayOf(hy, hy + 1f, hy + 2f)
        val shortPath = geometry.buildGlidePath(layout, xs, ys, 3)
        assertNotNull(shortPath)
        assertTrue(SpatialGlideDecoder.decodeEnglish(shortPath!!, lexicon, limit = 5).isEmpty())
    }

    @Test
    fun applyGlideShiftCase_handlesOffTitleAndLocked() {
        assertEquals("hello", CandidateEngine.applyGlideShiftCase("hello", CandidateEngine.GLIDE_SHIFT_OFF))
        assertEquals("Hello", CandidateEngine.applyGlideShiftCase("hello", CandidateEngine.GLIDE_SHIFT_TITLE))
        assertEquals("HELLO", CandidateEngine.applyGlideShiftCase("hello", CandidateEngine.GLIDE_SHIFT_LOCKED))
        assertEquals("नमस्ते", CandidateEngine.applyGlideShiftCase("नमस्ते", CandidateEngine.GLIDE_SHIFT_TITLE))
        assertEquals("", CandidateEngine.applyGlideShiftCase("", CandidateEngine.GLIDE_SHIFT_TITLE))
    }

    @Test
    fun candidateEngine_submitGlide_deliversEnglishAndRomanCandidatesOffMainThread() {
        val englishLexicon = loadEnglishLexicon()
        val nepaliLexicon = loadNepaliLexicon()

        val enLatch = CountDownLatch(1)
        var enCandidates: List<Candidate> = emptyList()
        var enRomanKey = ""

        val neLatch = CountDownLatch(1)
        var neCandidates: List<Candidate> = emptyList()
        var neRomanKey = ""

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val learning = LearningRepository(context = null)
        val engine = CandidateEngine(
            scope = scope,
            learning = learning,
            lexiconProvider = { nepaliLexicon },
            englishLexiconProvider = { englishLexicon },
            callback = object : CandidateEngine.Callback {
                override fun onCandidatesReady(
                    generation: Long,
                    candidates: List<Candidate>,
                    predictionOnly: Boolean,
                    isFinal: Boolean,
                ) = Unit

                override fun onGlideCandidatesReady(
                    generation: Long,
                    candidates: List<Candidate>,
                    topRomanKey: String?,
                ) {
                    if (generation == 1L) {
                        enCandidates = candidates
                        enRomanKey = topRomanKey.orEmpty()
                        enLatch.countDown()
                    } else if (generation == 2L) {
                        neCandidates = candidates
                        neRomanKey = topRomanKey.orEmpty()
                        neLatch.countDown()
                    }
                }
            },
            postToMain = { it() },
        )

        try {
            val enPath = synthesizePath("hello", LayoutId.ENGLISH)
            engine.submitGlide(
                generation = 1L,
                path = enPath,
                englishMode = true,
                autoTransliterate = true,
                devanagariDigits = false,
                previousWord = "",
                leftContext = "",
                shiftMode = CandidateEngine.GLIDE_SHIFT_TITLE,
            )
            assertTrue("Timed out waiting for English glide candidates", enLatch.await(5, TimeUnit.SECONDS))
            assertTrue("Expected English glide candidates", enCandidates.isNotEmpty())
            assertEquals("Hello", enCandidates.first().text)
            assertEquals("hello", enRomanKey)

            val nePath = synthesizePath("namaste", LayoutId.ROMAN)
            engine.submitGlide(
                generation = 2L,
                path = nePath,
                englishMode = false,
                autoTransliterate = true,
                devanagariDigits = false,
                previousWord = "",
                leftContext = "",
                shiftMode = CandidateEngine.GLIDE_SHIFT_OFF,
            )
            assertTrue("Timed out waiting for Romanized Nepali glide candidates", neLatch.await(5, TimeUnit.SECONDS))
            assertTrue("Expected Romanized Nepali glide candidates", neCandidates.isNotEmpty())
            assertTrue(
                "Expected नमस्ते in Romanized Nepali glide candidates, got ${neCandidates.map { it.text }}",
                neCandidates.take(3).any { it.text == "नमस्ते" },
            )
            assertFalse(neRomanKey.isEmpty())
            assertTrue(
                "Expected literal Roman fallback option in Romanized Nepali glide strip",
                neCandidates.any { it.kind == CandidateKind.LITERAL },
            )
        } finally {
            scope.cancel()
        }
    }
}
