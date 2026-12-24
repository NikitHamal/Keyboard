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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HandwritingRecognizerTest {

    @Test
    fun strokeNormalizer_mapsBoundsToUnitRange() {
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
    }

    @Test
    fun handwritingManager_activateTransitionsDirectlyToReady() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var latestState = HandwritingState()
            val manager = HandwritingManager(
                scope = scope,
                onStateChanged = { latestState = it },
                onCandidatesRecognized = {},
            )

            manager.activate()

            assertEquals(HandwritingStatus.READY, latestState.status)
            assertNull(latestState.errorCode)
        } finally {
            scope.cancel()
        }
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
    fun handwritingErrorMessageRes_mapsEveryErrorCodeToDedicatedResource() {
        val fallback = handwritingErrorMessageRes(null)
        for (code in HandwritingErrorCode.entries) {
            val mapped = handwritingErrorMessageRes(code)
            assertNotEquals("Error code $code must map to a dedicated string resource", fallback, mapped)
        }
    }
}
