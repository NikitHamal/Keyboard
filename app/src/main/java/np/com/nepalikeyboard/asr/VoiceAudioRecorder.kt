package np.com.nepalikeyboard.asr

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import np.com.nepalikeyboard.ime.VoiceErrorCode
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max

/**
 * Abstract audio capture source for [VoiceTypingManager], allowing deterministic
 * unit testing without requiring Android `AudioRecord` hardware.
 */
interface VoiceAudioCapture {
    interface Listener {
        fun onAudioChunk(pcm: FloatArray, length: Int, meterLevel: Float, db: Double = Double.NaN)
        fun onError(errorCode: VoiceErrorCode, detail: String? = null, cause: Throwable? = null)
    }

    val isRecording: Boolean
    fun start(listener: Listener): Boolean
    fun stop()
}

internal interface AudioRecordHandle {
    val isRecording: Boolean
    fun startRecording(): Boolean
    fun read(buffer: ShortArray, offset: Int, length: Int): Int
    fun stop()
    fun release()
}

internal interface AudioRecordBackend {
    fun getMinBufferSize(sampleRate: Int): Int
    fun create(sampleRate: Int, bufferBytes: Int): AudioRecordHandle?
}

internal object AndroidAudioRecordBackend : AudioRecordBackend {
    override fun getMinBufferSize(sampleRate: Int): Int =
        AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )

    @SuppressLint("MissingPermission")
    override fun create(sampleRate: Int, bufferBytes: Int): AudioRecordHandle? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        for (source in sources) {
            val candidate = runCatching {
                AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build(),
                    )
                    .setBufferSizeInBytes(bufferBytes)
                    .build()
            }.getOrNull()
            if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                return AndroidAudioRecordHandle(candidate)
            }
            candidate?.let { runCatching { it.release() } }
        }
        return null
    }

    private class AndroidAudioRecordHandle(
        private val record: AudioRecord,
    ) : AudioRecordHandle {
        override val isRecording: Boolean
            get() = record.recordingState == AudioRecord.RECORDSTATE_RECORDING

        override fun startRecording(): Boolean {
            record.startRecording()
            return record.recordingState == AudioRecord.RECORDSTATE_RECORDING
        }

        override fun read(buffer: ShortArray, offset: Int, length: Int): Int =
            record.read(buffer, offset, length, AudioRecord.READ_BLOCKING)

        override fun stop() {
            if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                record.stop()
            }
        }

        override fun release() {
            record.release()
        }
    }
}

/**
 * Low-latency 16 kHz mono PCM16 audio capture running on a dedicated urgent-audio
 * thread with reusable read/float buffers (zero per-frame heap allocations).
 *
 * AudioRecord creation, stop, thread join, and release are serialized on a dedicated
 * single-thread lifecycle executor so callers (including the IME main thread) never
 * block on AudioFlinger IPC or `Thread.join` and rapid cancel/restart cycles cleanly
 * release the previous `AudioRecord` before acquiring a new one.
 */
class VoiceAudioRecorder internal constructor(
    private val sampleRate: Int = LogMelExtractor.SAMPLE_RATE,
    private val readChunkSamples: Int = 1280, // 80 ms per read -> responsive waveform & low latency
    private val lifecycleExecutor: ExecutorService = sharedLifecycleExecutor,
    private val backend: AudioRecordBackend = AndroidAudioRecordBackend,
) : VoiceAudioCapture {

    constructor(
        sampleRate: Int = LogMelExtractor.SAMPLE_RATE,
        readChunkSamples: Int = 1280,
    ) : this(
        sampleRate = sampleRate,
        readChunkSamples = readChunkSamples,
        lifecycleExecutor = sharedLifecycleExecutor,
        backend = AndroidAudioRecordBackend,
    )

    private class CaptureSession(
        val token: Long,
        val active: AtomicBoolean = AtomicBoolean(true),
        @Volatile var listener: VoiceAudioCapture.Listener?,
    )

    private class ManagedRecord(
        val handle: AudioRecordHandle,
    ) {
        private val released = AtomicBoolean(false)

        fun stopSafely() {
            runCatching {
                if (handle.isRecording) {
                    handle.stop()
                }
            }
        }

        fun releaseOnce() {
            if (released.compareAndSet(false, true)) {
                stopSafely()
                runCatching { handle.release() }
            }
        }
    }

    private val running = AtomicBoolean(false)
    private val sessionSeq = AtomicLong(0L)
    private val currentSession = AtomicReference<CaptureSession?>(null)

    // Guarded by single-thread lifecycleExecutor.
    @Volatile
    private var workerThread: Thread? = null
    @Volatile
    private var activeRecord: ManagedRecord? = null

    override val isRecording: Boolean get() = running.get()

    @SuppressLint("MissingPermission")
    override fun start(listener: VoiceAudioCapture.Listener): Boolean {
        if (!running.compareAndSet(false, true)) return false
        val session = CaptureSession(
            token = sessionSeq.incrementAndGet(),
            listener = listener,
        )
        currentSession.set(session)
        return try {
            lifecycleExecutor.execute {
                startOnLifecycle(session)
            }
            true
        } catch (_: RejectedExecutionException) {
            session.active.set(false)
            session.listener = null
            if (currentSession.compareAndSet(session, null)) {
                running.set(false)
            }
            false
        }
    }

    override fun stop() {
        running.set(false)
        val session = currentSession.getAndSet(null)
        if (session != null) {
            session.active.set(false)
            session.listener = null
        }
        try {
            lifecycleExecutor.execute {
                teardownOnLifecycle()
            }
        } catch (_: RejectedExecutionException) {
            // Executor is already shut down; capture thread observes session.active == false.
        }
    }

    private fun startOnLifecycle(session: CaptureSession) {
        // Ensure any prior instance on this recorder is fully stopped & released first.
        teardownOnLifecycle()
        if (!session.active.get()) return

        val minBufBytes = backend.getMinBufferSize(sampleRate)
        if (minBufBytes == AudioRecord.ERROR || minBufBytes == AudioRecord.ERROR_BAD_VALUE) {
            failSession(session, VoiceErrorCode.AUDIO_HARDWARE_UNAVAILABLE, detail = "minBufBytes=$minBufBytes")
            return
        }

        // Size buffer to >= 4x read chunk (at least ~320 ms) to prevent overrun under CPU load.
        val bufferBytes = max(minBufBytes * 2, readChunkSamples * 2 * 4)
        val handle = backend.create(sampleRate, bufferBytes)
        if (handle == null) {
            failSession(session, VoiceErrorCode.MIC_INIT_FAILED)
            return
        }

        val managed = ManagedRecord(handle)
        if (!session.active.get()) {
            managed.releaseOnce()
            return
        }

        activeRecord = managed
        val thread = Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            val shortBuf = ShortArray(readChunkSamples)
            val floatBuf = FloatArray(readChunkSamples)
            val dcBlocker = DcBlocker()
            try {
                if (!managed.handle.startRecording()) {
                    if (session.active.get()) {
                        session.listener?.onError(VoiceErrorCode.MIC_START_FAILED)
                    }
                    return@Thread
                }
                while (session.active.get()) {
                    val read = managed.handle.read(shortBuf, 0, shortBuf.size)
                    if (!session.active.get()) break
                    if (read > 0) {
                        for (i in 0 until read) {
                            floatBuf[i] = shortBuf[i] * (1.0f / 32768.0f)
                        }
                        dcBlocker.processInPlace(floatBuf, read, 0)
                        val chunkLevel = AudioEnhancer.measureChunk(floatBuf, read, 0)
                        session.listener?.onAudioChunk(floatBuf, read, chunkLevel.meterLevel, chunkLevel.db)
                    } else if (read < 0) {
                        if (session.active.get()) {
                            session.listener?.onError(VoiceErrorCode.MIC_READ_ERROR, detail = "read=$read")
                        }
                        break
                    }
                }
            } catch (error: Throwable) {
                if (session.active.get()) {
                    session.listener?.onError(VoiceErrorCode.MIC_CAPTURE_FAILED, detail = error.message, cause = error)
                }
            } finally {
                if (session.active.compareAndSet(true, false)) {
                    session.listener = null
                    if (currentSession.compareAndSet(session, null)) {
                        running.set(false)
                    }
                }
                managed.releaseOnce()
                if (activeRecord === managed) {
                    activeRecord = null
                }
            }
        }, "shrota-audio-capture").apply {
            isDaemon = true
        }
        workerThread = thread
        thread.start()
    }

    private fun failSession(
        session: CaptureSession,
        errorCode: VoiceErrorCode,
        detail: String? = null,
    ) {
        val listener = session.listener
        val stillActive = session.active.compareAndSet(true, false)
        session.listener = null
        if (currentSession.compareAndSet(session, null)) {
            running.set(false)
        }
        if (stillActive) {
            listener?.onError(errorCode, detail)
        }
    }

    private fun teardownOnLifecycle() {
        val record = activeRecord
        val thread = workerThread
        workerThread = null
        if (record != null) {
            record.stopSafely()
        }
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(STOP_JOIN_TIMEOUT_MS) }
        }
        if (record != null) {
            record.releaseOnce()
            if (activeRecord === record) {
                activeRecord = null
            }
        }
    }

    companion object {
        private const val STOP_JOIN_TIMEOUT_MS = 350L

        internal fun newLifecycleExecutor(): ExecutorService =
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "shrota-audio-lifecycle").apply { isDaemon = true }
            }

        private val sharedLifecycleExecutor: ExecutorService by lazy {
            newLifecycleExecutor()
        }
    }
}
