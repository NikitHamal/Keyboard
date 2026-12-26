package np.com.nepalikeyboard.asr

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import np.com.nepalikeyboard.ime.VoiceErrorCode
import np.com.nepalikeyboard.util.KeyboardLog
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

enum class ModelDownloadPhase {
    IDLE,
    ENQUEUED,
    RUNNING,
    SUCCEEDED,
    FAILED,
    CANCELLED,
}

@Immutable
data class ModelDownloadProgress(
    val phase: ModelDownloadPhase = ModelDownloadPhase.IDLE,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = AsrModelStore.MODEL_SIZE_BYTES,
    val errorMessage: String? = null,
    val errorCode: VoiceErrorCode? = null,
) {
    val isActive: Boolean
        get() = phase == ModelDownloadPhase.ENQUEUED || phase == ModelDownloadPhase.RUNNING

    val fraction: Float
        get() {
            val safeTotal = if (totalBytes > 0L) totalBytes else AsrModelStore.MODEL_SIZE_BYTES
            return (downloadedBytes.toFloat() / safeTotal.toFloat()).coerceIn(0f, 1f)
        }

    val downloadedMb: Int
        get() = (downloadedBytes / BYTES_PER_MB).toInt().coerceAtLeast(0)

    val totalMb: Int
        get() {
            val safeTotal = if (totalBytes > 0L) totalBytes else AsrModelStore.MODEL_SIZE_BYTES
            return ((safeTotal + HALF_MB) / BYTES_PER_MB).toInt().coerceAtLeast(1)
        }

    companion object {
        private const val BYTES_PER_MB = 1_048_576L
        private const val HALF_MB = 524_288L
    }
}

/**
 * WorkManager worker that downloads and verifies the Shrota Swara ONNX voice model
 * in the background so progress survives keyboard hides, editor switches, and process
 * restarts. Runs as standard work without requiring `POST_NOTIFICATIONS` on Android 13+.
 */
class AsrModelDownloadWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (AsrModelStore.isModelReady(applicationContext)) {
            val size = AsrModelStore.downloadedModelSizeBytes(applicationContext)
                .takeIf { it > 0L } ?: AsrModelStore.MODEL_SIZE_BYTES
            return@withContext Result.success(
                workDataOf(
                    KEY_DOWNLOADED_BYTES to size,
                    KEY_TOTAL_BYTES to size,
                ),
            )
        }

        try {
            val file = AsrModelStore.downloadModel(
                context = applicationContext,
                onProgress = { downloaded, total ->
                    setProgressAsync(
                        workDataOf(
                            KEY_DOWNLOADED_BYTES to downloaded,
                            KEY_TOTAL_BYTES to total,
                        ),
                    )
                },
                isCancelled = { isStopped },
            )
            Result.success(
                workDataOf(
                    KEY_DOWNLOADED_BYTES to file.length(),
                    KEY_TOTAL_BYTES to file.length(),
                ),
            )
        } catch (_: CancellationException) {
            Result.failure()
        } catch (_: kotlinx.coroutines.CancellationException) {
            Result.failure()
        } catch (error: IOException) {
            KeyboardLog.w("Shrota Swara model download IO error (attempt $runAttemptCount): ${error.message}")
            if (!isStopped && runAttemptCount < MAX_RETRY_ATTEMPTS) {
                Result.retry()
            } else {
                Result.failure(failureOutputData(error))
            }
        } catch (error: Throwable) {
            KeyboardLog.e("Shrota Swara model download failed", error)
            Result.failure(failureOutputData(error))
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "shrota_swara_model_download"
        const val KEY_DOWNLOADED_BYTES = "downloaded_bytes"
        const val KEY_TOTAL_BYTES = "total_bytes"
        const val KEY_ERROR = "error_message"
        const val KEY_ERROR_CODE = "error_code"
        private const val MAX_RETRY_ATTEMPTS = 3
        private const val DEFAULT_ERROR_MESSAGE =
            "Could not download voice model. Check your connection."

        internal fun resolveFailureErrorCode(error: Throwable): VoiceErrorCode =
            (error as? AsrDownloadException)?.errorCode ?: VoiceErrorCode.DOWNLOAD_NETWORK_ERROR

        internal fun failureOutputData(error: Throwable): Data = workDataOf(
            KEY_ERROR to (error.message ?: DEFAULT_ERROR_MESSAGE),
            KEY_ERROR_CODE to resolveFailureErrorCode(error).name,
        )

        internal fun parseErrorCode(raw: String?): VoiceErrorCode? =
            raw?.let { name -> VoiceErrorCode.entries.firstOrNull { it.name == name } }

        internal fun buildWorkRequest(wifiOnly: Boolean): OneTimeWorkRequest {
            val networkType = if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(networkType)
                .build()
            return OneTimeWorkRequestBuilder<AsrModelDownloadWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15L, TimeUnit.SECONDS)
                .build()
        }

        internal fun resolveWorkPolicy(replaceExisting: Boolean): ExistingWorkPolicy =
            if (replaceExisting) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP

        fun enqueue(
            context: Context,
            wifiOnly: Boolean,
            replaceExisting: Boolean = false,
        ) {
            val request = buildWorkRequest(wifiOnly)
            runCatching {
                WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                    UNIQUE_WORK_NAME,
                    resolveWorkPolicy(replaceExisting),
                    request,
                )
            }.onFailure { error ->
                KeyboardLog.e("Unable to enqueue voice model download", error)
            }
        }

        fun cancel(context: Context) {
            runCatching {
                WorkManager.getInstance(context.applicationContext).cancelUniqueWork(UNIQUE_WORK_NAME)
            }.onFailure { error ->
                KeyboardLog.w("Unable to cancel voice model download: ${error.message}")
            }
        }

        fun observeProgress(context: Context): Flow<ModelDownloadProgress> {
            val appContext = context.applicationContext
            val manager = runCatching { WorkManager.getInstance(appContext) }.getOrNull()
                ?: return flowOf(
                    if (AsrModelStore.isModelReady(appContext)) {
                        ModelDownloadProgress(
                            phase = ModelDownloadPhase.SUCCEEDED,
                            downloadedBytes = AsrModelStore.downloadedModelSizeBytes(appContext),
                            totalBytes = AsrModelStore.MODEL_SIZE_BYTES,
                        )
                    } else {
                        ModelDownloadProgress()
                    },
                )
            return manager.getWorkInfosForUniqueWorkFlow(UNIQUE_WORK_NAME).map { infos ->
                mapWorkInfo(appContext, infos.firstOrNull())
            }
        }

        internal fun mapWorkInfo(context: Context, info: WorkInfo?): ModelDownloadProgress =
            mapWorkInfo(
                info = info,
                ready = AsrModelStore.isModelReady(context),
                downloadedModelSizeBytes = AsrModelStore.downloadedModelSizeBytes(context),
                partialOnDisk = AsrModelStore.partialDownloadBytes(context),
            )

        internal fun mapWorkInfo(
            info: WorkInfo?,
            ready: Boolean,
            downloadedModelSizeBytes: Long,
            partialOnDisk: Long,
        ): ModelDownloadProgress {
            if (info == null) {
                return if (ready) {
                    val size = downloadedModelSizeBytes
                        .takeIf { it > 0L } ?: AsrModelStore.MODEL_SIZE_BYTES
                    ModelDownloadProgress(
                        phase = ModelDownloadPhase.SUCCEEDED,
                        downloadedBytes = size,
                        totalBytes = size,
                    )
                } else {
                    ModelDownloadProgress(
                        phase = ModelDownloadPhase.IDLE,
                        downloadedBytes = partialOnDisk,
                        totalBytes = AsrModelStore.MODEL_SIZE_BYTES,
                    )
                }
            }

            val reportedBytes = info.progress.getLong(KEY_DOWNLOADED_BYTES, 0L)
            val totalBytes = info.progress.getLong(KEY_TOTAL_BYTES, AsrModelStore.MODEL_SIZE_BYTES)
                .takeIf { it > 0L } ?: AsrModelStore.MODEL_SIZE_BYTES

            return when (info.state) {
                WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> ModelDownloadProgress(
                    phase = ModelDownloadPhase.ENQUEUED,
                    downloadedBytes = maxOf(reportedBytes, partialOnDisk),
                    totalBytes = totalBytes,
                )

                WorkInfo.State.RUNNING -> ModelDownloadProgress(
                    phase = ModelDownloadPhase.RUNNING,
                    downloadedBytes = maxOf(reportedBytes, partialOnDisk),
                    totalBytes = totalBytes,
                )

                WorkInfo.State.SUCCEEDED -> {
                    if (ready) {
                        val size = downloadedModelSizeBytes
                            .takeIf { it > 0L } ?: totalBytes
                        ModelDownloadProgress(
                            phase = ModelDownloadPhase.SUCCEEDED,
                            downloadedBytes = size,
                            totalBytes = size,
                        )
                    } else {
                        // Model was deleted after a previous successful download.
                        ModelDownloadProgress(
                            phase = ModelDownloadPhase.IDLE,
                            downloadedBytes = partialOnDisk,
                            totalBytes = AsrModelStore.MODEL_SIZE_BYTES,
                        )
                    }
                }

                WorkInfo.State.FAILED -> ModelDownloadProgress(
                    phase = ModelDownloadPhase.FAILED,
                    downloadedBytes = partialOnDisk,
                    totalBytes = totalBytes,
                    errorMessage = info.outputData.getString(KEY_ERROR) ?: DEFAULT_ERROR_MESSAGE,
                    errorCode = parseErrorCode(info.outputData.getString(KEY_ERROR_CODE)),
                )

                WorkInfo.State.CANCELLED -> ModelDownloadProgress(
                    phase = if (ready) ModelDownloadPhase.SUCCEEDED else ModelDownloadPhase.CANCELLED,
                    downloadedBytes = if (ready) {
                        downloadedModelSizeBytes
                    } else {
                        partialOnDisk
                    },
                    totalBytes = AsrModelStore.MODEL_SIZE_BYTES,
                )
            }
        }
    }
}
