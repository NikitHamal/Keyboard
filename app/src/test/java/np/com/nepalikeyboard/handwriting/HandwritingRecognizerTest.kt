package np.com.nepalikeyboard.handwriting

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import np.com.nepalikeyboard.ime.HandwritingErrorCode
import np.com.nepalikeyboard.ime.HandwritingState
import np.com.nepalikeyboard.ime.HandwritingStatus
import np.com.nepalikeyboard.keyboard.handwritingErrorMessageRes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class HandwritingRecognizerTest {

    @Test
    fun strokeNormalizer_mapsBoundsToUnitRangeAndEncodesPenUp() {
        val stroke1 = InkStroke(listOf(InkPoint(100f, 200f), InkPoint(200f, 200f)))
        val stroke2 = InkStroke(listOf(InkPoint(150f, 200f), InkPoint(150f, 300f)))
        val normalized = StrokeNormalizer.normalize(listOf(stroke1, stroke2))
        assertEquals(2, normalized.size)
        for (s in normalized) {
            for (pt in s.points) {
                assertTrue("x out of [0,1]: ${pt.x}", pt.x in 0f..1f)
                assertTrue("y out of [0,1]: ${pt.y}", pt.y in 0f..1f)
            }
        }

        val (features, steps) = StrokeNormalizer.extractFeatureTensor(listOf(stroke1, stroke2), maxSteps = 20)
        assertTrue(steps >= 4)
        assertEquals(steps * StrokeNormalizer.FEATURE_DIM, features.size)

        var penUpCount = 0
        for (i in 0 until steps) {
            val penDown = features[i * 4 + 2]
            val penUp = features[i * 4 + 3]
            assertEquals(1f, penDown + penUp, 1e-5f)
            if (penUp > 0.5f) penUpCount++
        }
        assertEquals("Expected one penUp per stroke", 2, penUpCount)
    }

    @Test
    fun ctcInkDecoder_collapsesRepeatsAndReturnsTopKDevanagari() {
        val labels = listOf("", "न", "म", "स", "त")
        fun frame(scores: FloatArray): FloatArray = scores

        // Frame sequence strongly prefers: न, blank, म, म, blank -> "नम"
        // Secondary beam prefers "नस" or "नत"
        val logits = arrayOf(
            frame(floatArrayOf(0.0f, 5.0f, 1.0f, 0.5f, 0.2f)), // न
            frame(floatArrayOf(4.0f, 0.1f, 0.1f, 0.1f, 0.1f)), // blank
            frame(floatArrayOf(0.0f, 0.1f, 5.0f, 4.5f, 0.5f)), // म > स
            frame(floatArrayOf(0.0f, 0.1f, 4.8f, 4.4f, 0.5f)), // repeated म / स
            frame(floatArrayOf(4.5f, 0.1f, 0.1f, 0.1f, 0.1f)), // blank
        )
        val top5 = CtcInkDecoder.decodeTopK(logits, labels, beamWidth = 8, maxResults = 5)
        assertTrue(top5.isNotEmpty())
        assertEquals("नम", top5.first())
        assertTrue("Expected distinct top-5 results <= 5", top5.size <= 5)
        assertTrue("Expected secondary candidate नस in $top5", "नस" in top5)
    }

    @Test
    fun devanagariStrokeMatcher_recognizesCanonicalStrokesInTop5() {
        // Empty input returns empty list
        assertTrue(DevanagariStrokeMatcher.recognize(emptyList()).isEmpty())

        // Vertical line -> danda ।
        val dandaStroke = InkStroke(listOf(InkPoint(50f, 10f), InkPoint(50f, 90f)))
        val dandaCandidates = DevanagariStrokeMatcher.recognize(listOf(dandaStroke), maxResults = 5)
        assertEquals(5, dandaCandidates.size)
        assertEquals("।", dandaCandidates.first())

        // Circular loop -> Devanagari zero ०
        val zeroStroke = InkStroke(
            listOf(
                InkPoint(50f, 15f),
                InkPoint(25f, 35f),
                InkPoint(25f, 70f),
                InkPoint(50f, 88f),
                InkPoint(75f, 70f),
                InkPoint(75f, 35f),
                InkPoint(50f, 15f),
            ),
        )
        val zeroCandidates = DevanagariStrokeMatcher.recognize(listOf(zeroStroke), maxResults = 5)
        assertEquals("०", zeroCandidates.first())

        // Two-stroke र (body + shirorekha)
        val raStrokes = listOf(
            InkStroke(listOf(InkPoint(30f, 20f), InkPoint(56f, 34f), InkPoint(32f, 56f), InkPoint(64f, 88f))),
            InkStroke(listOf(InkPoint(15f, 16f), InkPoint(85f, 16f))),
        )
        val raCandidates = DevanagariStrokeMatcher.recognize(raStrokes, maxResults = 5)
        assertEquals("र", raCandidates.first())
    }

    @Test
    fun devanagariStrokeMatcher_coversFullNepaliCharacterSetInTop5() {
        val vowels = listOf("अ", "आ", "इ", "ई", "उ", "ऊ", "ऋ", "ए", "ऐ", "ओ", "औ")
        val consonants = listOf(
            "क", "ख", "ग", "घ", "ङ",
            "च", "छ", "ज", "झ", "ञ",
            "ट", "ठ", "ड", "ढ", "ण",
            "त", "थ", "द", "ध", "न",
            "प", "फ", "ब", "भ", "म",
            "य", "र", "ल", "व",
            "श", "ष", "स", "ह",
            "क्ष", "त्र", "ज्ञ",
        )
        val numerals = listOf("०", "१", "२", "३", "४", "५", "६", "७", "८", "९")
        val punctuation = listOf("।")
        val expectedAll = vowels + consonants + numerals + punctuation

        assertEquals(11, vowels.size)
        assertEquals(36, consonants.size)
        assertEquals(10, numerals.size)

        val supported = DevanagariStrokeMatcher.supportedLabels()
        for (ch in expectedAll) {
            assertTrue("Missing prototype for $ch", ch in supported)
            val canonical = DevanagariStrokeMatcher.canonicalStrokesFor(ch)
            assertNotNull("No canonical strokes for $ch", canonical)

            // Scale, translate, and apply realistic small handwritten jitter.
            val jittered = canonical!!.mapIndexed { sIdx, stroke ->
                InkStroke(
                    stroke.points.mapIndexed { pIdx, pt ->
                        val jx = 0.015f * sin((sIdx * 7 + pIdx * 3).toDouble()).toFloat()
                        val jy = 0.015f * sin((sIdx * 11 + pIdx * 5 + 1).toDouble()).toFloat()
                        InkPoint((pt.x + jx) * 240f + 40f, (pt.y + jy) * 240f + 30f)
                    },
                )
            }
            val top5 = DevanagariStrokeMatcher.recognize(jittered, maxResults = 5)
            assertEquals("Expected 5 candidates for $ch", 5, top5.size)
            assertTrue("Expected $ch in top-5 candidates $top5", ch in top5)
        }
    }

    @Test
    fun devanagariStrokeMatcher_toleratesReversedShirorekhaStrokeOrder() {
        val multiStrokeChars = listOf(
            "अ", "आ", "इ", "ई", "उ", "ऊ", "ऋ", "ए", "ऐ", "ओ", "औ",
            "क", "ख", "ग", "घ", "ङ",
            "च", "छ", "ज", "झ", "ञ",
            "ट", "ठ", "ड", "ढ", "ण",
            "त", "थ", "द", "ध", "न",
            "प", "फ", "ब", "भ", "म",
            "य", "र", "ल", "व",
            "श", "ष", "स", "ह",
            "क्ष", "त्र", "ज्ञ",
        )
        for (ch in multiStrokeChars) {
            val canonical = DevanagariStrokeMatcher.canonicalStrokesFor(ch)!!
            assertTrue("Expected >= 2 strokes for $ch", canonical.size >= 2)

            // Move the shirorekha (last stroke) to the front AND reverse its direction (right-to-left).
            val shirorekhaFirst = listOf(InkStroke(canonical.last().points.reversed())) + canonical.dropLast(1)
            val top5 = DevanagariStrokeMatcher.recognize(shirorekhaFirst, maxResults = 5)
            assertTrue(
                "Expected $ch in top-5 when shirorekha is drawn first (got $top5)",
                ch in top5,
            )
        }
    }

    @Test
    fun devanagariStrokeMatcher_recognitionStaysUnderLatencyBudget() {
        val sample = DevanagariStrokeMatcher.canonicalStrokesFor("क्ष")!!
        // Warm up lazy prototype initialization
        DevanagariStrokeMatcher.recognize(sample, maxResults = 5)

        val iterations = 20
        val startNs = System.nanoTime()
        repeat(iterations) {
            DevanagariStrokeMatcher.recognize(sample, maxResults = 5)
        }
        val avgMs = (System.nanoTime() - startNs) / 1_000_000.0 / iterations
        assertTrue("Expected avg recognition latency < 50 ms, got $avgMs ms", avgMs < 50.0)
    }

    @Test
    fun handwritingManager_activatesDirectlyIntoReadyState() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val emitted = mutableListOf<HandwritingState>()
            val manager = HandwritingManager(
                scope = scope,
                recognizerProvider = { FallbackHandwritingRecognizer() },
                onStateChanged = { emitted.add(it) },
                onCandidatesRecognized = {},
            )
            manager.activate()
            assertEquals(HandwritingStatus.READY, manager.currentState.status)
            assertNull(manager.currentState.errorCode)
            assertTrue("Expected READY state emission", emitted.last().status == HandwritingStatus.READY)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun handwritingErrorMessageRes_mapsEveryErrorCodeToDedicatedResource() {
        val fallback = handwritingErrorMessageRes(null)
        for (code in HandwritingErrorCode.entries) {
            val mapped = handwritingErrorMessageRes(code)
            assertNotEquals("Error code $code must map to a dedicated string resource", fallback, mapped)
        }
    }
}
