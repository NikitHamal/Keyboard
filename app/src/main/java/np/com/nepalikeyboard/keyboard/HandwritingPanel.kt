package np.com.nepalikeyboard.keyboard

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.SpaceBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import np.com.nepalikeyboard.R
import np.com.nepalikeyboard.handwriting.InkPoint
import np.com.nepalikeyboard.handwriting.InkStroke
import np.com.nepalikeyboard.ime.HandwritingErrorCode
import np.com.nepalikeyboard.ime.HandwritingStatus
import np.com.nepalikeyboard.ime.ImeUiState
import np.com.nepalikeyboard.ime.KeyboardActionSink
import np.com.nepalikeyboard.ui.theme.KeyboardTokens
import np.com.nepalikeyboard.ui.theme.LocalKeyboardTokens
import np.com.nepalikeyboard.ui.theme.devanagariStyle
import np.com.nepalikeyboard.ui.theme.latinStyle

@StringRes
internal fun handwritingErrorMessageRes(code: HandwritingErrorCode?): Int = when (code) {
    HandwritingErrorCode.MODEL_LOAD_FAILED -> R.string.handwriting_error_model_load
    HandwritingErrorCode.RECOGNITION_FAILED -> R.string.handwriting_error_recognition
    HandwritingErrorCode.DOWNLOAD_NETWORK_ERROR -> R.string.handwriting_error_download_network
    HandwritingErrorCode.DOWNLOAD_HTTP_ERROR -> R.string.handwriting_error_download_server
    HandwritingErrorCode.DOWNLOAD_INTEGRITY_FAILED -> R.string.handwriting_error_download_integrity
    null -> R.string.handwriting_status_error
}

/**
 * In-window offline Devanagari handwriting pad panel.
 *
 * Raw touch strokes live in local Compose pointer state so drawing stays smooth and
 * allocation-light without flooding [ImeUiState]. Completed strokes are sent to
 * [KeyboardActionSink.onHandwritingStrokesChanged], which feeds top-5 Devanagari
 * candidates into the existing [SuggestionStrip].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HandwritingPanel(
    state: ImeUiState,
    sink: KeyboardActionSink,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalKeyboardTokens.current
    val hw = state.handwriting

    val completedStrokes = remember { mutableStateListOf<InkStroke>() }
    val activePoints = remember { mutableStateListOf<InkPoint>() }

    LaunchedEffect(hw.clearToken) {
        if (hw.clearToken > 0) {
            completedStrokes.clear()
            activePoints.clear()
        }
    }
    LaunchedEffect(hw.undoToken) {
        if (hw.undoToken > 0 && completedStrokes.isNotEmpty()) {
            completedStrokes.removeAt(completedStrokes.lastIndex)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(tokens.panelBackground),
    ) {
        // Header row: Draw icon + title + status + ABC close chip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(tokens.toolbarHeight + 4.dp)
                .padding(horizontal = tokens.sidePadding + 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.Draw,
                contentDescription = null,
                tint = if (hw.status == HandwritingStatus.READY || hw.status == HandwritingStatus.RECOGNIZING) {
                    tokens.suggestionChipSelected
                } else {
                    tokens.iconTint
                },
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = stringResource(R.string.handwriting_title),
                style = latinStyle(13.sp, FontWeight.SemiBold),
                color = tokens.functionKeyLabel,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val statusLabel = when (hw.status) {
                HandwritingStatus.MODEL_NOT_DOWNLOADED -> stringResource(R.string.handwriting_status_download_needed)
                HandwritingStatus.DOWNLOADING_MODEL -> stringResource(
                    R.string.handwriting_status_downloading,
                    (hw.downloadProgress * 100f).toInt().coerceIn(0, 100),
                )
                HandwritingStatus.LOADING_MODEL -> stringResource(R.string.handwriting_status_loading)
                HandwritingStatus.ERROR -> stringResource(R.string.handwriting_status_error)
                HandwritingStatus.READY, HandwritingStatus.RECOGNIZING, HandwritingStatus.IDLE -> {
                    if (hw.usingBasicMode) {
                        stringResource(R.string.handwriting_status_basic_mode)
                    } else {
                        stringResource(R.string.handwriting_status_ready)
                    }
                }
            }
            Text(
                text = statusLabel,
                style = latinStyle(12.sp),
                color = tokens.iconTint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (hw.usingBasicMode && hw.status == HandwritingStatus.READY) {
                PanelActionChip(
                    label = stringResource(R.string.handwriting_download_chip),
                    tokens = tokens,
                    onClick = { sink.onHandwritingDownloadRequested() },
                    primary = false,
                    height = tokens.toolbarHeight - 6.dp,
                    horizontalPadding = 10.dp,
                    textStyle = latinStyle(11.sp, FontWeight.SemiBold),
                )
            }
            PanelActionChip(
                label = stringResource(R.string.key_letters),
                tokens = tokens,
                onClick = { sink.onHandwritingCloseRequested() },
                primary = false,
                height = tokens.toolbarHeight - 6.dp,
                horizontalPadding = 14.dp,
                textStyle = latinStyle(12.sp, FontWeight.SemiBold),
            )
        }

        // Main surface: download/loading/error card OR interactive Devanagari ink canvas
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 10.dp, vertical = 4.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(tokens.panelSurface),
        ) {
            when (hw.status) {
                HandwritingStatus.MODEL_NOT_DOWNLOADED -> {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.handwriting_download_body),
                            style = latinStyle(13.sp),
                            color = tokens.iconTint,
                            textAlign = TextAlign.Center,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            PanelActionChip(
                                label = stringResource(R.string.handwriting_download_action),
                                tokens = tokens,
                                onClick = { sink.onHandwritingDownloadRequested() },
                                primary = true,
                                height = tokens.toolbarHeight - 6.dp,
                                horizontalPadding = 14.dp,
                                textStyle = latinStyle(12.sp, FontWeight.SemiBold),
                            )
                            PanelActionChip(
                                label = stringResource(R.string.handwriting_basic_mode_action),
                                tokens = tokens,
                                onClick = { sink.onHandwritingUseBasicModeRequested() },
                                primary = false,
                                height = tokens.toolbarHeight - 6.dp,
                                horizontalPadding = 14.dp,
                                textStyle = latinStyle(12.sp, FontWeight.SemiBold),
                            )
                        }
                    }
                }

                HandwritingStatus.DOWNLOADING_MODEL -> {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .fillMaxWidth(0.85f),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = stringResource(
                                R.string.handwriting_downloading_progress,
                                hw.downloadedMb,
                                hw.totalMb,
                            ),
                            style = latinStyle(13.sp, FontWeight.Medium),
                            color = tokens.functionKeyLabel,
                            textAlign = TextAlign.Center,
                        )
                        LinearProgressIndicator(
                            progress = { hw.downloadProgress.coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp)),
                            color = tokens.suggestionChipSelected,
                            trackColor = tokens.functionKeyBackground,
                        )
                        Text(
                            text = stringResource(R.string.handwriting_downloading_hint),
                            style = latinStyle(11.sp),
                            color = tokens.iconTint,
                            textAlign = TextAlign.Center,
                        )
                    }
                }

                HandwritingStatus.LOADING_MODEL -> {
                    Row(
                        modifier = Modifier.align(Alignment.Center),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = tokens.suggestionChipSelected,
                        )
                        Text(
                            text = stringResource(R.string.handwriting_status_loading),
                            style = latinStyle(13.sp),
                            color = tokens.iconTint,
                        )
                    }
                }

                HandwritingStatus.ERROR -> {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(handwritingErrorMessageRes(hw.errorCode)),
                            style = latinStyle(13.sp),
                            color = tokens.iconTint,
                            textAlign = TextAlign.Center,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            PanelActionChip(
                                label = stringResource(R.string.handwriting_retry),
                                tokens = tokens,
                                onClick = { sink.onHandwritingDownloadRequested() },
                                primary = true,
                                height = tokens.toolbarHeight - 6.dp,
                                horizontalPadding = 14.dp,
                                textStyle = latinStyle(12.sp, FontWeight.SemiBold),
                            )
                            PanelActionChip(
                                label = stringResource(R.string.handwriting_basic_mode_action),
                                tokens = tokens,
                                onClick = { sink.onHandwritingUseBasicModeRequested() },
                                primary = false,
                                height = tokens.toolbarHeight - 6.dp,
                                horizontalPadding = 14.dp,
                                textStyle = latinStyle(12.sp, FontWeight.SemiBold),
                            )
                        }
                    }
                }

                HandwritingStatus.READY, HandwritingStatus.RECOGNIZING, HandwritingStatus.IDLE -> {
                    val canvasDesc = stringResource(R.string.handwriting_canvas_description)
                    val guideColor = tokens.divider.copy(alpha = 0.45f)
                    val inkColor = tokens.keyLabel

                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .semantics { contentDescription = canvasDesc }
                            .pointerInput(Unit) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    down.consume()
                                    activePoints.clear()
                                    activePoints.add(
                                        InkPoint(down.position.x, down.position.y, down.uptimeMillis),
                                    )
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                        if (!change.pressed) {
                                            change.consume()
                                            break
                                        }
                                        val pos = change.position
                                        val last = activePoints.lastOrNull()
                                        if (last == null ||
                                            kotlin.math.abs(pos.x - last.x) + kotlin.math.abs(pos.y - last.y) >= 2.5f
                                        ) {
                                            activePoints.add(InkPoint(pos.x, pos.y, change.uptimeMillis))
                                        }
                                        change.consume()
                                    }
                                    if (activePoints.isNotEmpty()) {
                                        completedStrokes.add(InkStroke(activePoints.toList()))
                                        activePoints.clear()
                                        sink.onHandwritingStrokesChanged(completedStrokes.toList())
                                    }
                                }
                            },
                    ) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val dashEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 10f), 0f)
                            val shirorekhaY = size.height * 0.30f
                            val baselineY = size.height * 0.74f
                            drawLine(
                                color = guideColor,
                                start = Offset(16.dp.toPx(), shirorekhaY),
                                end = Offset(size.width - 16.dp.toPx(), shirorekhaY),
                                strokeWidth = 1.dp.toPx(),
                                pathEffect = dashEffect,
                            )
                            drawLine(
                                color = guideColor,
                                start = Offset(16.dp.toPx(), baselineY),
                                end = Offset(size.width - 16.dp.toPx(), baselineY),
                                strokeWidth = 1.dp.toPx(),
                                pathEffect = dashEffect,
                            )

                            val strokeStyle = Stroke(
                                width = 3.5.dp.toPx(),
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round,
                            )

                            fun drawSmoothPoints(pts: List<InkPoint>) {
                                if (pts.isEmpty()) return
                                if (pts.size == 1) {
                                    drawCircle(
                                        color = inkColor,
                                        radius = 2.dp.toPx(),
                                        center = Offset(pts[0].x, pts[0].y),
                                    )
                                    return
                                }
                                val path = Path()
                                path.moveTo(pts[0].x, pts[0].y)
                                for (i in 1 until pts.size) {
                                    val prev = pts[i - 1]
                                    val curr = pts[i]
                                    val midX = (prev.x + curr.x) * 0.5f
                                    val midY = (prev.y + curr.y) * 0.5f
                                    path.quadraticTo(prev.x, prev.y, midX, midY)
                                }
                                val last = pts.last()
                                path.lineTo(last.x, last.y)
                                drawPath(path = path, color = inkColor, style = strokeStyle)
                            }

                            for (s in completedStrokes) {
                                drawSmoothPoints(s.points)
                            }
                            if (activePoints.isNotEmpty()) {
                                drawSmoothPoints(activePoints)
                            }
                        }

                        if (completedStrokes.isEmpty() && activePoints.isEmpty()) {
                            Text(
                                text = stringResource(R.string.handwriting_hint_draw),
                                style = devanagariStyle(14.sp),
                                color = tokens.iconTint.copy(alpha = 0.7f),
                                textAlign = TextAlign.Center,
                                modifier = Modifier.align(Alignment.Center),
                            )
                        }

                        if (hw.status == HandwritingStatus.RECOGNIZING) {
                            CircularProgressIndicator(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(10.dp)
                                    .size(16.dp),
                                strokeWidth = 2.dp,
                                color = tokens.suggestionChipSelected,
                            )
                        }
                    }
                }
            }
        }

        // Bottom control bar: Undo | Clear | Space | Backspace (or Cancel during download)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(tokens.toolbarHeight + 14.dp)
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (hw.status == HandwritingStatus.DOWNLOADING_MODEL) {
                Spacer(Modifier.weight(1f))
                PanelActionChip(
                    label = stringResource(R.string.handwriting_cancel_download),
                    tokens = tokens,
                    onClick = { sink.onHandwritingCancelDownloadRequested() },
                    primary = false,
                    height = 40.dp,
                    horizontalPadding = 18.dp,
                    textStyle = latinStyle(13.sp, FontWeight.SemiBold),
                )
                Spacer(Modifier.weight(1f))
            } else {
                val hasInk = completedStrokes.isNotEmpty() || hw.canUndo
                HandwritingIconButton(
                    icon = Icons.AutoMirrored.Filled.Undo,
                    description = stringResource(R.string.handwriting_undo),
                    enabled = hasInk,
                    tokens = tokens,
                    onClick = { sink.onHandwritingUndoRequested() },
                )
                HandwritingIconButton(
                    icon = Icons.Filled.DeleteOutline,
                    description = stringResource(R.string.handwriting_clear),
                    enabled = hasInk,
                    tokens = tokens,
                    onClick = { sink.onHandwritingClearRequested() },
                )
                // Wide spacebar key
                val spaceLabel = stringResource(R.string.key_space)
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(40.dp)
                        .clip(RoundedCornerShape(tokens.functionCornerRadius))
                        .background(tokens.functionKeyBackground)
                        .clickable(role = Role.Button) { sink.onHandwritingSpaceRequested() }
                        .semantics { contentDescription = spaceLabel },
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.SpaceBar,
                            contentDescription = null,
                            tint = tokens.functionKeyLabel,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = spaceLabel,
                            style = latinStyle(13.sp, FontWeight.Medium),
                            color = tokens.functionKeyLabel,
                            maxLines = 1,
                        )
                    }
                }
                HandwritingIconButton(
                    icon = Icons.AutoMirrored.Filled.Backspace,
                    description = stringResource(R.string.key_backspace),
                    enabled = true,
                    tokens = tokens,
                    onClick = { sink.onHandwritingBackspaceRequested() },
                )
            }
        }
    }
}

@Composable
private fun HandwritingIconButton(
    icon: ImageVector,
    description: String,
    enabled: Boolean,
    tokens: KeyboardTokens,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(tokens.functionKeyBackground)
            .alpha(if (enabled) 1f else 0.42f)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics {
                role = Role.Button
                contentDescription = description
            },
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
