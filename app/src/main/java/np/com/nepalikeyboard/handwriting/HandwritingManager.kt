package np.com.nepalikeyboard.handwriting

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import np.com.nepalikeyboard.ime.HandwritingErrorCode
import np.com.nepalikeyboard.ime.HandwritingState
import np.com.nepalikeyboard.ime.HandwritingStatus
import np.com.nepalikeyboard.util.KeyboardLog

/**
 * Main-thread-confined coordinator for the Devanagari handwriting panel.
 *
 * Debounces touch-stroke updates, runs offline recognition on [Dispatchers.Default],
 * and publishes top-5 Devanagari candidates back to `KeyboardController` -> `SuggestionStrip`.
 */
internal class HandwritingManager(
    private val scope: CoroutineScope,
    private val isModelReady: () -> Boolean,
    private val loadOnnxRecognizer: () -> HandwritingRecognizer?,
    private val onStateChanged: (HandwritingState) -> Unit,
    private val onCandidatesRecognized: (List<String>) -> Unit,
) {
    private var state = HandwritingState()
    private var strokes: List<InkStroke> = emptyList()
    private var recognizeJob: Job? = null
    private var loadJob: Job? = null
    private var activeRecognizer: HandwritingRecognizer? = null
    private val fallbackRecognizer = FallbackHandwritingRecognizer()

    val currentState: HandwritingState get() = state
    val hasStrokes: Boolean get() = strokes.isNotEmpty()

    /** Activates the handwriting panel, loading the cached ONNX model if available. */
    fun activate(downloadActive: Boolean, downloadProgress: Float, downloadedMb: Int, totalMb: Int) {
        if (isModelReady()) {
            loadOnnxModel()
        } else if (downloadActive) {
            showDownloading(downloadProgress, downloadedMb, totalMb)
        } else if (state.usingBasicMode) {
            activeRecognizer = fallbackRecognizer
            emit(
                state.copy(
                    status = HandwritingStatus.READY,
                    errorCode = null,
                    usingBasicMode = true,
                ),
            )
        } else {
            emit(
                state.copy(
                    status = HandwritingStatus.MODEL_NOT_DOWNLOADED,
                    errorCode = null,
                    usingBasicMode = false,
                    downloadedMb = downloadedMb,
                    totalMb = totalMb,
                    downloadProgress = downloadProgress,
                ),
            )
        }
    }

    /** Switches to the built-in pure-Kotlin stroke matcher without waiting for a download. */
    fun activateBasicMode() {
        loadJob?.cancel()
        loadJob = null
        activeRecognizer = fallbackRecognizer
        emit(
            state.copy(
                status = HandwritingStatus.READY,
                errorCode = null,
                usingBasicMode = true,
            ),
        )
    }

    /** Loads the downloaded ONNX recognizer off the main thread. */
    fun loadOnnxModel() {
        loadJob?.cancel()
        emit(
            state.copy(
                status = HandwritingStatus.LOADING_MODEL,
                errorCode = null,
                usingBasicMode = false,
            ),
        )
        loadJob = scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                loadOnnxRecognizer()
            }
            if (loaded != null) {
                activeRecognizer = loaded
                emit(
                    state.copy(
                        status = HandwritingStatus.READY,
                        errorCode = null,
                        usingBasicMode = false,
                    ),
                )
                if (strokes.isNotEmpty()) {
                    scheduleRecognition(strokes)
                }
            } else {
                // Gracefully fall back to basic mode if ONNX load failed, or report error.
                emit(
                    state.copy(
                        status = HandwritingStatus.ERROR,
                        errorCode = HandwritingErrorCode.MODEL_LOAD_FAILED,
                        usingBasicMode = false,
                    ),
                )
            }
        }
    }

    fun showDownloading(progress: Float, downloadedMb: Int, totalMb: Int) {
        emit(
            state.copy(
                status = HandwritingStatus.DOWNLOADING_MODEL,
                downloadProgress = progress.coerceIn(0f, 1f),
                downloadedMb = downloadedMb,
                totalMb = totalMb,
                errorCode = null,
            ),
        )
    }

    fun showModelNotDownloaded(downloadedMb: Int = 0, totalMb: Int = DEFAULT_TOTAL_MB) {
        emit(
            state.copy(
                status = HandwritingStatus.MODEL_NOT_DOWNLOADED,
                downloadProgress = 0f,
                downloadedMb = downloadedMb,
                totalMb = totalMb,
                errorCode = null,
                usingBasicMode = false,
            ),
        )
    }

    fun showError(errorCode: HandwritingErrorCode) {
        emit(
            state.copy(
                status = HandwritingStatus.ERROR,
                errorCode = errorCode,
            ),
        )
    }

    /** Called when the user finishes a stroke on the canvas. */
    fun onStrokesChanged(nextStrokes: List<InkStroke>) {
        strokes = nextStrokes
        if (nextStrokes.isEmpty()) {
            recognizeJob?.cancel()
            recognizeJob = null
            emit(
                state.copy(
                    status = if (state.status == HandwritingStatus.RECOGNIZING) HandwritingStatus.READY else state.status,
                    strokeCount = 0,
                ),
            )
            onCandidatesRecognized(emptyList())
            return
        }
        emit(state.copy(strokeCount = nextStrokes.size))
        scheduleRecognition(nextStrokes)
    }

    /** Removes the most recent stroke and triggers re-recognition of remaining strokes. */
    fun undoLastStroke() {
        if (strokes.isEmpty()) return
        val updated = strokes.dropLast(1)
        strokes = updated
        emit(
            state.copy(
                strokeCount = updated.size,
                undoToken = state.undoToken + 1,
            ),
        )
        if (updated.isEmpty()) {
            recognizeJob?.cancel()
            recognizeJob = null
            if (state.status == HandwritingStatus.RECOGNIZING) {
                emit(state.copy(status = HandwritingStatus.READY))
            }
            onCandidatesRecognized(emptyList())
        } else {
            scheduleRecognition(updated)
        }
    }

    /** Clears all strokes from the canvas and resets candidates. */
    fun clearCanvas() {
        recognizeJob?.cancel()
        recognizeJob = null
        strokes = emptyList()
        emit(
            state.copy(
                status = if (state.status == HandwritingStatus.RECOGNIZING) HandwritingStatus.READY else state.status,
                strokeCount = 0,
                clearToken = state.clearToken + 1,
            ),
        )
        onCandidatesRecognized(emptyList())
    }

    /** Deactivates the session (when panel closes or keyboard hides). */
    fun deactivate() {
        recognizeJob?.cancel()
        recognizeJob = null
        loadJob?.cancel()
        loadJob = null
        strokes = emptyList()
        activeRecognizer = null
        emit(
            state.copy(
                status = HandwritingStatus.IDLE,
                strokeCount = 0,
                clearToken = state.clearToken + 1,
            ),
        )
    }

    private fun scheduleRecognition(snapshot: List<InkStroke>) {
        val recognizer = activeRecognizer ?: if (state.usingBasicMode) fallbackRecognizer else return
        recognizeJob?.cancel()
        emit(state.copy(status = HandwritingStatus.RECOGNIZING))
        recognizeJob = scope.launch {
            delay(RECOGNIZE_DEBOUNCE_MS)
            val results = withContext(Dispatchers.Default) {
                try {
                    recognizer.recognize(snapshot, MAX_CANDIDATES)
                } catch (error: Throwable) {
                    KeyboardLog.w("Handwriting recognition failed: ${error.message}")
                    emptyList()
                }
            }
            if (strokes === snapshot) {
                emit(state.copy(status = HandwritingStatus.READY))
                onCandidatesRecognized(results)
            }
        }
    }

    private fun emit(next: HandwritingState) {
        if (next != state) {
            state = next
            onStateChanged(next)
        }
    }

    companion object {
        const val MAX_CANDIDATES = 5
        private const val RECOGNIZE_DEBOUNCE_MS = 90L
        private const val DEFAULT_TOTAL_MB = 4
    }
}
