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
    private val recognizerProvider: () -> HandwritingRecognizer = { FallbackHandwritingRecognizer() },
    private val onStateChanged: (HandwritingState) -> Unit,
    private val onCandidatesRecognized: (List<String>) -> Unit,
) {
    private var state = HandwritingState()
    private var strokes: List<InkStroke> = emptyList()
    private var recognizeJob: Job? = null
    private var activeRecognizer: HandwritingRecognizer? = null

    val currentState: HandwritingState get() = state
    val hasStrokes: Boolean get() = strokes.isNotEmpty()

    /** Activates the handwriting panel immediately in READY state with zero network calls. */
    fun activate() {
        activeRecognizer = recognizerProvider()
        emit(
            state.copy(
                status = HandwritingStatus.READY,
                errorCode = null,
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
                status = if (state.status == HandwritingStatus.RECOGNIZING || state.status == HandwritingStatus.ERROR) {
                    HandwritingStatus.READY
                } else {
                    state.status
                },
                errorCode = null,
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
        strokes = emptyList()
        activeRecognizer = null
        emit(
            state.copy(
                status = HandwritingStatus.IDLE,
                errorCode = null,
                strokeCount = 0,
                clearToken = state.clearToken + 1,
            ),
        )
    }

    private fun scheduleRecognition(snapshot: List<InkStroke>) {
        val recognizer = activeRecognizer ?: recognizerProvider().also { activeRecognizer = it }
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
    }
}
