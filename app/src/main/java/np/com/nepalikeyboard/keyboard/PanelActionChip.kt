package np.com.nepalikeyboard.keyboard

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import np.com.nepalikeyboard.ui.theme.KeyboardTokens
import np.com.nepalikeyboard.ui.theme.latinStyle

/**
 * Shared action chip used across keyboard panels (close, clear, apply, retry, etc.).
 *
 * Exposes [Role.Button] semantics and supports either a fixed [height] or a minimum
 * [minHeight] (which takes precedence when non-null so `Modifier.height` never
 * overrides `Modifier.heightIn`).
 */
@Composable
internal fun PanelActionChip(
    label: String,
    tokens: KeyboardTokens,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    height: Dp? = tokens.toolbarHeight - 4.dp,
    minHeight: Dp? = null,
    horizontalPadding: Dp = 10.dp,
    textStyle: TextStyle = latinStyle(13.sp, FontWeight.Medium),
) {
    val sizeModifier = when {
        minHeight != null -> Modifier.heightIn(min = minHeight)
        height != null -> Modifier.height(height)
        else -> Modifier
    }
    Box(
        modifier = modifier
            .then(sizeModifier)
            .clip(RoundedCornerShape(tokens.functionCornerRadius))
            .background(if (primary) tokens.suggestionChipSelected else tokens.functionKeyBackground)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = horizontalPadding),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = textStyle,
            color = if (primary) tokens.suggestionChipSelectedText else tokens.functionKeyLabel,
            maxLines = 1,
        )
    }
}
