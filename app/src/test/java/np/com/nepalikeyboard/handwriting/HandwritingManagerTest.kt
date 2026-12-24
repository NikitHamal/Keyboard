package np.com.nepalikeyboard.handwriting

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import np.com.nepalikeyboard.ime.HandwritingErrorCode
import np.com.nepalikeyboard.ime.HandwritingState
import np.com.nepalikeyboard.ime.HandwritingStatus
import np.com.nepalikeyboard.ime.ImeRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class HandwritingManagerTest {

    private fun newScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @Test
    fun activate_transitionsDirectlyToReadyWithoutDownloadGate() {
        val scope = newScope()
        try {
            val states = mutableListOf<HandwritingState>()
            val providerCalls = AtomicInteger(0)
            val manager = HandwritingManager(
                scope = scope,
                recognizerProvider = {
                    providerCalls.incrementAndGet()
                    FallbackHandwritingRecognizer()
                },
                onStateChanged = { states.add(it) },
                onCandidatesRecognized = {},
            )

            assertEquals(HandwritingStatus.IDLE, manager.currentState.status)

            manager.activate()

            assertEquals(1, providerCalls.get())
            assertEquals(HandwritingStatus.READY, manager.currentState.status)
            assertNull(manager.currentState.errorCode)
            assertEquals(0, manager.currentState.strokeCount)
            assertFalse(manager.currentState.canUndo)
            assertFalse(manager.hasStrokes)
            assertEquals(HandwritingStatus.READY, states.last().status)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun onStrokesChanged_recognizesDevanagariCandidatesViaFallbackRecognizer() {
        val scope = newScope()
        try {
            val recognizedRef = AtomicReference<List<String>>(emptyList())
            val latch = CountDownLatch(1)
            val manager = HandwritingManager(
                scope = scope,
                onStateChanged = {},
                onCandidatesRecognized = { candidates ->
                    if (candidates.isNotEmpty()) {
                        recognizedRef.set(candidates)
                        latch.countDown()
                    }
                },
            )

            manager.activate()

            // Two-stroke र (body + shirorekha)
            val raStrokes = listOf(
                InkStroke(listOf(InkPoint(30f, 20f), InkPoint(56f, 34f), InkPoint(32f, 56f), InkPoint(64f, 88f))),
                InkStroke(listOf(InkPoint(15f, 16f), InkPoint(85f, 16f))),
            )
            manager.onStrokesChanged(raStrokes)

            assertEquals(2, manager.currentState.strokeCount)
            assertTrue(manager.currentState.canUndo)
            assertTrue(manager.hasStrokes)

            assertTrue("Timed out waiting for recognition candidates", latch.await(2, TimeUnit.SECONDS))
            val candidates = recognizedRef.get()
            assertTrue("Expected non-empty candidates", candidates.isNotEmpty())
            assertTrue("Expected at most ${HandwritingManager.MAX_CANDIDATES} candidates", candidates.size <= HandwritingManager.MAX_CANDIDATES)
            assertEquals("र", candidates.first())
            assertEquals(HandwritingStatus.READY, manager.currentState.status)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun undoLastStroke_reRecognizesRemainingStrokesAndClearsWhenEmpty() {
        val scope = newScope()
        try {
            val lastCandidates = AtomicReference<List<String>>(emptyList())
            val firstLatch = CountDownLatch(1)
            val secondLatch = CountDownLatch(1)
            val callbackCount = AtomicInteger(0)

            val manager = HandwritingManager(
                scope = scope,
                onStateChanged = {},
                onCandidatesRecognized = { candidates ->
                    lastCandidates.set(candidates)
                    if (candidates.isNotEmpty()) {
                        val n = callbackCount.incrementAndGet()
                        if (n == 1) firstLatch.countDown()
                        if (n == 2) secondLatch.countDown()
                    }
                },
            )

            manager.activate()

            val stroke1 = InkStroke(listOf(InkPoint(50f, 10f), InkPoint(50f, 90f))) // ।
            val stroke2 = InkStroke(listOf(InkPoint(15f, 16f), InkPoint(85f, 16f)))
            manager.onStrokesChanged(listOf(stroke1, stroke2))
            assertTrue("Timed out waiting for initial recognition", firstLatch.await(2, TimeUnit.SECONDS))

            manager.undoLastStroke()
            assertEquals(1, manager.currentState.strokeCount)
            assertEquals(1, manager.currentState.undoToken)
            assertTrue(manager.hasStrokes)
            assertTrue("Timed out waiting for re-recognition after undo", secondLatch.await(2, TimeUnit.SECONDS))
            assertEquals("।", lastCandidates.get().first())

            manager.undoLastStroke()
            assertEquals(0, manager.currentState.strokeCount)
            assertEquals(2, manager.currentState.undoToken)
            assertFalse(manager.hasStrokes)
            assertTrue("Expected candidates cleared after undoing last stroke", lastCandidates.get().isEmpty())
            assertEquals(HandwritingStatus.READY, manager.currentState.status)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun clearCanvas_resetsStrokesCandidatesAndRecoversFromError() {
        val scope = newScope()
        try {
            val lastCandidates = AtomicReference<List<String>>(listOf("क"))
            val manager = HandwritingManager(
                scope = scope,
                onStateChanged = {},
                onCandidatesRecognized = { lastCandidates.set(it) },
            )

            manager.activate()
            manager.onStrokesChanged(listOf(InkStroke(listOf(InkPoint(50f, 10f), InkPoint(50f, 90f)))))
            assertEquals(1, manager.currentState.strokeCount)

            manager.clearCanvas()
            assertEquals(0, manager.currentState.strokeCount)
            assertFalse(manager.hasStrokes)
            assertEquals(1, manager.currentState.clearToken)
            assertTrue(lastCandidates.get().isEmpty())
            assertEquals(HandwritingStatus.READY, manager.currentState.status)

            manager.showError(HandwritingErrorCode.RECOGNITION_FAILED)
            assertEquals(HandwritingStatus.ERROR, manager.currentState.status)
            assertEquals(HandwritingErrorCode.RECOGNITION_FAILED, manager.currentState.errorCode)

            manager.clearCanvas()
            assertEquals(HandwritingStatus.READY, manager.currentState.status)
            assertNull(manager.currentState.errorCode)
            assertEquals(2, manager.currentState.clearToken)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun deactivate_resetsToIdleAndCancelsPendingRecognition() {
        val scope = newScope()
        try {
            val recognitionDelivered = AtomicInteger(0)
            val manager = HandwritingManager(
                scope = scope,
                onStateChanged = {},
                onCandidatesRecognized = { candidates ->
                    if (candidates.isNotEmpty()) recognitionDelivered.incrementAndGet()
                },
            )

            manager.activate()
            manager.onStrokesChanged(listOf(InkStroke(listOf(InkPoint(50f, 10f), InkPoint(50f, 90f)))))
            manager.deactivate()

            assertEquals(HandwritingStatus.IDLE, manager.currentState.status)
            assertEquals(0, manager.currentState.strokeCount)
            assertFalse(manager.hasStrokes)

            Thread.sleep(200L)
            assertEquals(0, recognitionDelivered.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun deleteLegacyHandwritingCache_removesLeftoverDirectoryAndIgnoresMissing() {
        val fakeFilesDir = Files.createTempDirectory("hw-legacy-cleanup-test").toFile()
        try {
            val legacyDir = File(fakeFilesDir, "handwriting/deva-ink-1.0").apply { mkdirs() }
            val legacyModel = File(legacyDir, "handwriting_deva.int8.onnx").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val legacyReady = File(legacyDir, ".ready").apply { writeText("deva-ink-1.0") }
            assertTrue(legacyModel.isFile)
            assertTrue(legacyReady.isFile)

            ImeRuntime.deleteLegacyHandwritingCache(fakeFilesDir)

            assertFalse(File(fakeFilesDir, "handwriting").exists())

            // Calling again when directory is already absent must not throw.
            ImeRuntime.deleteLegacyHandwritingCache(fakeFilesDir)
            assertFalse(File(fakeFilesDir, "handwriting").exists())
        } finally {
            fakeFilesDir.deleteRecursively()
        }
    }
}
