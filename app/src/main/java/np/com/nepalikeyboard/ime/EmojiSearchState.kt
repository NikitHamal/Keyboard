package np.com.nepalikeyboard.ime

import np.com.nepalikeyboard.engine.unicode.Graphemes
import np.com.nepalikeyboard.keyboard.KeyDef
import np.com.nepalikeyboard.keyboard.KeyKind

/**
 * Pure key-routing reducer for inline emoji search.
 *
 * Shared by [KeyboardController] and [np.com.nepalikeyboard.settings.SandboxController]
 * so both IME and typing sandbox handle search keystrokes identically without
 * touching `InputConnection` or the host editor buffer.
 */
internal object EmojiSearchRouter {

    enum class Outcome {
        /** Keystroke was not consumed by emoji search; dispatch normally. */
        PASS_THROUGH,

        /** Keystroke updated [query] or was safely swallowed (e.g. Backspace on empty query). */
        CONSUMED,

        /** Enter exited inline search mode back to the full emoji panel. */
        EXIT_SEARCH,
    }

    data class StepResult(
        val outcome: Outcome,
        val query: String,
        val consumeTransientShift: Boolean = false,
    )

    fun isActive(panel: ImePanel, emojiSearchActive: Boolean): Boolean =
        panel == ImePanel.EMOJI && emojiSearchActive

    fun onKeyPressed(
        panel: ImePanel,
        emojiSearchActive: Boolean,
        query: String,
        key: KeyDef,
    ): StepResult {
        if (!isActive(panel, emojiSearchActive)) {
            return StepResult(Outcome.PASS_THROUGH, query)
        }
        return when (key.kind) {
            KeyKind.BACKSPACE -> StepResult(Outcome.CONSUMED, backspace(query))
            else -> StepResult(Outcome.PASS_THROUGH, query)
        }
    }

    fun onKeyReleased(
        panel: ImePanel,
        emojiSearchActive: Boolean,
        query: String,
        key: KeyDef,
    ): StepResult {
        if (!isActive(panel, emojiSearchActive)) {
            return StepResult(Outcome.PASS_THROUGH, query)
        }
        return when (key.kind) {
            KeyKind.CHARACTER -> StepResult(
                outcome = Outcome.CONSUMED,
                query = append(query, key.output),
                consumeTransientShift = true,
            )

            KeyKind.COMMA, KeyKind.PERIOD -> StepResult(
                outcome = Outcome.CONSUMED,
                query = append(query, key.output),
            )

            KeyKind.SPACE -> StepResult(
                outcome = Outcome.CONSUMED,
                query = append(query, " "),
            )

            KeyKind.ENTER -> StepResult(
                outcome = Outcome.EXIT_SEARCH,
                query = query,
            )

            else -> StepResult(Outcome.PASS_THROUGH, query)
        }
    }

    fun onKeyLongPressed(
        panel: ImePanel,
        emojiSearchActive: Boolean,
        query: String,
        option: String?,
    ): StepResult {
        if (!isActive(panel, emojiSearchActive) || option == null) {
            return StepResult(Outcome.PASS_THROUGH, query)
        }
        return StepResult(
            outcome = Outcome.CONSUMED,
            query = append(query, option),
            consumeTransientShift = true,
        )
    }

    fun onSwipeDelete(
        panel: ImePanel,
        emojiSearchActive: Boolean,
        query: String,
        words: Int,
    ): StepResult {
        if (!isActive(panel, emojiSearchActive)) {
            return StepResult(Outcome.PASS_THROUGH, query)
        }
        if (words <= 0 || query.isEmpty()) {
            return StepResult(Outcome.CONSUMED, query)
        }
        var current = query
        var remaining = words
        while (remaining > 0 && current.isNotEmpty()) {
            val boundary = Graphemes.prevWordBoundary(current, current.length)
            val target = if (boundary >= current.length) current.length - 1 else boundary
            if (target < 0) break
            current = current.substring(0, target)
            remaining--
        }
        return StepResult(Outcome.CONSUMED, current)
    }

    fun append(query: String, text: String): String {
        if (text.isEmpty()) return query
        if (query.length >= MAX_QUERY_LENGTH) return query
        val remaining = MAX_QUERY_LENGTH - query.length
        return if (text.length <= remaining) query + text else query + text.substring(0, remaining)
    }

    fun backspace(query: String): String {
        if (query.isEmpty()) return query
        val boundary = Graphemes.prevBoundary(query, query.length)
        val target = if (boundary >= query.length) query.length - 1 else boundary
        return if (target <= 0) "" else query.substring(0, target)
    }

    internal const val MAX_QUERY_LENGTH = 64
}
