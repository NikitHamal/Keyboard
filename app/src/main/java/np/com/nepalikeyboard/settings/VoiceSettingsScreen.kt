package np.com.nepalikeyboard.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import np.com.nepalikeyboard.R
import np.com.nepalikeyboard.asr.AsrModelStore
import np.com.nepalikeyboard.asr.ModelDownloadPhase
import np.com.nepalikeyboard.asr.ModelDownloadProgress
import np.com.nepalikeyboard.asr.VoicePermissionActivity
import np.com.nepalikeyboard.data.SettingsSnapshot
import np.com.nepalikeyboard.ime.ImeRuntime
import np.com.nepalikeyboard.ime.VoiceErrorCode
import np.com.nepalikeyboard.keyboard.voiceErrorMessageRes
import java.util.Locale

@Composable
fun VoiceSettingsScreen(
    snapshot: SettingsSnapshot,
    writer: SettingsWriter,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val runtime = remember(context) { ImeRuntime.get(context) }
    val lifecycleOwner = LocalLifecycleOwner.current
    val colors = MaterialTheme.colorScheme

    val downloadFlow = remember(runtime) { runtime.observeVoiceDownload() }
    val progress by downloadFlow.collectAsStateWithLifecycle(initialValue = ModelDownloadProgress())
    val aedDownloadFlow = remember(runtime) { runtime.observeAedDownload() }
    val aedProgress by aedDownloadFlow.collectAsStateWithLifecycle(
        initialValue = ModelDownloadProgress(totalBytes = AsrModelStore.AED_SIZE_BYTES),
    )

    var refreshTick by remember { mutableIntStateOf(0) }
    var modelReady by remember { mutableStateOf(false) }
    var modelSizeBytes by remember { mutableLongStateOf(0L) }
    var partialBytes by remember { mutableLongStateOf(0L) }
    var aedReady by remember { mutableStateOf(false) }
    var aedSizeBytes by remember { mutableLongStateOf(0L) }
    var aedPartialBytes by remember { mutableLongStateOf(0L) }
    var micAllowed by remember { mutableStateOf(VoicePermissionActivity.hasRecordAudioPermission(context)) }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmDeleteAed by remember { mutableStateOf(false) }
    var deletedNotice by remember { mutableStateOf(false) }
    var aedDeletedNotice by remember { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                micAllowed = VoicePermissionActivity.hasRecordAudioPermission(context)
                refreshTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(progress.phase, refreshTick) {
        val (ready, size, partial) = withContext(Dispatchers.IO) {
            Triple(
                runtime.isAsrModelReady(),
                runtime.downloadedAsrModelSizeBytes(),
                runtime.partialAsrDownloadBytes(),
            )
        }
        modelReady = ready
        modelSizeBytes = size
        partialBytes = partial
    }

    LaunchedEffect(aedProgress.phase, refreshTick) {
        val (ready, size, partial) = withContext(Dispatchers.IO) {
            Triple(
                runtime.isAedRescorerReady(),
                runtime.downloadedAedModelSizeBytes(),
                runtime.partialAedDownloadBytes(),
            )
        }
        aedReady = ready
        aedSizeBytes = size
        aedPartialBytes = partial
    }

    val isDownloading = progress.isActive
    val canDelete = !isDownloading && (modelSizeBytes > 0L || partialBytes > 0L)
    val expectedSizeLabel = formatMb(AsrModelStore.MODEL_SIZE_BYTES)
    val isAedDownloading = aedProgress.isActive
    val canDeleteAed = !isAedDownloading && (aedSizeBytes > 0L || aedPartialBytes > 0L)
    val expectedAedSizeLabel = formatMb(AsrModelStore.AED_SIZE_BYTES)

    SettingsList(modifier) {
        Spacer(Modifier.height(8.dp))

        // Primary card: Shrota Swara Nepali voice model status & background download progress
        VoiceModelDownloadCard(
            title = stringResource(R.string.voice_model_card_title),
            subtitle = stringResource(R.string.voice_model_card_subtitle, expectedSizeLabel),
            progress = progress,
            modelReady = modelReady,
            modelSizeBytes = modelSizeBytes,
            expectedSizeBytes = AsrModelStore.MODEL_SIZE_BYTES,
            partialBytes = partialBytes,
            wifiOnly = snapshot.voiceDownloadWifiOnly,
            downloadingStatusText = { current ->
                stringResource(
                    R.string.voice_downloading_progress,
                    current.downloadedMb,
                    current.totalMb,
                )
            },
            waitingWifiStatusText = { current ->
                stringResource(
                    R.string.voice_model_status_waiting_wifi,
                    current.downloadedMb,
                    current.totalMb,
                )
            },
            waitingNetworkStatusText = { current ->
                stringResource(
                    R.string.voice_model_status_waiting_network,
                    current.downloadedMb,
                    current.totalMb,
                )
            },
            downloadActionLabel = stringResource(R.string.voice_model_download_action),
            errorFallbackText = stringResource(R.string.voice_status_error),
            onStartDownload = {
                deletedNotice = false
                runtime.startVoiceModelDownload(wifiOnly = snapshot.voiceDownloadWifiOnly)
            },
            onUseMobileData = {
                deletedNotice = false
                runtime.startVoiceModelDownload(wifiOnly = false, replaceExisting = true)
            },
            onCancelDownload = { runtime.cancelVoiceModelDownload() },
        )

        Spacer(Modifier.height(16.dp))

        // Accuracy boost card: optional offline rescorer pack (~4.8 MB)
        VoiceModelDownloadCard(
            title = stringResource(R.string.voice_accuracy_card_title),
            subtitle = stringResource(R.string.voice_accuracy_card_subtitle, expectedAedSizeLabel),
            progress = aedProgress,
            modelReady = aedReady,
            modelSizeBytes = aedSizeBytes,
            expectedSizeBytes = AsrModelStore.AED_SIZE_BYTES,
            partialBytes = aedPartialBytes,
            wifiOnly = snapshot.voiceDownloadWifiOnly,
            downloadingStatusText = { current ->
                val downloadedLabel = formatMb(current.downloadedBytes)
                val totalLabel = formatMb(
                    current.totalBytes.takeIf { it > 0L } ?: AsrModelStore.AED_SIZE_BYTES,
                )
                stringResource(
                    R.string.voice_accuracy_downloading_progress,
                    downloadedLabel,
                    totalLabel,
                )
            },
            waitingWifiStatusText = { current ->
                val downloadedLabel = formatMb(current.downloadedBytes)
                val totalLabel = formatMb(
                    current.totalBytes.takeIf { it > 0L } ?: AsrModelStore.AED_SIZE_BYTES,
                )
                stringResource(
                    R.string.voice_accuracy_status_waiting_wifi,
                    downloadedLabel,
                    totalLabel,
                )
            },
            waitingNetworkStatusText = { current ->
                val downloadedLabel = formatMb(current.downloadedBytes)
                val totalLabel = formatMb(
                    current.totalBytes.takeIf { it > 0L } ?: AsrModelStore.AED_SIZE_BYTES,
                )
                stringResource(
                    R.string.voice_accuracy_status_waiting_network,
                    downloadedLabel,
                    totalLabel,
                )
            },
            downloadActionLabel = stringResource(R.string.voice_accuracy_download_action),
            errorFallbackText = stringResource(R.string.voice_accuracy_error_default),
            onStartDownload = {
                aedDeletedNotice = false
                runtime.startAedModelDownload(wifiOnly = snapshot.voiceDownloadWifiOnly)
            },
            onUseMobileData = {
                aedDeletedNotice = false
                runtime.startAedModelDownload(wifiOnly = false, replaceExisting = true)
            },
            onCancelDownload = { runtime.cancelAedModelDownload() },
            footer = {
                if (canDeleteAed) {
                    OutlinedButton(
                        onClick = { confirmDeleteAed = true },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(999.dp),
                        border = BorderStroke(1.dp, colors.outlineVariant),
                    ) {
                        Text(
                            text = stringResource(R.string.voice_accuracy_delete_action),
                            color = colors.error,
                        )
                    }
                }
                if (aedDeletedNotice && !aedReady && !isAedDownloading) {
                    Text(
                        text = stringResource(R.string.voice_accuracy_deleted),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.primary,
                    )
                }
            },
        )

        Spacer(Modifier.height(16.dp))

        // Settings list card: Keep English words switch + Wi-Fi-only switch + Microphone permission row
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(colors.surfaceContainerLow)
                .padding(horizontal = 20.dp, vertical = 12.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .toggleable(
                        value = snapshot.voiceKeepEnglish,
                        role = Role.Switch,
                        onValueChange = { enabled ->
                            writer.write { it.setVoiceKeepEnglish(enabled) }
                        },
                    )
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = stringResource(R.string.voice_keep_english_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.onSurface,
                    )
                    Text(
                        text = stringResource(R.string.voice_keep_english_summary),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = snapshot.voiceKeepEnglish,
                    onCheckedChange = null,
                    thumbContent = if (snapshot.voiceKeepEnglish) {
                        { Icon(Icons.Rounded.Check, null, Modifier.size(SwitchDefaults.IconSize)) }
                    } else {
                        null
                    },
                )
            }

            HorizontalDivider(
                modifier = Modifier.padding(vertical = 6.dp),
                color = colors.surfaceContainerHigh,
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .toggleable(
                        value = snapshot.voiceDownloadWifiOnly,
                        role = Role.Switch,
                        onValueChange = { enabled ->
                            val currentVoiceProgress = progress
                            val currentAedProgress = aedProgress
                            writer.write { repo ->
                                repo.setVoiceDownloadWifiOnly(enabled)
                                if (shouldReenqueueOnWifiOnlyToggle(currentVoiceProgress, wifiOnlyEnabled = enabled)) {
                                    runtime.startVoiceModelDownload(wifiOnly = enabled, replaceExisting = true)
                                }
                                if (shouldReenqueueOnWifiOnlyToggle(currentAedProgress, wifiOnlyEnabled = enabled)) {
                                    runtime.startAedModelDownload(wifiOnly = enabled, replaceExisting = true)
                                }
                            }
                        },
                    )
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.voice_model_wifi_only),
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = snapshot.voiceDownloadWifiOnly,
                    onCheckedChange = null,
                    thumbContent = if (snapshot.voiceDownloadWifiOnly) {
                        { Icon(Icons.Rounded.Check, null, Modifier.size(SwitchDefaults.IconSize)) }
                    } else {
                        null
                    },
                )
            }

            HorizontalDivider(
                modifier = Modifier.padding(vertical = 6.dp),
                color = colors.surfaceContainerHigh,
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = stringResource(R.string.voice_model_mic_permission),
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(
                            if (micAllowed) R.string.voice_model_mic_allowed else R.string.voice_model_mic_not_allowed,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                TextButton(onClick = { VoicePermissionActivity.openAppSettings(context) }) {
                    Text(stringResource(R.string.voice_model_app_settings))
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        // Outlined destructive button (disabled while downloading or when nothing is stored)
        OutlinedButton(
            onClick = { confirmDelete = true },
            enabled = canDelete,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(999.dp),
            border = BorderStroke(
                width = 1.dp,
                color = if (canDelete) colors.outlineVariant else colors.outlineVariant.copy(alpha = 0.5f),
            ),
        ) {
            Text(
                text = stringResource(R.string.voice_model_delete_action),
                color = if (canDelete) colors.error else colors.onSurfaceVariant.copy(alpha = 0.5f),
            )
        }

        if (deletedNotice) {
            Text(
                text = stringResource(R.string.voice_model_deleted),
                style = MaterialTheme.typography.bodySmall,
                color = colors.primary,
                modifier = Modifier.padding(top = 10.dp, start = 4.dp),
            )
        }
    }

    if (confirmDelete) {
        ConfirmErase(
            title = stringResource(R.string.voice_model_delete_action),
            message = stringResource(R.string.voice_model_delete_confirm),
            onCancel = { confirmDelete = false },
            onConfirm = {
                runtime.deleteVoiceModel()
                confirmDelete = false
                deletedNotice = true
                refreshTick++
            },
        )
    }

    if (confirmDeleteAed) {
        ConfirmErase(
            title = stringResource(R.string.voice_accuracy_delete_action),
            message = stringResource(R.string.voice_accuracy_delete_confirm),
            onCancel = { confirmDeleteAed = false },
            onConfirm = {
                runtime.deleteAedModel()
                confirmDeleteAed = false
                aedDeletedNotice = true
                refreshTick++
            },
        )
    }
}

@StringRes
internal fun resolveAedDownloadErrorMessageRes(errorCode: VoiceErrorCode?): Int =
    errorCode?.let(::voiceErrorMessageRes) ?: R.string.voice_accuracy_error_default

internal fun shouldReenqueueOnWifiOnlyToggle(
    progress: ModelDownloadProgress,
    wifiOnlyEnabled: Boolean,
): Boolean = when {
    !progress.isActive -> false
    wifiOnlyEnabled -> true
    else -> progress.phase == ModelDownloadPhase.ENQUEUED
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VoiceModelDownloadCard(
    title: String,
    subtitle: String,
    progress: ModelDownloadProgress,
    modelReady: Boolean,
    modelSizeBytes: Long,
    expectedSizeBytes: Long,
    partialBytes: Long,
    wifiOnly: Boolean,
    downloadingStatusText: @Composable (ModelDownloadProgress) -> String,
    waitingWifiStatusText: @Composable (ModelDownloadProgress) -> String,
    waitingNetworkStatusText: @Composable (ModelDownloadProgress) -> String,
    downloadActionLabel: String,
    errorFallbackText: String,
    onStartDownload: () -> Unit,
    onUseMobileData: () -> Unit,
    onCancelDownload: () -> Unit,
    footer: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(colors.surfaceContainerLow)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = colors.onSurface,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }

        when {
            progress.isActive -> {
                val waitingForWifi = progress.isWaitingForWifi(wifiOnly)
                val waitingForNetwork = progress.isWaitingForNetwork(wifiOnly)
                val statusLine = when {
                    waitingForWifi -> waitingWifiStatusText(progress)
                    waitingForNetwork -> waitingNetworkStatusText(progress)
                    else -> downloadingStatusText(progress)
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = statusLine,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurface,
                    )
                    LinearProgressIndicator(
                        progress = { progress.fraction.coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(RoundedCornerShape(4.dp)),
                        color = if (waitingForWifi || waitingForNetwork) {
                            colors.onSurfaceVariant.copy(alpha = 0.45f)
                        } else {
                            colors.primary
                        },
                        trackColor = colors.secondaryContainer,
                    )
                    Text(
                        text = stringResource(
                            when {
                                waitingForWifi -> R.string.voice_waiting_wifi_hint
                                waitingForNetwork -> R.string.voice_waiting_network_hint
                                else -> R.string.voice_model_background_hint
                            },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                if (waitingForWifi) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = onUseMobileData,
                            shape = RoundedCornerShape(999.dp),
                        ) {
                            Text(stringResource(R.string.voice_use_mobile_data))
                        }
                        OutlinedButton(
                            onClick = onCancelDownload,
                            shape = RoundedCornerShape(999.dp),
                        ) {
                            Text(stringResource(R.string.voice_cancel_download))
                        }
                    }
                } else {
                    OutlinedButton(
                        onClick = onCancelDownload,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(999.dp),
                    ) {
                        Text(stringResource(R.string.voice_cancel_download))
                    }
                }
            }

            modelReady -> {
                val sizeText = formatMb(
                    modelSizeBytes.takeIf { it > 0L } ?: expectedSizeBytes,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = colors.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = stringResource(R.string.voice_model_status_ready, sizeText),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurface,
                    )
                }
            }

            progress.phase == ModelDownloadPhase.FAILED -> {
                val errorText = progress.errorCode?.let { code ->
                    stringResource(voiceErrorMessageRes(code))
                } ?: progress.errorMessage ?: errorFallbackText
                Text(
                    text = errorText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.error,
                )
                Button(
                    onClick = onStartDownload,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(999.dp),
                ) {
                    Text(stringResource(R.string.voice_model_retry_action))
                }
            }

            else -> {
                val statusText = if (partialBytes > 0L) {
                    stringResource(R.string.voice_model_status_partial, formatMb(partialBytes))
                } else {
                    stringResource(R.string.voice_model_status_not_downloaded)
                }
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                )
                Button(
                    onClick = onStartDownload,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(999.dp),
                ) {
                    Text(
                        if (partialBytes > 0L) {
                            stringResource(R.string.voice_model_resume_action)
                        } else {
                            downloadActionLabel
                        },
                    )
                }
            }
        }

        footer?.invoke(this)
    }
}

private fun formatMb(bytes: Long): String {
    val mb = bytes.toDouble() / 1_000_000.0
    return String.format(Locale.US, "%.2f MB", mb)
}
