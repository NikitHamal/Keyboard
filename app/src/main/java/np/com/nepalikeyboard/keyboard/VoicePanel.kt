package np.com.nepalikeyboard.keyboard

import androidx.annotation.StringRes
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import np.com.nepalikeyboard.R
import np.com.nepalikeyboard.ime.ImeUiState
import np.com.nepalikeyboard.ime.KeyboardActionSink
import np.com.nepalikeyboard.ime.VoiceErrorCode
import np.com.nepalikeyboard.ime.VoiceStatus
import np.com.nepalikeyboard.ime.VoiceTypingState
import np.com.nepalikeyboard.ui.theme.KeyboardTokens
import np.com.nepalikeyboard.ui.theme.LocalKeyboardTokens
import np.com.nepalikeyboard.ui.theme.devanagariStyle
import np.com.nepalikeyboard.ui.theme.latinStyle

@StringRes
internal fun voiceErrorMessageRes(code: VoiceErrorCode?): Int = when (code) {
    VoiceErrorCode.MODEL_UNAVAILABLE -> R.string.voice_error_model_unavailable
    VoiceErrorCode.AUDIO_HARDWARE_UNAVAILABLE -> R.string.voice_error_audio_hardware
    VoiceErrorCode.MIC_INIT_FAILED -> R.string.voice_error_mic_init
    VoiceErrorCode.MIC_START_FAILED -> R.string.voice_error_mic_start
    VoiceErrorCode.MIC_READ_ERROR -> R.string.voice_error_mic_read
    VoiceErrorCode.MIC_CAPTURE_FAILED -> R.string.voice_error_mic_capture
    VoiceErrorCode.RECOGNITION_FAILED -> R.string.voice_error_recognition
    VoiceErrorCode.DOWNLOAD_NETWORK_ERROR -> R.string.voice_error_download_network
    VoiceErrorCode.DOWNLOAD_HTTP_ERROR -> R.string.voice_error_download_server
    VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED -> R.string.voice_error_download_integrity
    null -> R.string.voice_status_error
}

internal data class VoiceDownloadDisplay(
    @StringRes val headerRes: Int,
    val headerHasPercentArg: Boolean,
    @StringRes val bodyRes: Int,
    @StringRes val hintRes: Int,
    val mutedProgress: Boolean,
    val showWifiWaitActions: Boolean,
)

internal fun resolveVoiceDownloadDisplay(voice: VoiceTypingState): VoiceDownloadDisplay = when {
    voice.waitingForWifi -> VoiceDownloadDisplay(
        headerRes = R.string.voice_status_waiting_wifi,
        headerHasPercentArg = false,
        bodyRes = R.string.voice_model_status_waiting_wifi,
        hintRes = R.string.voice_waiting_wifi_hint,
        mutedProgress = true,
        showWifiWaitActions = true,
    )

    voice.waitingForNetwork -> VoiceDownloadDisplay(
        headerRes = R.string.voice_status_waiting_network,
        headerHasPercentArg = false,
        bodyRes = R.string.voice_model_status_waiting_network,
        hintRes = R.string.voice_waiting_network_hint,
        mutedProgress = true,
        showWifiWaitActions = false,
    )

    else -> VoiceDownloadDisplay(
        headerRes = R.string.voice_status_downloading,
        headerHasPercentArg = true,
        bodyRes = R.string.voice_downloading_progress,
        hintRes = R.string.voice_downloading_hint,
        mutedProgress = false,
        showWifiWaitActions = false,
    )
}

/**
 * In-window on-device Nepali voice typing panel.
 *
 * Rendered directly inside [KeyboardHost]'s IME window (never a Compose Popup or Dialog)
 * so focus stays in the target editor throughout dictation.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VoicePanel(
    state: ImeUiState,
    sink: KeyboardActionSink,
    modifier: Modifier = Modifier,
    voiceMeterLevel: StateFlow<Float> = IdleVoiceMeterFlow,
) {
    val tokens = LocalKeyboardTokens.current
    val voice = state.voice
    val downloadDisplay = resolveVoiceDownloadDisplay(voice)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(tokens.panelBackground),
    ) {
        // Header row: Shrota Swara badge + live status + ABC close button
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(tokens.toolbarHeight + 4.dp)
                .padding(horizontal = tokens.sidePadding + 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = if (voice.status == VoiceStatus.LISTENING) Icons.Filled.GraphicEq else Icons.Filled.Mic,
                contentDescription = null,
                tint = if (voice.status == VoiceStatus.LISTENING) tokens.suggestionChipSelected else tokens.iconTint,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = stringResource(R.string.voice_title),
                style = latinStyle(13.sp, FontWeight.SemiBold),
                color = tokens.functionKeyLabel,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val statusLabel = when (voice.status) {
                VoiceStatus.MODEL_NOT_DOWNLOADED -> stringResource(R.string.voice_status_download_needed)
                VoiceStatus.DOWNLOADING_MODEL -> if (downloadDisplay.headerHasPercentArg) {
                    stringResource(
                        downloadDisplay.headerRes,
                        (voice.downloadProgress * 100f).toInt().coerceIn(0, 100),
                    )
                } else {
                    stringResource(downloadDisplay.headerRes)
                }
                VoiceStatus.LOADING_MODEL -> stringResource(R.string.voice_status_loading)
                VoiceStatus.LISTENING -> stringResource(R.string.voice_status_listening)
                VoiceStatus.PROCESSING -> stringResource(R.string.voice_status_processing)
                VoiceStatus.IDLE -> if (voice.silenceTimedOut) {
                    stringResource(R.string.voice_status_no_speech)
                } else {
                    stringResource(R.string.voice_status_ready)
                }
                VoiceStatus.PERMISSION_REQUIRED -> stringResource(R.string.voice_status_permission)
                VoiceStatus.ERROR -> stringResource(R.string.voice_status_error)
            }
            Text(
                text = statusLabel,
                style = latinStyle(12.sp),
                color = tokens.iconTint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            val showKeepEnglishChip = voice.status == VoiceStatus.LISTENING ||
                voice.status == VoiceStatus.IDLE ||
                voice.status == VoiceStatus.PROCESSING
            if (showKeepEnglishChip) {
                PanelActionChip(
                    label = stringResource(
                        if (voice.keepEnglishEnabled) {
                            R.string.voice_keep_english_chip_on
                        } else {
                            R.string.voice_keep_english_chip_off
                        },
                    ),
                    tokens = tokens,
                    onClick = { sink.onVoiceKeepEnglishToggled() },
                    primary = voice.keepEnglishEnabled,
                    height = tokens.toolbarHeight - 6.dp,
                    horizontalPadding = 12.dp,
                    textStyle = latinStyle(12.sp, FontWeight.SemiBold),
                )
            }
            PanelActionChip(
                label = stringResource(R.string.key_letters),
                tokens = tokens,
                onClick = { sink.onVoiceClosePanelRequested() },
                primary = false,
                height = tokens.toolbarHeight - 6.dp,
                horizontalPadding = 14.dp,
                textStyle = latinStyle(12.sp, FontWeight.SemiBold),
            )
        }

        // Transcript / prompt surface
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 10.dp, vertical = 4.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(tokens.panelSurface)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            when {
                voice.status == VoiceStatus.MODEL_NOT_DOWNLOADED -> {
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val allowDownloads = np.com.nepalikeyboard.BuildConfig.ALLOW_NETWORK_DOWNLOADS
                        Text(
                            text = stringResource(
                                if (allowDownloads) {
                                    R.string.voice_download_body
                                } else {
                                    R.string.voice_offline_panel_body
                                },
                            ),
                            style = latinStyle(13.sp),
                            color = tokens.iconTint,
                            textAlign = TextAlign.Center,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (allowDownloads) {
                                PanelActionChip(
                                    label = stringResource(R.string.voice_download_action),
                                    tokens = tokens,
                                    onClick = { sink.onVoiceDownloadRequested() },
                                    primary = true,
                                    height = tokens.toolbarHeight - 6.dp,
                                    horizontalPadding = 14.dp,
                                    textStyle = latinStyle(12.sp, FontWeight.SemiBold),
                                )
                            } else {
                                PanelActionChip(
                                    label = stringResource(R.string.voice_open_settings),
                                    tokens = tokens,
                                    onClick = { sink.onOpenSettings() },
                                    primary = true,
                                    height = tokens.toolbarHeight - 6.dp,
                                    horizontalPadding = 14.dp,
                                    textStyle = latinStyle(12.sp, FontWeight.SemiBold),
                                )
                            }
                            if (voice.systemFallbackAvailable) {
                                PanelActionChip(
                                    label = stringResource(R.string.voice_system_fallback),
                                    tokens = tokens,
                                    onClick = { sink.onVoiceSystemFallbackRequested() },
                                    primary = false,
                                    height = tokens.toolbarHeight - 6.dp,
                                    horizontalPadding = 14.dp,
                                    textStyle = latinStyle(12.sp, FontWeight.SemiBold),
                                )
                            }
                        }
                    }
                }

                voice.status == VoiceStatus.DOWNLOADING_MODEL -> {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .fillMaxWidth(0.85f),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(
                                downloadDisplay.bodyRes,
                                voice.downloadedMb,
                                voice.totalMb,
                            ),
                            style = latinStyle(13.sp, FontWeight.Medium),
                            color = tokens.functionKeyLabel,
                            textAlign = TextAlign.Center,
                        )
                        LinearProgressIndicator(
                            progress = { voice.downloadProgress.coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp)),
                            color = if (downloadDisplay.mutedProgress) {
                                tokens.iconTint.copy(alpha = 0.45f)
                            } else {
                                tokens.suggestionChipSelected
                            },
                            trackColor = tokens.functionKeyBackground,
                        )
                        Text(
                            text = stringResource(downloadDisplay.hintRes),
                            style = latinStyle(11.sp),
                            color = tokens.iconTint,
                            textAlign = TextAlign.Center,
                        )
                        if (downloadDisplay.showWifiWaitActions) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                PanelActionChip(
                                    label = stringResource(R.string.voice_use_mobile_data),
                                    tokens = tokens,
                                    onClick = { sink.onVoiceUseMobileDataRequested() },
                                    primary = true,
                                    height = tokens.toolbarHeight - 6.dp,
                                    horizontalPadding = 14.dp,
                                    textStyle = latinStyle(12.sp, FontWeight.SemiBold),
                                )
                                PanelActionChip(
                                    label = stringResource(R.string.voice_open_settings),
                                    tokens = tokens,
                                    onClick = { sink.onOpenVoiceSettings() },
                                    primary = false,
                                    height = tokens.toolbarHeight - 6.dp,
                                    horizontalPadding = 14.dp,
                                    textStyle = latinStyle(12.sp, FontWeight.SemiBold),
                                )
                            }
                        }
                    }
                }

                voice.status == VoiceStatus.PERMISSION_REQUIRED -> {
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(
                                if (voice.permissionPermanentlyDenied) {
                                    R.string.voice_permission_denied_body
                                } else {
                                    R.string.voice_permission_body
                                },
                            ),
                            style = latinStyle(13.sp),
                            color = tokens.iconTint,
                            textAlign = TextAlign.Center,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            PanelActionChip(
                                label = stringResource(
                                    if (voice.permissionPermanentlyDenied) {
                                        R.string.voice_permission_open_settings
                                    } else {
                                        R.string.voice_permission_allow
                                    },
                                ),
                                tokens = tokens,
                                onClick = {
                                    if (voice.permissionPermanentlyDenied) {
                                        sink.onVoiceOpenAppSettingsRequested()
                                    } else {
                                        sink.onVoicePermissionRequested()
                                    }
                                },
                                primary = true,
                                height = tokens.toolbarHeight - 6.dp,
                                horizontalPadding = 14.dp,
                                textStyle = latinStyle(12.sp, FontWeight.SemiBold),
                            )
                            if (voice.systemFallbackAvailable) {
                                PanelActionChip(
                                    label = stringResource(R.string.voice_system_fallback),
                                    tokens = tokens,
                                    onClick = { sink.onVoiceSystemFallbackRequested() },
                                    primary = false,
                                    height = tokens.toolbarHeight - 6.dp,
                                    horizontalPadding = 14.dp,
                                    textStyle = latinStyle(12.sp, FontWeight.SemiBold),
                                )
                            }
                        }
                    }
                }

                voice.status == VoiceStatus.ERROR -> {
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(voiceErrorMessageRes(voice.errorCode)),
                            style = latinStyle(13.sp),
                            color = tokens.iconTint,
                            textAlign = TextAlign.Center,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            PanelActionChip(
                                label = stringResource(R.string.voice_retry),
                                tokens = tokens,
                                onClick = { sink.onVoiceRestartRequested() },
                                primary = true,
                                height = tokens.toolbarHeight - 6.dp,
                                horizontalPadding = 14.dp,
                                textStyle = latinStyle(12.sp, FontWeight.SemiBold),
                            )
                            if (voice.systemFallbackAvailable) {
                                PanelActionChip(
                                    label = stringResource(R.string.voice_system_fallback),
                                    tokens = tokens,
                                    onClick = { sink.onVoiceSystemFallbackRequested() },
                                    primary = false,
                                    height = tokens.toolbarHeight - 6.dp,
                                    horizontalPadding = 14.dp,
                                    textStyle = latinStyle(12.sp, FontWeight.SemiBold),
                                )
                            }
                        }
                    }
                }

                voice.partialText.isNotEmpty() -> {
                    val scrollState = rememberScrollState()
                    LaunchedEffect(voice.partialText) {
                        scrollState.scrollTo(scrollState.maxValue)
                    }
                    Text(
                        text = voice.partialText,
                        style = devanagariStyle(18.sp),
                        color = tokens.functionKeyLabel,
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(scrollState),
                    )
                }

                else -> {
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (voice.status == VoiceStatus.LISTENING) {
                            VoiceWaveformBars(
                                voiceMeterLevel = voiceMeterLevel,
                                isSpeaking = voice.isSpeaking,
                                tokens = tokens,
                            )
                        }
                        Text(
                            text = when {
                                voice.status == VoiceStatus.LOADING_MODEL -> stringResource(R.string.voice_status_loading)
                                voice.status == VoiceStatus.PROCESSING -> stringResource(R.string.voice_status_processing)
                                voice.status == VoiceStatus.IDLE && voice.silenceTimedOut ->
                                    stringResource(R.string.voice_silence_timeout)
                                else -> stringResource(R.string.voice_hint_speak)
                            },
                            style = devanagariStyle(14.sp),
                            color = tokens.iconTint,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }

        val revert = voice.lastEnglishRevert
        val showQuickPunctuation = voice.status == VoiceStatus.LISTENING ||
            voice.status == VoiceStatus.IDLE ||
            voice.status == VoiceStatus.PROCESSING ||
            voice.status == VoiceStatus.LOADING_MODEL
        if (revert != null && showQuickPunctuation) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PanelActionChip(
                    label = stringResource(
                        if (revert.reverted) {
                            R.string.voice_restore_english
                        } else {
                            R.string.voice_revert_to_nepali
                        },
                    ),
                    tokens = tokens,
                    onClick = { sink.onVoiceRevertEnglishRequested() },
                    primary = !revert.reverted,
                    height = 30.dp,
                    horizontalPadding = 12.dp,
                    textStyle = latinStyle(12.sp, FontWeight.SemiBold),
                )
                Text(
                    text = if (revert.reverted) revert.restoredText else revert.devanagariText,
                    style = devanagariStyle(13.sp),
                    color = tokens.iconTint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        if (showQuickPunctuation) {
            VoiceQuickPunctuationStrip(
                tokens = tokens,
                onPunctuationSelected = { symbol -> sink.onVoicePunctuationRequested(symbol) },
            )
        }

        // Bottom control bar: Cancel (hidden during download so only one Cancel exists) | Center Mic/Done | Backspace
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(tokens.toolbarHeight + 18.dp)
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            if (voice.status == VoiceStatus.DOWNLOADING_MODEL) {
                Spacer(Modifier.size(MinAccessibleTouchTarget))
            } else {
                VoiceCircleButton(
                    icon = Icons.Filled.Close,
                    description = stringResource(R.string.voice_cancel),
                    primary = false,
                    tokens = tokens,
                    onClick = { sink.onVoiceCancelRequested() },
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (voice.status == VoiceStatus.LISTENING && voice.partialText.isNotEmpty()) {
                    VoiceWaveformBars(
                        voiceMeterLevel = voiceMeterLevel,
                        isSpeaking = voice.isSpeaking,
                        tokens = tokens,
                        compact = true,
                    )
                }

                val isListening = voice.status == VoiceStatus.LISTENING
                VoicePrimaryMicButton(
                    status = voice.status,
                    isListening = isListening,
                    permissionPermanentlyDenied = voice.permissionPermanentlyDenied,
                    voiceMeterLevel = voiceMeterLevel,
                    tokens = tokens,
                    onClick = {
                        when (voice.status) {
                            VoiceStatus.LISTENING -> sink.onVoiceStopRequested()
                            VoiceStatus.MODEL_NOT_DOWNLOADED -> sink.onVoiceDownloadRequested()
                            VoiceStatus.DOWNLOADING_MODEL -> sink.onVoiceCancelRequested()
                            VoiceStatus.PERMISSION_REQUIRED -> {
                                if (voice.permissionPermanentlyDenied) {
                                    sink.onVoiceOpenAppSettingsRequested()
                                } else {
                                    sink.onVoicePermissionRequested()
                                }
                            }
                            VoiceStatus.IDLE, VoiceStatus.ERROR -> sink.onVoiceRestartRequested()
                            VoiceStatus.LOADING_MODEL -> sink.onVoiceClosePanelRequested()
                            VoiceStatus.PROCESSING -> Unit
                        }
                    },
                )
            }

            VoiceCircleButton(
                icon = Icons.AutoMirrored.Filled.Backspace,
                description = stringResource(R.string.key_backspace),
                primary = false,
                tokens = tokens,
                onClick = { sink.onVoiceBackspaceRequested() },
            )
        }
    }
}

private val CompactWaveformWeights = floatArrayOf(0.55f, 0.95f, 0.7f, 1.0f, 0.6f)
private val RegularWaveformWeights = floatArrayOf(0.4f, 0.7f, 1.0f, 0.85f, 1.0f, 0.7f, 0.45f)

@Composable
private fun VoiceWaveformBars(
    voiceMeterLevel: StateFlow<Float>,
    isSpeaking: Boolean,
    tokens: KeyboardTokens,
    compact: Boolean = false,
) {
    val meterLevel by voiceMeterLevel.collectAsStateWithLifecycle()
    val smoothedState = animateFloatAsState(
        targetValue = meterLevel.coerceIn(0f, 1f),
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow, dampingRatio = Spring.DampingRatioNoBouncy),
        label = "voiceMeter",
    )
    val weights = if (compact) CompactWaveformWeights else RegularWaveformWeights
    val barWidthDp = if (compact) 3.dp else 4.dp
    val barGapDp = if (compact) 3.dp else 4.dp
    val maxHeightDp = if (compact) 22.dp else 30.dp
    val totalWidthDp = barWidthDp * weights.size + barGapDp * (weights.size - 1)
    val barColor = if (isSpeaking) tokens.suggestionChipSelected else tokens.iconTint

    Canvas(
        modifier = Modifier.size(width = totalWidthDp, height = maxHeightDp),
    ) {
        val smoothed = smoothedState.value
        val barWidthPx = barWidthDp.toPx()
        val barGapPx = barGapDp.toPx()
        val maxHeightPx = size.height
        val cornerRadius = CornerRadius(barWidthPx / 2f, barWidthPx / 2f)
        var x = 0f
        for (w in weights) {
            val fraction = (0.18f + smoothed * 0.82f * w).coerceIn(0.18f, 1f)
            val barHeightPx = maxHeightPx * fraction
            val top = (maxHeightPx - barHeightPx) / 2f
            drawRoundRect(
                color = barColor,
                topLeft = Offset(x, top),
                size = Size(barWidthPx, barHeightPx),
                cornerRadius = cornerRadius,
            )
            x += barWidthPx + barGapPx
        }
    }
}

@Composable
private fun VoicePrimaryMicButton(
    status: VoiceStatus,
    isListening: Boolean,
    permissionPermanentlyDenied: Boolean,
    voiceMeterLevel: StateFlow<Float>,
    tokens: KeyboardTokens,
    onClick: () -> Unit,
) {
    val label = when {
        status == VoiceStatus.MODEL_NOT_DOWNLOADED -> stringResource(R.string.voice_download_action)
        status == VoiceStatus.DOWNLOADING_MODEL -> stringResource(R.string.voice_cancel_download)
        isListening -> stringResource(R.string.voice_done)
        status == VoiceStatus.PROCESSING -> stringResource(R.string.voice_status_processing)
        status == VoiceStatus.LOADING_MODEL -> stringResource(R.string.voice_status_loading)
        status == VoiceStatus.PERMISSION_REQUIRED && permissionPermanentlyDenied ->
            stringResource(R.string.voice_permission_open_settings)
        status == VoiceStatus.PERMISSION_REQUIRED -> stringResource(R.string.voice_permission_allow)
        else -> stringResource(R.string.voice_speak)
    }
    val showSpinner = status == VoiceStatus.PROCESSING || status == VoiceStatus.LOADING_MODEL
    val icon: ImageVector? = when {
        showSpinner -> null
        status == VoiceStatus.DOWNLOADING_MODEL -> null
        status == VoiceStatus.MODEL_NOT_DOWNLOADED -> Icons.Filled.Download
        isListening -> Icons.Filled.Check
        status == VoiceStatus.PERMISSION_REQUIRED && permissionPermanentlyDenied -> Icons.Filled.Settings
        status == VoiceStatus.PERMISSION_REQUIRED -> Icons.Filled.MicOff
        else -> Icons.Filled.Mic
    }
    val enabled = status != VoiceStatus.PROCESSING

    AccessiblePanelKeyCell(
        contentDescription = label,
        onClick = onClick,
        enabled = enabled,
        containerColor = if (isListening || status == VoiceStatus.PROCESSING) {
            tokens.suggestionChipSelected.copy(alpha = 0.92f)
        } else {
            tokens.suggestionChipSelected
        },
        shape = RoundedCornerShape(22.dp),
        visualHeight = 44.dp,
        contentPadding = PaddingValues(horizontal = 20.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (showSpinner) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = tokens.suggestionChipSelectedText,
                )
            } else if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = tokens.suggestionChipSelectedText,
                    modifier = Modifier.size(20.dp),
                )
            }
            Text(
                text = label,
                style = latinStyle(13.sp, FontWeight.SemiBold),
                color = tokens.suggestionChipSelectedText,
                maxLines = 1,
                modifier = Modifier.clearAndSetSemantics {},
            )
            if (isListening) {
                Spacer(Modifier.width(2.dp))
                VoiceMicMeterDot(
                    voiceMeterLevel = voiceMeterLevel,
                    color = tokens.suggestionChipSelectedText,
                )
            }
        }
    }
}

@Composable
private fun VoiceMicMeterDot(
    voiceMeterLevel: StateFlow<Float>,
    color: Color,
) {
    val meterLevelState = voiceMeterLevel.collectAsStateWithLifecycle()
    Box(
        modifier = Modifier
            .size(8.dp)
            .drawBehind {
                val haloAlpha = (0.18f + meterLevelState.value * 0.35f).coerceIn(0.18f, 0.55f)
                drawCircle(color = color.copy(alpha = haloAlpha + 0.4f))
            },
    )
}

@Composable
private fun VoiceCircleButton(
    icon: ImageVector,
    description: String,
    primary: Boolean,
    tokens: KeyboardTokens,
    onClick: () -> Unit,
) {
    AccessiblePanelIconButton(
        icon = icon,
        contentDescription = description,
        tint = if (primary) tokens.suggestionChipSelectedText else tokens.functionKeyLabel,
        onClick = onClick,
        containerColor = if (primary) tokens.suggestionChipSelected else tokens.functionKeyBackground,
        shape = CircleShape,
        visualWidth = 42.dp,
        visualHeight = 42.dp,
        iconSize = 20.dp,
    )
}

@Composable
private fun VoiceQuickPunctuationStrip(
    tokens: KeyboardTokens,
    onPunctuationSelected: (String) -> Unit,
) {
    val dandaDesc = stringResource(R.string.voice_punct_danda)
    val commaDesc = stringResource(R.string.voice_punct_comma)
    val questionDesc = stringResource(R.string.voice_punct_question)
    val newlineDesc = stringResource(R.string.voice_punct_newline)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        VoicePunctuationKey(
            label = "।",
            description = dandaDesc,
            tokens = tokens,
            modifier = Modifier.weight(1f),
            onClick = { onPunctuationSelected("।") },
        )
        VoicePunctuationKey(
            label = ",",
            description = commaDesc,
            tokens = tokens,
            modifier = Modifier.weight(1f),
            onClick = { onPunctuationSelected(",") },
        )
        VoicePunctuationKey(
            label = "?",
            description = questionDesc,
            tokens = tokens,
            modifier = Modifier.weight(1f),
            onClick = { onPunctuationSelected("?") },
        )
        VoicePunctuationKey(
            label = "↵",
            description = newlineDesc,
            tokens = tokens,
            modifier = Modifier.weight(1f),
            onClick = { onPunctuationSelected("\n") },
        )
    }
}

@Composable
private fun VoicePunctuationKey(
    label: String,
    description: String,
    tokens: KeyboardTokens,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    AccessiblePanelKeyCell(
        contentDescription = description,
        onClick = onClick,
        modifier = modifier,
        containerColor = tokens.functionKeyBackground,
        shape = RoundedCornerShape(tokens.functionCornerRadius),
        visualHeight = 34.dp,
        fillVisualWidth = true,
    ) {
        Text(
            text = label,
            style = devanagariStyle(16.sp, FontWeight.Medium),
            color = tokens.functionKeyLabel,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}
