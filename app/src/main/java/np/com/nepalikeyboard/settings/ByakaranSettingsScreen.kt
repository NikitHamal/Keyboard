package np.com.nepalikeyboard.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import np.com.nepalikeyboard.BuildConfig
import np.com.nepalikeyboard.R
import np.com.nepalikeyboard.asr.AsrDownloadException
import np.com.nepalikeyboard.asr.ModelDownloadPhase
import np.com.nepalikeyboard.asr.ModelDownloadProgress
import np.com.nepalikeyboard.byakaran.ByakaranModelStore
import np.com.nepalikeyboard.data.ByakaranPreset
import np.com.nepalikeyboard.data.SettingsSnapshot
import np.com.nepalikeyboard.ime.ImeRuntime
import np.com.nepalikeyboard.ime.VoiceErrorCode
import np.com.nepalikeyboard.keyboard.voiceErrorMessageRes
import np.com.nepalikeyboard.util.KeyboardLog
import java.util.Locale

private sealed interface ByakaranImportState {
    data object Idle : ByakaranImportState
    data class Importing(val copiedBytes: Long, val totalBytes: Long) : ByakaranImportState
    data object Succeeded : ByakaranImportState
    data class Failed(@StringRes val messageRes: Int, val fileNameArg: String? = null) : ByakaranImportState
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ByakaranSettingsScreen(
    snapshot: SettingsSnapshot,
    writer: SettingsWriter,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val runtime = remember(context) { ImeRuntime.get(context) }
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val allowNetworkDownloads = BuildConfig.ALLOW_NETWORK_DOWNLOADS

    val downloadFlow = remember(runtime) { runtime.observeByakaranDownload() }
    val progress by downloadFlow.collectAsStateWithLifecycle(
        initialValue = ModelDownloadProgress(totalBytes = ByakaranModelStore.TOTAL_BUNDLE_SIZE_BYTES),
    )

    var refreshTick by remember { mutableIntStateOf(0) }
    var modelReady by remember { mutableStateOf(false) }
    var downloadedSizeBytes by remember { mutableLongStateOf(0L) }
    var partialBytes by remember { mutableLongStateOf(0L) }
    var confirmDelete by remember { mutableStateOf(false) }
    var deletedNotice by remember { mutableStateOf(false) }
    var importState by remember { mutableStateOf<ByakaranImportState>(ByakaranImportState.Idle) }

    val modelImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        deletedNotice = false
        importState = ByakaranImportState.Importing(0L, ByakaranModelStore.MODEL_SIZE_BYTES)
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    runtime.importByakaranModel(
                        uri = uri,
                        onProgress = { copied, total ->
                            importState = ByakaranImportState.Importing(copied, total)
                        },
                    )
                }
                importState = ByakaranImportState.Succeeded
                refreshTick++
            } catch (cancelled: CancellationException) {
                importState = ByakaranImportState.Idle
                throw cancelled
            } catch (error: AsrDownloadException) {
                KeyboardLog.w("Byakaran model import verification failed: ${error.message}")
                importState = if (error.errorCode == VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED) {
                    ByakaranImportState.Failed(R.string.byakaran_import_error_integrity, ByakaranModelStore.MODEL_FILE)
                } else {
                    ByakaranImportState.Failed(R.string.byakaran_import_error_read)
                }
                refreshTick++
            } catch (error: Throwable) {
                KeyboardLog.w("Byakaran model import failed: ${error.message}")
                importState = ByakaranImportState.Failed(R.string.byakaran_import_error_read)
                refreshTick++
            }
        }
    }

    val tokenizerImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        deletedNotice = false
        importState = ByakaranImportState.Importing(0L, ByakaranModelStore.TOKENIZER_SIZE_BYTES)
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    runtime.importByakaranTokenizer(
                        uri = uri,
                        onProgress = { copied, total ->
                            importState = ByakaranImportState.Importing(copied, total)
                        },
                    )
                }
                importState = ByakaranImportState.Succeeded
                refreshTick++
            } catch (cancelled: CancellationException) {
                importState = ByakaranImportState.Idle
                throw cancelled
            } catch (error: AsrDownloadException) {
                KeyboardLog.w("Byakaran tokenizer import verification failed: ${error.message}")
                importState = if (error.errorCode == VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED) {
                    ByakaranImportState.Failed(R.string.byakaran_import_error_integrity, ByakaranModelStore.TOKENIZER_FILE)
                } else {
                    ByakaranImportState.Failed(R.string.byakaran_import_error_read)
                }
                refreshTick++
            } catch (error: Throwable) {
                KeyboardLog.w("Byakaran tokenizer import failed: ${error.message}")
                importState = ByakaranImportState.Failed(R.string.byakaran_import_error_read)
                refreshTick++
            }
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(progress.phase, refreshTick) {
        val (ready, size, partial) = withContext(Dispatchers.IO) {
            Triple(
                runtime.isByakaranReady(),
                runtime.downloadedByakaranSizeBytes(),
                runtime.partialByakaranDownloadBytes(),
            )
        }
        modelReady = ready
        downloadedSizeBytes = size
        partialBytes = partial
    }

    val isDownloading = allowNetworkDownloads && progress.isActive
    val isImporting = importState is ByakaranImportState.Importing
    val canDelete = !isDownloading && !isImporting && (downloadedSizeBytes > 0L || partialBytes > 0L)
    val expectedSizeLabel = formatByakaranMb(ByakaranModelStore.TOTAL_BUNDLE_SIZE_BYTES)

    SettingsList(modifier) {
        Spacer(Modifier.height(8.dp))

        SettingsCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                RowCopy(
                    title = stringResource(R.string.byakaran_model_card_title),
                    description = stringResource(R.string.byakaran_model_card_subtitle, expectedSizeLabel),
                )

                when {
                    isImporting -> {
                        val state = importState as ByakaranImportState.Importing
                        val pct = if (state.totalBytes > 0L) {
                            (state.copiedBytes.toFloat() / state.totalBytes.toFloat()).coerceIn(0f, 1f)
                        } else {
                            0f
                        }
                        Text(
                            text = stringResource(R.string.byakaran_model_importing, formatByakaranMb(state.copiedBytes)),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.primary,
                        )
                        LinearProgressIndicator(progress = { pct }, modifier = Modifier.fillMaxWidth())
                    }

                    isDownloading -> {
                        val total = progress.totalBytes.takeIf { it > 0L } ?: ByakaranModelStore.TOTAL_BUNDLE_SIZE_BYTES
                        val pct = (progress.downloadedBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                        val downloadedMb = (progress.downloadedBytes / (1024L * 1024L)).toInt()
                        val totalMb = (total / (1024L * 1024L)).toInt().coerceAtLeast(1)
                        val statusText = when {
                            progress.phase == ModelDownloadPhase.ENQUEUED && snapshot.voiceDownloadWifiOnly ->
                                stringResource(R.string.voice_model_status_waiting_wifi, downloadedMb, totalMb)
                            progress.phase == ModelDownloadPhase.ENQUEUED ->
                                stringResource(R.string.voice_model_status_waiting_network, downloadedMb, totalMb)
                            else ->
                                stringResource(R.string.byakaran_model_downloading, downloadedMb, totalMb)
                        }
                        Text(statusText, style = MaterialTheme.typography.bodyMedium, color = colors.primary)
                        LinearProgressIndicator(progress = { pct }, modifier = Modifier.fillMaxWidth())
                        OutlinedButton(onClick = { runtime.cancelByakaranDownload() }) {
                            Text(stringResource(R.string.common_cancel))
                        }
                    }

                    modelReady -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = colors.primary,
                                modifier = Modifier.size(20.dp),
                            )
                            Text(
                                text = stringResource(
                                    R.string.byakaran_model_status_ready,
                                    formatByakaranMb(downloadedSizeBytes.takeIf { it > 0L } ?: ByakaranModelStore.TOTAL_BUNDLE_SIZE_BYTES),
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.onSurface,
                            )
                        }
                    }

                    else -> {
                        val statusText = when {
                            partialBytes > 0L -> stringResource(R.string.voice_model_status_partial, formatByakaranMb(partialBytes))
                            allowNetworkDownloads -> stringResource(R.string.byakaran_model_status_not_downloaded)
                            else -> stringResource(R.string.byakaran_model_status_not_installed)
                        }
                        Text(statusText, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    }
                }

                if (progress.phase == ModelDownloadPhase.FAILED && allowNetworkDownloads) {
                    val errText = progress.errorCode?.let { stringResource(voiceErrorMessageRes(it)) }
                        ?: progress.errorMessage
                        ?: stringResource(R.string.byakaran_download_failed)
                    Text(errText, style = MaterialTheme.typography.bodySmall, color = colors.error)
                }

                val failedImport = importState as? ByakaranImportState.Failed
                if (failedImport != null) {
                    val msg = if (failedImport.fileNameArg != null) {
                        stringResource(failedImport.messageRes, failedImport.fileNameArg)
                    } else {
                        stringResource(failedImport.messageRes)
                    }
                    Text(msg, style = MaterialTheme.typography.bodySmall, color = colors.error)
                }

                if (deletedNotice) {
                    Text(
                        text = stringResource(R.string.byakaran_model_deleted),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }

                if (!isDownloading && !isImporting) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (allowNetworkDownloads && !modelReady) {
                            val actionLabel = when {
                                progress.phase == ModelDownloadPhase.FAILED -> stringResource(R.string.voice_model_retry_action)
                                partialBytes > 0L -> stringResource(R.string.voice_model_resume_action)
                                else -> stringResource(R.string.byakaran_model_download_action)
                            }
                            Button(
                                onClick = {
                                    deletedNotice = false
                                    runtime.startByakaranDownload(
                                        wifiOnly = snapshot.voiceDownloadWifiOnly,
                                        replaceExisting = progress.phase == ModelDownloadPhase.FAILED,
                                    )
                                },
                            ) {
                                Text(actionLabel)
                            }
                        }
                        if (!allowNetworkDownloads) {
                            OutlinedButton(onClick = { modelImportLauncher.launch(arrayOf("*/*")) }) {
                                Text(stringResource(R.string.byakaran_import_model_action))
                            }
                            OutlinedButton(onClick = { tokenizerImportLauncher.launch(arrayOf("application/json", "*/*")) }) {
                                Text(stringResource(R.string.byakaran_import_tokenizer_action))
                            }
                        }
                        if (canDelete) {
                            TextButton(onClick = { confirmDelete = true }) {
                                Text(stringResource(R.string.byakaran_model_delete_action), color = colors.error)
                            }
                        }
                    }
                }
            }
        }

        SettingsSection(stringResource(R.string.byakaran_section_preferences)) {
            SettingSwitchRow(
                title = stringResource(R.string.byakaran_enable_title),
                description = stringResource(R.string.byakaran_enable_desc),
                checked = snapshot.byakaranEnabled,
                onCheckedChange = { enabled -> writer.write { it.setByakaranEnabled(enabled) } },
            )
            if (allowNetworkDownloads) {
                SettingSwitchRow(
                    title = stringResource(R.string.voice_model_wifi_only),
                    checked = snapshot.voiceDownloadWifiOnly,
                    onCheckedChange = { wifiOnly -> writer.write { it.setVoiceDownloadWifiOnly(wifiOnly) } },
                )
            }
            SettingsCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    RowCopy(
                        title = stringResource(R.string.byakaran_preset_title),
                        description = stringResource(R.string.byakaran_preset_desc),
                    )
                    SettingChoiceRow(
                        options = ByakaranPreset.entries.toList(),
                        selected = snapshot.byakaranPreset,
                        labelOf = { preset -> stringResource(presetLabelRes(preset)) },
                        onSelect = { preset -> writer.write { it.setByakaranPreset(preset) } },
                    )
                }
            }
        }
    }

    if (confirmDelete) {
        ConfirmErase(
            title = stringResource(R.string.byakaran_model_delete_action),
            message = stringResource(R.string.byakaran_model_delete_confirm),
            onCancel = { confirmDelete = false },
            onConfirm = {
                confirmDelete = false
                scope.launch {
                    withContext(Dispatchers.IO) { runtime.deleteByakaranModel() }
                    deletedNotice = true
                    importState = ByakaranImportState.Idle
                    refreshTick++
                }
            },
        )
    }
}

@StringRes
private fun presetLabelRes(preset: ByakaranPreset): Int = when (preset) {
    ByakaranPreset.BALANCED -> R.string.byakaran_preset_balanced
    ByakaranPreset.HIGH_PREC_90 -> R.string.byakaran_preset_high_prec_90
    ByakaranPreset.STRICT_95 -> R.string.byakaran_preset_strict_95
    ByakaranPreset.ULTRA_SAFE_97 -> R.string.byakaran_preset_ultra_safe_97
    ByakaranPreset.MAX_SAFE_98 -> R.string.byakaran_preset_max_safe_98
}

private fun formatByakaranMb(bytes: Long): String {
    val mb = bytes.toDouble() / (1024.0 * 1024.0)
    return String.format(Locale.US, "%.1f MB", mb)
}
