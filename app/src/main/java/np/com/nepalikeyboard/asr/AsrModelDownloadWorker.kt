package np.com.nepalikeyboard.asr

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import kotlinx.coroutines.flow.Flow
import np.com.nepalikeyboard.ime.VoiceErrorCode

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
    val requiresUnmeteredNetwork: Boolean? = null,
) {
    val isActive: Boolean
        get() = phase == ModelDownloadPhase.ENQUEUED || phase == ModelDownloadPhase.RUNNING

    fun isWaitingForWifi(wifiOnlyFallback: Boolean): Boolean =
        phase == ModelDownloadPhase.ENQUEUED && (requiresUnmeteredNetwork ?: wifiOnlyFallback)

    fun isWaitingForNetwork(wifiOnlyFallback: Boolean): Boolean =
        phase == ModelDownloadPhase.ENQUEUED && !isWaitingForWifi(wifiOnlyFallback)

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
) : ModelDownloadWorker(appContext, params) {

    override val work: ModelDownloadWork<AsrModelDownloadWorker> = Companion.work

    companion object {
        const val UNIQUE_WORK_NAME = "shrota_swara_model_download"
        const val KEY_DOWNLOADED_BYTES = ModelDownloadWork.KEY_DOWNLOADED_BYTES
        const val KEY_TOTAL_BYTES = ModelDownloadWork.KEY_TOTAL_BYTES
        const val KEY_ERROR = ModelDownloadWork.KEY_ERROR
        const val KEY_ERROR_CODE = ModelDownloadWork.KEY_ERROR_CODE
        private const val DEFAULT_ERROR_MESSAGE =
            "Could not download voice model. Check your connection."

        private val work = ModelDownloadWork(
            workerClass = AsrModelDownloadWorker::class.java,
            uniqueWorkName = UNIQUE_WORK_NAME,
            expectedSizeBytes = AsrModelStore.MODEL_SIZE_BYTES,
            defaultErrorMessage = DEFAULT_ERROR_MESSAGE,
            logLabel = "Shrota Swara model",
            isReady = AsrModelStore::isModelReady,
            downloadedSizeBytes = AsrModelStore::downloadedModelSizeBytes,
            partialDownloadBytes = AsrModelStore::partialDownloadBytes,
            download = { context, onProgress, isCancelled ->
                AsrModelStore.downloadModel(
                    context = context,
                    onProgress = onProgress,
                    isCancelled = isCancelled,
                )
            },
        )

        internal fun resolveFailureErrorCode(error: Throwable): VoiceErrorCode =
            ModelDownloadWork.resolveFailureErrorCode(error)

        internal fun failureOutputData(error: Throwable): Data =
            work.failureOutputData(error)

        internal fun parseErrorCode(raw: String?): VoiceErrorCode? =
            ModelDownloadWork.parseErrorCode(raw)

        internal fun buildWorkRequest(wifiOnly: Boolean): OneTimeWorkRequest =
            work.buildWorkRequest(wifiOnly)

        internal fun resolveWorkPolicy(replaceExisting: Boolean): ExistingWorkPolicy =
            ModelDownloadWork.resolveWorkPolicy(replaceExisting)

        fun enqueue(
            context: Context,
            wifiOnly: Boolean,
            replaceExisting: Boolean = false,
        ) = work.enqueue(context, wifiOnly, replaceExisting = replaceExisting)

        fun cancel(context: Context) =
            work.cancel(context)

        fun observeProgress(context: Context): Flow<ModelDownloadProgress> =
            work.observeProgress(context)

        internal fun mapWorkInfo(context: Context, info: WorkInfo?): ModelDownloadProgress =
            work.mapWorkInfo(context, info)

        internal fun mapWorkInfo(
            info: WorkInfo?,
            ready: Boolean,
            downloadedModelSizeBytes: Long,
            partialOnDisk: Long,
        ): ModelDownloadProgress = work.mapWorkInfo(
            info = info,
            ready = ready,
            downloadedModelSizeBytes = downloadedModelSizeBytes,
            partialOnDisk = partialOnDisk,
        )
    }
}
