package np.com.nepalikeyboard.asr

import android.content.Context
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/**
 * Manages on-demand download, SHA-256 verification, and local caching of the
 * Shrota Swara streaming ONNX model (`model.stream.int8.onnx`, ~30 MB) and the
 * optional AED rescorer (`aed_rescorer.int8.onnx`, ~5.49 MB) so the keyboard APK
 * stays lightweight (< 20 MB) while still supporting full offline Nepali voice
 * typing once downloaded.
 */
object AsrModelStore {
    const val MODEL_VERSION = "swara-1.1"
    const val MODEL_URL =
        "https://raw.githubusercontent.com/NikitHamal/asr/main/model_swara/model.stream.int8.onnx"
    const val MODEL_SHA256 =
        "100f9d875d48a2ece9054b0544c1847ef80db7db8456cc74e641fdd92ca44043"
    const val MODEL_SIZE_BYTES = 30_987_538L

    const val AED_FILE = "aed_rescorer.int8.onnx"
    const val AED_URL =
        "https://raw.githubusercontent.com/NikitHamal/asr/main/model_swara/aed_rescorer.int8.onnx"
    const val AED_SHA256 = ""
    const val AED_SIZE_BYTES = 5_756_682L // ~5.49 MB

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val PROGRESS_EMIT_STEP_BYTES = 128 * 1024L

    fun modelDir(context: Context, version: String = MODEL_VERSION): File =
        File(context.filesDir, "asr/$version")

    fun modelFile(context: Context, version: String = MODEL_VERSION): File =
        File(modelDir(context, version), ShrotaAsrEngine.MODEL_FILE)

    fun readyMarker(context: Context, version: String = MODEL_VERSION): File =
        File(modelDir(context, version), ".ready")

    fun aedFile(
        context: Context,
        version: String = MODEL_VERSION,
        fileName: String = AED_FILE,
    ): File = File(modelDir(context, version), fileName)

    fun aedReadyMarker(context: Context, version: String = MODEL_VERSION): File =
        File(modelDir(context, version), ".aed.ready")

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

    /** True if the AED rescorer ONNX file was bundled in APK assets (not expected in release APKs). */
    fun isAedBundledInAssets(context: Context, fileName: String = AED_FILE): Boolean = runCatching {
        val entries = context.assets.list(ShrotaAsrEngine.ASSET_DIR) ?: return false
        fileName in entries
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

    /** True if the optional AED rescorer is already cached on disk or bundled in assets. */
    fun isAedReady(
        context: Context,
        version: String = MODEL_VERSION,
        fileName: String = AED_FILE,
    ): Boolean {
        val cached = aedFile(context, version, fileName)
        val marker = aedReadyMarker(context, version)
        if (cached.isFile && marker.isFile && cached.length() > 0L) {
            return true
        }
        return isAedBundledInAssets(context, fileName)
    }

    /** Removes any downloaded model files from internal storage. */
    fun deleteDownloadedModel(context: Context, version: String = MODEL_VERSION) {
        runCatching { modelDir(context, version).deleteRecursively() }
    }

    /** Removes only the cached AED rescorer file and its ready marker from internal storage. */
    fun deleteDownloadedAed(
        context: Context,
        version: String = MODEL_VERSION,
        fileName: String = AED_FILE,
    ) {
        runCatching { aedFile(context, version, fileName).delete() }
        runCatching { aedReadyMarker(context, version).delete() }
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
    ): File = downloadFileToDir(
        dir = modelDir(context, version),
        target = modelFile(context, version),
        marker = readyMarker(context, version),
        version = version,
        url = url,
        expectedSha256 = expectedSha256,
        expectedSizeBytes = expectedSizeBytes,
        onProgress = onProgress,
        isCancelled = isCancelled,
    )

    /**
     * Downloads `aed_rescorer.int8.onnx` (~5.49 MB) from [url], verifies its SHA-256 digest
     * against [expectedSha256] (when non-empty), and atomically caches it in `filesDir/asr/<version>/`.
     */
    fun downloadAedRescorer(
        context: Context,
        version: String = MODEL_VERSION,
        fileName: String = AED_FILE,
        url: String = AED_URL,
        expectedSha256: String = AED_SHA256,
        expectedSizeBytes: Long = AED_SIZE_BYTES,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): File = downloadFileToDir(
        dir = modelDir(context, version),
        target = aedFile(context, version, fileName),
        marker = aedReadyMarker(context, version),
        version = version,
        url = url,
        expectedSha256 = expectedSha256,
        expectedSizeBytes = expectedSizeBytes,
        onProgress = onProgress,
        isCancelled = isCancelled,
    )

    internal fun downloadFileToDir(
        dir: File,
        target: File,
        marker: File,
        version: String,
        url: String,
        expectedSha256: String,
        expectedSizeBytes: Long,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): File {
        if (target.isFile && marker.isFile && target.length() > 0L) {
            onProgress(target.length(), target.length())
            return target
        }

        dir.mkdirs()
        val tmpFile = File(dir, "${target.name}.tmp")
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
                throw IOException("Download failed (HTTP $code)")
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
                    throw IOException("Downloaded model failed integrity check")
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
