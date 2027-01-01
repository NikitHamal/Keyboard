package np.com.nepalikeyboard.keyboard

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Android accessibility minimum touch target size for interactive panel controls. */
internal val MinAccessibleTouchTarget: Dp = 48.dp

/**
 * Shared accessible icon button for secondary keyboard panels.
 *
 * Requires an explicit [contentDescription], always exposes [Role.Button], and enforces
 * a 48dp minimum touch target even when the visual background surface ([visualWidth] x
 * [visualHeight]) is more compact to match `KeyboardTokens`.
 */
@Composable
internal fun AccessiblePanelIconButton(
    icon: ImageVector,
    contentDescription: String,
    tint: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    containerColor: Color = Color.Transparent,
    shape: Shape = CircleShape,
    visualWidth: Dp = MinAccessibleTouchTarget,
    visualHeight: Dp = MinAccessibleTouchTarget,
    iconSize: Dp = 20.dp,
    minTouchTarget: Dp = MinAccessibleTouchTarget,
) {
    val effectiveMin = maxOf(minTouchTarget, MinAccessibleTouchTarget)
    Box(
        modifier = modifier
            .defaultMinSize(minWidth = effectiveMin, minHeight = effectiveMin)
            .clip(shape)
            .semantics(mergeDescendants = true) {
                this.contentDescription = contentDescription
                this.role = Role.Button
            }
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(width = visualWidth, height = visualHeight)
                .clip(shape)
                .background(containerColor),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(iconSize),
            )
        }
    }
}

/**
 * Shared accessible key/cell button for secondary keyboard panels (emoji grid cells,
 * strip cells, skin-tone variants, voice mic pill, quick punctuation keys).
 *
 * Requires an explicit [contentDescription], always exposes [Role.Button], supports
 * optional [onLongClick] with a localized [onLongClickLabel], and enforces a 48dp minimum
 * touch target while allowing an optional compact visual surface ([visualWidth] /
 * [visualHeight]).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun AccessiblePanelKeyCell(
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    onLongClickLabel: String? = null,
    containerColor: Color = Color.Transparent,
    shape: Shape = CircleShape,
    visualWidth: Dp? = null,
    visualHeight: Dp? = null,
    fillVisualWidth: Boolean = false,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    minWidth: Dp = MinAccessibleTouchTarget,
    minHeight: Dp = MinAccessibleTouchTarget,
    content: @Composable BoxScope.() -> Unit,
) {
    val effectiveMinWidth = maxOf(minWidth, MinAccessibleTouchTarget)
    val effectiveMinHeight = maxOf(minHeight, MinAccessibleTouchTarget)
    val clickModifier = if (onLongClick != null) {
        Modifier.combinedClickable(
            enabled = enabled,
            role = Role.Button,
            onClick = onClick,
            onLongClick = onLongClick,
            onLongClickLabel = onLongClickLabel,
        )
    } else {
        Modifier.clickable(
            enabled = enabled,
            role = Role.Button,
            onClick = onClick,
        )
    }
    val hasInnerVisualSurface = visualWidth != null || visualHeight != null

    Box(
        modifier = modifier
            .defaultMinSize(minWidth = effectiveMinWidth, minHeight = effectiveMinHeight)
            .clip(shape)
            .then(
                if (!hasInnerVisualSurface && containerColor != Color.Transparent) {
                    Modifier.background(containerColor)
                } else {
                    Modifier
                },
            )
            .semantics(mergeDescendants = true) {
                this.contentDescription = contentDescription
                this.role = Role.Button
            }
            .then(clickModifier)
            .then(if (!hasInnerVisualSurface) Modifier.padding(contentPadding) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        if (hasInnerVisualSurface) {
            val visualSizeModifier = Modifier
                .then(
                    when {
                        visualWidth != null -> Modifier.width(visualWidth)
                        fillVisualWidth -> Modifier.fillMaxWidth()
                        else -> Modifier
                    },
                )
                .then(if (visualHeight != null) Modifier.height(visualHeight) else Modifier)
            Box(
                modifier = visualSizeModifier
                    .clip(shape)
                    .background(containerColor)
                    .padding(contentPadding),
                contentAlignment = Alignment.Center,
                content = content,
            )
        } else {
            content()
        }
    }
}
