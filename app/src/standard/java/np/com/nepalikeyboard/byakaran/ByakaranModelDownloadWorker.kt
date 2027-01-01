package np.com.nepalikeyboard.byakaran

import android.content.Context
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import kotlinx.coroutines.flow.Flow
import np.com.nepalikeyboard.asr.ModelDownloadProgress
import np.com.nepalikeyboard.asr.ModelDownloadWork
import np.com.nepalikeyboard.asr.ModelDownloadWorker
import np.com.nepalikeyboard.ime.ImeRuntime
import np.com.nepalikeyboard.ime.VoiceErrorCode

/**
 * WorkManager worker that downloads and SHA-256 verifies the on-demand Byakaran v0.1
 * Nepali grammar & spelling model bundle (`byakaran_v0.1_q4_b128_embq8.byk4` +
 * `tokenizer.json`, ~28.0 MB total) in the background.
 */
class ByakaranModelDownloadWorker(
    appContext: Context,
    params: WorkerParameters,
) : ModelDownloadWorker(appContext, params) {

    override val work: ModelDownloadWork<ByakaranModelDownloadWorker> = Companion.work

    companion object {
        const val UNIQUE_WORK_NAME = "byakaran_v0_1_download"
        const val KEY_DOWNLOADED_BYTES = ModelDownloadWork.KEY_DOWNLOADED_BYTES
        const val KEY_TOTAL_BYTES = ModelDownloadWork.KEY_TOTAL_BYTES
        const val KEY_ERROR = ModelDownloadWork.KEY_ERROR
        const val KEY_ERROR_CODE = ModelDownloadWork.KEY_ERROR_CODE
        private const val DEFAULT_ERROR_MESSAGE =
            "Could not download Byakaran v0.1 grammar model. Check your connection."

        private val work = ModelDownloadWork(
            workerClass = ByakaranModelDownloadWorker::class.java,
            uniqueWorkName = UNIQUE_WORK_NAME,
            expectedSizeBytes = ByakaranModelStore.TOTAL_BUNDLE_SIZE_BYTES,
            defaultErrorMessage = DEFAULT_ERROR_MESSAGE,
            logLabel = "Byakaran v0.1",
            isReady = ByakaranModelStore::isReady,
            downloadedSizeBytes = ByakaranModelStore::downloadedSizeBytes,
            partialDownloadBytes = ByakaranModelStore::partialDownloadBytes,
            download = { context, onProgress, isCancelled ->
                ByakaranModelStore.downloadBundle(
                    context = context,
                    onProgress = onProgress,
                    isCancelled = isCancelled,
                )
            },
            onDownloadCompleted = { context ->
                ImeRuntime.get(context).releaseByakaran()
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
