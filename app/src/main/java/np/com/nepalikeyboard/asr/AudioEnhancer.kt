package np.com.nepalikeyboard.asr

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Whisper-safe audio front-end ported from Shrota Swara's `js/audio-enhance.js`,
 * plus logarithmic dB metering and lightweight energy-based VAD endpointing.
 */
object AudioEnhancer {
    private const val EPS = 1e-9

    fun ampToDb(v: Double): Double = 20.0 * log10(max(v, EPS))

    fun dbToGain(db: Double): Double = 10.0.pow(db / 20.0)

    /**
     * Transparent soft-knee limiter preserving [-0.85, 0.85] linearly and smoothly
     * bounding peaks below [ceiling].
     */
    fun softLimit(x: Float, ceiling: Float = 0.96f): Float {
        val knee = 0.85f
        val ax = abs(x)
        if (ax <= knee) return x
        val span = (ceiling - knee).toDouble()
        val excess = (ax - knee).toDouble() / span
        val shaped = (knee + span * tanh(excess)).toFloat()
        return if (x < 0f) -shaped else shaped
    }

    data class ChunkLevel(
        val db: Double,
        val meterLevel: Float,
    )

    @Volatile
    internal var onRmsComputed: (() -> Unit)? = null

    /**
     * Computes RMS of a float PCM slice in [-1, 1].
     */
    fun rms(pcm: FloatArray, length: Int = pcm.size, offset: Int = 0): Double {
        onRmsComputed?.invoke()
        if (length <= 0) return 0.0
        var sumSq = 0.0
        for (i in offset until offset + length) {
            val s = pcm[i].toDouble()
            sumSq += s * s
        }
        return sqrt(sumSq / length)
    }

    /**
     * Converts a precomputed dBFS value to a logarithmic meter level in [0f, 1f].
     * Floor sits at -62 dBFS so very quiet nighttime whispers (-52..-35 dBFS)
     * animate visibly on the mic waveform.
     */
    fun meterLevelFromDb(db: Double, minDb: Double = -62.0, maxDb: Double = -6.0): Float {
        val norm = (db - minDb) / (maxDb - minDb)
        return max(0.0, min(1.0, norm)).toFloat()
    }

    /**
     * Computes RMS once for [length] samples starting at [offset], returning both
     * the dBFS level (for VAD) and the normalized [0f, 1f] meter level (for UI).
     */
    fun measureChunk(
        pcm: FloatArray,
        length: Int = pcm.size,
        offset: Int = 0,
        minDb: Double = -62.0,
        maxDb: Double = -6.0,
    ): ChunkLevel {
        if (length <= 0) return ChunkLevel(db = ampToDb(0.0), meterLevel = 0f)
        val db = ampToDb(rms(pcm, length, offset))
        return ChunkLevel(db = db, meterLevel = meterLevelFromDb(db, minDb, maxDb))
    }

    /**
     * Logarithmic dB-scaled level in [0f, 1f] so quiet whispers (-52..-24 dBFS)
     * animate visibly on the mic waveform without clipping on loud speech.
     */
    fun meterLevel(pcm: FloatArray, length: Int = pcm.size, offset: Int = 0, minDb: Double = -62.0, maxDb: Double = -6.0): Float {
        if (length <= 0) return 0f
        return measureChunk(pcm, length, offset, minDb, maxDb).meterLevel
    }
}

/**
 * First-order ~80 Hz DC-blocking high-pass filter for 16 kHz microphone audio:
 * `y[n] = x[n] - x[n-1] + r * y[n-1]` (with `r = 0.969` at 16 kHz).
 *
 * Strips microphone DC bias and sub-80 Hz rumble/handling noise before VAD metering
 * and whisper AGC so low-amplitude nighttime whispers are not masked by DC offset
 * or ceiling-clipped when boosted by +30 dB.
 */
class DcBlocker(private val r: Float = 0.969f) {
    private var prevX: Float = 0f
    private var prevY: Float = 0f

    fun reset() {
        prevX = 0f
        prevY = 0f
    }

    fun processInPlace(chunk: FloatArray, length: Int = chunk.size, offset: Int = 0) {
        if (length <= 0) return
        var xPrev = prevX
        var yPrev = prevY
        val coef = r
        for (i in offset until offset + length) {
            val x = chunk[i]
            val y = x - xPrev + coef * yPrev
            chunk[i] = y
            xPrev = x
            yPrev = y
        }
        prevX = xPrev
        prevY = yPrev
    }
}

/**
 * Stateful streaming soft-knee AGC for live 16 kHz microphone chunks.
 * Lifts very quiet nighttime whispers (-52..-35 dBFS) cleanly toward -14 dBFS
 * (up to +30 dB boost) with a transparent soft-knee limiter, while relaxing
 * gently during pure room silence (below -60 dBFS) so the noise floor isn't pumped.
 */
class StreamingWhisperAGC(
    var enabled: Boolean = true,
    targetDb: Double = -14.0,
    noiseFloorDb: Double = -60.0,
    maxBoostDb: Double = 30.0,
    private val attack: Double = 0.45,
    private val release: Double = 0.24,
    private val ceiling: Float = 0.96f,
) {
    private val targetRms = AudioEnhancer.dbToGain(targetDb)
    private val noiseFloorRms = AudioEnhancer.dbToGain(noiseFloorDb)
    private val maxGain = AudioEnhancer.dbToGain(maxBoostDb)
    private val dcBlocker = DcBlocker()
    var currentGain: Double = 1.0
        private set

    fun reset() {
        currentGain = 1.0
        dcBlocker.reset()
    }

    /**
     * Processes [length] samples of [chunk] starting at [offset] in-place.
     */
    fun processInPlace(chunk: FloatArray, length: Int = chunk.size, offset: Int = 0) {
        if (!enabled || length <= 0) return
        dcBlocker.processInPlace(chunk, length, offset)
        val rms = AudioEnhancer.rms(chunk, length, offset)
        val desiredGain = if (rms >= noiseFloorRms) {
            min(maxGain, max(1.0, targetRms / max(rms, 1e-9)))
        } else {
            // Gently relax toward neutral gain during pure silence so room floor isn't pumped.
            max(1.0, currentGain * 0.92)
        }
        val coeff = if (desiredGain < currentGain) attack else release
        val prevGain = currentGain
        val nextGain = prevGain + coeff * (desiredGain - prevGain)
        currentGain = nextGain

        val invN = if (length > 1) 1.0 / (length - 1) else 0.0
        for (i in 0 until length) {
            val g = (prevGain + (nextGain - prevGain) * (i * invN)).toFloat()
            val idx = offset + i
            chunk[idx] = AudioEnhancer.softLimit(chunk[idx] * g, ceiling)
        }
    }
}

/**
 * Lightweight adaptive energy-based VAD for voice typing endpointing.
 * Tracks whether speech has started (including very quiet nighttime whispers down
 * to ~-54 dBFS in a quiet room) and how much trailing silence has elapsed since
 * the last speech frame so the IME can auto-commit after a natural pause.
 */
class VoiceActivityTracker(
    private val speechThresholdDb: Double = -54.0,
    private val minSpeechMsToArmAutoStop: Long = 240L,
    private val trailingSilenceAutoStopMs: Long = 2200L,
    private val initialSilenceTimeoutMs: Long = 9000L,
) {
    data class VadSnapshot(
        val isSpeaking: Boolean,
        val hasHeardSpeech: Boolean,
        val trailingSilenceMs: Long,
        val totalElapsedMs: Long,
        val shouldAutoStop: Boolean,
        val timedOutWithoutSpeech: Boolean,
    )

    private var adaptiveNoiseDb: Double = -64.0
    private var speechMs: Long = 0L
    private var trailingSilenceMs: Long = 0L
    private var totalElapsedMs: Long = 0L
    private var hasHeardSpeech: Boolean = false

    fun reset() {
        adaptiveNoiseDb = -64.0
        speechMs = 0L
        trailingSilenceMs = 0L
        totalElapsedMs = 0L
        hasHeardSpeech = false
    }

    fun update(pcm: FloatArray, length: Int = pcm.size, offset: Int = 0, sampleRate: Int = LogMelExtractor.SAMPLE_RATE): VadSnapshot {
        val db = AudioEnhancer.ampToDb(AudioEnhancer.rms(pcm, length, offset))
        return updateWithDb(db = db, length = length, sampleRate = sampleRate)
    }

    fun updateWithDb(db: Double, length: Int, sampleRate: Int = LogMelExtractor.SAMPLE_RATE): VadSnapshot {
        val chunkMs = if (length > 0) (length * 1000L) / sampleRate else 0L
        totalElapsedMs += chunkMs

        // In very quiet rooms (<-52 dBFS), a +6 dB margin above the floor detects soft whispers
        // cleanly; in noisier environments, widen the margin to +8 dB to avoid background triggers.
        val marginDb = if (adaptiveNoiseDb < -52.0) 6.0 else 8.0
        val effectiveThresholdDb = max(speechThresholdDb, adaptiveNoiseDb + marginDb)
        val isSpeaking = db >= effectiveThresholdDb

        if (isSpeaking) {
            speechMs += chunkMs
            if (speechMs >= minSpeechMsToArmAutoStop) {
                hasHeardSpeech = true
            }
            trailingSilenceMs = 0L
        } else {
            // Slowly adapt noise floor downward or gently upward during quiet frames.
            if (db < effectiveThresholdDb - 2.0) {
                adaptiveNoiseDb = adaptiveNoiseDb * 0.92 + db.coerceIn(-75.0, -38.0) * 0.08
            }
            if (hasHeardSpeech) {
                trailingSilenceMs += chunkMs
            }
        }

        return VadSnapshot(
            isSpeaking = isSpeaking,
            hasHeardSpeech = hasHeardSpeech,
            trailingSilenceMs = trailingSilenceMs,
            totalElapsedMs = totalElapsedMs,
            shouldAutoStop = hasHeardSpeech && trailingSilenceMs >= trailingSilenceAutoStopMs,
            timedOutWithoutSpeech = !hasHeardSpeech && totalElapsedMs >= initialSilenceTimeoutMs,
        )
    }
}
