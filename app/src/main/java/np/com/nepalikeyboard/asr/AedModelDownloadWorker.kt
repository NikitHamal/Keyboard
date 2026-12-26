package np.com.nepalikeyboard.asr

import android.content.Context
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
import np.com.nepalikeyboard.ime.ImeRuntime
import np.com.nepalikeyboard.util.KeyboardLog
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

/**
 * WorkManager worker that downloads and verifies the optional accuracy boost pack
 * (`aed.q8_0.gguf`, ~4.8 MB) in the background so progress survives app switches
 * and respects the user's Wi-Fi-only preference.
 *
 * On completion, marks the cached ASR engine stale via [ImeRuntime.markAsrReloadPending]
 * instead of closing it immediately so any active dictation session completes uninterrupted.
 */
class AedModelDownloadWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (AsrModelStore.isAedReady(applicationContext)) {
            val size = AsrModelStore.downloadedAedSizeBytes(applicationContext)
                .takeIf { it > 0L } ?: AsrModelStore.AED_SIZE_BYTES
            ImeRuntime.get(applicationContext).markAsrReloadPending()
            return@withContext Result.success(
                workDataOf(
                    KEY_DOWNLOADED_BYTES to size,
                    KEY_TOTAL_BYTES to size,
                ),
            )
        }

        try {
            val file = AsrModelStore.downloadAedRescorer(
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
            // Defer reload until any active streaming session finishes.
            ImeRuntime.get(applicationContext).markAsrReloadPending()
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
            KeyboardLog.w("Accuracy boost download IO error (attempt $runAttemptCount): ${error.message}")
            if (!isStopped && runAttemptCount < MAX_RETRY_ATTEMPTS) {
                Result.retry()
            } else {
                Result.failure(failureOutputData(error))
            }
        } catch (error: Throwable) {
            KeyboardLog.e("Accuracy boost download failed", error)
            Result.failure(failureOutputData(error))
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "shrota_swara_aed_download"
        const val KEY_DOWNLOADED_BYTES = "downloaded_bytes"
        const val KEY_TOTAL_BYTES = "total_bytes"
        const val KEY_ERROR = "error_message"
        const val KEY_ERROR_CODE = AsrModelDownloadWorker.KEY_ERROR_CODE
        private const val MAX_RETRY_ATTEMPTS = 3
        private const val DEFAULT_ERROR_MESSAGE =
            "Could not download accuracy boost. Check your connection."

        internal fun failureOutputData(error: Throwable): Data = workDataOf(
            KEY_ERROR to (error.message ?: DEFAULT_ERROR_MESSAGE),
            KEY_ERROR_CODE to AsrModelDownloadWorker.resolveFailureErrorCode(error).name,
        )

        internal fun buildWorkRequest(wifiOnly: Boolean): OneTimeWorkRequest {
            val networkType = if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(networkType)
                .build()
            return OneTimeWorkRequestBuilder<AedModelDownloadWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15L, TimeUnit.SECONDS)
                .build()
        }

        fun enqueue(context: Context, wifiOnly: Boolean) {
            val request = buildWorkRequest(wifiOnly)
            runCatching {
                WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                    UNIQUE_WORK_NAME,
                    ExistingWorkPolicy.KEEP,
                    request,
                )
            }.onFailure { error ->
                KeyboardLog.e("Unable to enqueue accuracy boost download", error)
            }
        }

        fun cancel(context: Context) {
            runCatching {
                WorkManager.getInstance(context.applicationContext).cancelUniqueWork(UNIQUE_WORK_NAME)
            }.onFailure { error ->
                KeyboardLog.w("Unable to cancel accuracy boost download: ${error.message}")
            }
        }

        fun observeProgress(context: Context): Flow<ModelDownloadProgress> {
            val appContext = context.applicationContext
            val manager = runCatching { WorkManager.getInstance(appContext) }.getOrNull()
                ?: return flowOf(
                    if (AsrModelStore.isAedReady(appContext)) {
                        ModelDownloadProgress(
                            phase = ModelDownloadPhase.SUCCEEDED,
                            downloadedBytes = AsrModelStore.downloadedAedSizeBytes(appContext),
                            totalBytes = AsrModelStore.AED_SIZE_BYTES,
                        )
                    } else {
                        ModelDownloadProgress(
                            totalBytes = AsrModelStore.AED_SIZE_BYTES,
                        )
                    },
                )
            return manager.getWorkInfosForUniqueWorkFlow(UNIQUE_WORK_NAME).map { infos ->
                mapWorkInfo(appContext, infos.firstOrNull())
            }
        }

        internal fun mapWorkInfo(context: Context, info: WorkInfo?): ModelDownloadProgress =
            mapWorkInfo(
                info = info,
                ready = AsrModelStore.isAedReady(context),
                downloadedAedSizeBytes = AsrModelStore.downloadedAedSizeBytes(context),
                partialOnDisk = AsrModelStore.partialAedDownloadBytes(context),
            )

        internal fun mapWorkInfo(
            info: WorkInfo?,
            ready: Boolean,
            downloadedAedSizeBytes: Long,
            partialOnDisk: Long,
        ): ModelDownloadProgress {
            if (info == null) {
                return if (ready) {
                    val size = downloadedAedSizeBytes
                        .takeIf { it > 0L } ?: AsrModelStore.AED_SIZE_BYTES
                    ModelDownloadProgress(
                        phase = ModelDownloadPhase.SUCCEEDED,
                        downloadedBytes = size,
                        totalBytes = size,
                    )
                } else {
                    ModelDownloadProgress(
                        phase = ModelDownloadPhase.IDLE,
                        downloadedBytes = partialOnDisk,
                        totalBytes = AsrModelStore.AED_SIZE_BYTES,
                    )
                }
            }

            val reportedBytes = info.progress.getLong(KEY_DOWNLOADED_BYTES, 0L)
            val totalBytes = info.progress.getLong(KEY_TOTAL_BYTES, AsrModelStore.AED_SIZE_BYTES)
                .takeIf { it > 0L } ?: AsrModelStore.AED_SIZE_BYTES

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
                        val size = downloadedAedSizeBytes
                            .takeIf { it > 0L } ?: totalBytes
                        ModelDownloadProgress(
                            phase = ModelDownloadPhase.SUCCEEDED,
                            downloadedBytes = size,
                            totalBytes = size,
                        )
                    } else {
                        // Accuracy boost pack was deleted after a previous successful download.
                        ModelDownloadProgress(
                            phase = ModelDownloadPhase.IDLE,
                            downloadedBytes = partialOnDisk,
                            totalBytes = AsrModelStore.AED_SIZE_BYTES,
                        )
                    }
                }

                WorkInfo.State.FAILED -> ModelDownloadProgress(
                    phase = ModelDownloadPhase.FAILED,
                    downloadedBytes = partialOnDisk,
                    totalBytes = totalBytes,
                    errorMessage = info.outputData.getString(KEY_ERROR) ?: DEFAULT_ERROR_MESSAGE,
                    errorCode = AsrModelDownloadWorker.parseErrorCode(
                        info.outputData.getString(KEY_ERROR_CODE),
                    ),
                )

                WorkInfo.State.CANCELLED -> ModelDownloadProgress(
                    phase = if (ready) ModelDownloadPhase.SUCCEEDED else ModelDownloadPhase.CANCELLED,
                    downloadedBytes = if (ready) {
                        downloadedAedSizeBytes
                    } else {
                        partialOnDisk
                    },
                    totalBytes = AsrModelStore.AED_SIZE_BYTES,
                )
            }
        }
    }
}
