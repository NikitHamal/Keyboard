package np.com.nepalikeyboard.keyboard

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import np.com.nepalikeyboard.R
import np.com.nepalikeyboard.data.ClipboardEntry
import np.com.nepalikeyboard.data.OneHandedSide
import np.com.nepalikeyboard.engine.Candidate
import np.com.nepalikeyboard.ime.ImePanel
import np.com.nepalikeyboard.ime.ImeUiState
import np.com.nepalikeyboard.ime.KeyboardActionSink
import np.com.nepalikeyboard.ime.KeyboardMode
import np.com.nepalikeyboard.ime.VoiceStatus
import np.com.nepalikeyboard.ime.VoiceTypingState
import np.com.nepalikeyboard.ui.theme.LocalKeyboardTokens
import np.com.nepalikeyboard.ui.theme.defaultKeyboardTokens
import np.com.nepalikeyboard.util.EmojiCategory
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class VoicePanelAccessibilityTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun resString(id: Int): String =
        InstrumentationRegistry.getInstrumentation().targetContext.getString(id)

    private class RecordingVoiceSink : KeyboardActionSink {
        var cancelCount = 0
        var stopCount = 0
        var backspaceCount = 0
        val punctuations = mutableListOf<String>()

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

        override fun onVoiceCancelRequested() {
            cancelCount++
        }

        override fun onVoiceStopRequested() {
            stopCount++
        }

        override fun onVoiceBackspaceRequested() {
            backspaceCount++
        }

        override fun onVoicePunctuationRequested(symbol: String) {
            punctuations += symbol
        }
    }

    @Test
    fun voiceControlsAndQuickPunctuationMeetAccessibilityStandards() {
        val tokens = defaultKeyboardTokens()
        val sink = RecordingVoiceSink()

        composeRule.setContent {
            CompositionLocalProvider(LocalKeyboardTokens provides tokens) {
                VoicePanel(
                    state = ImeUiState(
                        panel = ImePanel.VOICE,
                        voice = VoiceTypingState(
                            status = VoiceStatus.LISTENING,
                            partialText = "नमस्ते",
                        ),
                    ),
                    sink = sink,
                    modifier = Modifier.size(360.dp, 260.dp),
                )
            }
        }

        val cancelNode = composeRule.onNodeWithContentDescription(resString(R.string.voice_cancel))
        cancelNode.assertIsDisplayed()
        cancelNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        cancelNode.assertWidthIsAtLeast(48.dp)
        cancelNode.assertHeightIsAtLeast(48.dp)
        cancelNode.performClick()

        val doneNode = composeRule.onNodeWithContentDescription(resString(R.string.voice_done))
        doneNode.assertIsDisplayed()
        doneNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        doneNode.assertWidthIsAtLeast(48.dp)
        doneNode.assertHeightIsAtLeast(48.dp)
        doneNode.performClick()

        val backspaceNode = composeRule.onNodeWithContentDescription(resString(R.string.key_backspace))
        backspaceNode.assertIsDisplayed()
        backspaceNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        backspaceNode.assertWidthIsAtLeast(48.dp)
        backspaceNode.assertHeightIsAtLeast(48.dp)
        backspaceNode.performClick()

        val punctuationSpecs = listOf(
            R.string.voice_punct_danda to "।",
            R.string.voice_punct_comma to ",",
            R.string.voice_punct_question to "?",
            R.string.voice_punct_newline to "\n",
        )
        for ((resId, _) in punctuationSpecs) {
            val keyNode = composeRule.onNodeWithContentDescription(resString(resId))
            keyNode.assertIsDisplayed()
            keyNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            keyNode.assertWidthIsAtLeast(48.dp)
            keyNode.assertHeightIsAtLeast(48.dp)
            keyNode.performClick()
        }

        composeRule.waitForIdle()

        assertEquals(1, sink.cancelCount)
        assertEquals(1, sink.stopCount)
        assertEquals(1, sink.backspaceCount)
        assertEquals(listOf("।", ",", "?", "\n"), sink.punctuations)
    }
}
