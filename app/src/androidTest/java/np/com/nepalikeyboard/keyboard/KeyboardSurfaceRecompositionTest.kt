package np.com.nepalikeyboard.keyboard

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import np.com.nepalikeyboard.data.ClipboardEntry
import np.com.nepalikeyboard.data.OneHandedSide
import np.com.nepalikeyboard.engine.Candidate
import np.com.nepalikeyboard.ime.ImePanel
import np.com.nepalikeyboard.ime.KeyboardActionSink
import np.com.nepalikeyboard.ime.KeyboardMode
import np.com.nepalikeyboard.ui.theme.LocalKeyboardTokens
import np.com.nepalikeyboard.ui.theme.defaultKeyboardTokens
import np.com.nepalikeyboard.util.EmojiCategory
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class KeyboardSurfaceRecompositionTest {

    @get:Rule
    val composeRule = createComposeRule()

    private class CountingObserver : KeyboardRecompositionObserver {
        var surfaceConstraintsCount = 0
        var keyGridCount = 0
        val keyCapCounts = mutableMapOf<Int, Int>()

        override fun onSurfaceConstraintsComposed() {
            surfaceConstraintsCount++
        }

        override fun onKeyGridComposed() {
            keyGridCount++
        }

        override fun onKeyCapComposed(key: KeyDef, pressed: Boolean, gliding: Boolean) {
            keyCapCounts[key.id] = (keyCapCounts[key.id] ?: 0) + 1
        }
    }

    private val noOpSink = object : KeyboardActionSink {
        override fun onKeyPressed(key: KeyDef) = Unit
        override fun onKeyReleased(key: KeyDef) = Unit
        override fun onKeyLongPressed(key: KeyDef, option: String?) = Unit
        override fun onKeySlid(key: KeyDef) = Unit
        override fun onCursorDrag(characters: Int) = Unit
        override fun onSwipeDelete(words: Int) = Unit
        override fun onGestureFinished() = Unit
        override fun onOpenSettings() = Unit
        override fun onHideKeyboard() = Unit
        override fun onPanelRequested(panel: ImePanel) = Unit
        override fun onEmojiQueryChanged(query: String) = Unit
        override fun onEmojiCategoryChanged(category: EmojiCategory) = Unit
        override fun onEmojiSelected(emoji: String) = Unit
        override fun onCandidateSelected(candidate: Candidate) = Unit
        override fun onClipboardEntrySelected(entry: ClipboardEntry) = Unit
        override fun onClipboardEntryRemoved(entry: ClipboardEntry) = Unit
        override fun onClipboardEntryPinned(entry: ClipboardEntry) = Unit
        override fun onClipboardCleared() = Unit
        override fun onClearEmojiRecents() = Unit
        override fun onOneHandedChanged(side: OneHandedSide) = Unit
        override fun onKeyboardHeightRequested(scale: Float) = Unit
        override fun onCycleModeRequested() = Unit
        override fun onModeSelected(mode: KeyboardMode) = Unit
        override fun onSwitchInputMethod() = Unit
        override fun onVoiceInputRequested() = Unit
    }

    private fun sampleLayout(): KeyboardLayout {
        val keyA = KeyDef(
            id = KeyDef.keyId(KeyKind.CHARACTER, "a"),
            label = "a",
            output = "a",
            kind = KeyKind.CHARACTER,
            longPress = listOf("á", "à"),
        )
        val keyB = KeyDef(
            id = KeyDef.keyId(KeyKind.CHARACTER, "b"),
            label = "b",
            output = "b",
            kind = KeyKind.CHARACTER,
        )
        val keyC = KeyDef(
            id = KeyDef.keyId(KeyKind.CHARACTER, "c"),
            label = "c",
            output = "c",
            kind = KeyKind.CHARACTER,
        )
        val backspace = KeyDef(
            id = KeyDef.keyId(KeyKind.BACKSPACE, ""),
            label = "",
            output = "",
            kind = KeyKind.BACKSPACE,
        )
        val space = KeyDef(
            id = KeyDef.keyId(KeyKind.SPACE, " "),
            label = "",
            output = " ",
            kind = KeyKind.SPACE,
            weight = 3f,
        )
        val enter = KeyDef(
            id = KeyDef.keyId(KeyKind.ENTER, "\n"),
            label = "",
            output = "\n",
            kind = KeyKind.ENTER,
        )
        return KeyboardLayout(
            id = LayoutId.ENGLISH,
            rows = listOf(
                KeyRow(listOf(keyA, keyB, keyC, backspace)),
                KeyRow(listOf(space, enter)),
            ),
        )
    }

    @Test
    fun pressedIndexMutationsRecomposeOnlyAffectedKeyCaps() {
        val layout = sampleLayout()
        val interaction = KeyboardInteractionState()
        val observer = CountingObserver()

        composeRule.setContent {
            val view = LocalView.current
            val feedback = remember(view) { KeyboardFeedback(view) }
            val tokens = remember { defaultKeyboardTokens() }
            CompositionLocalProvider(
                LocalKeyboardTokens provides tokens,
                LocalKeyboardRecompositionObserver provides observer,
            ) {
                KeyboardSurface(
                    layout = layout,
                    interaction = interaction,
                    sink = noOpSink,
                    gestureConfig = KeyboardGestureConfig.Default,
                    feedback = feedback,
                    actionLabel = "Done",
                    scriptLabel = "English",
                    modifier = Modifier.size(360.dp, 220.dp),
                )
            }
        }
        composeRule.waitForIdle()

        val keys = layout.keys
        assertEquals(1, observer.surfaceConstraintsCount)
        assertEquals(1, observer.keyGridCount)
        for (key in keys) {
            assertEquals("Initial compose count for ${key.label}", 1, observer.keyCapCounts[key.id])
        }

        // Press key 0 ("a"): only key 0 recomposes; KeyGrid and keys 1..5 skip.
        composeRule.runOnIdle { interaction.pressedIndex = 0 }
        composeRule.waitForIdle()

        assertEquals(1, observer.surfaceConstraintsCount)
        assertEquals(1, observer.keyGridCount)
        assertEquals(2, observer.keyCapCounts[keys[0].id])
        for (i in 1 until keys.size) {
            assertEquals("Unaffected key $i should skip", 1, observer.keyCapCounts[keys[i].id])
        }

        // Rollover / slide from key 0 ("a") to key 1 ("b"): only keys 0 and 1 recompose.
        composeRule.runOnIdle { interaction.pressedIndex = 1 }
        composeRule.waitForIdle()

        assertEquals(1, observer.surfaceConstraintsCount)
        assertEquals(1, observer.keyGridCount)
        assertEquals(3, observer.keyCapCounts[keys[0].id])
        assertEquals(2, observer.keyCapCounts[keys[1].id])
        for (i in 2 until keys.size) {
            assertEquals("Unaffected key $i should skip", 1, observer.keyCapCounts[keys[i].id])
        }

        // Release key 1 ("b"): only key 1 recomposes.
        composeRule.runOnIdle { interaction.pressedIndex = -1 }
        composeRule.waitForIdle()

        assertEquals(1, observer.surfaceConstraintsCount)
        assertEquals(1, observer.keyGridCount)
        assertEquals(3, observer.keyCapCounts[keys[0].id])
        assertEquals(3, observer.keyCapCounts[keys[1].id])
        for (i in 2 until keys.size) {
            assertEquals("Unaffected key $i should skip", 1, observer.keyCapCounts[keys[i].id])
        }
    }

    @Test
    fun glidingAndLongPressMutationsSkipGridAndUnaffectedKeys() {
        val layout = sampleLayout()
        val interaction = KeyboardInteractionState()
        val observer = CountingObserver()

        composeRule.setContent {
            val view = LocalView.current
            val feedback = remember(view) { KeyboardFeedback(view) }
            val tokens = remember { defaultKeyboardTokens() }
            CompositionLocalProvider(
                LocalKeyboardTokens provides tokens,
                LocalKeyboardRecompositionObserver provides observer,
            ) {
                KeyboardSurface(
                    layout = layout,
                    interaction = interaction,
                    sink = noOpSink,
                    gestureConfig = KeyboardGestureConfig.Default,
                    feedback = feedback,
                    actionLabel = "Done",
                    scriptLabel = "English",
                    modifier = Modifier.size(360.dp, 220.dp),
                )
            }
        }
        composeRule.waitForIdle()

        val keys = layout.keys
        val backspace = keys.first { it.kind == KeyKind.BACKSPACE }
        val space = keys.first { it.kind == KeyKind.SPACE }

        // Cursor gliding only recomposes SPACE.
        composeRule.runOnIdle { interaction.glidingCursor = true }
        composeRule.waitForIdle()

        assertEquals(1, observer.surfaceConstraintsCount)
        assertEquals(1, observer.keyGridCount)
        assertEquals(2, observer.keyCapCounts[space.id])
        for (key in keys) {
            if (key.id != space.id) {
                assertEquals(1, observer.keyCapCounts[key.id])
            }
        }

        // Swipe-to-delete gliding only recomposes BACKSPACE.
        composeRule.runOnIdle { interaction.glidingDelete = true }
        composeRule.waitForIdle()

        assertEquals(1, observer.surfaceConstraintsCount)
        assertEquals(1, observer.keyGridCount)
        assertEquals(2, observer.keyCapCounts[space.id])
        assertEquals(2, observer.keyCapCounts[backspace.id])
        for (key in keys) {
            if (key.id != space.id && key.id != backspace.id) {
                assertEquals(1, observer.keyCapCounts[key.id])
            }
        }

        // Long-press overlay updates do not recompose BoxWithConstraints, KeyGrid, or any KeyCap.
        composeRule.runOnIdle {
            interaction.longPressKey = keys[0]
            interaction.longPressKeyIndex = 0
            interaction.longPressOptions = keys[0].longPress
            interaction.longPressSelected = 1
        }
        composeRule.waitForIdle()

        assertEquals(1, observer.surfaceConstraintsCount)
        assertEquals(1, observer.keyGridCount)
        assertEquals(2, observer.keyCapCounts[space.id])
        assertEquals(2, observer.keyCapCounts[backspace.id])
        for (key in keys) {
            if (key.id != space.id && key.id != backspace.id) {
                assertEquals(1, observer.keyCapCounts[key.id])
            }
        }
    }
}
