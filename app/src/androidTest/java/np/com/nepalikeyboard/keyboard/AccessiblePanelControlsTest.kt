package np.com.nepalikeyboard.keyboard

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class AccessiblePanelControlsTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun iconButtonEnforces48dpTouchTargetRoleAndDescription() {
        var clicks = 0

        composeRule.setContent {
            AccessiblePanelIconButton(
                icon = Icons.Filled.Close,
                contentDescription = "Clear search",
                tint = Color.Black,
                onClick = { clicks++ },
                shape = CircleShape,
                visualWidth = 26.dp,
                visualHeight = 26.dp,
                iconSize = 16.dp,
                minTouchTarget = 24.dp,
            )
        }

        val node = composeRule.onNodeWithContentDescription("Clear search")
        node.assertIsDisplayed()
        node.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        node.assertWidthIsAtLeast(48.dp)
        node.assertHeightIsAtLeast(48.dp)
        node.performClick()
        composeRule.waitForIdle()

        assertEquals(1, clicks)
    }

    @Test
    fun keyCellEnforces48dpTouchTargetRoleAndLongClickLabel() {
        var clicks = 0
        var longClicks = 0

        composeRule.setContent {
            AccessiblePanelKeyCell(
                contentDescription = "thumbs up",
                onClick = { clicks++ },
                onLongClick = { longClicks++ },
                onLongClickLabel = "Choose skin tone",
                shape = RoundedCornerShape(8.dp),
                visualHeight = 34.dp,
                contentPadding = PaddingValues(horizontal = 8.dp),
                minWidth = 30.dp,
                minHeight = 30.dp,
            ) {
                Text(
                    text = "\uD83D\uDC4D",
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
        }

        val node = composeRule.onNodeWithContentDescription("thumbs up")
        node.assertIsDisplayed()
        node.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        node.assert(
            SemanticsMatcher("OnLongClick label is 'Choose skin tone'") { semanticsNode ->
                semanticsNode.config.contains(SemanticsActions.OnLongClick) &&
                    semanticsNode.config[SemanticsActions.OnLongClick].label == "Choose skin tone"
            },
        )
        node.assertWidthIsAtLeast(48.dp)
        node.assertHeightIsAtLeast(48.dp)

        node.performClick()
        node.performTouchInput { longClick() }
        composeRule.waitForIdle()

        assertEquals(1, clicks)
        assertEquals(1, longClicks)
    }
}
