package np.com.nepalikeyboard.keyboard

import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import np.com.nepalikeyboard.ui.theme.defaultKeyboardTokens
import np.com.nepalikeyboard.ui.theme.latinStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs

class PanelActionChipTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun rendersLabelInvokesClickAndExposesButtonRole() {
        val tokens = defaultKeyboardTokens()
        var clicks = 0

        composeRule.setContent {
            PanelActionChip(
                label = "ABC",
                tokens = tokens,
                onClick = { clicks++ },
            )
        }

        val node = composeRule.onNodeWithText("ABC")
        node.assertIsDisplayed()
        node.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        node.performClick()
        composeRule.waitForIdle()

        assertEquals(1, clicks)
    }

    @Test
    fun appliesPrimaryAndSecondaryStylingFromTokens() {
        val tokens = defaultKeyboardTokens().copy(
            suggestionChipSelected = Color(0xFF1A73E8),
            suggestionChipSelectedText = Color.White,
            functionKeyBackground = Color(0xFFE0E0E0),
            functionKeyLabel = Color.Black,
        )

        composeRule.setContent {
            PanelActionChip(
                label = "Replace",
                tokens = tokens,
                onClick = {},
                modifier = Modifier.testTag("primaryChip"),
                primary = true,
                height = tokens.toolbarHeight - 6.dp,
                horizontalPadding = 14.dp,
                textStyle = latinStyle(12.sp, FontWeight.SemiBold),
            )
        }

        val primaryPixels = composeRule.onNodeWithTag("primaryChip").captureToImage().toPixelMap()
        assertTrue(
            "Expected primary chip to render suggestionChipSelected background",
            primaryPixels.containsColor(tokens.suggestionChipSelected),
        )
    }

    @Test
    fun appliesSecondaryStylingByDefault() {
        val tokens = defaultKeyboardTokens().copy(
            suggestionChipSelected = Color(0xFF1A73E8),
            suggestionChipSelectedText = Color.White,
            functionKeyBackground = Color(0xFFE0E0E0),
            functionKeyLabel = Color.Black,
        )

        composeRule.setContent {
            PanelActionChip(
                label = "Clear",
                tokens = tokens,
                onClick = {},
                modifier = Modifier.testTag("secondaryChip"),
                primary = false,
            )
        }

        val secondaryPixels = composeRule.onNodeWithTag("secondaryChip").captureToImage().toPixelMap()
        assertTrue(
            "Expected secondary chip to render functionKeyBackground",
            secondaryPixels.containsColor(tokens.functionKeyBackground),
        )
    }

    @Test
    fun supportsDefaultAndCustomFixedHeightSizing() {
        val tokens = defaultKeyboardTokens()

        composeRule.setContent {
            PanelActionChip(
                label = "DefaultHeight",
                tokens = tokens,
                onClick = {},
                modifier = Modifier.testTag("defaultHeightChip"),
            )
        }

        composeRule.onNodeWithTag("defaultHeightChip")
            .assertHeightIsEqualTo(tokens.toolbarHeight - 4.dp)
    }

    @Test
    fun supportsCustomFixedHeightForWriteAndVoicePanels() {
        val tokens = defaultKeyboardTokens()

        composeRule.setContent {
            PanelActionChip(
                label = "Retry",
                tokens = tokens,
                onClick = {},
                modifier = Modifier.testTag("compactHeightChip"),
                primary = true,
                height = tokens.toolbarHeight - 6.dp,
                horizontalPadding = 14.dp,
                textStyle = latinStyle(12.sp, FontWeight.SemiBold),
            )
        }

        composeRule.onNodeWithTag("compactHeightChip")
            .assertHeightIsEqualTo(tokens.toolbarHeight - 6.dp)
    }

    @Test
    fun supportsMinHeightSizingWithoutHeightOverride() {
        val tokens = defaultKeyboardTokens()

        composeRule.setContent {
            PanelActionChip(
                label = "Settings",
                tokens = tokens,
                onClick = {},
                modifier = Modifier.testTag("minHeightChip"),
                height = null,
                minHeight = tokens.toolbarHeight,
            )
        }

        composeRule.onNodeWithTag("minHeightChip")
            .assertHeightIsAtLeast(tokens.toolbarHeight)
    }

    private fun androidx.compose.ui.graphics.PixelMap.containsColor(expected: Color): Boolean {
        val tolerance = 0.02f
        for (y in 0 until height) {
            for (x in 0 until width) {
                val actual = this[x, y]
                if (
                    abs(actual.red - expected.red) <= tolerance &&
                    abs(actual.green - expected.green) <= tolerance &&
                    abs(actual.blue - expected.blue) <= tolerance &&
                    abs(actual.alpha - expected.alpha) <= tolerance
                ) {
                    return true
                }
            }
        }
        return false
    }
}
