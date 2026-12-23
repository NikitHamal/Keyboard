package np.com.nepalikeyboard.asr

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import np.com.nepalikeyboard.ime.VoiceStatus
import np.com.nepalikeyboard.ime.VoiceTypingState
import np.com.nepalikeyboard.util.KeyboardLog
import java.util.concurrent.Executors

/**
 * Coordinates on-device Shrota Swara voice typing:
 *
 * - Captures 16 kHz mono PCM16 on [VoiceAudioRecorder]'s urgent-audio thread;
 * - Buffers chunks through a bounded non-blocking [Channel] so audio capture never stalls;
 * - Runs ONNX Runtime streaming inference sequentially on a dedicated single-thread dispatcher;
 * - Tracks speech/silence with [VoiceActivityTracker] for automatic pause commit;
 * - Publishes immutable [VoiceTypingState] updates on the caller's main-thread [scope].
 */
internal class VoiceTypingManager(
    private val scope: CoroutineScope,
    private val loadEngine: suspend () -> ShrotaAsrEngine?,
    private val onStateChanged: (VoiceTypingState) -> Unit,
    private val onFinalTranscript: (String) -> Unit,
    private val recorderFactory: () -> VoiceAudioCapture = { VoiceAudioRecorder() },
    private val inferenceDispatcher: CoroutineDispatcher? = null,
) {
    private data class AudioPacket(
        val pcm: FloatArray,
        val length: Int,
        val meterLevel: Float,
    )

    private val ownedExecutor = if (inferenceDispatcher == null) {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "shrota-asr-infer").apply { isDaemon = true }
        }
    } else {
        null
    }

    private val inferDispatcher: CoroutineDispatcher =
        inferenceDispatcher ?: ownedExecutor!!.asCoroutineDispatcher()

    private var activeRecorder: VoiceAudioCapture? = null
    private var sessionJob: Job? = null
    private var audioChannel: Channel<AudioPacket>? = null
    private var currentState: VoiceTypingState = VoiceTypingState()
    private var generation: Long = 0L

    val state: VoiceTypingState get() = currentState

    fun start(systemFallbackAvailable: Boolean) {
        stopInternal(commitFinal = false, nextStatus = VoiceStatus.LOADING_MODEL, systemFallbackAvailable = systemFallbackAvailable)
        val runGen = ++generation
        val channel = Channel<AudioPacket>(capacity = 48, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        audioChannel = channel

        emit(
            VoiceTypingState(
                status = VoiceStatus.LOADING_MODEL,
                partialText = "",
                meterLevel = 0f,
                isSpeaking = false,
                errorMessage = null,
                systemFallbackAvailable = systemFallbackAvailable,
            ),
        )

        sessionJob = scope.launch {
            val engine = try {
                withContext(inferDispatcher) { loadEngine() }
            } catch (error: Throwable) {
                KeyboardLog.e("Shrota Swara load failed", error)
                null
            }
            if (!isActive || runGen != generation) return@launch

            if (engine == null) {
                emit(
                    currentState.copy(
                        status = VoiceStatus.ERROR,
                        meterLevel = 0f,
                        isSpeaking = false,
                        errorMessage = "Voice model unavailable on this device",
                    ),
                )
                return@launch
            }

            val recorder = recorderFactory()
            activeRecorder = recorder
            val started = recorder.start(
                object : VoiceAudioCapture.Listener {
                    override fun onAudioChunk(pcm: FloatArray, length: Int, meterLevel: Float) {
                        // Copy slice so the audio thread can immediately reuse its read buffer.
                        val copy = pcm.copyOf(length)
                        channel.trySend(AudioPacket(copy, length, meterLevel))
                    }

                    override fun onError(message: String, cause: Throwable?) {
                        KeyboardLog.w("VoiceAudioRecorder error: $message")
                        scope.launch {
                            if (runGen != generation) return@launch
                            stopInternal(commitFinal = false, nextStatus = VoiceStatus.ERROR, systemFallbackAvailable = systemFallbackAvailable)
                            emit(
                                currentState.copy(
                                    status = VoiceStatus.ERROR,
                                    meterLevel = 0f,
                                    isSpeaking = false,
                                    errorMessage = message,
                                ),
                            )
                        }
                    }
                },
            )

            if (!started) {
                activeRecorder = null
                return@launch
            }

            emit(
                currentState.copy(
                    status = VoiceStatus.LISTENING,
                    meterLevel = 0f,
                    isSpeaking = false,
                    errorMessage = null,
                ),
            )

            runStreamingLoop(engine, channel, runGen)
        }
    }

    /**
     * Stops microphone capture, flushes any remaining buffered audio through the final
     * streaming chunk, and delivers the final transcript via [onFinalTranscript].
     */
    fun stopAndCommit() {
        val runGen = generation
        val recorder = activeRecorder
        activeRecorder = null
        recorder?.stop()
        audioChannel?.close()
        if (currentState.status == VoiceStatus.LISTENING) {
            emit(currentState.copy(status = VoiceStatus.PROCESSING, meterLevel = 0f, isSpeaking = false))
        } else if (currentState.status != VoiceStatus.PROCESSING && currentState.partialText.isNotBlank()) {
            val text = currentState.partialText.trim()
            if (runGen == generation) {
                emit(currentState.copy(status = VoiceStatus.IDLE, partialText = "", meterLevel = 0f, isSpeaking = false))
                onFinalTranscript(text)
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
                errorMessage = null,
                systemFallbackAvailable = systemFallbackAvailable,
                downloadProgress = progress.coerceIn(0f, 1f),
                downloadedMb = downloadedMb.coerceAtLeast(0),
                totalMb = totalMb.coerceAtLeast(1),
            ),
        )
    }

    fun showError(message: String, systemFallbackAvailable: Boolean) {
        stopInternal(commitFinal = false, nextStatus = VoiceStatus.ERROR, systemFallbackAvailable = systemFallbackAvailable)
        emit(currentState.copy(status = VoiceStatus.ERROR, errorMessage = message))
    }

    fun clearPartialText() {
        if (currentState.partialText.isNotEmpty()) {
            emit(currentState.copy(partialText = ""))
        }
    }

    fun destroy() {
        cancel()
        ownedExecutor?.shutdownNow()
    }

    private suspend fun runStreamingLoop(
        engine: ShrotaAsrEngine,
        channel: Channel<AudioPacket>,
        runGen: Long,
    ) {
        val vad = VoiceActivityTracker()
        var streamSession: ShrotaAsrEngine.StreamingSession? = null
        var lastPartial = ""
        var autoStopped = false
        var timedOutSilent = false

        try {
            streamSession = withContext(inferDispatcher) { engine.openStreamingSession(enableWhisperAgc = true) }

            for (packet in channel) {
                if (runGen != generation) break
                val vadSnap = vad.update(packet.pcm, packet.length)
                val result = withContext(inferDispatcher) {
                    streamSession.feedPcm(packet.pcm, packet.length)
                }
                if (runGen != generation) break

                val textChanged = result.text != lastPartial
                if (textChanged) lastPartial = result.text

                emit(
                    currentState.copy(
                        status = VoiceStatus.LISTENING,
                        partialText = lastPartial,
                        meterLevel = packet.meterLevel,
                        isSpeaking = vadSnap.isSpeaking,
                        errorMessage = null,
                    ),
                )

                if (vadSnap.shouldAutoStop && lastPartial.isNotBlank()) {
                    autoStopped = true
                    break
                }
                if (vadSnap.timedOutWithoutSpeech && lastPartial.isBlank()) {
                    timedOutSilent = true
                    break
                }
            }

            // Stop microphone before flushing the final chunk.
            val recorder = activeRecorder
            activeRecorder = null
            recorder?.stop()

            if (runGen != generation) return

            if (timedOutSilent && lastPartial.isBlank()) {
                emit(
                    currentState.copy(
                        status = VoiceStatus.IDLE,
                        partialText = "",
                        meterLevel = 0f,
                        isSpeaking = false,
                        errorMessage = SILENCE_TIMEOUT_MESSAGE,
                        silenceTimedOut = true,
                    ),
                )
                return
            }

            emit(currentState.copy(status = VoiceStatus.PROCESSING, meterLevel = 0f, isSpeaking = false))
            val finalResult = withContext(inferDispatcher) {
                streamSession.finish()
            }
            if (runGen != generation) return

            val finalText = finalResult.text.trim()
            emit(
                currentState.copy(
                    status = VoiceStatus.IDLE,
                    partialText = "",
                    meterLevel = 0f,
                    isSpeaking = false,
                    errorMessage = null,
                ),
            )
            if (finalText.isNotEmpty()) {
                onFinalTranscript(finalText)
            } else if (!autoStopped) {
                // Keep panel open in IDLE so user can tap mic again cleanly.
            }
        } catch (error: Throwable) {
            if (runGen == generation) {
                KeyboardLog.e("Shrota Swara streaming error", error)
                emit(
                    currentState.copy(
                        status = VoiceStatus.ERROR,
                        meterLevel = 0f,
                        isSpeaking = false,
                        errorMessage = error.message ?: "Voice recognition failed",
                    ),
                )
            }
        } finally {
            val sessionToClose = streamSession
            if (sessionToClose != null) {
                withContext(inferDispatcher) {
                    runCatching { sessionToClose.close() }
                }
            }
        }
    }

    private fun stopInternal(
        commitFinal: Boolean,
        nextStatus: VoiceStatus,
        systemFallbackAvailable: Boolean,
    ) {
        if (!commitFinal) {
            generation++
        }
        val recorder = activeRecorder
        activeRecorder = null
        recorder?.stop()
        audioChannel?.close()
        audioChannel = null
        if (!commitFinal) {
            sessionJob?.cancel()
            sessionJob = null
        }
        emit(
            VoiceTypingState(
                status = nextStatus,
                partialText = "",
                meterLevel = 0f,
                isSpeaking = false,
                errorMessage = null,
                systemFallbackAvailable = systemFallbackAvailable,
            ),
        )
    }

    private fun emit(next: VoiceTypingState) {
        currentState = next
        onStateChanged(next)
    }

    companion object {
        const val SILENCE_TIMEOUT_MESSAGE = "No speech heard. Tap Speak to try again."
    }
}
