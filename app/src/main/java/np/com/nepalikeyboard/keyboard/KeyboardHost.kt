package np.com.nepalikeyboard.keyboard

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.EmojiEmotions
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.OpenWith
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.ViewWeek
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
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
import np.com.nepalikeyboard.util.EmojiCatalog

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
    var moreExpanded by remember(state.panel, state.toolbarVisible) { mutableStateOf(false) }
    var searchSkinToneTarget by remember(state.panel, state.emojiSearchActive, state.emojiQuery) {
        mutableStateOf<String?>(null)
    }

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
                moreExpanded = moreExpanded,
                onToggleMore = { moreExpanded = !moreExpanded },
                onDismissMore = { moreExpanded = false },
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
                ImePanel.EMOJI -> if (state.emojiSearchActive) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        EmojiSearchStrip(
                            state = state,
                            sink = sink,
                            onOpenSkinTones = { searchSkinToneTarget = it },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OneHandedFrame(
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
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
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
                } else {
                    EmojiPanel(
                        state = state,
                        sink = sink,
                        modifier = Modifier.fillMaxSize(),
                    )
                }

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

                ImePanel.VOICE -> VoicePanel(
                    state = state,
                    sink = sink,
                    modifier = Modifier.fillMaxSize(),
                )

                ImePanel.HANDWRITING -> HandwritingPanel(
                    state = state,
                    sink = sink,
                    modifier = Modifier.fillMaxSize(),
                )

                ImePanel.TEXT_EDITING -> TextEditingPanel(
                    state = state,
                    sink = sink,
                    feedback = feedback,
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

            val activeSearchSkinTarget = searchSkinToneTarget
            if (state.panel == ImePanel.EMOJI && state.emojiSearchActive && activeSearchSkinTarget != null) {
                val variants = remember(activeSearchSkinTarget) {
                    EmojiCatalog.skinToneVariants(activeSearchSkinTarget)
                }
                if (variants.isNotEmpty()) {
                    SkinTonePickerOverlay(
                        variants = variants,
                        tokens = tokens,
                        onSelect = { chosen ->
                            searchSkinToneTarget = null
                            sink.onEmojiSelected(chosen)
                        },
                        onDismiss = { searchSkinToneTarget = null },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }

            if (moreExpanded && state.toolbarVisible) {
                MoreActionsOverlay(
                    oneHanded = state.oneHanded,
                    tokens = tokens,
                    onAction = { action ->
                        moreExpanded = false
                        when (action) {
                            MoreMenuAction.TEXT_EDITING -> sink.onPanelRequested(ImePanel.TEXT_EDITING)
                            MoreMenuAction.ENABLE_ONE_HANDED -> sink.onOneHandedChanged(OneHandedSide.LEFT)
                            MoreMenuAction.EXPAND_KEYBOARD -> sink.onOneHandedChanged(OneHandedSide.OFF)
                            MoreMenuAction.SWITCH_ONE_HANDED_SIDE -> sink.onOneHandedChanged(
                                if (state.oneHanded == OneHandedSide.LEFT) {
                                    OneHandedSide.RIGHT
                                } else {
                                    OneHandedSide.LEFT
                                },
                            )
                            MoreMenuAction.OPEN_SETTINGS -> sink.onOpenSettings()
                            MoreMenuAction.HIDE_KEYBOARD -> sink.onHideKeyboard()
                        }
                    },
                    onDismiss = { moreExpanded = false },
                    modifier = Modifier.fillMaxSize(),
                )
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
    moreExpanded: Boolean,
    onToggleMore: () -> Unit,
    onDismissMore: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalKeyboardTokens.current
    val hasUndo = state.undo != null && !state.isSecure
    val hasSuggestions = (state.suggestionsVisible || state.panel == ImePanel.HANDWRITING) &&
        (state.candidates.isNotEmpty() || state.romanBuffer.isNotEmpty())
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
                    .clickable(role = Role.Button) {
                        onDismissMore()
                        expanded = !expanded
                    }
                    .padding(4.dp).background(tokens.accentKeyBackground, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(if (toolsShown) Icons.Filled.ChevronRight else Icons.Filled.GridView,
                    toggleLabel, Modifier.size(20.dp), tint = tokens.accentKeyLabel)
            }
        }
        Box(Modifier.weight(1f).fillMaxHeight()) {
            if (toolsShown) {
                KeyboardToolbar(
                    state = state,
                    sink = sink,
                    scriptLabel = scriptLabel,
                    moreExpanded = moreExpanded,
                    onToggleMore = onToggleMore,
                    onDismissMore = onDismissMore,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                SuggestionStrip(state, sink, Modifier.fillMaxSize())
            }
        }
    }
}

@Composable
private fun KeyboardToolbar(
    state: ImeUiState,
    sink: KeyboardActionSink,
    scriptLabel: String,
    moreExpanded: Boolean,
    onToggleMore: () -> Unit,
    onDismissMore: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalKeyboardTokens.current
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            ToolbarIconButton(
                icon = Icons.Filled.Language,
                description = stringResource(R.string.key_change_mode, scriptLabel),
                tokens = tokens,
                onClick = { onDismissMore(); sink.onCycleModeRequested() },
            )
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            ToolbarIconButton(
                icon = Icons.Filled.EmojiEmotions,
                description = stringResource(R.string.key_emoji),
                tokens = tokens,
                selected = state.panel == ImePanel.EMOJI,
                onClick = { onDismissMore(); sink.onPanelRequested(ImePanel.EMOJI) },
            )
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            ToolbarIconButton(
                icon = Icons.Filled.ContentPaste,
                description = stringResource(R.string.key_clipboard),
                tokens = tokens,
                selected = state.panel == ImePanel.CLIPBOARD,
                onClick = { onDismissMore(); sink.onPanelRequested(ImePanel.CLIPBOARD) },
            )
        }
        if (!state.isSecure) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                ToolbarIconButton(
                    icon = Icons.Filled.AutoFixHigh,
                    description = stringResource(R.string.key_write_tools),
                    tokens = tokens,
                    selected = state.panel == ImePanel.WRITE,
                    onClick = { onDismissMore(); sink.onPanelRequested(ImePanel.WRITE) },
                )
            }
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                ToolbarIconButton(
                    icon = Icons.Filled.Draw,
                    description = stringResource(R.string.key_handwriting),
                    tokens = tokens,
                    selected = state.panel == ImePanel.HANDWRITING,
                    onClick = { onDismissMore(); sink.onPanelRequested(ImePanel.HANDWRITING) },
                )
            }
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            ToolbarIconButton(
                icon = Icons.Filled.Tune,
                description = stringResource(R.string.layout_sheet_title),
                tokens = tokens,
                selected = state.panel == ImePanel.LAYOUT,
                onClick = { onDismissMore(); sink.onPanelRequested(ImePanel.LAYOUT) },
            )
        }
        if (state.voiceInputAvailable && !state.isSecure) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                ToolbarIconButton(
                    icon = Icons.Filled.Mic,
                    description = stringResource(R.string.key_voice),
                    tokens = tokens,
                    selected = state.panel == ImePanel.VOICE,
                    onClick = { onDismissMore(); sink.onVoiceInputRequested() },
                )
            }
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            ToolbarIconButton(
                icon = Icons.Filled.MoreHoriz,
                description = stringResource(R.string.key_more_actions),
                tokens = tokens,
                selected = moreExpanded,
                onClick = onToggleMore,
            )
        }
    }
}

internal enum class MoreMenuAction {
    TEXT_EDITING,
    ENABLE_ONE_HANDED,
    EXPAND_KEYBOARD,
    SWITCH_ONE_HANDED_SIDE,
    OPEN_SETTINGS,
    HIDE_KEYBOARD,
}

internal fun moreMenuActions(oneHanded: OneHandedSide): List<MoreMenuAction> = buildList {
    add(MoreMenuAction.TEXT_EDITING)
    if (oneHanded == OneHandedSide.OFF) {
        add(MoreMenuAction.ENABLE_ONE_HANDED)
    } else {
        add(MoreMenuAction.EXPAND_KEYBOARD)
        add(MoreMenuAction.SWITCH_ONE_HANDED_SIDE)
    }
    add(MoreMenuAction.OPEN_SETTINGS)
    add(MoreMenuAction.HIDE_KEYBOARD)
}

/**
 * In-window overflow menu for the toolbar's More (3-dot) button.
 *
 * Rendered inside [KeyboardHost]'s own IME window rather than using Compose's
 * `DropdownMenu` / `Popup`, because creating a focusable popup window from an
 * `InputMethodService` throws `BadTokenException` or steals focus and dismisses
 * the keyboard.
 */
@Composable
private fun MoreActionsOverlay(
    oneHanded: OneHandedSide,
    tokens: KeyboardTokens,
    onAction: (MoreMenuAction) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val actions = remember(oneHanded) { moreMenuActions(oneHanded) }
    val scrimInteraction = remember { MutableInteractionSource() }

    Box(
        modifier = modifier
            .background(Color.Black.copy(alpha = 0.24f))
            .clickable(
                interactionSource = scrimInteraction,
                indication = null,
                onClick = onDismiss,
            )
            .padding(top = 4.dp, end = 8.dp, start = 8.dp, bottom = 8.dp),
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .widthIn(min = 188.dp, max = 240.dp)
                .shadow(6.dp, MoreMenuCardShape)
                .clip(MoreMenuCardShape)
                .background(tokens.panelSurface)
                .border(1.dp, tokens.divider, MoreMenuCardShape)
                .padding(vertical = 4.dp),
        ) {
            actions.forEach { action ->
                val (icon, labelRes) = when (action) {
                    MoreMenuAction.TEXT_EDITING -> Icons.Filled.OpenWith to R.string.key_text_editing
                    MoreMenuAction.ENABLE_ONE_HANDED -> Icons.Filled.ViewWeek to R.string.key_one_handed
                    MoreMenuAction.EXPAND_KEYBOARD -> Icons.Filled.Fullscreen to R.string.key_expand
                    MoreMenuAction.SWITCH_ONE_HANDED_SIDE -> Icons.Filled.SwapHoriz to R.string.key_switch_side
                    MoreMenuAction.OPEN_SETTINGS -> Icons.Filled.Settings to R.string.key_settings
                    MoreMenuAction.HIDE_KEYBOARD -> Icons.Filled.KeyboardArrowDown to R.string.key_hide
                }
                val label = stringResource(labelRes)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .clickable(role = Role.Button) { onAction(action) }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = tokens.iconTint,
                        modifier = Modifier.size(19.dp),
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = label,
                        color = tokens.keyLabel,
                        fontSize = 14.sp,
                        maxLines = 1,
                    )
                }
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

private val MoreMenuCardShape = RoundedCornerShape(14.dp)
