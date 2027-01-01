package np.com.nepalikeyboard.asr

import android.content.Context
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * Offline-flavor no-op stub for [AsrModelDownloadWorker].
 *
 * The `offline` flavor omits WorkManager and strips `android.permission.INTERNET`,
 * so in-app network downloads are disabled and models are imported locally via SAF.
 */
object AsrModelDownloadWorker {
    fun enqueue(
        context: Context,
        wifiOnly: Boolean,
        replaceExisting: Boolean = false,
    ) {
        // No-op in offline flavor: network downloads are disabled.
    }

    fun cancel(context: Context) {
        // No-op in offline flavor.
    }

    fun observeProgress(context: Context): Flow<ModelDownloadProgress> {
        val appContext = context.applicationContext ?: context
        val ready = runCatching { AsrModelStore.isModelReady(appContext) }.getOrDefault(false)
        val size = if (ready) {
            runCatching { AsrModelStore.downloadedModelSizeBytes(appContext) }.getOrDefault(0L)
                .takeIf { it > 0L } ?: AsrModelStore.MODEL_SIZE_BYTES
        } else {
            0L
        }
        return flowOf(
            if (ready) {
                ModelDownloadProgress(
                    phase = ModelDownloadPhase.SUCCEEDED,
                    downloadedBytes = size,
                    totalBytes = size,
                )
            } else {
                ModelDownloadProgress(
                    phase = ModelDownloadPhase.IDLE,
                    downloadedBytes = 0L,
                    totalBytes = AsrModelStore.MODEL_SIZE_BYTES,
                )
            },
        )
    }
}
