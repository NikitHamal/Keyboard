package np.com.nepalikeyboard.asr

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import np.com.nepalikeyboard.ime.VoiceEnglishRevert
import np.com.nepalikeyboard.ime.VoiceErrorCode
import np.com.nepalikeyboard.ime.VoiceStatus
import np.com.nepalikeyboard.ime.VoiceTypingState
import np.com.nepalikeyboard.util.KeyboardLog
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal interface VoiceStreamingSession : AutoCloseable {
    fun feedPcm(pcm: FloatArray, length: Int = pcm.size, offset: Int = 0): StreamChunkResult
    fun finalizeUtterance(): StreamChunkResult = finish()
    fun finish(): StreamChunkResult
}

internal interface VoiceStreamingEngine {
    val hasAedRescorer: Boolean get() = false
    fun openStreamingSession(enableWhisperAgc: Boolean = true): VoiceStreamingSession
    fun openStreamingSession(
        enableWhisperAgc: Boolean = true,
        isEnglishKeepEnabled: () -> Boolean,
    ): VoiceStreamingSession = openStreamingSession(enableWhisperAgc)
}

/**
 * Coordinates on-device Shrota Swara voice typing:
 *
 * - Captures 16 kHz mono PCM16 on [VoiceAudioRecorder]'s urgent-audio thread;
 * - Serializes AudioRecord startup and teardown on a dedicated audio lifecycle executor;
 * - Buffers chunks through a bounded non-blocking [Channel] so audio capture never stalls;
 * - Runs VAD endpointing and ONNX Runtime streaming inference sequentially on [inferDispatcher];
 * - Publishes immutable [VoiceTypingState] updates and final transcripts on the caller's main-thread [scope].
 */
internal class VoiceTypingManager(
    private val scope: CoroutineScope,
    private val loadEngine: suspend () -> ShrotaAsrEngine?,
    private val onStateChanged: (VoiceTypingState) -> Unit,
    private val onFinalTranscript: (String) -> Unit,
    private val recorderFactory: (() -> VoiceAudioCapture)? = null,
    private val inferenceDispatcher: CoroutineDispatcher? = null,
    private val loadStreamingEngine: (suspend () -> VoiceStreamingEngine?)? = null,
    private val isAedReady: () -> Boolean = { false },
    private val isEnglishKeepEnabled: () -> Boolean = { true },
    private val englishKeepPostprocessor: AsrEnglishKeepPostprocessor = AsrEnglishKeepPostprocessor.DEFAULT,
    private val englishKeepPostprocessorProvider: () -> AsrEnglishKeepPostprocessor = { englishKeepPostprocessor },
    private val onFinalTranscriptWithOriginal: ((text: String, originalDevanagariText: String, englishKeepCount: Int) -> Unit)? = null,
    private val onSessionStarted: () -> Unit = {},
    private val onSessionEnded: () -> Unit = {},
) {
    private sealed interface LoopEvent {
        class Audio(
            val pcm: FloatArray,
            val length: Int,
            val meterLevel: Float,
            val db: Double,
        ) : LoopEvent

        class FlushUtterance(
            val trailingPunctuation: String?,
        ) : LoopEvent
    }

    private val ownedExecutor: ExecutorService? = if (inferenceDispatcher == null) {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "shrota-asr-infer").apply { isDaemon = true }
        }
    } else {
        null
    }

    private val ownedAudioExecutor: ExecutorService? = if (recorderFactory == null) {
        VoiceAudioRecorder.newLifecycleExecutor()
    } else {
        null
    }

    private val inferDispatcher: CoroutineDispatcher =
        inferenceDispatcher ?: ownedExecutor!!.asCoroutineDispatcher()

    private val activeRecorder = AtomicReference<VoiceAudioCapture?>(null)
    private var sessionJob: Job? = null
    private var audioChannel: Channel<LoopEvent>? = null
    private val meterLock = Any()
    private val _meterLevel = MutableStateFlow(0f)
    val meterLevel: StateFlow<Float> = _meterLevel.asStateFlow()
    @Volatile
    private var currentState: VoiceTypingState = VoiceTypingState()
    private val generation = AtomicLong(0L)

    val state: VoiceTypingState get() = currentState

    fun start(systemFallbackAvailable: Boolean) {
        val previousJob = sessionJob
        stopInternal(commitFinal = false, nextStatus = VoiceStatus.LOADING_MODEL, systemFallbackAvailable = systemFallbackAvailable)
        val runGen = generation.incrementAndGet()
        val channel = Channel<LoopEvent>(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        audioChannel = channel

        emit(
            VoiceTypingState(
                status = VoiceStatus.LOADING_MODEL,
                partialText = "",
                isSpeaking = false,
                errorCode = null,
                systemFallbackAvailable = systemFallbackAvailable,
                aedRescorerReady = isAedReady(),
                keepEnglishEnabled = isEnglishKeepEnabled(),
                lastEnglishRevert = null,
            ),
        )

        sessionJob = scope.launch {
            // Wait for any previous session's finally block to release its native ONNX tensors
            // before loading/opening a fresh session on Retry.
            if (previousJob != null) {
                runCatching { previousJob.join() }
            }
            if (!isActive || runGen != generation.get()) return@launch

            val engine = try {
                withContext(inferDispatcher) { resolveStreamingEngine() }
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                KeyboardLog.e("Shrota Swara load failed", error)
                null
            }
            if (!isActive || runGen != generation.get()) return@launch

            if (engine == null) {
                emit(
                    currentState.copy(
                        status = VoiceStatus.ERROR,
                        isSpeaking = false,
                        errorCode = VoiceErrorCode.MODEL_UNAVAILABLE,
                        aedRescorerReady = isAedReady(),
                    ),
                )
                return@launch
            }

            onSessionStarted()
            try {
                val recorder = createRecorder()
                activeRecorder.getAndSet(recorder)?.stop()
                val started = recorder.start(
                    object : VoiceAudioCapture.Listener {
                        override fun onAudioChunk(pcm: FloatArray, length: Int, meterLevel: Float, db: Double) {
                            // Copy slice so the audio thread can immediately reuse its read buffer.
                            val copy = pcm.copyOf(length)
                            channel.trySend(LoopEvent.Audio(copy, length, meterLevel, db))
                        }

                        override fun onError(errorCode: VoiceErrorCode, detail: String?, cause: Throwable?) {
                            KeyboardLog.w("VoiceAudioRecorder error: $errorCode${detail?.let { " ($it)" } ?: ""}")
                            scope.launch {
                                if (runGen != generation.get()) return@launch
                                stopInternal(commitFinal = false, nextStatus = VoiceStatus.ERROR, systemFallbackAvailable = systemFallbackAvailable)
                                emit(
                                    currentState.copy(
                                        status = VoiceStatus.ERROR,
                                        isSpeaking = false,
                                        errorCode = errorCode,
                                    ),
                                )
                            }
                        }
                    },
                )

                if (!started) {
                    activeRecorder.compareAndSet(recorder, null)
                    return@launch
                }

                resetMeterLevel()
                emit(
                    currentState.copy(
                        status = VoiceStatus.LISTENING,
                        isSpeaking = false,
                        errorCode = null,
                        aedRescorerReady = engine.hasAedRescorer || isAedReady(),
                    ),
                )

                withContext(inferDispatcher) {
                    runStreamingLoop(engine, channel, runGen)
                }
            } finally {
                onSessionEnded()
            }
        }
    }

    /**
     * Flushes the current partial utterance on the inference loop (optionally appending
     * [trailingPunctuation] such as `।`, `,`, `?`, or `\n`) and keeps listening for
     * subsequent sentences without stopping the microphone.
     */
    fun flushCurrentUtterance(trailingPunctuation: String? = null) {
        if (currentState.status == VoiceStatus.LISTENING) {
            audioChannel?.trySend(LoopEvent.FlushUtterance(trailingPunctuation))
        }
    }

    /**
     * Updates whether post-ASR English-keep restoration is active for the VoicePanel chip.
     */
    fun setKeepEnglishEnabled(enabled: Boolean) {
        if (currentState.keepEnglishEnabled != enabled) {
            emit(currentState.copy(keepEnglishEnabled = enabled))
        }
    }

    /**
     * Updates or clears the inline revert chip metadata shown in the VoicePanel.
     */
    fun setLastEnglishRevert(revert: VoiceEnglishRevert?) {
        if (currentState.lastEnglishRevert != revert) {
            emit(currentState.copy(lastEnglishRevert = revert))
        }
    }

    /**
     * Stops microphone capture, flushes any remaining buffered audio through the final
     * streaming chunk, runs CTC beam search + AED rescoring, and delivers the final
     * transcript via [onFinalTranscript].
     */
    fun stopAndCommit() {
        val runGen = generation.get()
        activeRecorder.getAndSet(null)?.stop()
        audioChannel?.close()
        if (currentState.status == VoiceStatus.LISTENING) {
            emit(currentState.copy(status = VoiceStatus.PROCESSING, isSpeaking = false))
        } else if (currentState.status != VoiceStatus.PROCESSING && currentState.partialText.isNotBlank()) {
            val devaText = SpokenPunctuationMapper.apply(currentState.partialText.trim())
            val keep = if (isEnglishKeepEnabled() && devaText.isNotEmpty()) {
                englishKeepPostprocessorProvider().apply(devaText)
            } else {
                null
            }
            val text = keep?.text ?: devaText
            if (runGen == generation.get()) {
                emit(currentState.copy(status = VoiceStatus.IDLE, partialText = "", isSpeaking = false))
                if (text.isNotEmpty()) {
                    deliverTranscript(text, devaText, keep?.replacementCount ?: 0)
                }
            }
        }
    }

    /**
     * Immediately aborts recording and discards any uncommitted partial transcript.
     */
    fun cancel() {
        stopInternal(commitFinal = false, nextStatus = VoiceStatus.IDLE, systemFallbackAvailable = currentState.systemFallbackAvailable)
    }

    fun showPermissionRequired(
        systemFallbackAvailable: Boolean,
        permanentlyDenied: Boolean = false,
    ) {
        stopInternal(commitFinal = false, nextStatus = VoiceStatus.PERMISSION_REQUIRED, systemFallbackAvailable = systemFallbackAvailable)
        if (permanentlyDenied) {
            emit(currentState.copy(permissionPermanentlyDenied = true))
        }
    }

    fun showModelNotDownloaded(systemFallbackAvailable: Boolean) {
        stopInternal(commitFinal = false, nextStatus = VoiceStatus.MODEL_NOT_DOWNLOADED, systemFallbackAvailable = systemFallbackAvailable)
    }

    fun showDownloadingModel(
        progress: Float,
        downloadedMb: Int,
        totalMb: Int,
        systemFallbackAvailable: Boolean,
        waitingForWifi: Boolean = false,
        waitingForNetwork: Boolean = false,
    ) {
        if (currentState.status != VoiceStatus.DOWNLOADING_MODEL) {
            stopInternal(
                commitFinal = false,
                nextStatus = VoiceStatus.DOWNLOADING_MODEL,
                systemFallbackAvailable = systemFallbackAvailable,
            )
        }
        emit(
            currentState.copy(
                status = VoiceStatus.DOWNLOADING_MODEL,
                errorCode = null,
                systemFallbackAvailable = systemFallbackAvailable,
                downloadProgress = progress.coerceIn(0f, 1f),
                downloadedMb = downloadedMb.coerceAtLeast(0),
                totalMb = totalMb.coerceAtLeast(1),
                waitingForWifi = waitingForWifi,
                waitingForNetwork = waitingForNetwork,
            ),
        )
    }

    fun showError(errorCode: VoiceErrorCode, systemFallbackAvailable: Boolean) {
        stopInternal(commitFinal = false, nextStatus = VoiceStatus.ERROR, systemFallbackAvailable = systemFallbackAvailable)
        emit(currentState.copy(status = VoiceStatus.ERROR, errorCode = errorCode))
    }

    fun clearPartialText() {
        if (currentState.partialText.isNotEmpty()) {
            emit(currentState.copy(partialText = ""))
        }
    }

    fun destroy() {
        cancel()
        ownedAudioExecutor?.shutdown()
        ownedExecutor?.shutdown()
    }

    internal fun areOwnedExecutorsShutdown(): Boolean {
        val inferShutdown = ownedExecutor?.isShutdown ?: true
        val audioShutdown = ownedAudioExecutor?.isShutdown ?: true
        return inferShutdown && audioShutdown
    }

    private fun createRecorder(): VoiceAudioCapture {
        val customFactory = recorderFactory
        if (customFactory != null) return customFactory()
        return VoiceAudioRecorder(lifecycleExecutor = ownedAudioExecutor!!)
    }

    private suspend fun resolveStreamingEngine(): VoiceStreamingEngine? {
        val customLoader = loadStreamingEngine
        if (customLoader != null) return customLoader()
        val engine = loadEngine() ?: return null
        return ShrotaStreamingEngineAdapter(engine)
    }

    private suspend fun runStreamingLoop(
        engine: VoiceStreamingEngine,
        channel: Channel<LoopEvent>,
        runGen: Long,
    ) {
        val vad = VoiceActivityTracker()
        var streamSession: VoiceStreamingSession? = null
        var lastPartial = ""
        var lastSpeaking = false
        var timedOutSilent = false
        val uiSeq = AtomicLong(0L)
        val lastAppliedUiSeq = AtomicLong(0L)

        try {
            streamSession = engine.openStreamingSession(
                enableWhisperAgc = true,
                isEnglishKeepEnabled = isEnglishKeepEnabled,
            )

            for (event in channel) {
                if (runGen != generation.get()) break
                when (event) {
                    is LoopEvent.FlushUtterance -> {
                        val finalized = applyEnglishKeepIfNeeded(streamSession.finalizeUtterance())
                        if (runGen != generation.get()) break
                        val baseText = finalized.text.trimEnd(' ', '\t').trimStart(' ', '\t')
                        val baseDeva = finalized.originalDevanagariText.trimEnd(' ', '\t').trimStart(' ', '\t')
                        val punct = event.trailingPunctuation
                        val combined = appendTrailingPunct(baseText, punct)
                        val combinedDeva = appendTrailingPunct(baseDeva, punct)
                        vad.reset()
                        lastPartial = ""
                        lastSpeaking = false
                        resetMeterLevel()
                        val seq = uiSeq.incrementAndGet()
                        scope.launch {
                            if (runGen != generation.get()) return@launch
                            advanceMonotonic(lastAppliedUiSeq, seq)
                            emit(
                                currentState.copy(
                                    status = VoiceStatus.LISTENING,
                                    partialText = "",
                                    isSpeaking = false,
                                    errorCode = null,
                                ),
                            )
                            if (combined.isNotEmpty()) {
                                deliverTranscript(combined, combinedDeva, finalized.englishKeepCount)
                            }
                        }.join()
                    }

                    is LoopEvent.Audio -> {
                        val vadSnap = if (event.db.isNaN()) {
                            vad.update(event.pcm, event.length)
                        } else {
                            vad.updateWithDb(event.db, event.length)
                        }
                        val result = applyEnglishKeepIfNeeded(streamSession.feedPcm(event.pcm, event.length))
                        if (runGen != generation.get()) break

                        updateMeterLevel(runGen, event.meterLevel)

                        val textChanged = result.text != lastPartial
                        val speakingChanged = vadSnap.isSpeaking != lastSpeaking
                        if (textChanged) lastPartial = result.text
                        if (speakingChanged) lastSpeaking = vadSnap.isSpeaking

                        if (textChanged || speakingChanged) {
                            val partialSnapshot = lastPartial
                            val speakingSnapshot = lastSpeaking
                            val seq = uiSeq.incrementAndGet()
                            scope.launch {
                                if (runGen != generation.get()) return@launch
                                if (currentState.status != VoiceStatus.LISTENING) return@launch
                                if (!advanceMonotonic(lastAppliedUiSeq, seq)) return@launch
                                val next = currentState.copy(
                                    status = VoiceStatus.LISTENING,
                                    partialText = partialSnapshot,
                                    isSpeaking = speakingSnapshot,
                                    errorCode = null,
                                )
                                if (next != currentState) {
                                    emit(next)
                                }
                            }
                        }

                        if (vadSnap.shouldAutoStop && lastPartial.isNotBlank()) {
                            // Continuous multi-sentence commit: finalize this utterance with
                            // CTC beam search + AED rescoring + spoken punctuation and keep listening.
                            val finalized = applyEnglishKeepIfNeeded(
                                runCatching {
                                    streamSession.finalizeUtterance()
                                }.getOrElse { error ->
                                    if (error is CancellationException) throw error
                                    KeyboardLog.w("Shrota Swara auto-stop finalize failed; keeping partial: ${error.message}")
                                    StreamChunkResult(SpokenPunctuationMapper.apply(lastPartial), false, 0.0, 0L)
                                },
                            )
                            if (runGen != generation.get()) break
                            val committed = finalized.text.trimEnd(' ', '\t').trimStart(' ', '\t')
                            val committedDeva = finalized.originalDevanagariText.trimEnd(' ', '\t').trimStart(' ', '\t')
                            vad.reset()
                            lastPartial = ""
                            lastSpeaking = false
                            resetMeterLevel()
                            val flushSeq = uiSeq.incrementAndGet()
                            scope.launch {
                                if (runGen != generation.get()) return@launch
                                advanceMonotonic(lastAppliedUiSeq, flushSeq)
                                emit(
                                    currentState.copy(
                                        status = VoiceStatus.LISTENING,
                                        partialText = "",
                                        isSpeaking = false,
                                        errorCode = null,
                                    ),
                                )
                                if (committed.isNotEmpty()) {
                                    deliverTranscript(committed, committedDeva, finalized.englishKeepCount)
                                }
                            }.join()
                            continue
                        }
                        if (vadSnap.timedOutWithoutSpeech && lastPartial.isBlank()) {
                            timedOutSilent = true
                            break
                        }
                    }
                }
            }

            // Stop microphone before flushing the final chunk.
            activeRecorder.getAndSet(null)?.stop()

            if (runGen != generation.get()) return

            if (timedOutSilent && lastPartial.isBlank()) {
                emitOnScope(runGen) { current ->
                    current.copy(
                        status = VoiceStatus.IDLE,
                        partialText = "",
                        isSpeaking = false,
                        errorCode = null,
                        silenceTimedOut = true,
                    )
                }
                return
            }

            emitOnScope(runGen) { current ->
                current.copy(
                    status = VoiceStatus.PROCESSING,
                    isSpeaking = false,
                )
            }
            val finalResult = applyEnglishKeepIfNeeded(
                runCatching {
                    streamSession.finish()
                }.getOrElse { error ->
                    if (error is CancellationException) throw error
                    if (lastPartial.isNotBlank()) {
                        KeyboardLog.w("Shrota Swara finish failed; keeping partial: ${error.message}")
                        StreamChunkResult(SpokenPunctuationMapper.apply(lastPartial), false, 0.0, 0L)
                    } else {
                        throw error
                    }
                },
            )
            if (runGen != generation.get()) return

            val finalText = finalResult.text.trimEnd(' ', '\t').trimStart(' ', '\t')
            val finalDeva = finalResult.originalDevanagariText.trimEnd(' ', '\t').trimStart(' ', '\t')
            scope.launch {
                if (runGen != generation.get()) return@launch
                emit(
                    currentState.copy(
                        status = VoiceStatus.IDLE,
                        partialText = "",
                        isSpeaking = false,
                        errorCode = null,
                    ),
                )
                if (finalText.isNotEmpty()) {
                    deliverTranscript(finalText, finalDeva, finalResult.englishKeepCount)
                }
            }.join()
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            if (runGen == generation.get()) {
                KeyboardLog.e("Shrota Swara streaming error", error)
                emitOnScope(runGen) { current ->
                    current.copy(
                        status = VoiceStatus.ERROR,
                        isSpeaking = false,
                        errorCode = VoiceErrorCode.RECOGNITION_FAILED,
                    )
                }
            }
        } finally {
            val sessionToClose = streamSession
            if (sessionToClose != null) {
                runCatching { sessionToClose.close() }
            }
        }
    }

    private suspend fun emitOnScope(
        runGen: Long,
        transform: (VoiceTypingState) -> VoiceTypingState,
    ) {
        scope.launch {
            if (runGen != generation.get()) return@launch
            emit(transform(currentState))
        }.join()
    }

    private fun advanceMonotonic(cursor: AtomicLong, next: Long): Boolean {
        while (true) {
            val prev = cursor.get()
            if (next <= prev) return false
            if (cursor.compareAndSet(prev, next)) return true
        }
    }

    private fun stopInternal(
        commitFinal: Boolean,
        nextStatus: VoiceStatus,
        systemFallbackAvailable: Boolean,
    ) {
        if (!commitFinal) {
            generation.incrementAndGet()
        }
        activeRecorder.getAndSet(null)?.stop()
        audioChannel?.close()
        audioChannel = null
        if (!commitFinal) {
            sessionJob?.cancel()
            sessionJob = null
        }
        resetMeterLevel()
        emit(
            VoiceTypingState(
                status = nextStatus,
                partialText = "",
                isSpeaking = false,
                errorCode = null,
                systemFallbackAvailable = systemFallbackAvailable,
                aedRescorerReady = isAedReady(),
                keepEnglishEnabled = isEnglishKeepEnabled(),
                lastEnglishRevert = null,
            ),
        )
    }

    private fun applyEnglishKeepIfNeeded(result: StreamChunkResult): StreamChunkResult {
        if (result.englishKeepApplied) return result
        if (!isEnglishKeepEnabled() || result.text.isBlank()) return result
        if (result.englishKeepCount > 0 || result.originalDevanagariText != result.text) return result
        val keep = englishKeepPostprocessorProvider().apply(result.text)
        if (!keep.hasReplacements) return result
        return result.copy(
            text = keep.text,
            originalDevanagariText = result.text,
            englishKeepCount = keep.replacementCount,
            englishKeepApplied = true,
        )
    }

    private fun appendTrailingPunct(baseText: String, punct: String?): String = when {
        baseText.isEmpty() && !punct.isNullOrEmpty() -> punct
        baseText.isNotEmpty() && !punct.isNullOrEmpty() -> {
            if (baseText.endsWith(punct)) baseText else "$baseText$punct"
        }
        else -> baseText
    }

    private fun deliverTranscript(text: String, originalDevanagariText: String, englishKeepCount: Int) {
        val detailCallback = onFinalTranscriptWithOriginal
        if (detailCallback != null) {
            detailCallback(text, originalDevanagariText, englishKeepCount)
        } else {
            onFinalTranscript(text)
        }
    }

    private fun updateMeterLevel(runGen: Long, level: Float) {
        val clamped = if (level.isFinite()) level.coerceIn(0f, 1f) else 0f
        synchronized(meterLock) {
            if (runGen != generation.get()) return
            if (currentState.status != VoiceStatus.LISTENING) return
            _meterLevel.value = clamped
        }
    }

    private fun resetMeterLevel() {
        synchronized(meterLock) {
            _meterLevel.value = 0f
        }
    }

    private fun emit(next: VoiceTypingState) {
        synchronized(meterLock) {
            currentState = next
            if (next.status != VoiceStatus.LISTENING) {
                _meterLevel.value = 0f
            }
        }
        onStateChanged(next)
    }

    private class ShrotaStreamingEngineAdapter(
        private val engine: ShrotaAsrEngine,
    ) : VoiceStreamingEngine {
        override val hasAedRescorer: Boolean get() = engine.hasAedRescorer

        override fun openStreamingSession(enableWhisperAgc: Boolean): VoiceStreamingSession =
            openStreamingSession(enableWhisperAgc = enableWhisperAgc, isEnglishKeepEnabled = { true })

        override fun openStreamingSession(
            enableWhisperAgc: Boolean,
            isEnglishKeepEnabled: () -> Boolean,
        ): VoiceStreamingSession {
            val session = engine.openStreamingSession(
                enableWhisperAgc = enableWhisperAgc,
                isEnglishKeepEnabled = isEnglishKeepEnabled,
            )
            return object : VoiceStreamingSession {
                override fun feedPcm(pcm: FloatArray, length: Int, offset: Int): StreamChunkResult =
                    session.feedPcm(pcm, length, offset)

                override fun finalizeUtterance(): StreamChunkResult = session.finalizeUtterance()

                override fun finish(): StreamChunkResult = session.finish()

                override fun close() = session.close()
            }
        }
    }

    companion object {
        const val SILENCE_TIMEOUT_MESSAGE = "No speech heard. Tap Speak to try again."
    }
}
