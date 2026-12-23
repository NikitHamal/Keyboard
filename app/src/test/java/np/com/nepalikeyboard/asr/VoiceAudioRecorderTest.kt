package np.com.nepalikeyboard.asr

import np.com.nepalikeyboard.ime.VoiceErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.sin

class VoiceAudioRecorderTest {

    private class BlockingAudioRecordHandle(
        private val stopDelayMs: Long = 120L,
        private val readExitDelayMs: Long = 50L,
        private val onStopThread: (String) -> Unit = {},
        private val onReleaseThread: (String) -> Unit = {},
        private val onRelease: () -> Unit = {},
        private val readEnteredLatch: CountDownLatch = CountDownLatch(1),
        private val releasedLatch: CountDownLatch = CountDownLatch(1),
    ) : AudioRecordHandle {
        private val recording = AtomicBoolean(false)
        private val stopSignal = CountDownLatch(1)

        override val isRecording: Boolean get() = recording.get()

        override fun startRecording(): Boolean {
            recording.set(true)
            return true
        }

        override fun read(buffer: ShortArray, offset: Int, length: Int): Int {
            readEnteredLatch.countDown()
            stopSignal.await(5, TimeUnit.SECONDS)
            if (readExitDelayMs > 0L) {
                Thread.sleep(readExitDelayMs)
            }
            return 0
        }

        override fun stop() {
            onStopThread(Thread.currentThread().name)
            recording.set(false)
            if (stopDelayMs > 0L) {
                Thread.sleep(stopDelayMs)
            }
            stopSignal.countDown()
        }

        override fun release() {
            onReleaseThread(Thread.currentThread().name)
            onRelease()
            releasedLatch.countDown()
        }
    }

    @Test
    fun stop_returnsImmediatelyWithoutBlockingCallerThread() {
        val lifecycleExecutor = VoiceAudioRecorder.newLifecycleExecutor()
        try {
            val readEntered = CountDownLatch(1)
            val released = CountDownLatch(1)
            val stopThread = AtomicReference<String?>(null)
            val releaseThread = AtomicReference<String?>(null)

            val backend = object : AudioRecordBackend {
                override fun getMinBufferSize(sampleRate: Int): Int = 4096
                override fun create(sampleRate: Int, bufferBytes: Int): AudioRecordHandle =
                    BlockingAudioRecordHandle(
                        stopDelayMs = 120L,
                        readExitDelayMs = 50L,
                        onStopThread = { stopThread.set(it) },
                        onReleaseThread = { releaseThread.set(it) },
                        readEnteredLatch = readEntered,
                        releasedLatch = released,
                    )
            }

            // Warm up executor thread so timing reflects steady-state stop() latency.
            lifecycleExecutor.submit {}.get(2, TimeUnit.SECONDS)

            val recorder = VoiceAudioRecorder(
                lifecycleExecutor = lifecycleExecutor,
                backend = backend,
            )
            val chunksAfterStop = AtomicInteger(0)
            val errorsAfterStop = AtomicInteger(0)
            val stopped = AtomicBoolean(false)

            val started = recorder.start(
                object : VoiceAudioCapture.Listener {
                    override fun onAudioChunk(pcm: FloatArray, length: Int, meterLevel: Float, db: Double) {
                        if (stopped.get()) chunksAfterStop.incrementAndGet()
                    }

                    override fun onError(errorCode: VoiceErrorCode, detail: String?, cause: Throwable?) {
                        if (stopped.get()) errorsAfterStop.incrementAndGet()
                    }
                },
            )
            assertTrue(started)
            assertTrue("Timed out waiting for capture read()", readEntered.await(5, TimeUnit.SECONDS))

            val callerThreadName = Thread.currentThread().name
            val t0 = System.nanoTime()
            stopped.set(true)
            recorder.stop()
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            println("VoiceAudioRecorder.stop() caller latency = ${"%.3f".format(elapsedMs)} ms")

            assertFalse("isRecording must flip to false synchronously", recorder.isRecording)
            assertTrue(
                "VoiceAudioRecorder.stop() blocked caller thread for ${"%.2f".format(elapsedMs)} ms (expected < 2 ms)",
                elapsedMs < 2.0,
            )

            assertTrue("Timed out waiting for background release()", released.await(5, TimeUnit.SECONDS))
            assertNotEquals("AudioRecord.stop must not run on caller thread", callerThreadName, stopThread.get())
            assertNotEquals("AudioRecord.release must not run on caller thread", callerThreadName, releaseThread.get())
            assertEquals("shrota-audio-lifecycle", stopThread.get())
            assertEquals(0, chunksAfterStop.get())
            assertEquals(0, errorsAfterStop.get())
        } finally {
            lifecycleExecutor.shutdown()
            lifecycleExecutor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun rapidCancelAndStart_serializesReleaseBeforeReacquisition() {
        val lifecycleExecutor = VoiceAudioRecorder.newLifecycleExecutor()
        try {
            val liveHandles = AtomicInteger(0)
            val createdCount = AtomicInteger(0)
            val releasedCount = AtomicInteger(0)
            val hardwareBusyErrors = CopyOnWriteArrayList<Throwable>()
            val latestReadEntered = AtomicReference(CountDownLatch(1))

            val backend = object : AudioRecordBackend {
                override fun getMinBufferSize(sampleRate: Int): Int = 4096

                override fun create(sampleRate: Int, bufferBytes: Int): AudioRecordHandle {
                    val concurrent = liveHandles.incrementAndGet()
                    if (concurrent > 1) {
                        val err = IllegalStateException("Hardware busy: $concurrent concurrent AudioRecord instances")
                        hardwareBusyErrors.add(err)
                        liveHandles.decrementAndGet()
                        throw err
                    }
                    createdCount.incrementAndGet()
                    val latch = CountDownLatch(1)
                    latestReadEntered.set(latch)
                    return BlockingAudioRecordHandle(
                        stopDelayMs = 20L,
                        readExitDelayMs = 15L,
                        onRelease = {
                            liveHandles.decrementAndGet()
                            releasedCount.incrementAndGet()
                        },
                        readEnteredLatch = latch,
                    )
                }
            }

            val listenerErrors = CopyOnWriteArrayList<String>()
            val listener = object : VoiceAudioCapture.Listener {
                override fun onAudioChunk(pcm: FloatArray, length: Int, meterLevel: Float, db: Double) {}
                override fun onError(errorCode: VoiceErrorCode, detail: String?, cause: Throwable?) {
                    listenerErrors.add(detail ?: errorCode.name)
                }
            }

            // Test rapid cancel -> restart across distinct VoiceAudioRecorder instances sharing the lifecycle executor.
            var activeRecorder = VoiceAudioRecorder(lifecycleExecutor = lifecycleExecutor, backend = backend)
            assertTrue(activeRecorder.start(listener))
            lifecycleExecutor.submit {}.get(5, TimeUnit.SECONDS)
            assertTrue(latestReadEntered.get().await(5, TimeUnit.SECONDS))

            repeat(5) {
                activeRecorder.stop()
                val next = VoiceAudioRecorder(lifecycleExecutor = lifecycleExecutor, backend = backend)
                assertTrue(next.start(listener))
                activeRecorder = next
            }

            // Wait for the final session to enter read(), then stop it cleanly.
            lifecycleExecutor.submit {}.get(5, TimeUnit.SECONDS)
            assertTrue(latestReadEntered.get().await(5, TimeUnit.SECONDS))
            activeRecorder.stop()
            lifecycleExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertTrue("Expected zero hardware busy errors, got: $hardwareBusyErrors", hardwareBusyErrors.isEmpty())
            assertTrue("Expected zero listener errors, got: $listenerErrors", listenerErrors.isEmpty())
            assertEquals("Every created AudioRecord must be released", createdCount.get(), releasedCount.get())
            assertEquals(0, liveHandles.get())
        } finally {
            lifecycleExecutor.shutdown()
            lifecycleExecutor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun captureComputesRmsOncePerChunkAndMatchesVadDb() {
        val lifecycleExecutor = VoiceAudioRecorder.newLifecycleExecutor()
        val rmsCalls = AtomicInteger(0)
        val rmsThreads = CopyOnWriteArrayList<String>()
        val chunksToProduce = 4
        val chunkSamples = 1280
        val receivedLatch = CountDownLatch(chunksToProduce)
        val receivedChunks = CopyOnWriteArrayList<Triple<FloatArray, Float, Double>>()

        val toneShorts = ShortArray(chunkSamples) { i ->
            (0.25 * sin(2.0 * PI * 350.0 * i / 16000.0) * 32767.0).toInt().toShort()
        }

        val backend = object : AudioRecordBackend {
            override fun getMinBufferSize(sampleRate: Int): Int = 4096

            override fun create(sampleRate: Int, bufferBytes: Int): AudioRecordHandle =
                object : AudioRecordHandle {
                    private val recording = AtomicBoolean(false)
                    private val produced = AtomicInteger(0)

                    override val isRecording: Boolean get() = recording.get()

                    override fun startRecording(): Boolean {
                        recording.set(true)
                        return true
                    }

                    override fun read(buffer: ShortArray, offset: Int, length: Int): Int {
                        val idx = produced.getAndIncrement()
                        if (idx >= chunksToProduce) {
                            recording.set(false)
                            return 0
                        }
                        toneShorts.copyInto(buffer, destinationOffset = offset, startIndex = 0, endIndex = length)
                        return length
                    }

                    override fun stop() {
                        recording.set(false)
                    }

                    override fun release() {}
                }
        }

        try {
            AudioEnhancer.onRmsComputed = {
                rmsCalls.incrementAndGet()
                rmsThreads.add(Thread.currentThread().name)
            }

            val recorder = VoiceAudioRecorder(
                readChunkSamples = chunkSamples,
                lifecycleExecutor = lifecycleExecutor,
                backend = backend,
            )

            assertTrue(
                recorder.start(
                    object : VoiceAudioCapture.Listener {
                        override fun onAudioChunk(pcm: FloatArray, length: Int, meterLevel: Float, db: Double) {
                            receivedChunks.add(Triple(pcm.copyOf(length), meterLevel, db))
                            receivedLatch.countDown()
                        }

                        override fun onError(errorCode: VoiceErrorCode, detail: String?, cause: Throwable?) {}
                    },
                ),
            )

            assertTrue("Timed out waiting for captured chunks", receivedLatch.await(5, TimeUnit.SECONDS))
            recorder.stop()
            lifecycleExecutor.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals("Expected RMS to be computed exactly once per chunk", chunksToProduce, rmsCalls.get())
            assertTrue(
                "Expected all RMS computations on capture thread, got $rmsThreads",
                rmsThreads.all { it == "shrota-audio-capture" },
            )

            // Verify updateWithDb matches update(pcm) without invoking rms again.
            val vadFromDb = VoiceActivityTracker()
            val rmsBeforeVad = rmsCalls.get()
            val dbSnapshots = receivedChunks.map { (pcm, meter, db) ->
                assertEquals(AudioEnhancer.meterLevelFromDb(db), meter, 1e-6f)
                vadFromDb.updateWithDb(db, pcm.size)
            }
            assertEquals("VoiceActivityTracker.updateWithDb must not recompute RMS", rmsBeforeVad, rmsCalls.get())

            AudioEnhancer.onRmsComputed = null
            val vadFromPcm = VoiceActivityTracker()
            val pcmSnapshots = receivedChunks.map { (pcm, _, _) ->
                vadFromPcm.update(pcm, pcm.size)
            }
            assertEquals(pcmSnapshots, dbSnapshots)
        } finally {
            AudioEnhancer.onRmsComputed = null
            lifecycleExecutor.shutdown()
            lifecycleExecutor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }
}
