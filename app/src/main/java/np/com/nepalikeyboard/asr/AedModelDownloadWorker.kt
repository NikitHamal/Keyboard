package np.com.nepalikeyboard.asr

import android.content.Context
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import kotlinx.coroutines.flow.Flow
import np.com.nepalikeyboard.ime.ImeRuntime
import np.com.nepalikeyboard.ime.VoiceErrorCode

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
) : ModelDownloadWorker(appContext, params) {

    override val work: ModelDownloadWork<AedModelDownloadWorker> = Companion.work

    companion object {
        const val UNIQUE_WORK_NAME = "shrota_swara_aed_download"
        const val KEY_DOWNLOADED_BYTES = ModelDownloadWork.KEY_DOWNLOADED_BYTES
        const val KEY_TOTAL_BYTES = ModelDownloadWork.KEY_TOTAL_BYTES
        const val KEY_ERROR = ModelDownloadWork.KEY_ERROR
        const val KEY_ERROR_CODE = ModelDownloadWork.KEY_ERROR_CODE
        private const val DEFAULT_ERROR_MESSAGE =
            "Could not download accuracy boost. Check your connection."

        private val work = ModelDownloadWork(
            workerClass = AedModelDownloadWorker::class.java,
            uniqueWorkName = UNIQUE_WORK_NAME,
            expectedSizeBytes = AsrModelStore.AED_SIZE_BYTES,
            defaultErrorMessage = DEFAULT_ERROR_MESSAGE,
            logLabel = "Accuracy boost",
            isReady = AsrModelStore::isAedReady,
            downloadedSizeBytes = AsrModelStore::downloadedAedSizeBytes,
            partialDownloadBytes = AsrModelStore::partialAedDownloadBytes,
            download = { context, onProgress, isCancelled ->
                AsrModelStore.downloadAedRescorer(
                    context = context,
                    onProgress = onProgress,
                    isCancelled = isCancelled,
                )
            },
            onDownloadCompleted = { context ->
                // Defer reload until any active streaming session finishes.
                ImeRuntime.get(context).markAsrReloadPending()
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
