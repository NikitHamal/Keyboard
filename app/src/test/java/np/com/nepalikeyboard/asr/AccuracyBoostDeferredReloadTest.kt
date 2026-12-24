package np.com.nepalikeyboard.asr

import androidx.work.NetworkType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import np.com.nepalikeyboard.ime.VoiceErrorCode
import np.com.nepalikeyboard.ime.VoiceStatus
import np.com.nepalikeyboard.ime.VoiceTypingState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class AccuracyBoostDeferredReloadTest {

    private class FakeEngine(
        override val hasAedRescorer: Boolean,
    ) : VoiceStreamingEngine, AutoCloseable {
        @Volatile
        var closed: Boolean = false
            private set

        val feedCount = AtomicInteger(0)

        override fun close() {
            closed = true
        }

        override fun openStreamingSession(enableWhisperAgc: Boolean): VoiceStreamingSession {
            check(!closed) { "ShrotaAsrEngine has been closed" }
            return object : VoiceStreamingSession {
                override fun feedPcm(pcm: FloatArray, length: Int, offset: Int): StreamChunkResult {
                    check(!closed) { "ShrotaAsrEngine has been closed" }
                    feedCount.incrementAndGet()
                    return StreamChunkResult(
                        text = if (hasAedRescorer) "नमस्ते नेपाल" else "नमस्ते",
                        emittedNewTokens = true,
                        computeMs = 1.0,
                        totalAudioMs = 320L,
                    )
                }

                override fun finish(): StreamChunkResult {
                    check(!closed) { "ShrotaAsrEngine has been closed" }
                    return StreamChunkResult(
                        text = if (hasAedRescorer) "नमस्ते नेपाल" else "नमस्ते",
                        emittedNewTokens = true,
                        computeMs = 1.0,
                        totalAudioMs = 640L,
                    )
                }

                override fun close() = Unit
            }
        }
    }

    private class FakeCapture : VoiceAudioCapture {
        @Volatile
        var listener: VoiceAudioCapture.Listener? = null
        @Volatile
        override var isRecording: Boolean = false

        override fun start(listener: VoiceAudioCapture.Listener): Boolean {
            this.listener = listener
            isRecording = true
            return true
        }

        override fun stop() {
            isRecording = false
        }

        fun pushSpeech() {
            val pcm = FloatArray(5120) { 0.25f }
            listener?.onAudioChunk(pcm, pcm.size, 0.5f, -15.0)
        }
    }

    @Test
    fun holder_defersCloseWhileSessionActive_andReloadsOnNextSession() {
        val holder = AsrEngineHolder<FakeEngine>()
        var aedReadyOnDisk = false
        val loadCount = AtomicInteger(0)

        fun load(): FakeEngine? = holder.getOrLoad(
            isStale = { it.hasAedRescorer != aedReadyOnDisk },
            loader = {
                loadCount.incrementAndGet()
                FakeEngine(hasAedRescorer = aedReadyOnDisk)
            },
        )

        val first = load()!!
        assertFalse(first.hasAedRescorer)
        assertEquals(1, loadCount.get())

        // Start a streaming session.
        holder.onSessionStarted()
        assertTrue(holder.hasActiveSession)

        // Accuracy boost finishes downloading mid-dictation.
        aedReadyOnDisk = true
        holder.markReloadPending()
        holder.release()

        // Active engine must NOT be closed mid-session.
        assertFalse("Engine must not close while a streaming session is active", first.closed)
        assertTrue(holder.isReloadPending)
        assertSame(first, holder.currentEngine)

        // Ending the session closes the stale engine safely.
        holder.onSessionEnded()
        assertTrue("Stale engine should close once active session ends", first.closed)
        assertFalse(holder.isReloadPending)
        assertNull(holder.currentEngine)

        // Next session loads a fresh engine with hasAedRescorer == true.
        val second = load()!!
        assertNotSame(first, second)
        assertTrue(second.hasAedRescorer)
        assertEquals(2, loadCount.get())
    }

    @Test
    fun midDictationAedCompletion_completesWithoutRecognitionError_andNextSessionLoadsAed() = runBlocking {
        val holder = AsrEngineHolder<FakeEngine>()
        val aedOnDisk = AtomicBoolean(false)
        val loadedEngines = CopyOnWriteArrayList<FakeEngine>()
        val states = CopyOnWriteArrayList<VoiceTypingState>()
        val finals = CopyOnWriteArrayList<String>()

        var listeningLatch = CountDownLatch(1)
        var finalLatch = CountDownLatch(1)
        val captures = CopyOnWriteArrayList<FakeCapture>()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val manager = VoiceTypingManager(
            scope = scope,
            loadEngine = { null },
            loadStreamingEngine = {
                holder.getOrLoad(
                    isStale = { it.hasAedRescorer != aedOnDisk.get() },
                    loader = {
                        FakeEngine(hasAedRescorer = aedOnDisk.get()).also { loadedEngines.add(it) }
                    },
                )
            },
            onStateChanged = { s ->
                states.add(s)
                if (s.status == VoiceStatus.LISTENING) listeningLatch.countDown()
            },
            onFinalTranscript = { text ->
                finals.add(text)
                finalLatch.countDown()
            },
            recorderFactory = { FakeCapture().also { captures.add(it) } },
            isAedReady = { aedOnDisk.get() },
            onSessionStarted = { holder.onSessionStarted() },
            onSessionEnded = { holder.onSessionEnded() },
        )

        try {
            // Session 1: starts without AED.
            manager.start(systemFallbackAvailable = false)
            assertTrue("Timed out waiting for session 1 LISTENING", listeningLatch.await(5, TimeUnit.SECONDS))
            assertEquals(1, loadedEngines.size)
            assertFalse(loadedEngines[0].hasAedRescorer)

            captures[0].pushSpeech()

            // Simulate AedModelDownloadWorker finishing mid-sentence.
            aedOnDisk.set(true)
            holder.markReloadPending()
            assertFalse("Active engine must stay open mid-sentence", loadedEngines[0].closed)

            // Feed another audio chunk after download completion — must NOT throw or fail.
            captures[0].pushSpeech()
            manager.stopAndCommit()

            assertTrue("Timed out waiting for session 1 final transcript", finalLatch.await(5, TimeUnit.SECONDS))
            assertEquals("नमस्ते", finals.last())
            assertFalse(
                "Must not emit RECOGNITION_FAILED when accuracy boost finishes mid-dictation",
                states.any { it.errorCode == VoiceErrorCode.RECOGNITION_FAILED },
            )

            // Session 2: should reload ShrotaAsrEngine with hasAedRescorer == true.
            listeningLatch = CountDownLatch(1)
            finalLatch = CountDownLatch(1)
            manager.start(systemFallbackAvailable = false)
            assertTrue("Timed out waiting for session 2 LISTENING", listeningLatch.await(5, TimeUnit.SECONDS))

            assertEquals(2, loadedEngines.size)
            assertTrue("Previous engine should have been closed after session 1", loadedEngines[0].closed)
            assertTrue("Session 2 engine must load with hasAedRescorer == true", loadedEngines[1].hasAedRescorer)
            assertTrue(manager.state.aedRescorerReady)

            captures[1].pushSpeech()
            manager.stopAndCommit()
            assertTrue("Timed out waiting for session 2 final transcript", finalLatch.await(5, TimeUnit.SECONDS))
            assertEquals("नमस्ते नेपाल", finals.last())
        } finally {
            manager.destroy()
            scope.cancel()
        }
    }

    @Test
    fun aedWorkerBuildRequest_enforcesUnmeteredNetworkWhenWifiOnlyEnabled() {
        val wifiOnlyRequest = AedModelDownloadWorker.buildWorkRequest(wifiOnly = true)
        assertEquals(
            NetworkType.UNMETERED,
            wifiOnlyRequest.workSpec.constraints.requiredNetworkType,
        )

        val anyNetworkRequest = AedModelDownloadWorker.buildWorkRequest(wifiOnly = false)
        assertEquals(
            NetworkType.CONNECTED,
            anyNetworkRequest.workSpec.constraints.requiredNetworkType,
        )
    }

    @Test
    fun deleteDownloadedAedInDir_removesOnlyAedFilesAndPreservesPrimaryModel() {
        val dir = Files.createTempDirectory("asr-aed-delete-test").toFile()
        try {
            val primaryModel = File(dir, ShrotaAsrEngine.MODEL_FILE).apply { writeText("primary-weights") }
            val primaryReady = File(dir, ".ready").apply { writeText(AsrModelStore.MODEL_VERSION) }
            val aedModel = File(dir, AsrModelStore.AED_FILE).apply { writeText("aed-weights") }
            val aedTmp = File(dir, "${AsrModelStore.AED_FILE}.tmp").apply { writeText("partial-aed") }
            val aedReady = File(dir, ".aed.ready").apply { writeText(AsrModelStore.MODEL_VERSION) }

            AsrModelStore.deleteDownloadedAedInDir(dir)

            assertFalse("aed.q8_0.gguf must be deleted", aedModel.exists())
            assertFalse("aed.q8_0.gguf.tmp must be deleted", aedTmp.exists())
            assertFalse(".aed.ready marker must be deleted", aedReady.exists())
            assertTrue("Primary model.q8_0.gguf must remain intact", primaryModel.isFile)
            assertTrue("Primary .ready marker must remain intact", primaryReady.isFile)
        } finally {
            dir.deleteRecursively()
        }
    }
}
