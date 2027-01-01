package np.com.nepalikeyboard.asr

import androidx.compose.runtime.Immutable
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
