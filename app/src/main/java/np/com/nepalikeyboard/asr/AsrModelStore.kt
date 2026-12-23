package np.com.nepalikeyboard.asr

import android.content.Context
import np.com.nepalikeyboard.ime.VoiceErrorCode
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/** Typed download exception carrying a [VoiceErrorCode] for localized UI display. */
class AsrDownloadException(
    val errorCode: VoiceErrorCode,
    val httpStatusCode: Int? = null,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * Manages on-demand download, SHA-256 verification, and local caching of the
 * Shrota Swara streaming ONNX model (`model.stream.int8.onnx`, ~30 MB) so the
 * keyboard APK stays lightweight (< 20 MB) while still supporting full offline
 * Nepali voice typing once downloaded.
 */
object AsrModelStore {
    const val MODEL_VERSION = "swara-1.1"
    const val MODEL_URL =
        "https://raw.githubusercontent.com/NikitHamal/asr/main/model_swara/model.stream.int8.onnx"
    const val MODEL_SHA256 =
        "100f9d875d48a2ece9054b0544c1847ef80db7db8456cc74e641fdd92ca44043"
    const val MODEL_SIZE_BYTES = 30_987_538L

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val PROGRESS_EMIT_STEP_BYTES = 128 * 1024L

    fun modelDir(context: Context, version: String = MODEL_VERSION): File =
        File(context.filesDir, "asr/$version")

    fun modelFile(context: Context, version: String = MODEL_VERSION): File =
        File(modelDir(context, version), ShrotaAsrEngine.MODEL_FILE)

    fun readyMarker(context: Context, version: String = MODEL_VERSION): File =
        File(modelDir(context, version), ".ready")

    /** True when the tiny ASR metadata/tokenizer assets are packaged in the APK. */
    fun hasMetadataAssets(context: Context): Boolean = runCatching {
        val entries = context.assets.list(ShrotaAsrEngine.ASSET_DIR) ?: return false
        ShrotaAsrEngine.META_FILE in entries &&
            ShrotaAsrEngine.TOKENIZER_FILE in entries &&
            ShrotaAsrEngine.CMVN_FILE in entries
    }.getOrDefault(false)

    /** True if the ONNX weight file itself was bundled in APK assets (dev/local builds). */
    fun isWeightBundledInAssets(context: Context): Boolean = runCatching {
        val entries = context.assets.list(ShrotaAsrEngine.ASSET_DIR) ?: return false
        ShrotaAsrEngine.MODEL_FILE in entries
    }.getOrDefault(false)

    /** True if the model is already cached on disk or bundled in assets. */
    fun isModelReady(context: Context, version: String = MODEL_VERSION): Boolean {
        val cached = modelFile(context, version)
        val marker = readyMarker(context, version)
        if (cached.isFile && marker.isFile && cached.length() > 0L) {
            return true
        }
        return isWeightBundledInAssets(context)
    }

    /** Removes any downloaded model files from internal storage. */
    fun deleteDownloadedModel(context: Context, version: String = MODEL_VERSION) {
        runCatching { modelDir(context, version).deleteRecursively() }
    }

    /**
     * Downloads `model.stream.int8.onnx` from [url], verifies its SHA-256 digest against
     * [expectedSha256] (when non-empty), and atomically moves it into `filesDir/asr/<version>/`.
     */
    fun downloadModel(
        context: Context,
        version: String = MODEL_VERSION,
        url: String = MODEL_URL,
        expectedSha256: String = MODEL_SHA256,
        expectedSizeBytes: Long = MODEL_SIZE_BYTES,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): File {
        val dir = modelDir(context, version)
        val target = modelFile(context, version)
        val marker = readyMarker(context, version)
        if (target.isFile && marker.isFile && target.length() > 0L) {
            onProgress(target.length(), target.length())
            return target
        }

        dir.mkdirs()
        val tmpFile = File(dir, "${ShrotaAsrEngine.MODEL_FILE}.tmp")
        if (tmpFile.exists()) tmpFile.delete()

        var connection: HttpURLConnection? = null
        try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", "NepaliKeyboard-Android")
            }

            val code = connection.responseCode
            if (code !in 200..299) {
                throw AsrDownloadException(
                    errorCode = VoiceErrorCode.DOWNLOAD_HTTP_ERROR,
                    httpStatusCode = code,
                    message = "Download failed (HTTP $code)",
                )
            }

            val contentLength = connection.contentLengthLong.let { len ->
                if (len > 0L) len else expectedSizeBytes
            }
            onProgress(0L, contentLength)

            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastReported = 0L
            val buffer = ByteArray(64 * 1024)

            connection.inputStream.use { input ->
                tmpFile.outputStream().use { output ->
                    while (true) {
                        if (isCancelled()) {
                            throw CancellationException("Model download cancelled")
                        }
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        downloaded += read
                        if (downloaded - lastReported >= PROGRESS_EMIT_STEP_BYTES) {
                            lastReported = downloaded
                            onProgress(downloaded, contentLength)
                        }
                    }
                    output.flush()
                }
            }

            if (isCancelled()) {
                throw CancellationException("Model download cancelled")
            }
            onProgress(downloaded, contentLength)

            if (expectedSha256.isNotBlank()) {
                val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actualSha256.equals(expectedSha256, ignoreCase = true)) {
                    throw AsrDownloadException(
                        errorCode = VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED,
                        message = "Downloaded model failed integrity check",
                    )
                }
            }

            if (target.exists()) target.delete()
            if (!tmpFile.renameTo(target)) {
                tmpFile.copyTo(target, overwrite = true)
                tmpFile.delete()
            }
            marker.writeText(version)
            return target
        } catch (error: Throwable) {
            runCatching { tmpFile.delete() }
            throw error
        } finally {
            connection?.disconnect()
        }
    }
}
