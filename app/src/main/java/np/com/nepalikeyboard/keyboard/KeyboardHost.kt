package np.com.nepalikeyboard.keyboard

import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.EmojiEmotions
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import np.com.nepalikeyboard.R
import np.com.nepalikeyboard.data.OneHandedSide
import np.com.nepalikeyboard.ime.ImePanel
import np.com.nepalikeyboard.ime.ImeUiState
import np.com.nepalikeyboard.ime.KeyboardActionSink
import np.com.nepalikeyboard.ime.KeyboardMode
import np.com.nepalikeyboard.ui.theme.KeyboardTokens
import np.com.nepalikeyboard.ui.theme.LocalKeyboardTokens

/**
 * The complete keyboard window.
 *
 * Vertical composition, top to bottom:
 * ```
 * +--------------------------------------------------+
 * | suggestion strip (candidates, or the secure hint) |
 * | toolbar (mode, emoji, clipboard, layout, more)    |
 * +--------------------------------------------------+
 * | emoji / clipboard / layout panel  OR  the keys    |
 * +--------------------------------------------------+
 * ```
 *
 * Everything renders from [ImeUiState]; the only state owned here is the
 * gesture holder and the haptics helper, both created once per input view. The
 * panels are swapped in place of the key grid rather than pushed as new screens,
 * so the keyboard height never changes between layers.
 */
@Composable
fun KeyboardHost(
    state: ImeUiState,
    sink: KeyboardActionSink,
    modifier: Modifier = Modifier,
    bottomInsetPx: Int = 0,
) {
    val tokens = LocalKeyboardTokens.current
    val view = LocalView.current
    val bottomInset = with(androidx.compose.ui.platform.LocalDensity.current) { bottomInsetPx.toDp() }
    val feedback = remember(view) { KeyboardFeedback(view) }
    DisposableEffect(feedback) {
        onDispose { feedback.release() }
    }

    val interaction = remember { KeyboardInteractionState() }
    val gestureConfig = remember(
        state.swipeDeleteEnabled,
        state.cursorDragEnabled,
        state.longPressSymbols,
        state.cursorGlideSpeed,
        state.feedback,
    ) {
        KeyboardGestureConfig(
            swipeDeleteEnabled = state.swipeDeleteEnabled,
            cursorDragEnabled = state.cursorDragEnabled,
            longPressEnabled = state.longPressSymbols,
            cursorGlideSpeed = state.cursorGlideSpeed,
            feedback = state.feedback,
        )
    }

    val scriptLabel = when (state.mode) {
        KeyboardMode.ROMAN -> stringResource(R.string.language_roman)
        KeyboardMode.NATIVE -> stringResource(R.string.language_nepali)
        KeyboardMode.ENGLISH -> stringResource(R.string.language_english)
    }
    val actionLabel = state.customActionLabel ?: stringResource(state.actionLabelRes)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(tokens.keyboardBackground)
            .padding(bottom = bottomInset),
    ) {
        // Both rows are settings-controlled. Hiding the strip is how a user turns
        // suggestions off; hiding the toolbar hands every secondary action back to
        // the settings app. Neither row leaves a gap when it is off.
        if (state.suggestionsVisible || state.isSecure || state.toolbarVisible) {
            TopBar(
                state = state,
                sink = sink,
                scriptLabel = scriptLabel,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(tokens.stripHeight),
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            when (state.panel) {
                ImePanel.EMOJI -> EmojiPanel(
                    state = state,
                    sink = sink,
                    modifier = Modifier.fillMaxSize(),
                )

                ImePanel.CLIPBOARD -> ClipboardPanel(
                    state = state,
                    sink = sink,
                    modifier = Modifier.fillMaxSize(),
                )

                ImePanel.LAYOUT -> LayoutPanel(
                    state = state,
                    sink = sink,
                    modifier = Modifier.fillMaxSize(),
                )

                ImePanel.WRITE -> WritePanel(
                    state = state,
                    sink = sink,
                    modifier = Modifier.fillMaxSize(),
                )

                ImePanel.NONE -> OneHandedFrame(
                    side = state.oneHanded,
                    widthFraction = state.oneHandedWidthFraction,
                    tokens = tokens,
                    onExpand = { sink.onOneHandedChanged(OneHandedSide.OFF) },
                    onSwitchSide = {
                        sink.onOneHandedChanged(
                            if (state.oneHanded == OneHandedSide.LEFT) {
                                OneHandedSide.RIGHT
                            } else {
                                OneHandedSide.LEFT
                            },
                        )
                    },
                    modifier = Modifier.fillMaxSize(),
                ) {
                    val layout = state.layout
                    if (layout == null) {
                        Box(Modifier.fillMaxSize())
                    } else {
                        KeyboardSurface(
                            layout = layout,
                            interaction = interaction,
                            sink = sink,
                            gestureConfig = gestureConfig,
                            feedback = feedback,
                            actionLabel = actionLabel,
                            scriptLabel = scriptLabel,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Toolbar
// ---------------------------------------------------------------------------

/**
 * The left toggle swaps suggestions for the most-used tools. Secondary actions live in More so
 * every primary control remains visible at phone width.
 */
@Composable
private fun TopBar(
    state: ImeUiState,
    sink: KeyboardActionSink,
    scriptLabel: String,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalKeyboardTokens.current
    val hasUndo = state.undo != null && !state.isSecure
    val hasSuggestions = state.suggestionsVisible && (state.candidates.isNotEmpty() || state.romanBuffer.isNotEmpty())
    val showStrip = hasSuggestions || hasUndo || state.isSecure
    var expanded by remember(state.panel, state.undo) { mutableStateOf(false) }
    val toolsShown = state.toolbarVisible && (expanded || !showStrip)
    Row(
        modifier = modifier.background(tokens.suggestionBackground).padding(horizontal = tokens.sidePadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (state.toolbarVisible && showStrip) {
            val toggleLabel = stringResource(if (toolsShown) R.string.show_candidates else R.string.show_tools)
            Box(
                Modifier.size(tokens.toolbarHeight).clip(CircleShape)
                    .clickable(role = Role.Button) { expanded = !expanded }
                    .padding(4.dp).background(tokens.accentKeyBackground, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(if (toolsShown) Icons.Filled.ChevronRight else Icons.Filled.GridView,
                    toggleLabel, Modifier.size(20.dp), tint = tokens.accentKeyLabel)
            }
        }
        Box(Modifier.weight(1f).fillMaxHeight()) {
            if (toolsShown) KeyboardToolbar(state, sink, scriptLabel, Modifier.fillMaxSize())
            else SuggestionStrip(state, sink, Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun KeyboardToolbar(
    state: ImeUiState,
    sink: KeyboardActionSink,
    scriptLabel: String,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalKeyboardTokens.current
    var moreExpanded by remember(state.panel) { mutableStateOf(false) }
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            ToolbarIconButton(
                icon = Icons.Filled.Language,
                description = stringResource(R.string.key_change_mode, scriptLabel),
                tokens = tokens,
                onClick = { sink.onCycleModeRequested() },
            )
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            ToolbarIconButton(
                icon = Icons.Filled.EmojiEmotions,
                description = stringResource(R.string.key_emoji),
                tokens = tokens,
                selected = state.panel == ImePanel.EMOJI,
                onClick = { sink.onPanelRequested(ImePanel.EMOJI) },
            )
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            ToolbarIconButton(
                icon = Icons.Filled.ContentPaste,
                description = stringResource(R.string.key_clipboard),
                tokens = tokens,
                selected = state.panel == ImePanel.CLIPBOARD,
                onClick = { sink.onPanelRequested(ImePanel.CLIPBOARD) },
            )
        }
        if (!state.isSecure) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                ToolbarIconButton(
                    icon = Icons.Filled.AutoFixHigh,
                    description = stringResource(R.string.key_write_tools),
                    tokens = tokens,
                    selected = state.panel == ImePanel.WRITE,
                    onClick = { sink.onPanelRequested(ImePanel.WRITE) },
                )
            }
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            ToolbarIconButton(
                icon = Icons.Filled.Tune,
                description = stringResource(R.string.layout_sheet_title),
                tokens = tokens,
                selected = state.panel == ImePanel.LAYOUT,
                onClick = { sink.onPanelRequested(ImePanel.LAYOUT) },
            )
        }
        if (state.voiceInputAvailable && !state.isSecure) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                ToolbarIconButton(
                    icon = Icons.Filled.Mic,
                    description = stringResource(R.string.key_voice),
                    tokens = tokens,
                    onClick = { sink.onVoiceInputRequested() },
                )
            }
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            ToolbarIconButton(
                icon = Icons.Filled.MoreHoriz,
                description = stringResource(R.string.key_more_actions),
                tokens = tokens,
                selected = moreExpanded,
                onClick = { moreExpanded = true },
            )
            DropdownMenu(expanded = moreExpanded, onDismissRequest = { moreExpanded = false }) {
                if (state.oneHanded == OneHandedSide.OFF) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.key_one_handed)) },
                        onClick = { moreExpanded = false; sink.onOneHandedChanged(OneHandedSide.LEFT) },
                    )
                } else {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.key_expand)) },
                        onClick = { moreExpanded = false; sink.onOneHandedChanged(OneHandedSide.OFF) },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.key_switch_side)) },
                        onClick = {
                            moreExpanded = false
                            sink.onOneHandedChanged(if (state.oneHanded == OneHandedSide.LEFT) OneHandedSide.RIGHT else OneHandedSide.LEFT)
                        },
                    )
                }
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.key_settings)) },
                    onClick = { moreExpanded = false; sink.onOpenSettings() },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.key_hide)) },
                    onClick = { moreExpanded = false; sink.onHideKeyboard() },
                )
            }
        }
    }
}

@Composable
private fun ToolbarIconButton(
    icon: ImageVector,
    description: String,
    tokens: KeyboardTokens,
    selected: Boolean = false,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(tokens.toolbarHeight)
            .clip(CircleShape)
            .background(if (selected) tokens.functionKeyBackground else Color.Transparent)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (selected) tokens.iconTintActive else tokens.iconTint,
            modifier = Modifier.size(21.dp),
        )
    }
}

// ---------------------------------------------------------------------------
// One-handed frame
// ---------------------------------------------------------------------------

/**
 * Pins the key grid to one side and dims the other side into dead space.
 *
 * A fraction, not a fixed width, so the result is proportional on every screen.
 * The two handles expand back to full width and flip the side without leaving
 * the keyboard.
 */
@Composable
private fun OneHandedFrame(
    side: OneHandedSide,
    widthFraction: Float,
    tokens: KeyboardTokens,
    onExpand: () -> Unit,
    onSwitchSide: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    if (side == OneHandedSide.OFF) {
        content()
        return
    }
    val fraction = widthFraction.coerceIn(0.6f, 0.92f)
    BoxWithConstraints(modifier.fillMaxSize()) {
        val left = side == OneHandedSide.LEFT
        val safeFraction = fraction.coerceAtMost((1f - 48.dp / maxWidth).coerceIn(0.6f, 0.92f))
        Box(Modifier.align(if (left) Alignment.CenterStart else Alignment.CenterEnd)
            .fillMaxWidth(safeFraction).fillMaxHeight()) { content() }
        Column(
            Modifier.align(if (left) Alignment.CenterEnd else Alignment.CenterStart).fillMaxWidth(1f - safeFraction),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            HandleButton(Icons.Filled.Fullscreen, stringResource(R.string.key_expand), tokens, onExpand)
            HandleButton(Icons.Filled.SwapHoriz, stringResource(R.string.key_switch_side), tokens, onSwitchSide)
        }
    }
}

@Composable
private fun HandleButton(
    icon: ImageVector,
    description: String,
    tokens: KeyboardTokens,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(tokens.toolbarHeight)
            .clip(RoundedCornerShape(tokens.functionCornerRadius))
            .background(tokens.functionKeyBackground)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tokens.functionKeyLabel,
            modifier = Modifier.size(20.dp),
        )
    }
}
