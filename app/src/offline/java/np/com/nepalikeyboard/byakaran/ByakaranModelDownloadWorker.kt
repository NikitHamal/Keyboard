package np.com.nepalikeyboard.byakaran

import android.content.Context
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import np.com.nepalikeyboard.asr.ModelDownloadPhase
import np.com.nepalikeyboard.asr.ModelDownloadProgress

/**
 * Offline-flavor no-op stub for [ByakaranModelDownloadWorker].
 *
 * The `offline` flavor omits WorkManager and strips `android.permission.INTERNET`,
 * so in-app network downloads are disabled and Byakaran v0.1 files are imported locally via SAF.
 */
object ByakaranModelDownloadWorker {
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
        val ready = runCatching { ByakaranModelStore.isReady(appContext) }.getOrDefault(false)
        val size = if (ready) {
            runCatching { ByakaranModelStore.downloadedSizeBytes(appContext) }.getOrDefault(0L)
                .takeIf { it > 0L } ?: ByakaranModelStore.TOTAL_BUNDLE_SIZE_BYTES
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
                    totalBytes = ByakaranModelStore.TOTAL_BUNDLE_SIZE_BYTES,
                )
            },
        )
    }
}
