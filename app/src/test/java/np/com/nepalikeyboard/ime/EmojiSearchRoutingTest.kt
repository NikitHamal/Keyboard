package np.com.nepalikeyboard.ime

import np.com.nepalikeyboard.keyboard.KeyDef
import np.com.nepalikeyboard.keyboard.KeyKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EmojiSearchRoutingTest {

    private fun charKey(output: String) = KeyDef(
        id = KeyDef.keyId(KeyKind.CHARACTER, output),
        label = output,
        output = output,
        kind = KeyKind.CHARACTER,
    )

    private fun specialKey(kind: KeyKind, output: String = "") = KeyDef(
        id = KeyDef.keyId(kind, output),
        label = output,
        output = output,
        kind = kind,
    )

    @Test
    fun inactiveSearchPassesAllKeystrokesThrough() {
        val letter = charKey("h")
        val backspace = specialKey(KeyKind.BACKSPACE)
        val space = specialKey(KeyKind.SPACE, " ")
        val enter = specialKey(KeyKind.ENTER)

        assertEquals(
            EmojiSearchRouter.Outcome.PASS_THROUGH,
            EmojiSearchRouter.onKeyReleased(ImePanel.NONE, emojiSearchActive = false, query = "", key = letter).outcome,
        )
        assertEquals(
            EmojiSearchRouter.Outcome.PASS_THROUGH,
            EmojiSearchRouter.onKeyReleased(ImePanel.EMOJI, emojiSearchActive = false, query = "", key = letter).outcome,
        )
        // Even if emojiSearchActive were stale while panel != EMOJI, routing must stay inactive.
        assertEquals(
            EmojiSearchRouter.Outcome.PASS_THROUGH,
            EmojiSearchRouter.onKeyPressed(ImePanel.NONE, emojiSearchActive = true, query = "hi", key = backspace).outcome,
        )
        assertEquals(
            EmojiSearchRouter.Outcome.PASS_THROUGH,
            EmojiSearchRouter.onKeyReleased(ImePanel.CLIPBOARD, emojiSearchActive = true, query = "hi", key = space).outcome,
        )
        assertEquals(
            EmojiSearchRouter.Outcome.PASS_THROUGH,
            EmojiSearchRouter.onKeyReleased(ImePanel.NONE, emojiSearchActive = true, query = "hi", key = enter).outcome,
        )
    }

    @Test
    fun activeSearchInterceptsCharactersSpacePunctuationAndLongPress() {
        var query = ""

        val step1 = EmojiSearchRouter.onKeyReleased(ImePanel.EMOJI, true, query, charKey("h"))
        assertEquals(EmojiSearchRouter.Outcome.CONSUMED, step1.outcome)
        assertTrue(step1.consumeTransientShift)
        query = step1.query

        val step2 = EmojiSearchRouter.onKeyReleased(ImePanel.EMOJI, true, query, charKey("e"))
        query = step2.query

        val step3 = EmojiSearchRouter.onKeyReleased(ImePanel.EMOJI, true, query, specialKey(KeyKind.SPACE, " "))
        assertEquals(EmojiSearchRouter.Outcome.CONSUMED, step3.outcome)
        query = step3.query

        val step4 = EmojiSearchRouter.onKeyReleased(ImePanel.EMOJI, true, query, specialKey(KeyKind.COMMA, ","))
        assertEquals(EmojiSearchRouter.Outcome.CONSUMED, step4.outcome)
        query = step4.query

        val step5 = EmojiSearchRouter.onKeyLongPressed(ImePanel.EMOJI, true, query, "ā")
        assertEquals(EmojiSearchRouter.Outcome.CONSUMED, step5.outcome)
        assertTrue(step5.consumeTransientShift)
        query = step5.query

        assertEquals("he ,ā", query)
    }

    @Test
    fun backspaceOnEmptyQueryIsConsumedWithoutTouchingHostEditor() {
        val backspace = specialKey(KeyKind.BACKSPACE)
        val step = EmojiSearchRouter.onKeyPressed(
            panel = ImePanel.EMOJI,
            emojiSearchActive = true,
            query = "",
            key = backspace,
        )
        assertEquals(EmojiSearchRouter.Outcome.CONSUMED, step.outcome)
        assertEquals("", step.query)
    }

    @Test
    fun backspaceDeletesOneGraphemeClusterAtATime() {
        val backspace = specialKey(KeyKind.BACKSPACE)

        // Surrogate-pair emoji is deleted atomically instead of leaving a broken half-surrogate.
        val step1 = EmojiSearchRouter.onKeyPressed(ImePanel.EMOJI, true, "hi\uD83D\uDC4D", backspace)
        assertEquals(EmojiSearchRouter.Outcome.CONSUMED, step1.outcome)
        assertEquals("hi", step1.query)

        val step2 = EmojiSearchRouter.onKeyPressed(ImePanel.EMOJI, true, step1.query, backspace)
        assertEquals(EmojiSearchRouter.Outcome.CONSUMED, step2.outcome)
        assertEquals("h", step2.query)

        val step3 = EmojiSearchRouter.onKeyPressed(ImePanel.EMOJI, true, step2.query, backspace)
        assertEquals(EmojiSearchRouter.Outcome.CONSUMED, step3.outcome)
        assertEquals("", step3.query)
    }

    @Test
    fun enterExitsSearchModeWhilePreservingQuery() {
        val enter = specialKey(KeyKind.ENTER)
        val step = EmojiSearchRouter.onKeyReleased(
            panel = ImePanel.EMOJI,
            emojiSearchActive = true,
            query = "heart",
            key = enter,
        )
        assertEquals(EmojiSearchRouter.Outcome.EXIT_SEARCH, step.outcome)
        assertEquals("heart", step.query)
    }

    @Test
    fun shiftSymbolsAndPanelKeysPassThroughDuringSearch() {
        val shift = specialKey(KeyKind.SHIFT)
        val symbols = specialKey(KeyKind.SYMBOLS)
        val emoji = specialKey(KeyKind.EMOJI)
        val layoutSwitch = specialKey(KeyKind.LAYOUT_SWITCH)

        assertEquals(
            EmojiSearchRouter.Outcome.PASS_THROUGH,
            EmojiSearchRouter.onKeyReleased(ImePanel.EMOJI, true, "love", shift).outcome,
        )
        assertEquals(
            EmojiSearchRouter.Outcome.PASS_THROUGH,
            EmojiSearchRouter.onKeyReleased(ImePanel.EMOJI, true, "love", symbols).outcome,
        )
        assertEquals(
            EmojiSearchRouter.Outcome.PASS_THROUGH,
            EmojiSearchRouter.onKeyReleased(ImePanel.EMOJI, true, "love", emoji).outcome,
        )
        assertEquals(
            EmojiSearchRouter.Outcome.PASS_THROUGH,
            EmojiSearchRouter.onKeyReleased(ImePanel.EMOJI, true, "love", layoutSwitch).outcome,
        )
        assertEquals(
            EmojiSearchRouter.Outcome.PASS_THROUGH,
            EmojiSearchRouter.onKeyLongPressed(ImePanel.EMOJI, true, "love", option = null).outcome,
        )
    }

    @Test
    fun swipeDeleteEditsSearchQueryInsteadOfHostEditor() {
        val step = EmojiSearchRouter.onSwipeDelete(
            panel = ImePanel.EMOJI,
            emojiSearchActive = true,
            query = "thumbs up",
            words = 1,
        )
        assertEquals(EmojiSearchRouter.Outcome.CONSUMED, step.outcome)
        assertEquals("thumbs ", step.query)

        val emptyStep = EmojiSearchRouter.onSwipeDelete(
            panel = ImePanel.EMOJI,
            emojiSearchActive = true,
            query = "",
            words = 2,
        )
        assertEquals(EmojiSearchRouter.Outcome.CONSUMED, emptyStep.outcome)
        assertEquals("", emptyStep.query)
    }

    @Test
    fun isActiveRequiresBothEmojiPanelAndSearchFlag() {
        assertTrue(EmojiSearchRouter.isActive(ImePanel.EMOJI, true))
        assertFalse(EmojiSearchRouter.isActive(ImePanel.EMOJI, false))
        assertFalse(EmojiSearchRouter.isActive(ImePanel.NONE, true))
        assertFalse(EmojiSearchRouter.isActive(ImePanel.VOICE, true))
    }

    @Test
    fun queryLengthIsCapped() {
        val longBase = "a".repeat(EmojiSearchRouter.MAX_QUERY_LENGTH)
        assertEquals(longBase, EmojiSearchRouter.append(longBase, "b"))
    }
}
