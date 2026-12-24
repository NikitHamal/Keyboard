package np.com.nepalikeyboard.ime

import android.view.inputmethod.InputConnection

/**
 * Coordinates the text editing panel's sticky Select mode, composition flushing,
 * and sensitive-field clipboard guards.
 *
 * Main-thread confined and owned by [KeyboardController]. All editor mutations
 * flow through [CompositionController].
 */
internal class TextEditingSession(
    private val composer: CompositionController,
    private val inputConnection: () -> InputConnection?,
    private val isSensitive: () -> Boolean,
    private val flushComposition: () -> Unit,
    private val clearUndo: () -> Unit,
    private val performBackspace: () -> Unit,
    private val onStateChanged: () -> Unit,
    private val onEditorMutated: () -> Unit,
) {
    var selecting: Boolean = false
        private set

    /** Prepares editor state when opening the text editing panel. */
    fun onPanelOpened() {
        flushComposition()
        selecting = false
    }

    /** Resets sticky selection mode when closing the panel, switching panels, or changing editors. */
    fun resetSelectionMode(): Boolean {
        if (!selecting) return false
        selecting = false
        return true
    }

    fun toggleSelect() {
        flushComposition()
        selecting = !selecting
        onStateChanged()
    }

    fun move(direction: CursorDirection) {
        flushComposition()
        val ic = inputConnection() ?: return
        clearUndo()
        composer.moveCursorDirection(ic, direction, extendSelection = selecting)
        onStateChanged()
    }

    fun moveToLineBoundary(toStart: Boolean) {
        flushComposition()
        val ic = inputConnection() ?: return
        clearUndo()
        composer.moveCursorToLineBoundary(ic, toStart = toStart, extendSelection = selecting)
        onStateChanged()
    }

    fun selectAll() {
        flushComposition()
        val ic = inputConnection() ?: return
        clearUndo()
        composer.performSelectAll(ic)
        onStateChanged()
    }

    fun cut() {
        flushComposition()
        if (isSensitive()) return
        val ic = inputConnection() ?: return
        clearUndo()
        selecting = false
        composer.performCut(ic)
        onEditorMutated()
    }

    fun copy() {
        flushComposition()
        if (isSensitive()) return
        val ic = inputConnection() ?: return
        selecting = false
        composer.performCopy(ic)
        onStateChanged()
    }

    fun paste() {
        flushComposition()
        if (isSensitive()) return
        val ic = inputConnection() ?: return
        clearUndo()
        selecting = false
        composer.performPaste(ic)
        onEditorMutated()
    }

    fun backspace() {
        flushComposition()
        selecting = false
        performBackspace()
    }
}
