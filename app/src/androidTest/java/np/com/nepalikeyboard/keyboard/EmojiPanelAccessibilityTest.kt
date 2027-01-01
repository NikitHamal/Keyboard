package np.com.nepalikeyboard.keyboard

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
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
import np.com.nepalikeyboard.ui.theme.LocalKeyboardTokens
import np.com.nepalikeyboard.ui.theme.defaultKeyboardTokens
import np.com.nepalikeyboard.util.EmojiCatalog
import np.com.nepalikeyboard.util.EmojiCategory
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class EmojiPanelAccessibilityTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun resString(id: Int, vararg args: Any): String {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        return if (args.isEmpty()) context.getString(id) else context.getString(id, *args)
    }

    private open class RecordingSink : KeyboardActionSink {
        val selectedEmojis = mutableListOf<String>()
        val queries = mutableListOf<String>()
        var backspaceCount = 0
        var searchActiveUpdates = mutableListOf<Boolean>()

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
        override fun onEmojiQueryChanged(query: String) {
            queries += query
        }
        override fun onEmojiSearchActiveChanged(active: Boolean) {
            searchActiveUpdates += active
        }
        override fun onEmojiBackspaceRequested() {
            backspaceCount++
        }
        override fun onEmojiCategoryChanged(category: EmojiCategory) = Unit
        override fun onEmojiSelected(emoji: String) {
            selectedEmojis += emoji
        }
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

    @Test
    fun emojiPanelGridAndBackspaceMeetAccessibilityStandards() {
        val tokens = defaultKeyboardTokens()
        val sink = RecordingSink()
        val firstSkinToneEntry = EmojiCatalog.PEOPLE.first { EmojiCatalog.skinToneVariants(it.emoji).isNotEmpty() }
        val expectedLabel = EmojiCatalog.labelFor(firstSkinToneEntry)
        val expectedLongClickLabel = resString(R.string.emoji_skin_tone_picker)
        val backspaceLabel = resString(R.string.key_backspace)

        composeRule.setContent {
            CompositionLocalProvider(LocalKeyboardTokens provides tokens) {
                EmojiPanel(
                    state = ImeUiState(
                        panel = ImePanel.EMOJI,
                        emojiCategory = EmojiCategory.PEOPLE,
                    ),
                    sink = sink,
                    modifier = Modifier.size(360.dp, 260.dp),
                )
            }
        }

        val emojiNode = composeRule.onNodeWithContentDescription(expectedLabel)
        emojiNode.assertIsDisplayed()
        emojiNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        emojiNode.assert(hasLongClickLabel(expectedLongClickLabel))
        emojiNode.assertWidthIsAtLeast(48.dp)
        emojiNode.assertHeightIsAtLeast(48.dp)

        val backspaceNode = composeRule.onNodeWithContentDescription(backspaceLabel)
        backspaceNode.assertIsDisplayed()
        backspaceNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        backspaceNode.assertWidthIsAtLeast(48.dp)
        backspaceNode.assertHeightIsAtLeast(48.dp)
        backspaceNode.performClick()
        composeRule.waitForIdle()

        assertEquals(1, sink.backspaceCount)
    }

    @Test
    fun recentCategoryResolvesCatalogLabelsForStandardAndTintedEmojis() {
        val tokens = defaultKeyboardTokens()
        val sink = RecordingSink()
        val smiley = "\uD83D\uDE00" // 😀
        val tintedThumb = "\uD83D\uDC4D\uD83C\uDFFD" // 👍🏽
        val smileyLabel = EmojiCatalog.labelFor(EmojiCatalog.entryFor(smiley))
        val thumbLabel = EmojiCatalog.labelFor(EmojiCatalog.entryFor(tintedThumb))
        val expectedLongClickLabel = resString(R.string.emoji_skin_tone_picker)

        composeRule.setContent {
            CompositionLocalProvider(LocalKeyboardTokens provides tokens) {
                EmojiPanel(
                    state = ImeUiState(
                        panel = ImePanel.EMOJI,
                        emojiCategory = EmojiCategory.RECENT,
                        emojiRecents = listOf(smiley, tintedThumb),
                    ),
                    sink = sink,
                    modifier = Modifier.size(360.dp, 260.dp),
                )
            }
        }

        val smileyNode = composeRule.onNodeWithContentDescription(smileyLabel)
        smileyNode.assertIsDisplayed()
        smileyNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        smileyNode.assertWidthIsAtLeast(48.dp)
        smileyNode.assertHeightIsAtLeast(48.dp)

        val tintedNode = composeRule.onNodeWithContentDescription(thumbLabel)
        tintedNode.assertIsDisplayed()
        tintedNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        tintedNode.assert(hasLongClickLabel(expectedLongClickLabel))
        tintedNode.assertWidthIsAtLeast(48.dp)
        tintedNode.assertHeightIsAtLeast(48.dp)
        tintedNode.performClick()
        composeRule.waitForIdle()

        assertEquals(listOf(tintedThumb), sink.selectedEmojis)
    }

    @Test
    fun emojiSearchStripHidesPipeCursorFromSemanticsAndUses48dpControls() {
        val tokens = defaultKeyboardTokens()
        val sink = RecordingSink()
        val clearLabel = resString(R.string.emoji_search_clear)
        val backLabel = resString(R.string.emoji_search_back)
        val matchingEntry = EmojiCatalog.search("thumbs").first()
        val matchingLabel = EmojiCatalog.labelFor(matchingEntry)

        composeRule.setContent {
            CompositionLocalProvider(LocalKeyboardTokens provides tokens) {
                EmojiSearchStrip(
                    state = ImeUiState(
                        panel = ImePanel.EMOJI,
                        emojiSearchActive = true,
                        emojiQuery = "thumbs",
                    ),
                    sink = sink,
                    onOpenSkinTones = {},
                    modifier = Modifier.size(360.dp, 120.dp),
                )
            }
        }

        composeRule.onAllNodesWithText("|", substring = true).assertCountEquals(0)
        composeRule.onNodeWithText("thumbs").assertIsDisplayed()

        val backNode = composeRule.onNodeWithContentDescription(backLabel)
        backNode.assertIsDisplayed()
        backNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        backNode.assertWidthIsAtLeast(48.dp)
        backNode.assertHeightIsAtLeast(48.dp)

        val clearNode = composeRule.onNodeWithContentDescription(clearLabel)
        clearNode.assertIsDisplayed()
        clearNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        clearNode.assertWidthIsAtLeast(48.dp)
        clearNode.assertHeightIsAtLeast(48.dp)
        clearNode.performClick()
        composeRule.waitForIdle()

        assertEquals(listOf(""), sink.queries)

        val stripCellNode = composeRule.onNodeWithContentDescription(matchingLabel)
        stripCellNode.assertIsDisplayed()
        stripCellNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        stripCellNode.assertWidthIsAtLeast(48.dp)
        stripCellNode.assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun skinTonePickerOverlayExposesLocalizedToneDescriptionsAnd48dpBounds() {
        val tokens = defaultKeyboardTokens()
        val variants = EmojiCatalog.skinToneVariants("\uD83D\uDC4D") // 👍
        val baseLabel = EmojiCatalog.labelFor(EmojiCatalog.entryFor("\uD83D\uDC4D"))
        val toneResIds = listOf(
            R.string.emoji_skin_tone_default,
            R.string.emoji_skin_tone_light,
            R.string.emoji_skin_tone_medium_light,
            R.string.emoji_skin_tone_medium,
            R.string.emoji_skin_tone_medium_dark,
            R.string.emoji_skin_tone_dark,
        )
        var chosen: String? = null

        composeRule.setContent {
            CompositionLocalProvider(LocalKeyboardTokens provides tokens) {
                SkinTonePickerOverlay(
                    variants = variants,
                    tokens = tokens,
                    onSelect = { chosen = it },
                    onDismiss = {},
                    modifier = Modifier.size(360.dp, 220.dp),
                )
            }
        }

        for ((index, toneResId) in toneResIds.withIndex()) {
            val expectedDesc = resString(R.string.emoji_skin_tone_variant_desc, baseLabel, resString(toneResId))
            val variantNode = composeRule.onNodeWithContentDescription(expectedDesc)
            variantNode.assertIsDisplayed()
            variantNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            variantNode.assertWidthIsAtLeast(48.dp)
            variantNode.assertHeightIsAtLeast(48.dp)
            if (index == 3) {
                variantNode.performClick()
            }
        }

        composeRule.waitForIdle()
        assertEquals(variants[3], chosen)
    }

    private fun hasLongClickLabel(expectedLabel: String): SemanticsMatcher =
        SemanticsMatcher("OnLongClick label is '$expectedLabel'") { node ->
            node.config.contains(SemanticsActions.OnLongClick) &&
                node.config[SemanticsActions.OnLongClick].label == expectedLabel
        }
}
