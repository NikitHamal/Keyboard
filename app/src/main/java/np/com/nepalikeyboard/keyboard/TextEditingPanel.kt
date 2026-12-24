package np.com.nepalikeyboard.keyboard

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.LastPage
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.FirstPage
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import np.com.nepalikeyboard.R
import np.com.nepalikeyboard.ime.CursorDirection
import np.com.nepalikeyboard.ime.ImePanel
import np.com.nepalikeyboard.ime.ImeUiState
import np.com.nepalikeyboard.ime.KeyboardActionSink
import np.com.nepalikeyboard.ui.theme.KeyboardTokens
import np.com.nepalikeyboard.ui.theme.LocalKeyboardTokens
import np.com.nepalikeyboard.ui.theme.latinStyle

/**
 * Full-height text editing panel replacing the key grid in place.
 *
 * Three-column layout matching the approved design:
 *  - Left column: sticky Select toggle, Select all, and Home / End line jumps.
 *  - Center column: 4-way directional cursor pad with press-and-hold auto-repeat.
 *  - Right column: Cut, Copy, Paste (disabled in secure fields), and repeating Backspace.
 */
@Composable
fun TextEditingPanel(
    state: ImeUiState,
    sink: KeyboardActionSink,
    feedback: KeyboardFeedback,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalKeyboardTokens.current
    val clipboardAllowed = !state.isSecure
    val gap = tokens.keyGap + 2.dp
    val tileShape = RoundedCornerShape(tokens.keyCornerRadius)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(tokens.panelBackground)
            .padding(horizontal = tokens.sidePadding + 4.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(gap),
    ) {
        // Compact header row: title + ABC return chip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = MIN_TOUCH_TARGET),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.text_edit_title),
                style = latinStyle(14.sp, FontWeight.Medium),
                color = tokens.iconTint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 4.dp),
            )
            PanelActionChip(
                label = stringResource(R.string.key_letters),
                tokens = tokens,
                onClick = {
                    feedback.onKeyPress(state.feedback)
                    sink.onPanelRequested(ImePanel.TEXT_EDITING)
                },
                minHeight = MIN_TOUCH_TARGET,
                horizontalPadding = 14.dp,
                textStyle = latinStyle(12.sp, FontWeight.SemiBold),
            )
        }

        // Three-column control layout
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            horizontalArrangement = Arrangement.spacedBy(gap),
        ) {
            // Left column (4 parts): Select, Select all, Home / End
            Column(
                modifier = Modifier
                    .weight(4f)
                    .fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(gap),
            ) {
                val selectLabel = stringResource(R.string.text_edit_select)
                val selectActive = state.textEditingSelecting
                val selectBg = if (selectActive) {
                    if (tokens.enterBackground != Color.Unspecified) tokens.enterBackground else tokens.accentKeyBackground
                } else {
                    tokens.keyBackground
                }
                val selectFg = if (selectActive) {
                    if (tokens.enterLabel != Color.Unspecified) tokens.enterLabel else tokens.accentKeyLabel
                } else {
                    tokens.keyLabel
                }
                EditingActionTile(
                    icon = Icons.Filled.SelectAll,
                    label = selectLabel,
                    description = selectLabel,
                    background = selectBg,
                    contentColor = selectFg,
                    shape = tileShape,
                    selected = selectActive,
                    onClick = {
                        feedback.onKeyPress(state.feedback)
                        sink.onTextEditToggleSelect()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )

                val selectAllLabel = stringResource(R.string.text_edit_select_all)
                EditingActionTile(
                    icon = Icons.Filled.DoneAll,
                    label = selectAllLabel,
                    description = selectAllLabel,
                    background = tokens.keyBackground,
                    contentColor = tokens.keyLabel,
                    shape = tileShape,
                    onClick = {
                        feedback.onKeyPress(state.feedback)
                        sink.onTextEditSelectAll()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(gap),
                ) {
                    EditingActionTile(
                        icon = Icons.Filled.FirstPage,
                        label = stringResource(R.string.text_edit_home),
                        description = stringResource(R.string.text_edit_home_desc),
                        background = tokens.functionKeyBackground,
                        contentColor = tokens.functionKeyLabel,
                        shape = tileShape,
                        compact = true,
                        onClick = {
                            feedback.onCursorStep(state.feedback)
                            sink.onTextEditLineBoundary(toStart = true)
                        },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                    )
                    EditingActionTile(
                        icon = Icons.AutoMirrored.Filled.LastPage,
                        label = stringResource(R.string.text_edit_end),
                        description = stringResource(R.string.text_edit_end_desc),
                        background = tokens.functionKeyBackground,
                        contentColor = tokens.functionKeyLabel,
                        shape = tileShape,
                        compact = true,
                        onClick = {
                            feedback.onCursorStep(state.feedback)
                            sink.onTextEditLineBoundary(toStart = false)
                        },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                    )
                }
            }

            // Center column (5 parts): 3x3 4-way directional pad
            Column(
                modifier = Modifier
                    .weight(5f)
                    .fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(gap),
            ) {
                // Row 1: Up
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(gap),
                ) {
                    Spacer(Modifier.weight(1f))
                    RepeatingIconTile(
                        icon = Icons.Filled.KeyboardArrowUp,
                        description = stringResource(R.string.text_edit_move_up),
                        background = tokens.keyBackground,
                        pressedBackground = tokens.keyBackgroundPressed,
                        contentColor = tokens.keyLabel,
                        shape = tileShape,
                        pressedScale = tokens.keyPressedScale,
                        onTrigger = {
                            feedback.onCursorStep(state.feedback)
                            sink.onTextEditMove(CursorDirection.UP)
                        },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                    )
                    Spacer(Modifier.weight(1f))
                }

                // Row 2: Left, center dot, Right
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(gap),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RepeatingIconTile(
                        icon = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                        description = stringResource(R.string.text_edit_move_left),
                        background = tokens.keyBackground,
                        pressedBackground = tokens.keyBackgroundPressed,
                        contentColor = tokens.keyLabel,
                        shape = tileShape,
                        pressedScale = tokens.keyPressedScale,
                        onTrigger = {
                            feedback.onCursorStep(state.feedback)
                            sink.onTextEditMove(CursorDirection.LEFT)
                        },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                    )
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(tokens.divider),
                        )
                    }
                    RepeatingIconTile(
                        icon = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        description = stringResource(R.string.text_edit_move_right),
                        background = tokens.keyBackground,
                        pressedBackground = tokens.keyBackgroundPressed,
                        contentColor = tokens.keyLabel,
                        shape = tileShape,
                        pressedScale = tokens.keyPressedScale,
                        onTrigger = {
                            feedback.onCursorStep(state.feedback)
                            sink.onTextEditMove(CursorDirection.RIGHT)
                        },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                    )
                }

                // Row 3: Down
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(gap),
                ) {
                    Spacer(Modifier.weight(1f))
                    RepeatingIconTile(
                        icon = Icons.Filled.KeyboardArrowDown,
                        description = stringResource(R.string.text_edit_move_down),
                        background = tokens.keyBackground,
                        pressedBackground = tokens.keyBackgroundPressed,
                        contentColor = tokens.keyLabel,
                        shape = tileShape,
                        pressedScale = tokens.keyPressedScale,
                        onTrigger = {
                            feedback.onCursorStep(state.feedback)
                            sink.onTextEditMove(CursorDirection.DOWN)
                        },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                    )
                    Spacer(Modifier.weight(1f))
                }
            }

            // Right column (3 parts): Cut, Copy, Paste, Backspace
            Column(
                modifier = Modifier
                    .weight(3f)
                    .fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(gap),
            ) {
                val cutLabel = stringResource(R.string.text_edit_cut)
                ClipboardActionTile(
                    icon = Icons.Filled.ContentCut,
                    label = cutLabel,
                    tokens = tokens,
                    shape = tileShape,
                    enabled = clipboardAllowed,
                    onClick = {
                        feedback.onKeyPress(state.feedback)
                        sink.onTextEditCut()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )

                val copyLabel = stringResource(R.string.text_edit_copy)
                ClipboardActionTile(
                    icon = Icons.Filled.ContentCopy,
                    label = copyLabel,
                    tokens = tokens,
                    shape = tileShape,
                    enabled = clipboardAllowed,
                    onClick = {
                        feedback.onKeyPress(state.feedback)
                        sink.onTextEditCopy()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )

                val pasteLabel = stringResource(R.string.text_edit_paste)
                ClipboardActionTile(
                    icon = Icons.Filled.ContentPaste,
                    label = pasteLabel,
                    tokens = tokens,
                    shape = tileShape,
                    enabled = clipboardAllowed,
                    onClick = {
                        feedback.onKeyPress(state.feedback)
                        sink.onTextEditPaste()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )

                RepeatingIconTile(
                    icon = Icons.AutoMirrored.Filled.Backspace,
                    description = stringResource(R.string.key_backspace),
                    background = tokens.functionKeyBackground,
                    pressedBackground = tokens.functionKeyPressed,
                    contentColor = tokens.functionKeyLabel,
                    shape = tileShape,
                    pressedScale = tokens.keyPressedScale,
                    iconSize = 20.dp,
                    onTrigger = {
                        feedback.onKeyPress(state.feedback)
                        sink.onTextEditBackspace()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )
            }
        }
    }
}

@Composable
private fun EditingActionTile(
    icon: ImageVector,
    label: String,
    description: String,
    background: Color,
    contentColor: Color,
    shape: RoundedCornerShape,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean? = null,
    compact: Boolean = false,
) {
    Column(
        modifier = modifier
            .heightIn(min = MIN_TOUCH_TARGET)
            .widthIn(min = MIN_TOUCH_TARGET)
            .clip(shape)
            .background(background)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) {
                contentDescription = description
                if (selected != null) {
                    this.selected = selected
                }
            }
            .padding(horizontal = 4.dp, vertical = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(if (compact) 18.dp else 20.dp),
        )
        Text(
            text = label,
            style = latinStyle(if (compact) 11.sp else 12.sp, FontWeight.Medium),
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ClipboardActionTile(
    icon: ImageVector,
    label: String,
    tokens: KeyboardTokens,
    shape: RoundedCornerShape,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .heightIn(min = MIN_TOUCH_TARGET)
            .widthIn(min = MIN_TOUCH_TARGET)
            .clip(shape)
            .background(tokens.keyBackground)
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) {
                contentDescription = label
                if (!enabled) disabled()
            }
            .padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tokens.keyLabel,
            modifier = Modifier.size(17.dp),
        )
        Spacer(Modifier.width(5.dp))
        Text(
            text = label,
            style = latinStyle(11.sp, FontWeight.Medium),
            color = tokens.keyLabel,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun RepeatingIconTile(
    icon: ImageVector,
    description: String,
    background: Color,
    pressedBackground: Color,
    contentColor: Color,
    shape: RoundedCornerShape,
    pressedScale: Float,
    onTrigger: () -> Unit,
    modifier: Modifier = Modifier,
    iconSize: androidx.compose.ui.unit.Dp = 24.dp,
) {
    val latestTrigger by rememberUpdatedState(onTrigger)
    val repeatScope = rememberCoroutineScope()
    var pressed by remember { mutableStateOf(false) }

    Box(
        modifier = modifier
            .heightIn(min = MIN_TOUCH_TARGET)
            .widthIn(min = MIN_TOUCH_TARGET)
            .graphicsLayer {
                val scale = if (pressed) pressedScale else 1f
                scaleX = scale
                scaleY = scale
            }
            .clip(shape)
            .background(if (pressed) pressedBackground else background)
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    pressed = true
                    latestTrigger()
                    val repeatJob = repeatScope.launch {
                        delay(REPEAT_INITIAL_DELAY_MS)
                        while (true) {
                            latestTrigger()
                            delay(REPEAT_INTERVAL_MS)
                        }
                    }
                    try {
                        waitForUpOrCancellation()
                    } finally {
                        repeatJob.cancel()
                        pressed = false
                    }
                }
            }
            .semantics {
                role = Role.Button
                contentDescription = description
                onClick(label = description) {
                    latestTrigger()
                    true
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(iconSize),
        )
    }
}

private val MIN_TOUCH_TARGET = 44.dp
private const val DISABLED_ALPHA = 0.38f
private const val REPEAT_INITIAL_DELAY_MS = 400L
private const val REPEAT_INTERVAL_MS = 55L
