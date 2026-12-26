package np.com.nepalikeyboard.asr

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import np.com.nepalikeyboard.ime.VoiceErrorCode
import np.com.nepalikeyboard.ime.VoiceStatus
import np.com.nepalikeyboard.ime.VoiceTypingState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin

class VoiceTypingManagerTest {

    private class FakeCapture(
        private val startResult: Boolean = true,
    ) : VoiceAudioCapture {
        @Volatile
        var listener: VoiceAudioCapture.Listener? = null
        @Volatile
        override var isRecording: Boolean = false
        @Volatile
        var stopCount: Int = 0

        override fun start(listener: VoiceAudioCapture.Listener): Boolean {
            if (!startResult) return false
            this.listener = listener
            isRecording = true
            return true
        }

        override fun stop() {
            isRecording = false
            stopCount++
        }

        fun push(pcm: FloatArray, level: Float = 0.5f) {
            listener?.onAudioChunk(pcm, pcm.size, level)
        }

        fun fail(errorCode: VoiceErrorCode, detail: String? = null) {
            listener?.onError(errorCode, detail)
        }
    }

    @Test
    fun missingModel_transitionsToErrorWithFallbackFlag() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val states = CopyOnWriteArrayList<VoiceTypingState>()
        val done = CountDownLatch(1)
        val manager = VoiceTypingManager(
            scope = scope,
            loadEngine = { null },
            onStateChanged = { s ->
                states.add(s)
                if (s.status == VoiceStatus.ERROR) done.countDown()
            },
            onFinalTranscript = {},
            recorderFactory = { FakeCapture() },
        )
        try {
            manager.start(systemFallbackAvailable = true)
            assertTrue("Timed out waiting for ERROR state", done.await(5, TimeUnit.SECONDS))
            assertTrue(states.any { it.status == VoiceStatus.LOADING_MODEL })
            val last = manager.state
            assertEquals(VoiceStatus.ERROR, last.status)
            assertTrue(last.systemFallbackAvailable)
            assertEquals(VoiceErrorCode.MODEL_UNAVAILABLE, last.errorCode)
        } finally {
            manager.destroy()
            scope.cancel()
        }
    }

    @Test
    fun showError_setsTypedErrorCodeAndPreservesFallback() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val manager = VoiceTypingManager(
            scope = scope,
            loadEngine = { null },
            onStateChanged = {},
            onFinalTranscript = {},
            recorderFactory = { FakeCapture() },
        )
        try {
            manager.showError(VoiceErrorCode.DOWNLOAD_HTTP_ERROR, systemFallbackAvailable = true)
            assertEquals(VoiceStatus.ERROR, manager.state.status)
            assertEquals(VoiceErrorCode.DOWNLOAD_HTTP_ERROR, manager.state.errorCode)
            assertTrue(manager.state.systemFallbackAvailable)

            manager.showError(VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED, systemFallbackAvailable = false)
            assertEquals(VoiceStatus.ERROR, manager.state.status)
            assertEquals(VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED, manager.state.errorCode)
            assertFalse(manager.state.systemFallbackAvailable)
        } finally {
            manager.destroy()
            scope.cancel()
        }
    }

    @Test
    fun permissionRequired_setsStateAndPreservesFallback() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val manager = VoiceTypingManager(
            scope = scope,
            loadEngine = { null },
            onStateChanged = {},
            onFinalTranscript = {},
            recorderFactory = { FakeCapture() },
        )
        try {
            manager.showPermissionRequired(systemFallbackAvailable = true)
            assertEquals(VoiceStatus.PERMISSION_REQUIRED, manager.state.status)
            assertTrue(manager.state.systemFallbackAvailable)

            manager.showPermissionRequired(systemFallbackAvailable = false)
            assertEquals(VoiceStatus.PERMISSION_REQUIRED, manager.state.status)
            assertFalse(manager.state.systemFallbackAvailable)
            assertFalse(manager.state.permissionPermanentlyDenied)

            manager.showPermissionRequired(systemFallbackAvailable = true, permanentlyDenied = true)
            assertEquals(VoiceStatus.PERMISSION_REQUIRED, manager.state.status)
            assertTrue(manager.state.permissionPermanentlyDenied)
        } finally {
            manager.destroy()
            scope.cancel()
        }
    }

    @Test
    fun modelDownloadStates_reportNotDownloadedAndProgress() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val manager = VoiceTypingManager(
            scope = scope,
            loadEngine = { null },
            onStateChanged = {},
            onFinalTranscript = {},
            recorderFactory = { FakeCapture() },
        )
        try {
            manager.showModelNotDownloaded(systemFallbackAvailable = true)
            assertEquals(VoiceStatus.MODEL_NOT_DOWNLOADED, manager.state.status)
            assertTrue(manager.state.systemFallbackAvailable)

            manager.showDownloadingModel(
                progress = 0f,
                downloadedMb = 0,
                totalMb = 30,
                systemFallbackAvailable = true,
                waitingForWifi = true,
            )
            assertEquals(VoiceStatus.DOWNLOADING_MODEL, manager.state.status)
            assertTrue(manager.state.waitingForWifi)

            manager.showDownloadingModel(
                progress = 0.5f,
                downloadedMb = 15,
                totalMb = 30,
                systemFallbackAvailable = true,
                waitingForWifi = false,
            )
            assertEquals(VoiceStatus.DOWNLOADING_MODEL, manager.state.status)
            assertFalse(manager.state.waitingForWifi)
            assertEquals(0.5f, manager.state.downloadProgress, 1e-4f)
            assertEquals(15, manager.state.downloadedMb)
            assertEquals(30, manager.state.totalMb)

            manager.showDownloadingModel(
                progress = 0f,
                downloadedMb = 0,
                totalMb = 30,
                systemFallbackAvailable = true,
                waitingForWifi = true,
            )
            manager.showError(VoiceErrorCode.DOWNLOAD_HTTP_ERROR, systemFallbackAvailable = true)
            assertEquals(VoiceStatus.ERROR, manager.state.status)
            assertFalse(manager.state.waitingForWifi)
        } finally {
            manager.destroy()
            scope.cancel()
        }
    }

    @Test
    fun cancelDuringListening_stopsCaptureAndSuppressesTranscript() = runBlocking {
        val assetDir = resolveAsrAssetDir()
        val modelFile = resolveOptionalModelFile(assetDir) ?: return@runBlocking
        val engine = ShrotaAsrEngine.loadFromDirectory(assetDir, modelFile)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val capture = FakeCapture()
        val listeningLatch = CountDownLatch(1)
        val finals = CopyOnWriteArrayList<String>()

        val manager = VoiceTypingManager(
            scope = scope,
            loadEngine = { engine },
            onStateChanged = { s ->
                if (s.status == VoiceStatus.LISTENING) listeningLatch.countDown()
            },
            onFinalTranscript = { finals.add(it) },
            recorderFactory = { capture },
        )
        try {
            manager.start(systemFallbackAvailable = true)
            assertTrue("Timed out waiting for LISTENING", listeningLatch.await(10, TimeUnit.SECONDS))
            assertTrue(capture.isRecording)

            capture.push(FloatArray(5120) { 0f }, level = 0.2f)
            delay(50)
            manager.cancel()

            assertEquals(VoiceStatus.IDLE, manager.state.status)
            assertFalse(capture.isRecording)
            assertTrue(capture.stopCount >= 1)
            assertTrue("Cancel must not emit final transcript", finals.isEmpty())
        } finally {
            manager.destroy()
            scope.cancel()
            engine.close()
        }
    }

    @Test
    fun stopAndCommit_flushesStreamingAudioAndDeliversFinalTranscript() = runBlocking {
        val sampleWav = listOf(
            File("/tmp/asr_samples/test_slr54_03.wav"),
            File("/tmp/repos/asr/samples/test_slr54_03.wav"),
        ).firstOrNull { it.isFile } ?: return@runBlocking

        val assetDir = resolveAsrAssetDir()
        val modelFile = resolveOptionalModelFile(assetDir) ?: return@runBlocking
        val engine = ShrotaAsrEngine.loadFromDirectory(assetDir, modelFile)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val capture = FakeCapture()
        val listeningLatch = CountDownLatch(1)
        val finalLatch = CountDownLatch(1)
        val finals = CopyOnWriteArrayList<String>()

        val manager = VoiceTypingManager(
            scope = scope,
            loadEngine = { engine },
            onStateChanged = { s ->
                if (s.status == VoiceStatus.LISTENING) listeningLatch.countDown()
            },
            onFinalTranscript = { text ->
                finals.add(text)
                finalLatch.countDown()
            },
            recorderFactory = { capture },
        )
        try {
            manager.start(systemFallbackAvailable = true)
            assertTrue("Timed out waiting for LISTENING", listeningLatch.await(10, TimeUnit.SECONDS))

            val pcm = readWav16Mono(sampleWav)
            var off = 0
            val step = 1280
            while (off < pcm.size) {
                val len = minOf(step, pcm.size - off)
                capture.push(pcm.copyOfRange(off, off + len), level = 0.6f)
                off += len
                delay(5)
            }

            manager.stopAndCommit()
            assertTrue("Timed out waiting for final transcript", finalLatch.await(15, TimeUnit.SECONDS))
            assertEquals(1, finals.size)
            assertTrue("Expected non-empty Devanagari transcript, got '${finals[0]}'", finals[0].isNotBlank())
            assertEquals(VoiceStatus.IDLE, manager.state.status)
            assertFalse(capture.isRecording)
        } finally {
            manager.destroy()
            scope.cancel()
            engine.close()
        }
    }

    @Test
    fun streamingLoop_runsVadAndInferenceOnInferDispatcher_computesRmsOncePerChunk_andDispatchesCallbacksOnScope() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-main-thread").apply { isDaemon = true } }
        val inferExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-infer-thread").apply { isDaemon = true } }
        val lifecycleExecutor = VoiceAudioRecorder.newLifecycleExecutor()
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val inferDispatcher = inferExecutor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)

        val chunksToProduce = 5
        val chunkSamples = 1280
        val speechShorts = ShortArray(chunkSamples) { i ->
            (0.25 * sin(2.0 * PI * 350.0 * i / 16000.0) * 32767.0).toInt().toShort()
        }

        val feedThreads = CopyOnWriteArrayList<String>()
        val finishThreads = CopyOnWriteArrayList<String>()
        val closeThreads = CopyOnWriteArrayList<String>()
        val stateThreads = CopyOnWriteArrayList<String>()
        val finalThreads = CopyOnWriteArrayList<String>()
        val rmsThreads = CopyOnWriteArrayList<String>()
        val rmsCount = AtomicInteger(0)
        val fedChunks = AtomicInteger(0)
        val allFedLatch = CountDownLatch(chunksToProduce)
        val finalLatch = CountDownLatch(1)
        val closedLatch = CountDownLatch(1)
        val finals = CopyOnWriteArrayList<String>()
        val states = CopyOnWriteArrayList<VoiceTypingState>()

        val backend = object : AudioRecordBackend {
            override fun getMinBufferSize(sampleRate: Int): Int = 4096

            override fun create(sampleRate: Int, bufferBytes: Int): AudioRecordHandle =
                object : AudioRecordHandle {
                    private val recording = AtomicBoolean(false)
                    private val produced = AtomicInteger(0)
                    private val stopLatch = CountDownLatch(1)

                    override val isRecording: Boolean get() = recording.get()

                    override fun startRecording(): Boolean {
                        recording.set(true)
                        return true
                    }

                    override fun read(buffer: ShortArray, offset: Int, length: Int): Int {
                        val idx = produced.getAndIncrement()
                        if (idx < chunksToProduce) {
                            speechShorts.copyInto(buffer, destinationOffset = offset, startIndex = 0, endIndex = length)
                            return length
                        }
                        stopLatch.await(5, TimeUnit.SECONDS)
                        return 0
                    }

                    override fun stop() {
                        recording.set(false)
                        stopLatch.countDown()
                    }

                    override fun release() {}
                }
        }

        val fakeEngine = object : VoiceStreamingEngine {
            override fun openStreamingSession(enableWhisperAgc: Boolean): VoiceStreamingSession =
                object : VoiceStreamingSession {
                    override fun feedPcm(pcm: FloatArray, length: Int, offset: Int): StreamChunkResult {
                        feedThreads.add(Thread.currentThread().name)
                        val count = fedChunks.incrementAndGet()
                        allFedLatch.countDown()
                        return StreamChunkResult(
                            text = "नमस्ते $count",
                            emittedNewTokens = true,
                            computeMs = 1.0,
                            totalAudioMs = count * 80L,
                        )
                    }

                    override fun finish(): StreamChunkResult {
                        finishThreads.add(Thread.currentThread().name)
                        return StreamChunkResult(
                            text = "नमस्ते संसार",
                            emittedNewTokens = true,
                            computeMs = 1.0,
                            totalAudioMs = chunksToProduce * 80L,
                        )
                    }

                    override fun close() {
                        closeThreads.add(Thread.currentThread().name)
                        closedLatch.countDown()
                    }
                }
        }

        val manager = VoiceTypingManager(
            scope = scope,
            loadEngine = { null },
            onStateChanged = { s ->
                stateThreads.add(Thread.currentThread().name)
                states.add(s)
            },
            onFinalTranscript = { text ->
                finalThreads.add(Thread.currentThread().name)
                finals.add(text)
                finalLatch.countDown()
            },
            recorderFactory = {
                VoiceAudioRecorder(
                    readChunkSamples = chunkSamples,
                    lifecycleExecutor = lifecycleExecutor,
                    backend = backend,
                )
            },
            inferenceDispatcher = inferDispatcher,
            loadStreamingEngine = { fakeEngine },
        )

        try {
            AudioEnhancer.onRmsComputed = {
                rmsCount.incrementAndGet()
                rmsThreads.add(Thread.currentThread().name)
            }

            withContext(mainDispatcher) {
                manager.start(systemFallbackAvailable = true)
            }

            assertTrue("Timed out waiting for all chunks to feed", allFedLatch.await(5, TimeUnit.SECONDS))
            withContext(mainDispatcher) {
                manager.stopAndCommit()
            }

            assertTrue("Timed out waiting for final transcript", finalLatch.await(5, TimeUnit.SECONDS))
            assertTrue("Timed out waiting for session close", closedLatch.await(5, TimeUnit.SECONDS))

            assertEquals(chunksToProduce, feedThreads.size)
            assertTrue("feedPcm must run on inferDispatcher, got $feedThreads", feedThreads.all { it.startsWith("test-infer-thread") })
            assertEquals(1, finishThreads.size)
            assertTrue("finish must run on inferDispatcher, got $finishThreads", finishThreads.all { it.startsWith("test-infer-thread") })
            assertEquals(1, closeThreads.size)
            assertTrue("close must run on inferDispatcher, got $closeThreads", closeThreads.all { it.startsWith("test-infer-thread") })

            assertEquals("RMS must be computed exactly once per 1,280-sample chunk", chunksToProduce, rmsCount.get())
            assertTrue("Zero RMS calls may occur on main thread, got $rmsThreads", rmsThreads.none { it.startsWith("test-main-thread") })
            assertTrue("Zero RMS calls may occur in VAD on infer thread, got $rmsThreads", rmsThreads.none { it.startsWith("test-infer-thread") })
            assertTrue("All RMS calls must run on capture thread, got $rmsThreads", rmsThreads.all { it == "shrota-audio-capture" })

            assertTrue("All onStateChanged callbacks must run on main scope, got $stateThreads", stateThreads.all { it.startsWith("test-main-thread") })
            assertEquals(1, finalThreads.size)
            assertTrue("onFinalTranscript must run on main scope, got $finalThreads", finalThreads.all { it.startsWith("test-main-thread") })
            assertEquals(listOf("नमस्ते संसार"), finals)
            assertEquals(VoiceStatus.IDLE, manager.state.status)
            assertTrue("Expected LISTENING state updates", states.any { it.status == VoiceStatus.LISTENING && it.isSpeaking })
            assertTrue("Expected PROCESSING state before IDLE", states.any { it.status == VoiceStatus.PROCESSING })
        } finally {
            AudioEnhancer.onRmsComputed = null
            withContext(mainDispatcher) {
                manager.destroy()
            }
            scope.cancel()
            lifecycleExecutor.shutdown()
            lifecycleExecutor.awaitTermination(5, TimeUnit.SECONDS)
            inferExecutor.shutdown()
            inferExecutor.awaitTermination(5, TimeUnit.SECONDS)
            mainExecutor.shutdown()
            mainExecutor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun stopAndCommitCancelAndDestroy_stayBelow2MsOnMainThread() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-main-thread").apply { isDaemon = true } }
        val lifecycleExecutor = VoiceAudioRecorder.newLifecycleExecutor()
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)

        // Warm up executors and Kotlin runtime so measurements reflect steady-state latency.
        lifecycleExecutor.submit {}.get(2, TimeUnit.SECONDS)

        val readEnteredLatches = CopyOnWriteArrayList<CountDownLatch>()
        val releasedLatches = CopyOnWriteArrayList<CountDownLatch>()

        val backend = object : AudioRecordBackend {
            override fun getMinBufferSize(sampleRate: Int): Int = 4096

            override fun create(sampleRate: Int, bufferBytes: Int): AudioRecordHandle {
                val readLatch = CountDownLatch(1)
                val releaseLatch = CountDownLatch(1)
                readEnteredLatches.add(readLatch)
                releasedLatches.add(releaseLatch)
                return object : AudioRecordHandle {
                    private val recording = AtomicBoolean(false)
                    private val stopSignal = CountDownLatch(1)

                    override val isRecording: Boolean get() = recording.get()

                    override fun startRecording(): Boolean {
                        recording.set(true)
                        return true
                    }

                    override fun read(buffer: ShortArray, offset: Int, length: Int): Int {
                        readLatch.countDown()
                        stopSignal.await(5, TimeUnit.SECONDS)
                        Thread.sleep(40L)
                        return 0
                    }

                    override fun stop() {
                        recording.set(false)
                        Thread.sleep(120L)
                        stopSignal.countDown()
                    }

                    override fun release() {
                        releaseLatch.countDown()
                    }
                }
            }
        }

        val fakeEngine = object : VoiceStreamingEngine {
            override fun openStreamingSession(enableWhisperAgc: Boolean): VoiceStreamingSession =
                object : VoiceStreamingSession {
                    override fun feedPcm(pcm: FloatArray, length: Int, offset: Int): StreamChunkResult =
                        StreamChunkResult("परीक्षण", true, 0.5, 80L)

                    override fun finish(): StreamChunkResult =
                        StreamChunkResult("परीक्षण", false, 0.5, 80L)

                    override fun close() {}
                }
        }

        val manager = VoiceTypingManager(
            scope = scope,
            loadEngine = { null },
            onStateChanged = {},
            onFinalTranscript = {},
            recorderFactory = {
                VoiceAudioRecorder(
                    lifecycleExecutor = lifecycleExecutor,
                    backend = backend,
                )
            },
            loadStreamingEngine = { fakeEngine },
        )

        try {
            // 1. Measure stopAndCommit() on main thread while AudioRecord teardown blocks 160 ms in background.
            withContext(mainDispatcher) { manager.start(systemFallbackAvailable = true) }
            while (readEnteredLatches.size < 1) delay(5)
            assertTrue(readEnteredLatches[0].await(5, TimeUnit.SECONDS))

            val stopAndCommitMs = withContext(mainDispatcher) {
                val t0 = System.nanoTime()
                manager.stopAndCommit()
                (System.nanoTime() - t0) / 1_000_000.0
            }
            assertTrue("Timed out waiting for stopAndCommit release", releasedLatches[0].await(5, TimeUnit.SECONDS))

            // 2. Measure cancel() on main thread.
            withContext(mainDispatcher) { manager.start(systemFallbackAvailable = true) }
            while (readEnteredLatches.size < 2) delay(5)
            assertTrue(readEnteredLatches[1].await(5, TimeUnit.SECONDS))

            val cancelMs = withContext(mainDispatcher) {
                val t0 = System.nanoTime()
                manager.cancel()
                (System.nanoTime() - t0) / 1_000_000.0
            }
            assertTrue("Timed out waiting for cancel release", releasedLatches[1].await(5, TimeUnit.SECONDS))

            // 3. Measure destroy() on main thread.
            withContext(mainDispatcher) { manager.start(systemFallbackAvailable = true) }
            while (readEnteredLatches.size < 3) delay(5)
            assertTrue(readEnteredLatches[2].await(5, TimeUnit.SECONDS))

            val destroyMs = withContext(mainDispatcher) {
                val t0 = System.nanoTime()
                manager.destroy()
                (System.nanoTime() - t0) / 1_000_000.0
            }
            assertTrue("Timed out waiting for destroy release", releasedLatches[2].await(5, TimeUnit.SECONDS))
            assertTrue("Owned executors must be shut down after destroy()", manager.areOwnedExecutorsShutdown())

            println(
                "Main-thread latencies: stopAndCommit=${"%.3f".format(stopAndCommitMs)}ms, " +
                    "cancel=${"%.3f".format(cancelMs)}ms, destroy=${"%.3f".format(destroyMs)}ms",
            )
            assertTrue("stopAndCommit blocked main thread (${"%.2f".format(stopAndCommitMs)} ms)", stopAndCommitMs < 2.0)
            assertTrue("cancel blocked main thread (${"%.2f".format(cancelMs)} ms)", cancelMs < 2.0)
            assertTrue("destroy blocked main thread (${"%.2f".format(destroyMs)} ms)", destroyMs < 2.0)
        } finally {
            scope.cancel()
            lifecycleExecutor.shutdown()
            lifecycleExecutor.awaitTermination(5, TimeUnit.SECONDS)
            mainExecutor.shutdown()
            mainExecutor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun cancelledSession_emitsZeroStaleUpdatesOrTranscripts() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-main-thread").apply { isDaemon = true } }
        val inferExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-infer-thread").apply { isDaemon = true } }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val inferDispatcher = inferExecutor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)

        val capture = FakeCapture()
        val inFeedLatch = CountDownLatch(1)
        val allowFeedToFinish = CountDownLatch(1)
        val listeningLatch = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)
        val staleStatesAfterCancel = CopyOnWriteArrayList<VoiceTypingState>()
        val finals = CopyOnWriteArrayList<String>()

        val fakeEngine = object : VoiceStreamingEngine {
            override fun openStreamingSession(enableWhisperAgc: Boolean): VoiceStreamingSession =
                object : VoiceStreamingSession {
                    override fun feedPcm(pcm: FloatArray, length: Int, offset: Int): StreamChunkResult {
                        inFeedLatch.countDown()
                        allowFeedToFinish.await(5, TimeUnit.SECONDS)
                        return StreamChunkResult("पुरानो पाठ", true, 1.0, 80L)
                    }

                    override fun finish(): StreamChunkResult =
                        StreamChunkResult("पुरानो पाठ", false, 1.0, 80L)

                    override fun close() {}
                }
        }

        val manager = VoiceTypingManager(
            scope = scope,
            loadEngine = { null },
            onStateChanged = { s ->
                if (s.status == VoiceStatus.LISTENING) listeningLatch.countDown()
                if (cancelled.get()) {
                    staleStatesAfterCancel.add(s)
                }
            },
            onFinalTranscript = { finals.add(it) },
            recorderFactory = { capture },
            inferenceDispatcher = inferDispatcher,
            loadStreamingEngine = { fakeEngine },
        )

        try {
            withContext(mainDispatcher) { manager.start(systemFallbackAvailable = true) }
            assertTrue("Timed out waiting for LISTENING", listeningLatch.await(5, TimeUnit.SECONDS))

            capture.push(FloatArray(1280) { 0.2f }, level = 0.7f)
            assertTrue("Timed out waiting for feedPcm to start", inFeedLatch.await(5, TimeUnit.SECONDS))

            withContext(mainDispatcher) {
                manager.cancel()
                cancelled.set(true)
            }
            // Let the in-flight feedPcm return after cancel().
            allowFeedToFinish.countDown()
            delay(100)
            // Drain main dispatcher queue to verify no stale tasks were posted.
            withContext(mainDispatcher) {}

            assertEquals(VoiceStatus.IDLE, manager.state.status)
            assertTrue("Cancelled session must not emit stale states, got $staleStatesAfterCancel", staleStatesAfterCancel.isEmpty())
            assertTrue("Cancelled session must not emit final transcript, got $finals", finals.isEmpty())
        } finally {
            withContext(mainDispatcher) { manager.destroy() }
            scope.cancel()
            inferExecutor.shutdown()
            inferExecutor.awaitTermination(5, TimeUnit.SECONDS)
            mainExecutor.shutdown()
            mainExecutor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun retry_waitsForPreviousSessionCloseBeforeOpeningNewSession() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor()
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val inferExecutor = Executors.newSingleThreadExecutor()
        val inferDispatcher = inferExecutor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)

        val firstFeedStarted = CountDownLatch(1)
        val allowFirstFeedToReturn = CountDownLatch(1)
        val secondSessionOpened = CountDownLatch(1)
        val secondListening = CountDownLatch(1)
        val openCount = AtomicInteger(0)
        val firstClosedBeforeSecondOpened = AtomicBoolean(false)
        val firstClosed = AtomicBoolean(false)

        val fakeEngine = object : VoiceStreamingEngine {
            override fun openStreamingSession(enableWhisperAgc: Boolean): VoiceStreamingSession {
                val id = openCount.incrementAndGet()
                if (id == 2) {
                    firstClosedBeforeSecondOpened.set(firstClosed.get())
                    secondSessionOpened.countDown()
                }
                return object : VoiceStreamingSession {
                    override fun feedPcm(pcm: FloatArray, length: Int, offset: Int): StreamChunkResult {
                        if (id == 1) {
                            firstFeedStarted.countDown()
                            allowFirstFeedToReturn.await(5, TimeUnit.SECONDS)
                        }
                        return StreamChunkResult("नमस्ते", true, 1.0, 80L)
                    }

                    override fun finalizeUtterance(): StreamChunkResult =
                        StreamChunkResult("नमस्ते", false, 1.0, 80L)

                    override fun finish(): StreamChunkResult =
                        StreamChunkResult("नमस्ते", false, 1.0, 80L)

                    override fun close() {
                        if (id == 1) {
                            firstClosed.set(true)
                        }
                    }
                }
            }
        }

        val capture1 = FakeCapture()
        val capture2 = FakeCapture()
        val captures = ArrayDeque(listOf(capture1, capture2))
        val listeningCount = AtomicInteger(0)
        val firstListening = CountDownLatch(1)

        val manager = VoiceTypingManager(
            scope = scope,
            loadEngine = { null },
            onStateChanged = { s ->
                if (s.status == VoiceStatus.LISTENING) {
                    if (listeningCount.incrementAndGet() == 1) {
                        firstListening.countDown()
                    } else {
                        secondListening.countDown()
                    }
                }
            },
            onFinalTranscript = {},
            recorderFactory = { captures.removeFirst() },
            inferenceDispatcher = inferDispatcher,
            loadStreamingEngine = { fakeEngine },
        )

        try {
            withContext(mainDispatcher) { manager.start(systemFallbackAvailable = true) }
            assertTrue(firstListening.await(5, TimeUnit.SECONDS))
            capture1.push(FloatArray(1280) { 0.2f })
            assertTrue(firstFeedStarted.await(5, TimeUnit.SECONDS))

            // Trigger Retry while session #1 is still inside feedPcm / cleanup.
            withContext(mainDispatcher) { manager.start(systemFallbackAvailable = true) }
            allowFirstFeedToReturn.countDown()

            assertTrue("Timed out waiting for second LISTENING", secondListening.await(5, TimeUnit.SECONDS))
            assertTrue("Timed out waiting for second session open", secondSessionOpened.await(5, TimeUnit.SECONDS))
            assertTrue("Second session must not open until first session closed", firstClosedBeforeSecondOpened.get())
        } finally {
            withContext(mainDispatcher) { manager.destroy() }
            scope.cancel()
            inferExecutor.shutdown()
            inferExecutor.awaitTermination(5, TimeUnit.SECONDS)
            mainExecutor.shutdown()
            mainExecutor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun finishFailure_preservesLivePartialTranscriptInsteadOfError() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor()
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val inferExecutor = Executors.newSingleThreadExecutor()
        val inferDispatcher = inferExecutor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)

        val capture = FakeCapture()
        val listeningLatch = CountDownLatch(1)
        val partialLatch = CountDownLatch(1)
        val finalLatch = CountDownLatch(1)
        val finals = CopyOnWriteArrayList<String>()

        val fakeEngine = object : VoiceStreamingEngine {
            override fun openStreamingSession(enableWhisperAgc: Boolean): VoiceStreamingSession =
                object : VoiceStreamingSession {
                    override fun feedPcm(pcm: FloatArray, length: Int, offset: Int): StreamChunkResult =
                        StreamChunkResult("मेरो नाम निकित हमाल हो", true, 1.0, 320L)

                    override fun finalizeUtterance(): StreamChunkResult =
                        error("simulated tail failure")

                    override fun finish(): StreamChunkResult =
                        error("simulated finish failure")

                    override fun close() {}
                }
        }

        val manager = VoiceTypingManager(
            scope = scope,
            loadEngine = { null },
            onStateChanged = { s ->
                if (s.status == VoiceStatus.LISTENING) {
                    listeningLatch.countDown()
                    if (s.partialText.isNotEmpty()) partialLatch.countDown()
                }
            },
            onFinalTranscript = { text ->
                finals.add(text)
                finalLatch.countDown()
            },
            recorderFactory = { capture },
            inferenceDispatcher = inferDispatcher,
            loadStreamingEngine = { fakeEngine },
        )

        try {
            withContext(mainDispatcher) { manager.start(systemFallbackAvailable = true) }
            assertTrue(listeningLatch.await(5, TimeUnit.SECONDS))

            capture.push(FloatArray(1600) { 0.25f }, level = 0.6f)
            assertTrue(partialLatch.await(5, TimeUnit.SECONDS))

            withContext(mainDispatcher) { manager.stopAndCommit() }
            assertTrue("Expected fallback final transcript", finalLatch.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("मेरो नाम निकित हमाल हो"), finals)
            assertEquals(VoiceStatus.IDLE, manager.state.status)
        } finally {
            withContext(mainDispatcher) { manager.destroy() }
            scope.cancel()
            inferExecutor.shutdown()
            inferExecutor.awaitTermination(5, TimeUnit.SECONDS)
            mainExecutor.shutdown()
            mainExecutor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun audioChunksWithUnchangedPartialAndSpeaking_updateMeterFlowWithoutEmittingState() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-main-thread").apply { isDaemon = true } }
        val inferExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-infer-thread").apply { isDaemon = true } }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val inferDispatcher = inferExecutor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)

        val capture = FakeCapture()
        val listeningLatch = CountDownLatch(1)
        val firstSpeechStateLatch = CountDownLatch(1)
        val flushStateLatch = CountDownLatch(1)
        val finalLatch = CountDownLatch(1)
        val stateEmissionCount = AtomicInteger(0)
        val feedCount = AtomicInteger(0)
        var targetFeedLatch = CountDownLatch(1)
        val meterSamples = CopyOnWriteArrayList<Float>()
        val finals = CopyOnWriteArrayList<String>()

        val speechChunk = FloatArray(1280) { i ->
            (0.25 * sin(2.0 * PI * 350.0 * i / 16000.0)).toFloat()
        }

        val fakeEngine = object : VoiceStreamingEngine {
            override fun openStreamingSession(enableWhisperAgc: Boolean): VoiceStreamingSession =
                object : VoiceStreamingSession {
                    override fun feedPcm(pcm: FloatArray, length: Int, offset: Int): StreamChunkResult {
                        val n = feedCount.incrementAndGet()
                        targetFeedLatch.countDown()
                        return StreamChunkResult(
                            text = "नमस्ते",
                            emittedNewTokens = n == 1,
                            computeMs = 1.0,
                            totalAudioMs = n * 80L,
                        )
                    }

                    override fun finalizeUtterance(): StreamChunkResult =
                        StreamChunkResult("नमस्ते", false, 1.0, 480L)

                    override fun finish(): StreamChunkResult =
                        StreamChunkResult("नमस्ते", false, 1.0, 560L)

                    override fun close() {}
                }
        }

        val manager = VoiceTypingManager(
            scope = scope,
            loadEngine = { null },
            onStateChanged = { s ->
                stateEmissionCount.incrementAndGet()
                if (s.status == VoiceStatus.LISTENING) {
                    listeningLatch.countDown()
                    if (s.partialText == "नमस्ते" && s.isSpeaking) {
                        firstSpeechStateLatch.countDown()
                    }
                    if (s.partialText.isEmpty() && !s.isSpeaking && feedCount.get() >= 6) {
                        flushStateLatch.countDown()
                    }
                }
            },
            onFinalTranscript = { text ->
                finals.add(text)
                if (finals.size == 2) finalLatch.countDown()
            },
            recorderFactory = { capture },
            inferenceDispatcher = inferDispatcher,
            loadStreamingEngine = { fakeEngine },
        )

        try {
            withContext(mainDispatcher) { manager.start(systemFallbackAvailable = true) }
            assertTrue("Timed out waiting for LISTENING", listeningLatch.await(5, TimeUnit.SECONDS))
            assertEquals(0f, manager.meterLevel.value, 1e-6f)

            // First chunk establishes partialText="नमस्ते" and isSpeaking=true.
            capture.push(speechChunk, level = 0.25f)
            assertTrue("Timed out waiting for initial speech state", firstSpeechStateLatch.await(5, TimeUnit.SECONDS))
            assertEquals(0.25f, manager.meterLevel.value, 1e-6f)

            // Drain main dispatcher and snapshot emission count before meter-only ticks.
            withContext(mainDispatcher) {}
            val emissionsBeforeMeterTicks = stateEmissionCount.get()

            // Feed 5 more chunks with unchanged partialText and isSpeaking, varying only meterLevel.
            val levels = listOf(0.40f, 0.65f, 0.90f, 0.35f, 0.75f)
            for (level in levels) {
                targetFeedLatch = CountDownLatch(1)
                capture.push(speechChunk, level = level)
                assertTrue("Timed out waiting for feedPcm", targetFeedLatch.await(5, TimeUnit.SECONDS))
                // Wait briefly for updateMeterLevel (runs right after feedPcm on inferDispatcher).
                withContext(inferDispatcher) {}
                meterSamples.add(manager.meterLevel.value)
            }
            // Drain main dispatcher to ensure zero VoiceTypingState emissions were scheduled.
            withContext(mainDispatcher) {}

            assertEquals(
                "Meter-only audio chunks must not emit VoiceTypingState",
                emissionsBeforeMeterTicks,
                stateEmissionCount.get(),
            )
            assertEquals(levels, meterSamples)
            assertEquals(0.75f, manager.meterLevel.value, 1e-6f)

            // Utterance flush resets meterLevel to 0f.
            withContext(mainDispatcher) { manager.flushCurrentUtterance() }
            assertTrue("Timed out waiting for flush state", flushStateLatch.await(5, TimeUnit.SECONDS))
            assertEquals(0f, manager.meterLevel.value, 1e-6f)

            // Push one more chunk then stopAndCommit -> meterLevel must reset to 0f immediately.
            targetFeedLatch = CountDownLatch(1)
            capture.push(speechChunk, level = 0.80f)
            assertTrue(targetFeedLatch.await(5, TimeUnit.SECONDS))
            withContext(inferDispatcher) {}
            assertEquals(0.80f, manager.meterLevel.value, 1e-6f)

            withContext(mainDispatcher) {
                manager.stopAndCommit()
                assertEquals(0f, manager.meterLevel.value, 1e-6f)
            }
            assertTrue("Timed out waiting for final transcript", finalLatch.await(5, TimeUnit.SECONDS))
            assertEquals(0f, manager.meterLevel.value, 1e-6f)
        } finally {
            withContext(mainDispatcher) { manager.destroy() }
            scope.cancel()
            inferExecutor.shutdown()
            inferExecutor.awaitTermination(5, TimeUnit.SECONDS)
            mainExecutor.shutdown()
            mainExecutor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun cancelAndError_resetMeterLevelToZeroAndDropStaleInFlightMeter() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-main-thread").apply { isDaemon = true } }
        val inferExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-infer-thread").apply { isDaemon = true } }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val inferDispatcher = inferExecutor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)

        val capture = FakeCapture()
        val listeningLatch = CountDownLatch(1)
        val firstFeedDone = CountDownLatch(1)
        val secondFeedEntered = CountDownLatch(1)
        val allowSecondFeedReturn = CountDownLatch(1)
        val feedCalls = AtomicInteger(0)

        val fakeEngine = object : VoiceStreamingEngine {
            override fun openStreamingSession(enableWhisperAgc: Boolean): VoiceStreamingSession =
                object : VoiceStreamingSession {
                    override fun feedPcm(pcm: FloatArray, length: Int, offset: Int): StreamChunkResult {
                        val call = feedCalls.incrementAndGet()
                        if (call == 1) {
                            firstFeedDone.countDown()
                        } else {
                            secondFeedEntered.countDown()
                            allowSecondFeedReturn.await(5, TimeUnit.SECONDS)
                        }
                        return StreamChunkResult("नमस्ते", call == 1, 1.0, call * 80L)
                    }

                    override fun finish(): StreamChunkResult = StreamChunkResult("नमस्ते", false, 1.0, 160L)

                    override fun close() {}
                }
        }

        val manager = VoiceTypingManager(
            scope = scope,
            loadEngine = { null },
            onStateChanged = { s ->
                if (s.status == VoiceStatus.LISTENING) listeningLatch.countDown()
            },
            onFinalTranscript = {},
            recorderFactory = { capture },
            inferenceDispatcher = inferDispatcher,
            loadStreamingEngine = { fakeEngine },
        )

        try {
            withContext(mainDispatcher) { manager.start(systemFallbackAvailable = true) }
            assertTrue(listeningLatch.await(5, TimeUnit.SECONDS))

            capture.push(FloatArray(1280) { 0.2f }, level = 0.6f)
            assertTrue(firstFeedDone.await(5, TimeUnit.SECONDS))
            withContext(inferDispatcher) {}
            assertEquals(0.6f, manager.meterLevel.value, 1e-6f)

            // Start a second chunk that blocks inside feedPcm, then cancel while it's in flight.
            capture.push(FloatArray(1280) { 0.2f }, level = 0.9f)
            assertTrue(secondFeedEntered.await(5, TimeUnit.SECONDS))

            withContext(mainDispatcher) {
                manager.cancel()
                assertEquals(0f, manager.meterLevel.value, 1e-6f)
            }
            allowSecondFeedReturn.countDown()
            withContext(inferDispatcher) {}
            withContext(mainDispatcher) {}
            assertEquals("Stale in-flight chunk must not overwrite 0f meter after cancel", 0f, manager.meterLevel.value, 1e-6f)

            // Verify error transition also keeps meter at 0f.
            withContext(mainDispatcher) {
                manager.showError(VoiceErrorCode.MIC_READ_ERROR, systemFallbackAvailable = true)
                assertEquals(0f, manager.meterLevel.value, 1e-6f)
            }
        } finally {
            withContext(mainDispatcher) { manager.destroy() }
            scope.cancel()
            inferExecutor.shutdown()
            inferExecutor.awaitTermination(5, TimeUnit.SECONDS)
            mainExecutor.shutdown()
            mainExecutor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun englishKeepAppliedResult_withZeroReplacements_triggersZeroDuplicatePostprocessorCalls() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-main-thread").apply { isDaemon = true } }
        val inferExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-infer-thread").apply { isDaemon = true } }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val inferDispatcher = inferExecutor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)

        val applyCalls = AtomicInteger(0)
        val countingPostprocessor = object : AsrEnglishKeepPostprocessor() {
            override fun apply(text: String): EnglishKeepResult {
                applyCalls.incrementAndGet()
                return super.apply(text)
            }
        }

        val capture = FakeCapture()
        val listeningLatch = CountDownLatch(1)
        val fedLatch = CountDownLatch(4)
        val finalLatch = CountDownLatch(1)
        val finals = CopyOnWriteArrayList<String>()

        val fakeEngine = object : VoiceStreamingEngine {
            override fun openStreamingSession(enableWhisperAgc: Boolean): VoiceStreamingSession =
                object : VoiceStreamingSession {
                    override fun feedPcm(pcm: FloatArray, length: Int, offset: Int): StreamChunkResult {
                        fedLatch.countDown()
                        return StreamChunkResult(
                            text = "नमस्ते संसार",
                            emittedNewTokens = false,
                            computeMs = 0.5,
                            totalAudioMs = 80L,
                            originalDevanagariText = "नमस्ते संसार",
                            englishKeepCount = 0,
                            englishKeepApplied = true,
                        )
                    }

                    override fun finish(): StreamChunkResult = StreamChunkResult(
                        text = "नमस्ते संसार",
                        emittedNewTokens = false,
                        computeMs = 0.5,
                        totalAudioMs = 320L,
                        originalDevanagariText = "नमस्ते संसार",
                        englishKeepCount = 0,
                        englishKeepApplied = true,
                    )

                    override fun close() {}
                }
        }

        val manager = VoiceTypingManager(
            scope = scope,
            loadEngine = { null },
            onStateChanged = { s ->
                if (s.status == VoiceStatus.LISTENING) listeningLatch.countDown()
            },
            onFinalTranscript = { text ->
                finals.add(text)
                finalLatch.countDown()
            },
            recorderFactory = { capture },
            inferenceDispatcher = inferDispatcher,
            loadStreamingEngine = { fakeEngine },
            isEnglishKeepEnabled = { true },
            englishKeepPostprocessorProvider = { countingPostprocessor },
        )

        try {
            withContext(mainDispatcher) { manager.start(systemFallbackAvailable = true) }
            assertTrue("Timed out waiting for LISTENING", listeningLatch.await(5, TimeUnit.SECONDS))

            repeat(4) {
                capture.push(FloatArray(1280) { 0.1f }, level = 0.4f)
            }
            assertTrue("Timed out waiting for chunks to feed", fedLatch.await(5, TimeUnit.SECONDS))

            withContext(mainDispatcher) { manager.stopAndCommit() }
            assertTrue("Timed out waiting for final transcript", finalLatch.await(5, TimeUnit.SECONDS))

            assertEquals(listOf("नमस्ते संसार"), finals)
            assertEquals(
                "StreamChunkResult with englishKeepApplied = true and englishKeepCount = 0 must trigger zero apply() calls",
                0,
                applyCalls.get(),
            )
        } finally {
            withContext(mainDispatcher) { manager.destroy() }
            scope.cancel()
            inferExecutor.shutdown()
            inferExecutor.awaitTermination(5, TimeUnit.SECONDS)
            mainExecutor.shutdown()
            mainExecutor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun unflaggedStreamChunkResult_stillRunsEnglishKeepPostprocessorFallback() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-main-thread").apply { isDaemon = true } }
        val inferExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-infer-thread").apply { isDaemon = true } }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val inferDispatcher = inferExecutor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)

        val applyCalls = AtomicInteger(0)
        val countingPostprocessor = object : AsrEnglishKeepPostprocessor() {
            override fun apply(text: String): EnglishKeepResult {
                applyCalls.incrementAndGet()
                return super.apply(text)
            }
        }

        val capture = FakeCapture()
        val listeningLatch = CountDownLatch(1)
        val fedLatch = CountDownLatch(1)
        val finalLatch = CountDownLatch(1)
        val finals = CopyOnWriteArrayList<String>()

        val fakeEngine = object : VoiceStreamingEngine {
            override fun openStreamingSession(enableWhisperAgc: Boolean): VoiceStreamingSession =
                object : VoiceStreamingSession {
                    override fun feedPcm(pcm: FloatArray, length: Int, offset: Int): StreamChunkResult {
                        fedLatch.countDown()
                        return StreamChunkResult("वाइफाइ चल्यो", true, 0.5, 80L)
                    }

                    override fun finish(): StreamChunkResult =
                        StreamChunkResult("वाइफाइ चल्यो", false, 0.5, 160L)

                    override fun close() {}
                }
        }

        val manager = VoiceTypingManager(
            scope = scope,
            loadEngine = { null },
            onStateChanged = { s ->
                if (s.status == VoiceStatus.LISTENING) listeningLatch.countDown()
            },
            onFinalTranscript = { text ->
                finals.add(text)
                finalLatch.countDown()
            },
            recorderFactory = { capture },
            inferenceDispatcher = inferDispatcher,
            loadStreamingEngine = { fakeEngine },
            isEnglishKeepEnabled = { true },
            englishKeepPostprocessorProvider = { countingPostprocessor },
        )

        try {
            withContext(mainDispatcher) { manager.start(systemFallbackAvailable = true) }
            assertTrue("Timed out waiting for LISTENING", listeningLatch.await(5, TimeUnit.SECONDS))

            capture.push(FloatArray(1280) { 0.1f }, level = 0.4f)
            assertTrue("Timed out waiting for chunk to feed", fedLatch.await(5, TimeUnit.SECONDS))

            withContext(mainDispatcher) { manager.stopAndCommit() }
            assertTrue("Timed out waiting for final transcript", finalLatch.await(5, TimeUnit.SECONDS))

            assertEquals(listOf("WiFi चल्यो"), finals)
            assertTrue("Expected fallback postprocessing to run on unflagged results", applyCalls.get() >= 2)
        } finally {
            withContext(mainDispatcher) { manager.destroy() }
            scope.cancel()
            inferExecutor.shutdown()
            inferExecutor.awaitTermination(5, TimeUnit.SECONDS)
            mainExecutor.shutdown()
            mainExecutor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    private fun resolveAsrAssetDir(): File {
        val candidates = listOf(
            File("src/main/assets/asr"),
            File("app/src/main/assets/asr"),
        )
        return candidates.first { File(it, ShrotaAsrEngine.META_FILE).isFile }
    }

    private fun resolveOptionalModelFile(assetDir: File): File? {
        val candidates = listOf(
            File(assetDir, ShrotaAsrEngine.MODEL_FILE),
            File("/tmp/${ShrotaAsrEngine.MODEL_FILE}"),
        )
        return candidates.firstOrNull { it.isFile && it.length() > 0L }
    }

    private fun readWav16Mono(file: File): FloatArray {
        val bytes = file.readBytes()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = buf.getInt(pos + 4)
            pos += 8
            if (id == "data") {
                val samples = size / 2
                val out = FloatArray(samples)
                for (i in 0 until samples) {
                    out[i] = buf.getShort(pos + i * 2) * (1.0f / 32768.0f)
                }
                return out
            }
            pos += size
        }
        error("No data chunk in WAV ${file.absolutePath}")
    }
}
