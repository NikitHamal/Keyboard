package np.com.nepalikeyboard.asr

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import np.com.nepalikeyboard.ime.VoiceErrorCode
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Abstract audio capture source for [VoiceTypingManager], allowing deterministic
 * unit testing without requiring Android `AudioRecord` hardware.
 */
interface VoiceAudioCapture {
    interface Listener {
        fun onAudioChunk(pcm: FloatArray, length: Int, meterLevel: Float)
        fun onError(errorCode: VoiceErrorCode, detail: String? = null, cause: Throwable? = null)
    }

    val isRecording: Boolean
    fun start(listener: Listener): Boolean
    fun stop()
}

/**
 * Low-latency 16 kHz mono PCM16 audio capture running on a dedicated urgent-audio
 * thread with reusable read/float buffers (zero per-frame heap allocations).
 */
class VoiceAudioRecorder(
    private val sampleRate: Int = LogMelExtractor.SAMPLE_RATE,
    private val readChunkSamples: Int = 1280, // 80 ms per read -> responsive waveform & low latency
) : VoiceAudioCapture {
    private val running = AtomicBoolean(false)
    @Volatile
    private var workerThread: Thread? = null
    @Volatile
    private var activeRecord: AudioRecord? = null

    override val isRecording: Boolean get() = running.get()

    @SuppressLint("MissingPermission")
    override fun start(listener: VoiceAudioCapture.Listener): Boolean {
        if (!running.compareAndSet(false, true)) return false

        val minBufBytes = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBufBytes == AudioRecord.ERROR || minBufBytes == AudioRecord.ERROR_BAD_VALUE) {
            running.set(false)
            listener.onError(VoiceErrorCode.AUDIO_HARDWARE_UNAVAILABLE, detail = "minBufBytes=$minBufBytes")
            return false
        }

        // Size buffer to >= 4x read chunk (at least ~320 ms) to prevent overrun under CPU load.
        val bufferBytes = max(minBufBytes * 2, readChunkSamples * 2 * 4)
        val record = createAudioRecord(bufferBytes)
        if (record == null) {
            running.set(false)
            listener.onError(VoiceErrorCode.MIC_INIT_FAILED)
            return false
        }

        activeRecord = record
        val thread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Throwable) {
            }
            val shortBuf = ShortArray(readChunkSamples)
            val floatBuf = FloatArray(readChunkSamples)
            try {
                record.startRecording()
                if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    listener.onError(VoiceErrorCode.MIC_START_FAILED)
                    return@Thread
                }
                while (running.get()) {
                    val read = record.read(shortBuf, 0, shortBuf.size, AudioRecord.READ_BLOCKING)
                    if (read > 0) {
                        for (i in 0 until read) {
                            floatBuf[i] = shortBuf[i] * (1.0f / 32768.0f)
                        }
                        val level = AudioEnhancer.meterLevel(floatBuf, read, 0)
                        listener.onAudioChunk(floatBuf, read, level)
                    } else if (read < 0) {
                        if (running.get()) {
                            listener.onError(VoiceErrorCode.MIC_READ_ERROR, detail = "read=$read")
                        }
                        break
                    }
                }
            } catch (error: Throwable) {
                if (running.get()) {
                    listener.onError(VoiceErrorCode.MIC_CAPTURE_FAILED, detail = error.message, cause = error)
                }
            } finally {
                running.set(false)
                releaseRecord(record)
                if (activeRecord === record) {
                    activeRecord = null
                }
            }
        }, "shrota-audio-capture").apply {
            isDaemon = true
        }
        workerThread = thread
        thread.start()
        return true
    }

    override fun stop() {
        running.set(false)
        val record = activeRecord
        if (record != null) {
            runCatching {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop()
                }
            }
        }
        val thread = workerThread
        workerThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(350L) }
        }
        if (record != null) {
            releaseRecord(record)
            if (activeRecord === record) {
                activeRecord = null
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(bufferBytes: Int): AudioRecord? {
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
                return candidate
            }
            candidate?.let { runCatching { it.release() } }
        }
        return null
    }

    private fun releaseRecord(record: AudioRecord) {
        runCatching {
            if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                record.stop()
            }
        }
        runCatching { record.release() }
    }
}
