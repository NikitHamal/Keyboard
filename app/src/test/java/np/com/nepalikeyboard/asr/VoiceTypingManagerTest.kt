package np.com.nepalikeyboard.asr

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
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
import java.util.concurrent.TimeUnit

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
                progress = 0.5f,
                downloadedMb = 15,
                totalMb = 30,
                systemFallbackAvailable = true,
            )
            assertEquals(VoiceStatus.DOWNLOADING_MODEL, manager.state.status)
            assertEquals(0.5f, manager.state.downloadProgress, 1e-4f)
            assertEquals(15, manager.state.downloadedMb)
            assertEquals(30, manager.state.totalMb)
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
