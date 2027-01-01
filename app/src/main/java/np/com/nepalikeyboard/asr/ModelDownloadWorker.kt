package np.com.nepalikeyboard.asr

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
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
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

/**
 * Shared WorkManager base class for on-demand voice model downloads.
 *
 * Concrete workers remain public with their stable class names and unique work names
 * so WorkManager can resolve in-flight jobs across app updates.
 */
abstract class ModelDownloadWorker internal constructor(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    internal abstract val work: ModelDownloadWork<out ModelDownloadWorker>

    final override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (work.isReady(applicationContext)) {
            val size = work.downloadedSizeBytes(applicationContext)
                .takeIf { it > 0L } ?: work.expectedSizeBytes
            work.onDownloadCompleted(applicationContext)
            return@withContext Result.success(
                workDataOf(
                    ModelDownloadWork.KEY_DOWNLOADED_BYTES to size,
                    ModelDownloadWork.KEY_TOTAL_BYTES to size,
                ),
            )
        }

        try {
            val file = work.download(
                applicationContext,
                { downloaded, total ->
                    setProgressAsync(
                        workDataOf(
                            ModelDownloadWork.KEY_DOWNLOADED_BYTES to downloaded,
                            ModelDownloadWork.KEY_TOTAL_BYTES to total,
                        ),
                    )
                },
                { isStopped },
            )
            work.onDownloadCompleted(applicationContext)
            Result.success(
                workDataOf(
                    ModelDownloadWork.KEY_DOWNLOADED_BYTES to file.length(),
                    ModelDownloadWork.KEY_TOTAL_BYTES to file.length(),
                ),
            )
        } catch (_: CancellationException) {
            Result.failure()
        } catch (_: kotlinx.coroutines.CancellationException) {
            Result.failure()
        } catch (error: IOException) {
            KeyboardLog.w("${work.logLabel} download IO error (attempt $runAttemptCount): ${error.message}")
            if (!isStopped && runAttemptCount < ModelDownloadWork.MAX_RETRY_ATTEMPTS) {
                Result.retry()
            } else {
                Result.failure(work.failureOutputData(error))
            }
        } catch (error: Throwable) {
            KeyboardLog.e("${work.logLabel} download failed", error)
            Result.failure(work.failureOutputData(error))
        }
    }
}

/**
 * Shared WorkManager scheduling, cancellation, progress observation, typed error propagation,
 * and pure [WorkInfo]-to-[ModelDownloadProgress] mapping for [ModelDownloadWorker] subclasses.
 */
internal class ModelDownloadWork<W : ModelDownloadWorker>(
    val workerClass: Class<W>,
    val uniqueWorkName: String,
    val expectedSizeBytes: Long,
    val defaultErrorMessage: String,
    val logLabel: String,
    val isReady: (Context) -> Boolean,
    val downloadedSizeBytes: (Context) -> Long,
    val partialDownloadBytes: (Context) -> Long,
    val download: (
        context: Context,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
        isCancelled: () -> Boolean,
    ) -> File,
    val onDownloadCompleted: (Context) -> Unit = {},
) {
    fun failureOutputData(error: Throwable): Data = workDataOf(
        KEY_ERROR to (error.message ?: defaultErrorMessage),
        KEY_ERROR_CODE to resolveFailureErrorCode(error).name,
    )

    fun buildWorkRequest(wifiOnly: Boolean): OneTimeWorkRequest {
        val networkType = if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(networkType)
            .build()
        return OneTimeWorkRequest.Builder(workerClass)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_DELAY_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    fun enqueue(
        context: Context,
        wifiOnly: Boolean,
        replaceExisting: Boolean = false,
    ) {
        val request = buildWorkRequest(wifiOnly)
        runCatching {
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                uniqueWorkName,
                resolveWorkPolicy(replaceExisting),
                request,
            )
        }.onFailure { error ->
            KeyboardLog.e("Unable to enqueue ${logLabel.lowercase()} download", error)
        }
    }

    fun cancel(context: Context) {
        runCatching {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(uniqueWorkName)
        }.onFailure { error ->
            KeyboardLog.w("Unable to cancel ${logLabel.lowercase()} download: ${error.message}")
        }
    }

    fun observeProgress(context: Context): Flow<ModelDownloadProgress> {
        val appContext = context.applicationContext
        val manager = runCatching { WorkManager.getInstance(appContext) }.getOrNull()
            ?: return flowOf(
                if (isReady(appContext)) {
                    ModelDownloadProgress(
                        phase = ModelDownloadPhase.SUCCEEDED,
                        downloadedBytes = downloadedSizeBytes(appContext),
                        totalBytes = expectedSizeBytes,
                    )
                } else {
                    ModelDownloadProgress(
                        totalBytes = expectedSizeBytes,
                    )
                },
            )
        return manager.getWorkInfosForUniqueWorkFlow(uniqueWorkName).map { infos ->
            mapWorkInfo(appContext, infos.firstOrNull())
        }
    }

    fun mapWorkInfo(context: Context, info: WorkInfo?): ModelDownloadProgress =
        mapWorkInfo(
            info = info,
            ready = isReady(context),
            downloadedModelSizeBytes = downloadedSizeBytes(context),
            partialOnDisk = partialDownloadBytes(context),
        )

    fun mapWorkInfo(
        info: WorkInfo?,
        ready: Boolean,
        downloadedModelSizeBytes: Long,
        partialOnDisk: Long,
    ): ModelDownloadProgress {
        if (info == null) {
            return if (ready) {
                val size = downloadedModelSizeBytes
                    .takeIf { it > 0L } ?: expectedSizeBytes
                ModelDownloadProgress(
                    phase = ModelDownloadPhase.SUCCEEDED,
                    downloadedBytes = size,
                    totalBytes = size,
                )
            } else {
                ModelDownloadProgress(
                    phase = ModelDownloadPhase.IDLE,
                    downloadedBytes = partialOnDisk,
                    totalBytes = expectedSizeBytes,
                )
            }
        }

        val reportedBytes = info.progress.getLong(KEY_DOWNLOADED_BYTES, 0L)
        val totalBytes = info.progress.getLong(KEY_TOTAL_BYTES, expectedSizeBytes)
            .takeIf { it > 0L } ?: expectedSizeBytes
        val requiresUnmetered = resolveRequiresUnmeteredNetwork(info.constraints.requiredNetworkType)

        return when (info.state) {
            WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> ModelDownloadProgress(
                phase = ModelDownloadPhase.ENQUEUED,
                downloadedBytes = maxOf(reportedBytes, partialOnDisk),
                totalBytes = totalBytes,
                requiresUnmeteredNetwork = requiresUnmetered,
            )

            WorkInfo.State.RUNNING -> ModelDownloadProgress(
                phase = ModelDownloadPhase.RUNNING,
                downloadedBytes = maxOf(reportedBytes, partialOnDisk),
                totalBytes = totalBytes,
                requiresUnmeteredNetwork = requiresUnmetered,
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
                        totalBytes = expectedSizeBytes,
                    )
                }
            }

            WorkInfo.State.FAILED -> ModelDownloadProgress(
                phase = ModelDownloadPhase.FAILED,
                downloadedBytes = partialOnDisk,
                totalBytes = totalBytes,
                errorMessage = info.outputData.getString(KEY_ERROR) ?: defaultErrorMessage,
                errorCode = parseErrorCode(info.outputData.getString(KEY_ERROR_CODE)),
            )

            WorkInfo.State.CANCELLED -> ModelDownloadProgress(
                phase = if (ready) ModelDownloadPhase.SUCCEEDED else ModelDownloadPhase.CANCELLED,
                downloadedBytes = if (ready) {
                    downloadedModelSizeBytes
                } else {
                    partialOnDisk
                },
                totalBytes = expectedSizeBytes,
            )
        }
    }

    companion object {
        const val KEY_DOWNLOADED_BYTES = "downloaded_bytes"
        const val KEY_TOTAL_BYTES = "total_bytes"
        const val KEY_ERROR = "error_message"
        const val KEY_ERROR_CODE = "error_code"
        const val MAX_RETRY_ATTEMPTS = 3
        const val BACKOFF_DELAY_SECONDS = 15L

        fun resolveWorkPolicy(replaceExisting: Boolean): ExistingWorkPolicy =
            if (replaceExisting) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP

        fun resolveRequiresUnmeteredNetwork(networkType: NetworkType): Boolean? = when (networkType) {
            NetworkType.UNMETERED -> true
            NetworkType.NOT_REQUIRED -> null
            else -> false
        }

        fun resolveFailureErrorCode(error: Throwable): VoiceErrorCode =
            (error as? AsrDownloadException)?.errorCode ?: VoiceErrorCode.DOWNLOAD_NETWORK_ERROR

        fun parseErrorCode(raw: String?): VoiceErrorCode? =
            raw?.let { name -> VoiceErrorCode.entries.firstOrNull { it.name == name } }
    }
}
