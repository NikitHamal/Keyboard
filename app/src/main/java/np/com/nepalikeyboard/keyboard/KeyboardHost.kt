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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.SideEffect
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
internal val IdleVoiceMeterFlow: StateFlow<Float> = MutableStateFlow(0f).asStateFlow()

@Composable
fun KeyboardHost(
    state: ImeUiState,
    sink: KeyboardActionSink,
    modifier: Modifier = Modifier,
    bottomInsetPx: Int = 0,
    voiceMeterLevel: StateFlow<Float> = IdleVoiceMeterFlow,
) {
    val tokens = LocalKeyboardTokens.current
    val view = LocalView.current
    val bottomInset = with(androidx.compose.ui.platform.LocalDensity.current) { bottomInsetPx.toDp() }
    val feedback = remember(view) { KeyboardFeedback(view) }
    DisposableEffect(feedback) {
        onDispose { feedback.release() }
    }

    val interaction = remember { KeyboardInteractionState() }
    val glideTypingEnabled = state.glideTypingEnabled && !state.isSecure && !state.emojiSearchActive
    val gestureConfig = remember(
        state.swipeDeleteEnabled,
        state.cursorDragEnabled,
        state.longPressSymbols,
        state.cursorGlideSpeed,
        glideTypingEnabled,
        state.glideTrailEnabled,
        state.feedback,
    ) {
        KeyboardGestureConfig(
            swipeDeleteEnabled = state.swipeDeleteEnabled,
            cursorDragEnabled = state.cursorDragEnabled,
            longPressEnabled = state.longPressSymbols,
            cursorGlideSpeed = state.cursorGlideSpeed,
            glideTypingEnabled = glideTypingEnabled,
            glideTrailEnabled = state.glideTrailEnabled,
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
    var overflowToolbarActions by remember { mutableStateOf<List<ToolbarAction>>(emptyList()) }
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
                onOverflowActionsChanged = { next ->
                    if (overflowToolbarActions != next) {
                        overflowToolbarActions = next
                    }
                },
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
                    voiceMeterLevel = voiceMeterLevel,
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
                    overflowActions = overflowToolbarActions,
                    activePanel = state.panel,
                    oneHanded = state.oneHanded,
                    tokens = tokens,
                    onToolbarAction = { toolbarAction ->
                        moreExpanded = false
                        dispatchToolbarAction(toolbarAction, sink)
                    },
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
    onOverflowActionsChanged: (List<ToolbarAction>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalKeyboardTokens.current
    val hasUndo = state.undo != null && !state.isSecure
    val hasRecentClipboard = state.recentClipboardChip != null && !state.isSecure
    val hasSuggestions = (state.suggestionsVisible || state.panel == ImePanel.HANDWRITING) &&
        (state.candidates.isNotEmpty() || state.romanBuffer.isNotEmpty())
    val showStrip = hasSuggestions || hasUndo || hasRecentClipboard || state.isSecure
    var expanded by remember(state.panel, state.undo, state.recentClipboardChip) { mutableStateOf(false) }
    val toolsShown = state.toolbarVisible && (expanded || !showStrip)
    val oneHandedActive = state.oneHanded != OneHandedSide.OFF &&
        (state.panel == ImePanel.NONE || (state.panel == ImePanel.EMOJI && state.emojiSearchActive))

    BoxWithConstraints(modifier = modifier.background(tokens.suggestionBackground)) {
        val barFraction = if (oneHandedActive) {
            oneHandedSafeFraction(
                widthFraction = state.oneHandedWidthFraction,
                maxWidthDp = maxWidth.value,
                handleWidthDp = tokens.toolbarHeight.value,
            )
        } else {
            1f
        }
        val barAlignment = when {
            !oneHandedActive -> Alignment.CenterStart
            state.oneHanded == OneHandedSide.LEFT -> Alignment.CenterStart
            else -> Alignment.CenterEnd
        }
        Row(
            modifier = Modifier
                .align(barAlignment)
                .fillMaxWidth(barFraction)
                .fillMaxHeight()
                .padding(horizontal = tokens.sidePadding),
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
                        onOverflowActionsChanged = onOverflowActionsChanged,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    SuggestionStrip(state, sink, Modifier.fillMaxSize())
                }
            }
        }
    }
}

internal enum class ToolbarAction {
    LANGUAGE,
    EMOJI,
    VOICE,
    CLIPBOARD,
    WRITE,
    HANDWRITING,
    LAYOUT,
}

internal data class ToolbarLayoutPlan(
    val inlineActions: List<ToolbarAction>,
    val overflowActions: List<ToolbarAction>,
)

internal fun eligibleToolbarActions(
    isSecure: Boolean,
    voiceInputAvailable: Boolean,
): List<ToolbarAction> = buildList {
    add(ToolbarAction.LANGUAGE)
    add(ToolbarAction.EMOJI)
    if (voiceInputAvailable && !isSecure) add(ToolbarAction.VOICE)
    add(ToolbarAction.CLIPBOARD)
    if (!isSecure) add(ToolbarAction.WRITE)
    if (!isSecure) add(ToolbarAction.HANDWRITING)
    add(ToolbarAction.LAYOUT)
}

internal fun planToolbarActions(
    availableWidthDp: Float,
    slotWidthDp: Float,
    isSecure: Boolean,
    voiceInputAvailable: Boolean,
): ToolbarLayoutPlan {
    val maxSlots = if (slotWidthDp > 0f) {
        (availableWidthDp / slotWidthDp).toInt().coerceAtLeast(2)
    } else {
        2
    }
    val eligible = eligibleToolbarActions(
        isSecure = isSecure,
        voiceInputAvailable = voiceInputAvailable,
    )
    val inlineCapacity = (maxSlots - 1).coerceAtLeast(1)
    return ToolbarLayoutPlan(
        inlineActions = eligible.take(inlineCapacity),
        overflowActions = eligible.drop(inlineCapacity),
    )
}

private fun dispatchToolbarAction(action: ToolbarAction, sink: KeyboardActionSink) {
    when (action) {
        ToolbarAction.LANGUAGE -> sink.onCycleModeRequested()
        ToolbarAction.EMOJI -> sink.onPanelRequested(ImePanel.EMOJI)
        ToolbarAction.VOICE -> sink.onVoiceInputRequested()
        ToolbarAction.CLIPBOARD -> sink.onPanelRequested(ImePanel.CLIPBOARD)
        ToolbarAction.WRITE -> sink.onPanelRequested(ImePanel.WRITE)
        ToolbarAction.HANDWRITING -> sink.onPanelRequested(ImePanel.HANDWRITING)
        ToolbarAction.LAYOUT -> sink.onPanelRequested(ImePanel.LAYOUT)
    }
}

private fun toolbarActionIcon(action: ToolbarAction): ImageVector = when (action) {
    ToolbarAction.LANGUAGE -> Icons.Filled.Language
    ToolbarAction.EMOJI -> Icons.Filled.EmojiEmotions
    ToolbarAction.VOICE -> Icons.Filled.Mic
    ToolbarAction.CLIPBOARD -> Icons.Filled.ContentPaste
    ToolbarAction.WRITE -> Icons.Filled.AutoFixHigh
    ToolbarAction.HANDWRITING -> Icons.Filled.Draw
    ToolbarAction.LAYOUT -> Icons.Filled.Tune
}

private fun toolbarActionSelected(action: ToolbarAction, panel: ImePanel): Boolean = when (action) {
    ToolbarAction.LANGUAGE -> false
    ToolbarAction.EMOJI -> panel == ImePanel.EMOJI
    ToolbarAction.VOICE -> panel == ImePanel.VOICE
    ToolbarAction.CLIPBOARD -> panel == ImePanel.CLIPBOARD
    ToolbarAction.WRITE -> panel == ImePanel.WRITE
    ToolbarAction.HANDWRITING -> panel == ImePanel.HANDWRITING
    ToolbarAction.LAYOUT -> panel == ImePanel.LAYOUT
}

@Composable
private fun toolbarActionDescription(action: ToolbarAction, scriptLabel: String): String = when (action) {
    ToolbarAction.LANGUAGE -> stringResource(R.string.key_change_mode, scriptLabel)
    ToolbarAction.EMOJI -> stringResource(R.string.key_emoji)
    ToolbarAction.VOICE -> stringResource(R.string.key_voice)
    ToolbarAction.CLIPBOARD -> stringResource(R.string.key_clipboard)
    ToolbarAction.WRITE -> stringResource(R.string.key_write_tools)
    ToolbarAction.HANDWRITING -> stringResource(R.string.key_handwriting)
    ToolbarAction.LAYOUT -> stringResource(R.string.layout_sheet_title)
}

@Composable
private fun toolbarOverflowLabel(action: ToolbarAction): String = when (action) {
    ToolbarAction.LANGUAGE -> stringResource(R.string.key_language_switch)
    ToolbarAction.EMOJI -> stringResource(R.string.key_emoji)
    ToolbarAction.VOICE -> stringResource(R.string.key_voice)
    ToolbarAction.CLIPBOARD -> stringResource(R.string.key_clipboard)
    ToolbarAction.WRITE -> stringResource(R.string.key_write_tools)
    ToolbarAction.HANDWRITING -> stringResource(R.string.key_handwriting)
    ToolbarAction.LAYOUT -> stringResource(R.string.key_layout)
}

@Composable
private fun KeyboardToolbar(
    state: ImeUiState,
    sink: KeyboardActionSink,
    scriptLabel: String,
    moreExpanded: Boolean,
    onToggleMore: () -> Unit,
    onDismissMore: () -> Unit,
    onOverflowActionsChanged: (List<ToolbarAction>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalKeyboardTokens.current
    BoxWithConstraints(modifier = modifier) {
        val plan = remember(maxWidth, tokens.toolbarHeight, state.isSecure, state.voiceInputAvailable) {
            planToolbarActions(
                availableWidthDp = maxWidth.value,
                slotWidthDp = tokens.toolbarHeight.value,
                isSecure = state.isSecure,
                voiceInputAvailable = state.voiceInputAvailable,
            )
        }
        SideEffect {
            onOverflowActionsChanged(plan.overflowActions)
        }
        Row(
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            plan.inlineActions.forEach { action ->
                ToolbarIconButton(
                    icon = toolbarActionIcon(action),
                    description = toolbarActionDescription(action, scriptLabel),
                    tokens = tokens,
                    selected = toolbarActionSelected(action, state.panel),
                    onClick = {
                        onDismissMore()
                        dispatchToolbarAction(action, sink)
                    },
                )
            }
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
    overflowActions: List<ToolbarAction>,
    activePanel: ImePanel,
    oneHanded: OneHandedSide,
    tokens: KeyboardTokens,
    onToolbarAction: (ToolbarAction) -> Unit,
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
                .verticalScroll(rememberScrollState())
                .padding(vertical = 4.dp),
        ) {
            if (overflowActions.isNotEmpty()) {
                overflowActions.forEach { toolbarAction ->
                    val selected = toolbarActionSelected(toolbarAction, activePanel)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .background(if (selected) tokens.functionKeyBackground else Color.Transparent)
                            .clickable(role = Role.Button) { onToolbarAction(toolbarAction) }
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = toolbarActionIcon(toolbarAction),
                            contentDescription = null,
                            tint = if (selected) tokens.iconTintActive else tokens.iconTint,
                            modifier = Modifier.size(19.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = toolbarOverflowLabel(toolbarAction),
                            color = if (selected) tokens.iconTintActive else tokens.keyLabel,
                            fontSize = 14.sp,
                            maxLines = 1,
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .height(1.dp)
                        .background(tokens.divider),
                )
            }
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
internal fun oneHandedSafeFraction(
    widthFraction: Float,
    maxWidthDp: Float,
    handleWidthDp: Float = 48f,
): Float {
    val fraction = widthFraction.coerceIn(0.6f, 0.92f)
    if (maxWidthDp <= 0f) return fraction
    return fraction.coerceAtMost((1f - handleWidthDp / maxWidthDp).coerceIn(0.6f, 0.92f))
}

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
    BoxWithConstraints(modifier.fillMaxSize()) {
        val left = side == OneHandedSide.LEFT
        val safeFraction = oneHandedSafeFraction(
            widthFraction = widthFraction,
            maxWidthDp = maxWidth.value,
            handleWidthDp = tokens.toolbarHeight.value,
        )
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
