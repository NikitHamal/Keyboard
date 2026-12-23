package np.com.nepalikeyboard.handwriting

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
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
import np.com.nepalikeyboard.asr.ModelDownloadPhase
import np.com.nepalikeyboard.asr.ModelDownloadProgress
import np.com.nepalikeyboard.util.KeyboardLog
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

/**
 * WorkManager worker that downloads and caches the offline Devanagari handwriting
 * ONNX model in the background, mirroring `AsrModelDownloadWorker` so progress
 * survives keyboard hides, editor switches, and process restarts.
 */
class HandwritingModelDownloadWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (HandwritingModelStore.isModelReady(applicationContext)) {
            val size = HandwritingModelStore.downloadedModelSizeBytes(applicationContext)
                .takeIf { it > 0L } ?: HandwritingModelStore.MODEL_SIZE_BYTES
            return@withContext Result.success(
                workDataOf(
                    KEY_DOWNLOADED_BYTES to size,
                    KEY_TOTAL_BYTES to size,
                ),
            )
        }

        try {
            val file = HandwritingModelStore.downloadModel(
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
            KeyboardLog.w("Handwriting model download IO error (attempt $runAttemptCount): ${error.message}")
            if (!isStopped && runAttemptCount < MAX_RETRY_ATTEMPTS) {
                Result.retry()
            } else {
                Result.failure(
                    workDataOf(
                        KEY_ERROR to (error.message ?: DEFAULT_ERROR_MESSAGE),
                    ),
                )
            }
        } catch (error: Throwable) {
            KeyboardLog.e("Handwriting model download failed", error)
            Result.failure(
                workDataOf(
                    KEY_ERROR to (error.message ?: DEFAULT_ERROR_MESSAGE),
                ),
            )
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "devanagari_handwriting_model_download"
        const val KEY_DOWNLOADED_BYTES = "downloaded_bytes"
        const val KEY_TOTAL_BYTES = "total_bytes"
        const val KEY_ERROR = "error_message"
        private const val MAX_RETRY_ATTEMPTS = 3
        private const val DEFAULT_ERROR_MESSAGE =
            "Could not download handwriting model. Check your connection."

        fun enqueue(context: Context, wifiOnly: Boolean) {
            val networkType = if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(networkType)
                .build()
            val request = OneTimeWorkRequestBuilder<HandwritingModelDownloadWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15L, TimeUnit.SECONDS)
                .build()
            runCatching {
                WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                    UNIQUE_WORK_NAME,
                    ExistingWorkPolicy.KEEP,
                    request,
                )
            }.onFailure { error ->
                KeyboardLog.e("Unable to enqueue handwriting model download", error)
            }
        }

        fun cancel(context: Context) {
            runCatching {
                WorkManager.getInstance(context.applicationContext).cancelUniqueWork(UNIQUE_WORK_NAME)
            }.onFailure { error ->
                KeyboardLog.w("Unable to cancel handwriting model download: ${error.message}")
            }
        }

        fun observeProgress(context: Context): Flow<ModelDownloadProgress> {
            val appContext = context.applicationContext
            val manager = runCatching { WorkManager.getInstance(appContext) }.getOrNull()
                ?: return flowOf(
                    if (HandwritingModelStore.isModelReady(appContext)) {
                        ModelDownloadProgress(
                            phase = ModelDownloadPhase.SUCCEEDED,
                            downloadedBytes = HandwritingModelStore.downloadedModelSizeBytes(appContext),
                            totalBytes = HandwritingModelStore.MODEL_SIZE_BYTES,
                        )
                    } else {
                        ModelDownloadProgress(totalBytes = HandwritingModelStore.MODEL_SIZE_BYTES)
                    },
                )
            return manager.getWorkInfosForUniqueWorkFlow(UNIQUE_WORK_NAME).map { infos ->
                mapWorkInfo(appContext, infos.firstOrNull())
            }
        }

        internal fun mapWorkInfo(context: Context, info: WorkInfo?): ModelDownloadProgress {
            val ready = HandwritingModelStore.isModelReady(context)
            val defaultTotal = HandwritingModelStore.MODEL_SIZE_BYTES
            if (info == null) {
                return if (ready) {
                    val size = HandwritingModelStore.downloadedModelSizeBytes(context)
                        .takeIf { it > 0L } ?: defaultTotal
                    ModelDownloadProgress(
                        phase = ModelDownloadPhase.SUCCEEDED,
                        downloadedBytes = size,
                        totalBytes = size,
                    )
                } else {
                    ModelDownloadProgress(
                        phase = ModelDownloadPhase.IDLE,
                        downloadedBytes = HandwritingModelStore.partialDownloadBytes(context),
                        totalBytes = defaultTotal,
                    )
                }
            }

            val partialOnDisk = HandwritingModelStore.partialDownloadBytes(context)
            val reportedBytes = info.progress.getLong(KEY_DOWNLOADED_BYTES, 0L)
            val totalBytes = info.progress.getLong(KEY_TOTAL_BYTES, defaultTotal)
                .takeIf { it > 0L } ?: defaultTotal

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
                        val size = HandwritingModelStore.downloadedModelSizeBytes(context)
                            .takeIf { it > 0L } ?: totalBytes
                        ModelDownloadProgress(
                            phase = ModelDownloadPhase.SUCCEEDED,
                            downloadedBytes = size,
                            totalBytes = size,
                        )
                    } else {
                        ModelDownloadProgress(
                            phase = ModelDownloadPhase.IDLE,
                            downloadedBytes = partialOnDisk,
                            totalBytes = defaultTotal,
                        )
                    }
                }

                WorkInfo.State.FAILED -> ModelDownloadProgress(
                    phase = ModelDownloadPhase.FAILED,
                    downloadedBytes = partialOnDisk,
                    totalBytes = totalBytes,
                    errorMessage = info.outputData.getString(KEY_ERROR) ?: DEFAULT_ERROR_MESSAGE,
                )

                WorkInfo.State.CANCELLED -> ModelDownloadProgress(
                    phase = if (ready) ModelDownloadPhase.SUCCEEDED else ModelDownloadPhase.CANCELLED,
                    downloadedBytes = if (ready) {
                        HandwritingModelStore.downloadedModelSizeBytes(context)
                    } else {
                        partialOnDisk
                    },
                    totalBytes = defaultTotal,
                )
            }
        }
    }
}
