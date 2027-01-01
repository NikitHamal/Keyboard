package np.com.nepalikeyboard.keyboard

import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.automirrored.filled.KeyboardReturn
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Search
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.EmojiEmotions
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardCapslock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.ViewWeek
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.withTimeoutOrNull
import np.com.nepalikeyboard.R
import np.com.nepalikeyboard.engine.unicode.Devanagari
import np.com.nepalikeyboard.ime.ImePanel
import np.com.nepalikeyboard.ime.KeyboardActionSink
import np.com.nepalikeyboard.ui.theme.KeyboardTokens
import np.com.nepalikeyboard.ui.theme.LocalKeyboardTokens
import np.com.nepalikeyboard.ui.theme.devanagariStyle
import np.com.nepalikeyboard.ui.theme.latinStyle

/** Everything the pointer state machine needs from settings. */
@Immutable
data class KeyboardGestureConfig(
    val cursorDragEnabled: Boolean,
    val swipeDeleteEnabled: Boolean,
    val longPressEnabled: Boolean,
    val cursorGlideSpeed: Float,
    val feedback: FeedbackConfig,
    val glideTypingEnabled: Boolean = true,
    val glideTrailEnabled: Boolean = true,
) {
    companion object {
        val Default = KeyboardGestureConfig(
            cursorDragEnabled = true,
            swipeDeleteEnabled = true,
            longPressEnabled = true,
            cursorGlideSpeed = 1f,
            feedback = FeedbackConfig.Off,
            glideTypingEnabled = true,
            glideTrailEnabled = true,
        )
    }
}

/**
 * Mutable, hoisted interaction state for the key grid.
 *
 * Lives outside the composable so the pointer loop can mutate it without
 * capturing lambdas (which would allocate on every pointer event). Compose reads
 * it as ordinary snapshot state inside narrow key and overlay scopes, so a press
 * only recomposes the affected key caps and preview bubble.
 */
@Stable
class KeyboardInteractionState {
    var pressedIndex by mutableIntStateOf(-1)
    var longPressKey by mutableStateOf<KeyDef?>(null)
    var longPressKeyIndex by mutableIntStateOf(-1)
    var longPressOptions by mutableStateOf<List<String>>(emptyList())
    var longPressSelected by mutableIntStateOf(0)
    var glidingCursor by mutableStateOf(false)
    var glidingDelete by mutableStateOf(false)
    var glideActive by mutableStateOf(false)
    var glideTrailVersion by mutableIntStateOf(0)

    /** Fixed-size primitive buffers for zero-allocation multi-key glide capture. */
    val glideXs = FloatArray(MAX_GLIDE_POINTS)
    val glideYs = FloatArray(MAX_GLIDE_POINTS)
    var glidePointCount: Int = 0
        private set

    fun startGlidePath(x: Float, y: Float) {
        glideXs[0] = x
        glideYs[0] = y
        glidePointCount = 1
        glideTrailVersion++
    }

    fun appendGlidePoint(x: Float, y: Float, minStepPx: Float) {
        val count = glidePointCount
        if (count <= 0) {
            startGlidePath(x, y)
            return
        }
        val dx = x - glideXs[count - 1]
        val dy = y - glideYs[count - 1]
        if (minStepPx > 0f && dx * dx + dy * dy < minStepPx * minStepPx) return
        if (count < MAX_GLIDE_POINTS) {
            glideXs[count] = x
            glideYs[count] = y
            glidePointCount = count + 1
        } else {
            var write = 1
            var read = 2
            while (read < MAX_GLIDE_POINTS) {
                glideXs[write] = glideXs[read]
                glideYs[write] = glideYs[read]
                write++
                read += 2
            }
            glideXs[write] = x
            glideYs[write] = y
            glidePointCount = write + 1
        }
        glideTrailVersion++
    }

    fun clearGlidePath() {
        glideActive = false
        if (glidePointCount != 0) {
            glidePointCount = 0
            glideTrailVersion++
        }
    }

    fun clearLongPress() {
        longPressKey = null
        longPressKeyIndex = -1
        longPressOptions = emptyList()
        longPressSelected = 0
    }

    fun clearAll() {
        pressedIndex = -1
        clearLongPress()
        glidingCursor = false
        glidingDelete = false
        clearGlidePath()
    }

    companion object {
        const val MAX_GLIDE_POINTS = 128
    }
}

internal interface KeyboardRecompositionObserver {
    fun onSurfaceConstraintsComposed() = Unit
    fun onKeyGridComposed() = Unit
    fun onKeyCapComposed(key: KeyDef, pressed: Boolean, gliding: Boolean) = Unit
}

internal val LocalKeyboardRecompositionObserver = staticCompositionLocalOf<KeyboardRecompositionObserver?> { null }

/**
 * The key grid.
 *
 * Rendering: one custom [Layout] whose measure policy writes every key rectangle
 * into [KeyboardGeometry]. Placement happens once per size change, and hit
 * testing during a gesture is pure integer arithmetic against those arrays.
 *
 * Input: a single pointer handler for the whole keyboard (not one per key)
 * implements press, slide-to-select, long-press popups, space-bar caret gliding
 * and swipe-to-delete in one state machine - see [keyboardGestures].
 */
@Composable
fun KeyboardSurface(
    layout: KeyboardLayout,
    interaction: KeyboardInteractionState,
    sink: KeyboardActionSink,
    gestureConfig: KeyboardGestureConfig,
    feedback: KeyboardFeedback,
    actionLabel: String,
    scriptLabel: String,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalKeyboardTokens.current
    val geometry = remember { KeyboardGeometry() }

    // Holding the latest values in snapshot state keeps the pointerInput block
    // stable (it never restarts) while still seeing fresh settings and callbacks.
    val sinkState = rememberUpdatedState(sink)
    val layoutState = rememberUpdatedState(layout)
    val configState = rememberUpdatedState(gestureConfig)
    val feedbackState = rememberUpdatedState(feedback)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(tokens.keyboardBackground),
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            LocalKeyboardRecompositionObserver.current?.onSurfaceConstraintsComposed()
            val rowCount = layout.rows.size.coerceAtLeast(1)
            val keyHeightDp: Dp = maxHeight / rowCount
            val devanagari = layout.id == LayoutId.DEVANAGARI || layout.id == LayoutId.DEVANAGARI_ALT
            val labelSize: TextUnit = (keyHeightDp.value * if (devanagari) 0.42f else 0.40f)
                .coerceIn(MIN_LABEL_SP, MAX_LABEL_SP)
                .sp
            val actionSize: TextUnit = (keyHeightDp.value * 0.26f).coerceIn(9f, 15f).sp

            KeyGrid(
                layout = layout,
                geometry = geometry,
                interaction = interaction,
                tokens = tokens,
                sinkState = sinkState,
                layoutState = layoutState,
                configState = configState,
                feedbackState = feedbackState,
                labelSize = labelSize,
                actionSize = actionSize,
                actionLabel = actionLabel,
                scriptLabel = scriptLabel,
            )

            GlideTrailOverlay(
                interaction = interaction,
                enabled = gestureConfig.glideTypingEnabled && gestureConfig.glideTrailEnabled,
                tokens = tokens,
            )

            KeyPreviewOverlay(
                layout = layout,
                interaction = interaction,
                geometry = geometry,
                tokens = tokens,
                labelSize = labelSize,
            )
        }

        LongPressOverlayHost(
            interaction = interaction,
            geometry = geometry,
            tokens = tokens,
        )
    }
}

@Composable
private fun GlideTrailOverlay(
    interaction: KeyboardInteractionState,
    enabled: Boolean,
    tokens: KeyboardTokens,
) {
    if (!enabled) return
    val active = interaction.glideActive
    val version = interaction.glideTrailVersion
    if (!active || interaction.glidePointCount < 2) return
    val trailColor = tokens.enterBackground
    Canvas(modifier = Modifier.fillMaxSize()) {
        @Suppress("UNUSED_VARIABLE")
        val drawVersion = version
        val count = interaction.glidePointCount
        if (count < 2) return@Canvas
        val xs = interaction.glideXs
        val ys = interaction.glideYs
        val minStrokePx = GLIDE_TRAIL_MIN_WIDTH_DP.dp.toPx()
        val maxStrokePx = GLIDE_TRAIL_MAX_WIDTH_DP.dp.toPx()
        val segments = count - 1
        val tailStart = (segments - GLIDE_TRAIL_TAIL_SEGMENTS).coerceAtLeast(0)
        val visibleSegments = (segments - tailStart).coerceAtLeast(1)
        for (i in tailStart until segments) {
            val progress = (i - tailStart + 1).toFloat() / visibleSegments.toFloat()
            val alpha = (0.12f + 0.78f * progress * progress).coerceIn(0f, 0.9f)
            val strokeWidth = minStrokePx + (maxStrokePx - minStrokePx) * progress
            drawLine(
                color = trailColor.copy(alpha = alpha),
                start = Offset(xs[i], ys[i]),
                end = Offset(xs[i + 1], ys[i + 1]),
                strokeWidth = strokeWidth,
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
private fun KeyPreviewOverlay(
    layout: KeyboardLayout,
    interaction: KeyboardInteractionState,
    geometry: KeyboardGeometry,
    tokens: KeyboardTokens,
    labelSize: TextUnit,
) {
    if (interaction.glideActive) return
    val pressedIdx = interaction.pressedIndex
    val pressedKey = layout.keyAt(pressedIdx)
    if (pressedKey != null &&
        (pressedKey.kind == KeyKind.CHARACTER || pressedKey.kind == KeyKind.PERIOD || pressedKey.kind == KeyKind.COMMA) &&
        pressedKey.label.isNotEmpty() &&
        interaction.longPressKey == null
    ) {
        KeyPreviewBubble(
            key = pressedKey,
            index = pressedIdx,
            geometry = geometry,
            tokens = tokens,
            labelSize = labelSize,
        )
    }
}

@Composable
private fun LongPressOverlayHost(
    interaction: KeyboardInteractionState,
    geometry: KeyboardGeometry,
    tokens: KeyboardTokens,
) {
    val heldKey = interaction.longPressKey
    if (heldKey != null) {
        LongPressOverlay(
            key = heldKey,
            keyIndex = interaction.longPressKeyIndex,
            geometry = geometry,
            options = interaction.longPressOptions,
            selectedIndex = interaction.longPressSelected,
            tokens = tokens,
        )
    }
}

@Composable
private fun KeyGrid(
    layout: KeyboardLayout,
    geometry: KeyboardGeometry,
    interaction: KeyboardInteractionState,
    tokens: KeyboardTokens,
    sinkState: State<KeyboardActionSink>,
    layoutState: State<KeyboardLayout>,
    configState: State<KeyboardGestureConfig>,
    feedbackState: State<KeyboardFeedback>,
    labelSize: TextUnit,
    actionSize: TextUnit,
    actionLabel: String,
    scriptLabel: String,
) {
    LocalKeyboardRecompositionObserver.current?.onKeyGridComposed()
    val keys = layout.keys
    val measurePolicy: MeasurePolicy = remember(geometry, layout) { keyGridMeasurePolicy(geometry, layout) }
    val densityScale = LocalDensity.current.density
    val gestureModifier = remember(geometry, interaction, densityScale) {
        Modifier.keyboardGestures(
            geometry = geometry,
            interaction = interaction,
            densityScale = densityScale,
            layoutState = layoutState,
            sinkState = sinkState,
            configState = configState,
            feedbackState = feedbackState,
        )
    }

    Layout(
        content = {
            for (index in keys.indices) {
                InteractiveKeyCap(
                    key = keys[index],
                    index = index,
                    interaction = interaction,
                    tokens = tokens,
                    labelSize = labelSize,
                    actionSize = actionSize,
                    actionLabel = actionLabel,
                    scriptLabel = scriptLabel,
                    sinkState = sinkState,
                )
            }
        },
        modifier = Modifier
            .fillMaxSize()
            .then(gestureModifier),
        measurePolicy = measurePolicy,
    )
}

@Composable
private fun InteractiveKeyCap(
    key: KeyDef,
    index: Int,
    interaction: KeyboardInteractionState,
    tokens: KeyboardTokens,
    labelSize: TextUnit,
    actionSize: TextUnit,
    actionLabel: String,
    scriptLabel: String,
    sinkState: State<KeyboardActionSink>,
) {
    val pressed by remember(interaction, index) {
        derivedStateOf { interaction.pressedIndex == index }
    }
    val gliding = when (key.kind) {
        KeyKind.SPACE -> interaction.glidingCursor
        KeyKind.BACKSPACE -> interaction.glidingDelete
        else -> false
    }
    KeyCap(
        key = key,
        pressed = pressed,
        gliding = gliding,
        tokens = tokens,
        labelSize = labelSize,
        actionSize = actionSize,
        actionLabel = actionLabel,
        scriptLabel = scriptLabel,
        sinkState = sinkState,
    )
}

/**
 * Measure policy for the key grid.
 *
 * Runs only when the layer or the available size changes: it records every key
 * rectangle into [geometry] and places the placeables at exactly those
 * coordinates, so visuals and hit-test data can never drift apart.
 */
private fun keyGridMeasurePolicy(geometry: KeyboardGeometry, layout: KeyboardLayout): MeasurePolicy =
    MeasurePolicy { measurables, constraints ->
        val width = constraints.maxWidth.coerceAtLeast(0)
        val height = constraints.maxHeight.coerceAtLeast(0)
        geometry.update(layout, width, height)

        val placeables = arrayOfNulls<Placeable>(measurables.size)
        for (index in measurables.indices) {
            placeables[index] = measurables[index].measure(
                Constraints.fixed(
                    geometry.width(index).coerceAtLeast(0),
                    geometry.height(index).coerceAtLeast(0),
                ),
            )
        }
        layout(width, height) {
            for (index in placeables.indices) {
                val placeable = placeables[index] ?: continue
                placeable.place(geometry.left(index), geometry.top(index))
            }
        }
    }

// ---------------------------------------------------------------------------
// Key cap
// ---------------------------------------------------------------------------

@Composable
internal fun KeyCap(
    key: KeyDef,
    pressed: Boolean,
    gliding: Boolean,
    tokens: KeyboardTokens,
    labelSize: TextUnit,
    actionSize: TextUnit,
    actionLabel: String,
    scriptLabel: String,
    sinkState: State<KeyboardActionSink>? = null,
) {
    val isEnter = key.kind == KeyKind.ENTER
    val isSpace = key.kind == KeyKind.SPACE
    val functionKey = key.kind != KeyKind.CHARACTER &&
        key.kind != KeyKind.COMMA && key.kind != KeyKind.PERIOD && !isSpace

    LocalKeyboardRecompositionObserver.current?.onKeyCapComposed(key, pressed, gliding)

    val restRadius = when {
        isEnter -> tokens.functionCornerRadius * 1.9f
        isSpace -> tokens.functionCornerRadius * 1.5f
        functionKey -> tokens.functionCornerRadius
        else -> tokens.keyCornerRadius
    }
    val pressedRadius = when {
        isEnter -> tokens.functionCornerRadius
        else -> restRadius * 1.4f
    }
    val restShape = remember(restRadius) { RoundedCornerShape(restRadius) }
    val pressedShape = remember(pressedRadius) { RoundedCornerShape(pressedRadius) }
    val shape = if (pressed) pressedShape else restShape
    val scale = if (pressed) tokens.keyPressedScale else 1f

    val background = when {
        isEnter -> if (pressed) tokens.enterPressed else tokens.enterBackground
        isSpace -> if (pressed) tokens.accentKeyPressed else tokens.accentKeyBackground
        functionKey -> if (pressed) tokens.functionKeyPressed else tokens.functionKeyBackground
        else -> if (pressed) tokens.keyBackgroundPressed else tokens.keyBackground
    }

    val labelColor = when {
        isEnter -> tokens.enterLabel
        isSpace || gliding || (pressed && !functionKey) -> tokens.accentKeyLabel
        functionKey -> tokens.functionKeyLabel
        else -> tokens.keyLabel
    }

    val hint = keyHint(key)
    val resolvedLabelRes = if (key.labelRes != 0) stringResource(key.labelRes) else ""
    val accessibilityLabel = keyAccessibilityLabel(key, actionLabel, scriptLabel, resolvedLabelRes)

    val gap = tokens.keyGap / 2

    Box(
        modifier = Modifier
            .padding(horizontal = gap, vertical = gap)
            .fillMaxSize()
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(shape)
            .background(if (gliding) tokens.accentKeyBackground else background)
            .semantics(mergeDescendants = true) {
                contentDescription = accessibilityLabel
                if (sinkState != null) {
                    role = Role.Button
                    onClick {
                        val sink = sinkState.value
                        sink.onKeyPressed(key)
                        sink.onKeyReleased(key)
                        true
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        KeyContent(
            key = key,
            labelSize = labelSize,
            actionSize = actionSize,
            actionLabel = actionLabel,
            scriptLabel = scriptLabel,
            color = labelColor,
        )
        if (hint != null) {
            val devanagariHint = isDevanagariHint(key, hint)
            Text(
                text = hint,
                style = if (devanagariHint) {
                    devanagariStyle((labelSize.value * 0.42f).coerceIn(8f, 11f).sp, FontWeight.Normal)
                } else {
                    latinStyle((labelSize.value * 0.46f).coerceAtLeast(8f).sp, FontWeight.Normal)
                },
                color = tokens.iconTint,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(
                        top = if (devanagariHint) 1.dp else 2.dp,
                        end = if (devanagariHint) 3.dp else 5.dp,
                    ),
                softWrap = false,
                maxLines = 1,
                overflow = TextOverflow.Visible,
            )
        }
    }
}

/** The floating glyph bubble Gboard shows above a pressed key. It may overlap the strip above. */
@Composable
private fun KeyPreviewBubble(
    key: KeyDef,
    index: Int,
    geometry: KeyboardGeometry,
    tokens: KeyboardTokens,
    labelSize: TextUnit,
) {
    val density = LocalDensity.current
    val keyW = geometry.width(index)
    val keyH = geometry.height(index)
    if (keyW <= 0 || keyH <= 0) return
    val bubbleW = (keyW * 1.5f).toInt()
    val bubbleH = (keyH * 1.3f).toInt()
    val maxX = (geometry.widthPx - bubbleW).coerceAtLeast(0)
    val x = (geometry.left(index) + keyW / 2 - bubbleW / 2).coerceIn(0, maxX)
    val y = geometry.top(index) - bubbleH + (keyH * 0.12f).toInt()
    val previewRadius = tokens.functionCornerRadius * 1.4f
    val shape = remember(previewRadius) { RoundedCornerShape(previewRadius) }
    val devanagari = key.labelStyle == KeyLabelStyle.DEVANAGARI || containsDevanagari(key.label)
    Box(
        modifier = Modifier
            .offset { IntOffset(x, y) }
            .width(with(density) { bubbleW.toDp() })
            .height(with(density) { bubbleH.toDp() })
            .clip(shape)
            .background(tokens.previewBackground),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = key.label,
            style = if (devanagari) {
                devanagariStyle(labelSize * 1.45f, FontWeight.Normal)
            } else {
                latinStyle(labelSize * 1.5f, FontWeight.Normal)
            },
            color = tokens.previewLabel,
            softWrap = false,
            maxLines = 1,
            overflow = TextOverflow.Visible,
        )
    }
}

@Composable
private fun KeyContent(
    key: KeyDef,
    labelSize: TextUnit,
    actionSize: TextUnit,
    actionLabel: String,
    scriptLabel: String,
    color: Color,
) {
    val label = key.label

    // Any key that carries a printable label renders it, in the font the script
    // demands. Space and Enter are the only keys whose label is overridden.
    if (label.isNotEmpty() && key.kind != KeyKind.SPACE && key.kind != KeyKind.ENTER) {
        val style = when {
            // A label decides its own font: the Devanagari shift key that pages to
            // the extras layer carries an independent vowel, and it must not be
            // drawn with the Latin family.
            key.labelStyle == KeyLabelStyle.DEVANAGARI || containsDevanagari(label) ->
                devanagariStyle(labelSize, FontWeight.Normal)

            key.labelStyle == KeyLabelStyle.ACTION -> latinStyle(actionSize * 1.1f, FontWeight.Medium)
            else -> latinStyle(labelSize, FontWeight.Normal)
        }
        Text(
            text = label,
            style = style,
            color = color,
            softWrap = false,
            maxLines = 1,
            // Matras and conjunct stacks draw outside the Latin line box; never
            // clip them or the key cap would shear the glyph.
            overflow = TextOverflow.Visible,
        )
        return
    }

    when (key.kind) {
        KeyKind.SPACE -> Text(
            text = scriptLabel,
            style = if (containsDevanagari(scriptLabel)) devanagariStyle(actionSize, FontWeight.Medium) else latinStyle(actionSize, FontWeight.Medium),
            color = color,
            softWrap = false,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )

        KeyKind.ENTER -> {
            val icon = when (actionLabel) {
                stringResource(R.string.action_search) -> Icons.Filled.Search
                stringResource(R.string.action_send) -> Icons.AutoMirrored.Filled.Send
                stringResource(R.string.action_go), stringResource(R.string.action_next) -> Icons.AutoMirrored.Filled.ArrowForward
                stringResource(R.string.action_done) -> Icons.Filled.Check
                stringResource(R.string.action_default), stringResource(R.string.action_none) -> Icons.AutoMirrored.Filled.KeyboardReturn
                else -> null
            }
            if (icon != null) {
                KeyIcon(icon = icon, color = color, labelSize = labelSize)
            } else {
                Text(
                    text = actionLabel,
                    style = latinStyle(actionSize * 1.2f, FontWeight.Medium),
                    color = color,
                    softWrap = false,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        KeyKind.SHIFT -> KeyIcon(
            // `KeyboardCapslock` is the shift glyph in the *core* Material icons
            // set. The extended set's `Shift` would draw the same arrow, but it
            // never shipped in this BOM, so using it would be an unresolved
            // reference for a cosmetic difference at most.
            icon = Icons.Filled.KeyboardCapslock,
            color = color,
            labelSize = labelSize,
        )

        KeyKind.BACKSPACE -> KeyIcon(
            icon = Icons.AutoMirrored.Filled.Backspace,
            color = color,
            labelSize = labelSize,
        )

        KeyKind.LAYOUT_SWITCH -> if (key.labelRes == R.string.key_layout) {
            KeyIcon(icon = Icons.Filled.Language, color = color, labelSize = labelSize)
        } else {
            Text(
                text = stringResource(key.labelRes),
                style = latinStyle(actionSize * 1.05f, FontWeight.Medium),
                color = color,
                softWrap = false,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        KeyKind.EMOJI -> KeyIcon(
            icon = Icons.Filled.EmojiEmotions,
            color = color,
            labelSize = labelSize,
        )

        KeyKind.CLIPBOARD -> KeyIcon(
            icon = Icons.Filled.ContentPaste,
            color = color,
            labelSize = labelSize,
        )

        KeyKind.SETTINGS -> KeyIcon(
            icon = Icons.Filled.Settings,
            color = color,
            labelSize = labelSize,
        )

        KeyKind.ONE_HANDED -> KeyIcon(
            icon = Icons.Filled.ViewWeek,
            color = color,
            labelSize = labelSize,
        )

        KeyKind.HIDE -> KeyIcon(
            icon = Icons.Filled.KeyboardArrowDown,
            color = color,
            labelSize = labelSize,
        )

        KeyKind.VOICE -> KeyIcon(
            icon = Icons.Filled.Mic,
            color = color,
            labelSize = labelSize,
        )

        else -> {
            val resolved = if (key.labelRes != 0) stringResource(key.labelRes) else ""
            Text(
                text = resolved,
                style = latinStyle(actionSize * 1.05f, FontWeight.Medium),
                color = color,
                softWrap = false,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun KeyIcon(icon: ImageVector, color: Color, labelSize: TextUnit) {
    Icon(
        imageVector = icon,
        contentDescription = null,
        tint = color,
        modifier = Modifier.size(iconSizeFor(labelSize)),
    )
}

internal fun keyHint(key: KeyDef): String? {
    val first = key.longPress.firstOrNull()?.takeIf { it.isNotEmpty() } ?: return null
    return when {
        key.labelStyle == KeyLabelStyle.DEVANAGARI &&
            (key.kind == KeyKind.CHARACTER || key.kind == KeyKind.COMMA || key.kind == KeyKind.PERIOD) -> first

        key.kind == KeyKind.PERIOD || key.kind == KeyKind.COMMA || key.kind == KeyKind.CHARACTER ->
            first.takeIf { it.length in 1..2 && !it[0].isLetter() }

        else -> null
    }
}

internal fun isDevanagariHint(key: KeyDef, hint: String): Boolean =
    key.labelStyle == KeyLabelStyle.DEVANAGARI || containsDevanagari(hint)

internal fun isDevanagariPopupHeader(key: KeyDef): Boolean =
    key.labelStyle == KeyLabelStyle.DEVANAGARI || containsDevanagari(key.label)

internal fun isDevanagariPopupOption(option: String): Boolean =
    containsDevanagari(option)

internal fun keyAccessibilityLabel(
    key: KeyDef,
    actionLabel: String,
    scriptLabel: String,
    resolvedLabelRes: String = "",
): String = when (key.kind) {
    KeyKind.CHARACTER -> key.label
    KeyKind.COMMA -> key.label.ifEmpty { "," }
    KeyKind.PERIOD -> key.label.ifEmpty { "." }
    KeyKind.SPACE -> scriptLabel.ifEmpty { resolvedLabelRes.ifEmpty { key.kind.name.lowercase() } }
    KeyKind.ENTER -> actionLabel.ifEmpty { resolvedLabelRes.ifEmpty { key.kind.name.lowercase() } }
    else -> resolvedLabelRes.ifEmpty { key.label }.ifEmpty { key.kind.name.lowercase() }
}

private fun iconSizeFor(labelSize: TextUnit): Dp =
    (labelSize.value * 1.15f).coerceIn(14f, 26f).dp

// ---------------------------------------------------------------------------
// Long-press popup
// ---------------------------------------------------------------------------

/** Resolved pixel bounds for the floating long-press option popup. */
internal data class LongPressPopupLayout(
    val leftPx: Int,
    val topPx: Int,
    val widthPx: Int,
    val heightPx: Int,
    val cellWidthPx: Int,
    val contentPaddingPx: Int,
)

/**
 * Computes content-wrapped pixel bounds for the long-press popup anchored near
 * the held key, clamped inside the keyboard surface.
 *
 * Shared between [LongPressOverlay] (rendering) and [keyboardGestures] (pointer
 * drag selection) so visuals and hit-testing always match.
 */
internal fun computeLongPressPopupLayout(
    keyLeftPx: Int,
    keyTopPx: Int,
    keyWidthPx: Int,
    options: List<String>,
    surfaceWidthPx: Int,
    surfaceHeightPx: Int,
    minCellWidthPx: Int,
    contentPaddingPx: Int,
    sideMarginPx: Int,
    popupHeightPx: Int,
    verticalGapPx: Int,
): LongPressPopupLayout {
    val optionCount = options.size.coerceAtLeast(1)
    val maxOptionChars = options.maxOfOrNull { it.length } ?: 1
    val baseCellWidth = maxOf(minCellWidthPx, keyWidthPx)
    val desiredCellWidth = if (maxOptionChars >= 3) {
        maxOf(baseCellWidth, (minCellWidthPx * 1.25f).roundToInt())
    } else {
        baseCellWidth
    }

    val safeSurfaceWidth = surfaceWidthPx.coerceAtLeast(1)
    val maxPopupWidth = (safeSurfaceWidth - 2 * sideMarginPx).coerceAtLeast(1)
    val desiredWidth = optionCount * desiredCellWidth + 2 * contentPaddingPx
    val widthPx = desiredWidth.coerceAtMost(maxPopupWidth)
    val cellWidthPx = ((widthPx - 2 * contentPaddingPx) / optionCount).coerceAtLeast(1)

    val keyCenterX = keyLeftPx + keyWidthPx / 2
    val minLeft = if (safeSurfaceWidth >= widthPx + 2 * sideMarginPx) sideMarginPx else 0
    val maxLeft = (safeSurfaceWidth - widthPx - minLeft).coerceAtLeast(minLeft)
    val leftPx = (keyCenterX - widthPx / 2).coerceIn(minLeft, maxLeft)

    val safeSurfaceHeight = surfaceHeightPx.coerceAtLeast(popupHeightPx)
    val minTop = sideMarginPx.coerceAtMost((safeSurfaceHeight - popupHeightPx).coerceAtLeast(0))
    val maxTop = (safeSurfaceHeight - popupHeightPx - minTop).coerceAtLeast(minTop)
    val rawTop = keyTopPx - popupHeightPx - verticalGapPx
    val topPx = rawTop.coerceIn(minTop, maxTop)

    return LongPressPopupLayout(
        leftPx = leftPx,
        topPx = topPx,
        widthPx = widthPx,
        heightPx = popupHeightPx,
        cellWidthPx = cellWidthPx,
        contentPaddingPx = contentPaddingPx,
    )
}

/** Maps a pointer x coordinate inside the keyboard surface to a popup option index. */
internal fun resolveLongPressOptionIndex(
    pointerX: Float,
    popup: LongPressPopupLayout,
    optionCount: Int,
): Int {
    if (optionCount <= 1) return 0
    val innerLeft = popup.leftPx + popup.contentPaddingPx
    val innerWidth = (popup.widthPx - 2 * popup.contentPaddingPx).coerceAtLeast(1)
    val fraction = ((pointerX - innerLeft) / innerWidth).coerceIn(0f, 0.9999f)
    return (fraction * optionCount).toInt().coerceIn(0, optionCount - 1)
}

private fun computeLongPressPopupLayoutForKey(
    keyIndex: Int,
    geometry: KeyboardGeometry,
    options: List<String>,
    densityScale: Float,
    popupHeightPx: Int,
): LongPressPopupLayout {
    val validKey = keyIndex in 0 until geometry.keyCount
    val keyLeftPx = if (validKey) geometry.left(keyIndex) else geometry.widthPx / 2
    val keyTopPx = if (validKey) geometry.top(keyIndex) else 0
    val keyWidthPx = if (validKey) geometry.width(keyIndex) else 0
    return computeLongPressPopupLayout(
        keyLeftPx = keyLeftPx,
        keyTopPx = keyTopPx,
        keyWidthPx = keyWidthPx,
        options = options,
        surfaceWidthPx = geometry.widthPx,
        surfaceHeightPx = geometry.heightPx,
        minCellWidthPx = (LONG_PRESS_MIN_CELL_DP * densityScale).roundToInt(),
        contentPaddingPx = (LONG_PRESS_PADDING_DP * densityScale).roundToInt(),
        sideMarginPx = (LONG_PRESS_MARGIN_DP * densityScale).roundToInt(),
        popupHeightPx = popupHeightPx,
        verticalGapPx = (LONG_PRESS_GAP_DP * densityScale).roundToInt(),
    )
}

/**
 * Floating option popup shown while a key with alternatives is held.
 *
 * Wraps its content width tightly around the available options and anchors
 * directly above the held key (clamped inside the keyboard surface).
 */
@Composable
private fun LongPressOverlay(
    key: KeyDef,
    keyIndex: Int,
    geometry: KeyboardGeometry,
    options: List<String>,
    selectedIndex: Int,
    tokens: KeyboardTokens,
) {
    if (options.isEmpty() || geometry.widthPx <= 0) return
    val density = LocalDensity.current
    val popupHeightPx = with(density) { tokens.stripHeight.roundToPx() }
    val popup = computeLongPressPopupLayoutForKey(
        keyIndex = keyIndex,
        geometry = geometry,
        options = options,
        densityScale = density.density,
        popupHeightPx = popupHeightPx,
    )
    val shape = remember(tokens.functionCornerRadius) { RoundedCornerShape(tokens.functionCornerRadius) }
    val optionShape = remember(tokens.keyCornerRadius) { RoundedCornerShape(tokens.keyCornerRadius) }
    val headerIsDevanagari = isDevanagariPopupHeader(key)

    Row(
        modifier = Modifier
            .offset { IntOffset(popup.leftPx, popup.topPx) }
            .width(with(density) { popup.widthPx.toDp() })
            .height(with(density) { popup.heightPx.toDp() })
            .shadow(elevation = 6.dp, shape = shape)
            .clip(shape)
            .background(tokens.panelSurface)
            .padding(horizontal = LONG_PRESS_PADDING_DP.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (index in options.indices) {
            val option = options[index]
            val selected = index == selectedIndex
            val fontSize = when {
                option.length >= 3 -> 14.sp
                options.size >= 7 -> 18.sp
                else -> 20.sp
            }
            val optionStyle = if (headerIsDevanagari || isDevanagariPopupOption(option)) {
                devanagariStyle(fontSize, FontWeight.Normal)
            } else {
                latinStyle(fontSize, FontWeight.Normal)
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .padding(horizontal = 1.dp)
                    .clip(optionShape)
                    .background(if (selected) tokens.suggestionChipSelected else Color.Transparent),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = option,
                    style = optionStyle,
                    color = if (selected) tokens.suggestionChipSelectedText else tokens.suggestionText,
                    softWrap = false,
                    maxLines = 1,
                    overflow = TextOverflow.Visible,
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Gesture state machine
// ---------------------------------------------------------------------------

/**
 * Entire-keyboard pointer handling.
 *
 * One `pointerInput` node serves every key. Outcomes, in priority order:
 *  1. **tap** - press feedback on down, action on up, slide-to-select in between;
 *  2. **long press** - option strip for keys with alternatives, plus caps lock
 *     and layout-sheet actions for function keys;
 *  3. **space-bar glide** - horizontal drag moves the caret through
 *     `InputConnection.setSelection`;
 *  4. **swipe-to-delete** - leftward drag from Backspace consumes whole words.
 *
 * Allocation discipline: the loop keeps its state in locals, indexes
 * `event.changes` with a for-loop instead of `firstOrNull { }` (which would
 * allocate a capturing lambda on every pointer event), and never builds a Rect,
 * an Offset or a list.
 *
 * [densityScale] is resolved once from `LocalDensity` in `KeyGrid` and used to
 * key both the remembered modifier and `pointerInput`, so configuration or
 * density changes recreate the pointer handler with accurate pixel thresholds
 * while the dispatch path stays allocation-free.
 */
private fun Modifier.keyboardGestures(
    geometry: KeyboardGeometry,
    interaction: KeyboardInteractionState,
    densityScale: Float,
    layoutState: State<KeyboardLayout>,
    sinkState: State<KeyboardActionSink>,
    configState: State<KeyboardGestureConfig>,
    feedbackState: State<KeyboardFeedback>,
): Modifier = this.pointerInput(geometry, interaction, densityScale) {
        val slop = viewConfiguration.touchSlop
        val longPressTimeout = viewConfiguration.longPressTimeoutMillis

    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val initialIndex = geometry.hitTest(down.position.x, down.position.y)
        if (initialIndex < 0) return@awaitEachGesture

        var layout = layoutState.value
        var sink = sinkState.value
        var config = configState.value
        var feedback = feedbackState.value

        var activeId: PointerId = down.id
        var startIndex = initialIndex
        var startKey = layout.keyAt(initialIndex) ?: return@awaitEachGesture
        var slideIndex = initialIndex
        var slideKey = startKey
        var options = if (config.longPressEnabled) startKey.longPress else emptyList()
        var coreLongPress = hasCoreLongPressAction(startKey.kind, config.longPressEnabled)
        var repeating = startKey.kind == KeyKind.BACKSPACE
        var longPressFired = false
        var longPressDragStarted = false
        var longPressOriginX = down.position.x
        var lastPointerX = down.position.x
        var gestureConsumed = false
        var symbolsSlideActive = false
        var glideCandidate = config.glideTypingEnabled && isGlideLayout(layout.id) && isGlideStartKey(startKey)
        var glideActive = false
        var cancelled = false
        var totalDx = 0f
        var totalDy = 0f
        var cursorAccumulator = 0f
        var deleteAccumulator = 0f
        var deadline: Long = when {
            repeating -> REPEAT_FIRST_MS
            options.isNotEmpty() || coreLongPress -> longPressTimeout
            else -> NO_DEADLINE
        }

        if (glideCandidate) {
            interaction.startGlidePath(down.position.x, down.position.y)
        } else {
            interaction.clearGlidePath()
        }
        interaction.pressedIndex = startIndex
        feedback.onKeyPress(config.feedback)
        sink.onKeyPressed(startKey)

        val glideSpeed = config.cursorGlideSpeed.coerceIn(0.4f, 2.5f)
        val cursorStepPx = (CURSOR_STEP_DP * densityScale) / glideSpeed
        val deleteStepPx = DELETE_STEP_DP * densityScale
        val glideMinStepPx = GLIDE_MIN_STEP_DP * densityScale

        try {
            while (true) {
                val event = if (deadline == NO_DEADLINE) {
                    awaitPointerEvent()
                } else {
                    withTimeoutOrNull(deadline) { awaitPointerEvent() }
                }

                if (event == null) {
                    if (repeating && !gestureConsumed && !cancelled) {
                        feedback.onKeyPress(config.feedback)
                        sink.onKeyPressed(startKey)
                        deadline = REPEAT_NEXT_MS
                        continue
                    }
                    if (!cancelled) {
                        longPressFired = true
                        longPressDragStarted = false
                        longPressOriginX = lastPointerX
                        interaction.longPressKey = startKey
                        interaction.longPressKeyIndex = startIndex
                        interaction.longPressOptions = options
                        interaction.longPressSelected = 0
                        feedback.onLongPress(config.feedback)
                    }
                    deadline = NO_DEADLINE
                    continue
                }

                // Multi-touch rollover: if a second finger presses another key before the first lifts,
                // commit the first finger's key immediately and transfer tracking to the new finger.
                var newDown: PointerInputChange? = null
                for (index in 0 until event.changes.size) {
                    val candidate = event.changes[index]
                    if (candidate.id != activeId && candidate.changedToDownIgnoreConsumed()) {
                        newDown = candidate
                        break
                    }
                }
                if (newDown != null && !longPressFired && !gestureConsumed && !symbolsSlideActive && !glideActive) {
                    val nextIndex = geometry.hitTest(newDown.position.x, newDown.position.y)
                    layout = layoutState.value
                    sink = sinkState.value
                    config = configState.value
                    feedback = feedbackState.value
                    val nextKey = layout.keyAt(nextIndex)
                    if (nextKey != null) {
                        if (!cancelled) {
                            sink.onKeyReleased(
                                slideKey,
                                geometry.normalizedLetterX(lastPointerX),
                                geometry.normalizedLetterY(geometry.centerY(slideIndex)),
                            )
                        }
                        interaction.clearAll()

                        activeId = newDown.id
                        startIndex = nextIndex
                        startKey = nextKey
                        slideIndex = nextIndex
                        slideKey = nextKey
                        options = if (config.longPressEnabled) nextKey.longPress else emptyList()
                        coreLongPress = hasCoreLongPressAction(nextKey.kind, config.longPressEnabled)
                        repeating = nextKey.kind == KeyKind.BACKSPACE
                        longPressFired = false
                        longPressDragStarted = false
                        longPressOriginX = newDown.position.x
                        lastPointerX = newDown.position.x
                        gestureConsumed = false
                        symbolsSlideActive = false
                        glideCandidate = config.glideTypingEnabled && isGlideLayout(layout.id) && isGlideStartKey(nextKey)
                        glideActive = false
                        cancelled = false
                        totalDx = 0f
                        totalDy = 0f
                        cursorAccumulator = 0f
                        deleteAccumulator = 0f
                        deadline = when {
                            repeating -> REPEAT_FIRST_MS
                            options.isNotEmpty() || coreLongPress -> longPressTimeout
                            else -> NO_DEADLINE
                        }
                        if (glideCandidate) {
                            interaction.startGlidePath(newDown.position.x, newDown.position.y)
                        }
                        interaction.pressedIndex = nextIndex
                        feedback.onKeyPress(config.feedback)
                        sink.onKeyPressed(nextKey)
                        newDown.consume()
                        continue
                    }
                }

                var active: PointerInputChange? = null
                for (index in 0 until event.changes.size) {
                    val candidate = event.changes[index]
                    if (candidate.id == activeId) {
                        active = candidate
                        break
                    }
                }
                val change = active ?: continue
                lastPointerX = change.position.x

                if (change.changedToUpIgnoreConsumed()) {
                    interaction.pressedIndex = -1
                    when {
                        longPressFired -> {
                            val chosen = interaction.longPressOptions.getOrNull(interaction.longPressSelected)
                            interaction.clearLongPress()
                            onKeyLongPressAction(startKey, chosen, sink)
                        }

                        symbolsSlideActive -> {
                            layout = layoutState.value
                            sink = sinkState.value
                            var committed = false
                            if (!cancelled) {
                                val upIndex = geometry.nearestKeyIndex(change.position.x, change.position.y, slideIndex)
                                val releaseKey = layout.keyAt(upIndex) ?: slideKey
                                if (shouldCommitSymbolsSlideRelease(releaseKey)) {
                                    sink.onKeyReleased(releaseKey)
                                    committed = true
                                }
                            }
                            symbolsSlideActive = false
                            sink.onSymbolsSlideEnded()
                            if (!committed) sink.onGestureFinished()
                        }

                        glideActive -> {
                            interaction.appendGlidePoint(change.position.x, change.position.y, 0f)
                            val path = geometry.buildGlidePath(
                                layout = layout,
                                rawXs = interaction.glideXs,
                                rawYs = interaction.glideYs,
                                count = interaction.glidePointCount,
                            )
                            glideActive = false
                            interaction.clearAll()
                            if (path != null) {
                                sink.onGlidePathCommitted(path)
                            } else {
                                sink.onGestureFinished()
                            }
                            return@awaitEachGesture
                        }

                        !gestureConsumed && !cancelled -> sink.onKeyReleased(
                            slideKey,
                            geometry.normalizedLetterX(change.position.x),
                            geometry.normalizedLetterY(change.position.y),
                        )

                        else -> sink.onGestureFinished()
                    }
                    interaction.clearAll()
                    return@awaitEachGesture
                }

                val dx = change.position.x - change.previousPosition.x
                val dy = change.position.y - change.previousPosition.y
                totalDx += dx
                totalDy += dy

                if (longPressFired) {
                    val longPressOptions = interaction.longPressOptions
                    val optionCount = longPressOptions.size
                    if (optionCount > 1 && geometry.widthPx > 0) {
                        if (!longPressDragStarted && abs(change.position.x - longPressOriginX) >= slop * 0.5f) {
                            longPressDragStarted = true
                        }
                        if (longPressDragStarted) {
                            val popup = computeLongPressPopupLayoutForKey(
                                keyIndex = interaction.longPressKeyIndex,
                                geometry = geometry,
                                options = longPressOptions,
                                densityScale = densityScale,
                                popupHeightPx = 1,
                            )
                            interaction.longPressSelected = resolveLongPressOptionIndex(
                                pointerX = change.position.x,
                                popup = popup,
                                optionCount = optionCount,
                            )
                        }
                    }
                    change.consume()
                    continue
                }

                if (!gestureConsumed && !symbolsSlideActive && isSymbolsSlideKey(startKey) && exceedsTouchSlop(totalDx, totalDy, slop)) {
                    symbolsSlideActive = true
                    sink = sinkState.value
                    sink.onSymbolsSlideStarted()
                    layout = layoutState.value
                }

                if (!gestureConsumed && !symbolsSlideActive && abs(totalDx) > slop) {
                    when (slideKey.kind) {
                        KeyKind.SPACE -> if (config.cursorDragEnabled) {
                            gestureConsumed = true
                            interaction.glidingCursor = true
                        }

                        KeyKind.BACKSPACE -> if (config.swipeDeleteEnabled && totalDx < 0f) {
                            gestureConsumed = true
                            interaction.glidingDelete = true
                        }

                        else -> Unit
                    }
                }

                if (gestureConsumed) {
                    when (slideKey.kind) {
                        KeyKind.SPACE -> {
                            cursorAccumulator += dx
                            while (cursorAccumulator >= cursorStepPx) {
                                cursorAccumulator -= cursorStepPx
                                sink.onCursorDrag(1)
                                feedback.onCursorStep(config.feedback)
                            }
                            while (cursorAccumulator <= -cursorStepPx) {
                                cursorAccumulator += cursorStepPx
                                sink.onCursorDrag(-1)
                                feedback.onCursorStep(config.feedback)
                            }
                        }

                        KeyKind.BACKSPACE -> {
                            deleteAccumulator += dx
                            while (deleteAccumulator <= -deleteStepPx) {
                                deleteAccumulator += deleteStepPx
                                sink.onSwipeDelete(1)
                                feedback.onDeleteStep(config.feedback)
                            }
                        }

                        else -> Unit
                    }
                } else {
                    if (glideActive) {
                        interaction.appendGlidePoint(change.position.x, change.position.y, glideMinStepPx)
                        change.consume()
                        continue
                    }
                    if (glideCandidate && !symbolsSlideActive) {
                        interaction.appendGlidePoint(change.position.x, change.position.y, glideMinStepPx)
                        if (exceedsTouchSlop(totalDx, totalDy, slop)) {
                            val hitIndex = geometry.hitTest(change.position.x, change.position.y)
                            if (hitIndex >= 0 && hitIndex != startIndex) {
                                glideActive = true
                                interaction.glideActive = true
                                interaction.pressedIndex = -1
                                deadline = NO_DEADLINE
                                change.consume()
                                continue
                            }
                        }
                    }
                    if (symbolsSlideActive) {
                        layout = layoutState.value
                    }
                    val outOfBounds = change.position.y < -slop * 2f || change.position.y > geometry.heightPx + slop * 2f
                    if (outOfBounds) {
                        cancelled = true
                        interaction.pressedIndex = -1
                    } else {
                        cancelled = false
                        val movedIndex = geometry.nearestKeyIndex(change.position.x, change.position.y, slideIndex)
                        val movedKey = layout.keyAt(movedIndex)
                        if (movedKey != null && (movedIndex != slideIndex || movedKey != slideKey)) {
                            slideIndex = movedIndex
                            slideKey = movedKey
                            interaction.pressedIndex = movedIndex
                            sink.onKeySlid(movedKey)
                        } else if (interaction.pressedIndex < 0) {
                            interaction.pressedIndex = slideIndex
                        }
                    }
                }
                change.consume()
            }
        } finally {
            if (glideActive || glideCandidate) {
                interaction.clearGlidePath()
            }
            if (symbolsSlideActive) {
                symbolsSlideActive = false
                sinkState.value.onSymbolsSlideEnded()
                interaction.clearAll()
            }
        }
    }
}

private fun containsDevanagari(text: String): Boolean {
    for (index in text.indices) {
        if (Devanagari.isDevanagariBlock(text[index])) return true
    }
    return false
}

internal fun isSymbolsSlideKey(key: KeyDef): Boolean =
    key.kind == KeyKind.SYMBOLS && key.output.isEmpty()

internal fun isGlideLayout(layoutId: LayoutId): Boolean =
    layoutId == LayoutId.ENGLISH || layoutId == LayoutId.ROMAN

internal fun isGlideStartKey(key: KeyDef): Boolean {
    if (key.kind != KeyKind.CHARACTER || key.output.length != 1) return false
    val ch = key.output[0]
    return ch in 'a'..'z' || ch in 'A'..'Z'
}

internal fun exceedsTouchSlop(dx: Float, dy: Float, slop: Float): Boolean =
    dx * dx + dy * dy > slop * slop

internal fun shouldCommitSymbolsSlideRelease(key: KeyDef?): Boolean =
    key != null && key.kind != KeyKind.SYMBOLS

internal fun hasCoreLongPressAction(kind: KeyKind, longPressEnabled: Boolean): Boolean = when (kind) {
    KeyKind.LAYOUT_SWITCH, KeyKind.SHIFT -> true
    else -> false
}

/**
 * Resolves a long-press release.
 *
 * [option] is the popup character the finger settled on, or null when the gesture
 * was a plain hold. Component actions (caps lock, the layout sheet) take
 * precedence for their own keys so the same physical key keeps one identity.
 */
private fun onKeyLongPressAction(key: KeyDef, option: String?, sink: KeyboardActionSink) {
    when (key.kind) {
        KeyKind.LAYOUT_SWITCH -> sink.onPanelRequested(ImePanel.LAYOUT)
        else -> sink.onKeyLongPressed(key, option)
    }
}

private const val NO_DEADLINE = -1L
private const val REPEAT_FIRST_MS = 400L
private const val REPEAT_NEXT_MS = 55L
private const val MIN_LABEL_SP = 11f
private const val MAX_LABEL_SP = 24f
private const val CURSOR_STEP_DP = 7f
private const val DELETE_STEP_DP = 22f
private const val LONG_PRESS_MIN_CELL_DP = 44f
private const val LONG_PRESS_PADDING_DP = 4f
private const val LONG_PRESS_MARGIN_DP = 6f
private const val GLIDE_MIN_STEP_DP = 4f
private const val GLIDE_TRAIL_MIN_WIDTH_DP = 2.5f
private const val GLIDE_TRAIL_MAX_WIDTH_DP = 8.5f
private const val GLIDE_TRAIL_TAIL_SEGMENTS = 28
private const val LONG_PRESS_GAP_DP = 4f
