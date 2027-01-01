package np.com.nepalikeyboard.asr

import android.content.Context
import android.net.Uri
import np.com.nepalikeyboard.ime.VoiceErrorCode
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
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
 * Manages on-demand download, HTTP Range resume, SHA-256 verification, and local
 * caching of the Shrota Swara streaming GGUF model (`model.q8_0.gguf`, ~30.6 MB)
 * and the optional AED rescorer (`aed.q8_0.gguf`, ~4.8 MB) hosted on HuggingFace
 * so the keyboard APK stays lightweight (< 20 MB) while supporting full offline
 * Nepali voice typing once explicitly downloaded by the user.
 */
object AsrModelStore {
    const val LEGACY_ONNX_VERSION = "swara-1.1"
    const val MODEL_VERSION = "swara-1.1-gguf"
    const val MODEL_URL =
        "https://huggingface.co/NikitHamal/shrota-swara/resolve/main/model.q8_0.gguf"
    const val MODEL_SHA256 =
        "4bfd6f7a4be2a6ee5ccbcbeee1328c384365d9004fc3c804302054ce955c4626"
    const val MODEL_SIZE_BYTES = 30_561_632L

    const val AED_FILE = "aed.q8_0.gguf"
    const val AED_URL =
        "https://huggingface.co/NikitHamal/shrota-swara/resolve/main/aed.q8_0.gguf"
    const val AED_SHA256 =
        "d45950446cbf76821e4e3005bd1db3d8bc23a71547557c4ffedb87911e7ab93f"
    const val AED_SIZE_BYTES = 4_799_776L // ~4.8 MB

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val PROGRESS_EMIT_STEP_BYTES = 128 * 1024L
    private const val HTTP_RANGE_NOT_SATISFIABLE = 416

    fun modelDir(context: Context, version: String = MODEL_VERSION): File =
        File(context.filesDir, "asr/$version")

    fun modelFile(context: Context, version: String = MODEL_VERSION): File =
        File(modelDir(context, version), ShrotaAsrEngine.MODEL_FILE)

    fun tempModelFile(context: Context, version: String = MODEL_VERSION): File =
        File(modelDir(context, version), "${ShrotaAsrEngine.MODEL_FILE}.tmp")

    fun readyMarker(context: Context, version: String = MODEL_VERSION): File =
        File(modelDir(context, version), ".ready")

    fun aedFile(
        context: Context,
        version: String = MODEL_VERSION,
        fileName: String = AED_FILE,
    ): File = File(modelDir(context, version), fileName)

    fun tempAedFile(
        context: Context,
        version: String = MODEL_VERSION,
        fileName: String = AED_FILE,
    ): File = File(modelDir(context, version), "$fileName.tmp")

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

    /** Size in bytes of the completed downloaded model on disk, or 0 if not downloaded. */
    fun downloadedModelSizeBytes(context: Context, version: String = MODEL_VERSION): Long {
        val cached = modelFile(context, version)
        val marker = readyMarker(context, version)
        return if (cached.isFile && marker.isFile && cached.length() > 0L) cached.length() else 0L
    }

    /** Size in bytes of an in-progress/paused `.tmp` download file, or 0 if none exists. */
    fun partialDownloadBytes(context: Context, version: String = MODEL_VERSION): Long {
        val tmp = tempModelFile(context, version)
        return if (tmp.isFile && tmp.length() > 0L) tmp.length() else 0L
    }

    /** True if either a completed model or partial download exists in internal storage. */
    fun hasDownloadedOrPartialModel(context: Context, version: String = MODEL_VERSION): Boolean =
        downloadedModelSizeBytes(context, version) > 0L || partialDownloadBytes(context, version) > 0L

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

    /** Size in bytes of the completed downloaded AED rescorer on disk, or 0 if not downloaded. */
    fun downloadedAedSizeBytes(
        context: Context,
        version: String = MODEL_VERSION,
        fileName: String = AED_FILE,
    ): Long {
        val cached = aedFile(context, version, fileName)
        val marker = aedReadyMarker(context, version)
        return if (cached.isFile && marker.isFile && cached.length() > 0L) cached.length() else 0L
    }

    /** Size in bytes of an in-progress/paused `.tmp` AED download file, or 0 if none exists. */
    fun partialAedDownloadBytes(
        context: Context,
        version: String = MODEL_VERSION,
        fileName: String = AED_FILE,
    ): Long {
        val tmp = tempAedFile(context, version, fileName)
        return if (tmp.isFile && tmp.length() > 0L) tmp.length() else 0L
    }

    /** Removes any downloaded or partial model files (including legacy ONNX cache) from internal storage. */
    fun deleteDownloadedModel(context: Context, version: String = MODEL_VERSION) {
        runCatching { modelDir(context, version).deleteRecursively() }
        if (version == MODEL_VERSION) {
            runCatching { modelDir(context, LEGACY_ONNX_VERSION).deleteRecursively() }
        }
    }

    /** Removes only the cached AED rescorer file, its partial temp file, and its ready marker from internal storage. */
    fun deleteDownloadedAed(
        context: Context,
        version: String = MODEL_VERSION,
        fileName: String = AED_FILE,
    ) {
        deleteDownloadedAedInDir(modelDir(context, version), fileName)
    }

    internal fun deleteDownloadedAedInDir(
        dir: File,
        fileName: String = AED_FILE,
    ) {
        runCatching { File(dir, fileName).delete() }
        runCatching { File(dir, "$fileName.tmp").delete() }
        runCatching { File(dir, ".aed.ready").delete() }
    }

    /**
     * Downloads `model.q8_0.gguf` from [url], resuming any existing `.tmp` file via
     * HTTP `Range` headers, verifies its full-file SHA-256 digest against [expectedSha256]
     * (when non-empty), and atomically moves it into `filesDir/asr/<version>/`.
     *
     * Partial `.tmp` bytes are intentionally preserved on cancellation or transient I/O
     * errors so subsequent attempts can resume without re-downloading.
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
        if (version == MODEL_VERSION) {
            runCatching { modelDir(context, LEGACY_ONNX_VERSION).deleteRecursively() }
        }
        return downloadModelToDir(
            dir = modelDir(context, version),
            version = version,
            url = url,
            expectedSha256 = expectedSha256,
            expectedSizeBytes = expectedSizeBytes,
            onProgress = onProgress,
            isCancelled = isCancelled,
        )
    }

    internal fun downloadModelToDir(
        dir: File,
        version: String = MODEL_VERSION,
        url: String = MODEL_URL,
        expectedSha256: String = MODEL_SHA256,
        expectedSizeBytes: Long = MODEL_SIZE_BYTES,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): File = downloadFileToDir(
        dir = dir,
        target = File(dir, ShrotaAsrEngine.MODEL_FILE),
        marker = File(dir, ".ready"),
        version = version,
        url = url,
        expectedSha256 = expectedSha256,
        expectedSizeBytes = expectedSizeBytes,
        onProgress = onProgress,
        isCancelled = isCancelled,
    )

    /**
     * Downloads `aed.q8_0.gguf` (~5.6 MB) from [url], verifies its SHA-256 digest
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
        var existingBytes = if (tmpFile.isFile) tmpFile.length() else 0L

        if (expectedSizeBytes > 0L && existingBytes > expectedSizeBytes) {
            runCatching { tmpFile.delete() }
            existingBytes = 0L
        } else if (expectedSizeBytes > 0L && existingBytes == expectedSizeBytes) {
            if (expectedSha256.isBlank() || verifySha256(tmpFile, expectedSha256)) {
                onProgress(existingBytes, existingBytes)
                return promoteTempFile(tmpFile, target, marker, version)
            } else {
                runCatching { tmpFile.delete() }
                existingBytes = 0L
            }
        }

        var attempt = 0
        while (attempt < 2) {
            attempt++
            if (isCancelled()) {
                throw CancellationException("Model download cancelled")
            }

            var connection: HttpURLConnection? = null
            try {
                connection = (URL(url).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "NepaliKeyboard-Android")
                    if (existingBytes > 0L) {
                        setRequestProperty("Range", "bytes=$existingBytes-")
                    }
                }

                val code = connection.responseCode
                if (code == HTTP_RANGE_NOT_SATISFIABLE && existingBytes > 0L) {
                    if (expectedSha256.isNotBlank() && tmpFile.isFile && verifySha256(tmpFile, expectedSha256)) {
                        onProgress(existingBytes, existingBytes)
                        return promoteTempFile(tmpFile, target, marker, version)
                    }
                    runCatching { tmpFile.delete() }
                    existingBytes = 0L
                    continue
                }

                if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                    throw AsrDownloadException(
                        errorCode = VoiceErrorCode.DOWNLOAD_HTTP_ERROR,
                        httpStatusCode = code,
                        message = "Download failed (HTTP $code)",
                    )
                }

                val isResuming = code == HttpURLConnection.HTTP_PARTIAL && existingBytes > 0L
                val totalBytes = if (isResuming) {
                    parseContentRangeTotal(connection.getHeaderField("Content-Range"))
                        ?: connection.contentLengthLong.takeIf { it > 0L }?.let { existingBytes + it }
                        ?: expectedSizeBytes
                } else {
                    connection.contentLengthLong.takeIf { it > 0L } ?: expectedSizeBytes
                }

                var downloaded = if (isResuming) existingBytes else 0L
                var lastReported = downloaded
                onProgress(downloaded, totalBytes)

                val buffer = ByteArray(64 * 1024)
                connection.inputStream.use { input ->
                    FileOutputStream(tmpFile, isResuming).use { output ->
                        while (true) {
                            if (isCancelled()) {
                                output.flush()
                                throw CancellationException("Model download cancelled")
                            }
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read == 0) continue
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (downloaded - lastReported >= PROGRESS_EMIT_STEP_BYTES) {
                                lastReported = downloaded
                                onProgress(downloaded, totalBytes)
                            }
                        }
                        output.flush()
                    }
                }

                if (isCancelled()) {
                    throw CancellationException("Model download cancelled")
                }
                onProgress(downloaded, totalBytes)

                if (expectedSha256.isNotBlank() && !verifySha256(tmpFile, expectedSha256)) {
                    // The completed file failed integrity verification; discard it so the next
                    // attempt starts cleanly rather than resuming a corrupt file.
                    runCatching { tmpFile.delete() }
                    throw AsrDownloadException(
                        errorCode = VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED,
                        message = "Downloaded model failed integrity check",
                    )
                }

                return promoteTempFile(tmpFile, target, marker, version)
            } finally {
                connection?.disconnect()
            }
        }
        throw AsrDownloadException(
            errorCode = VoiceErrorCode.DOWNLOAD_NETWORK_ERROR,
            message = "Download failed after range reset",
        )
    }

    /**
     * Imports `model.q8_0.gguf` from a Storage Access Framework document [uri],
     * verifies its full-file SHA-256 digest against [expectedSha256] (when non-empty),
     * and atomically promotes it into `filesDir/asr/<version>/`.
     */
    fun importModelFromUri(
        context: Context,
        uri: Uri,
        version: String = MODEL_VERSION,
        expectedSha256: String = MODEL_SHA256,
        expectedSizeBytes: Long = MODEL_SIZE_BYTES,
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): File {
        if (version == MODEL_VERSION) {
            runCatching { modelDir(context, LEGACY_ONNX_VERSION).deleteRecursively() }
        }
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Unable to open selected model file")
        return inputStream.use { stream ->
            importModelFromStream(
                dir = modelDir(context, version),
                inputStream = stream,
                version = version,
                expectedSha256 = expectedSha256,
                expectedSizeBytes = expectedSizeBytes,
                onProgress = onProgress,
                isCancelled = isCancelled,
            )
        }
    }

    internal fun importModelFromStream(
        dir: File,
        inputStream: InputStream,
        version: String = MODEL_VERSION,
        expectedSha256: String = MODEL_SHA256,
        expectedSizeBytes: Long = MODEL_SIZE_BYTES,
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): File = importFileFromStream(
        dir = dir,
        target = File(dir, ShrotaAsrEngine.MODEL_FILE),
        marker = File(dir, ".ready"),
        version = version,
        inputStream = inputStream,
        expectedSha256 = expectedSha256,
        expectedSizeBytes = expectedSizeBytes,
        onProgress = onProgress,
        isCancelled = isCancelled,
    )

    /**
     * Imports `aed.q8_0.gguf` from a Storage Access Framework document [uri],
     * verifies its full-file SHA-256 digest against [expectedSha256] (when non-empty),
     * and atomically promotes it into `filesDir/asr/<version>/`.
     */
    fun importAedFromUri(
        context: Context,
        uri: Uri,
        version: String = MODEL_VERSION,
        fileName: String = AED_FILE,
        expectedSha256: String = AED_SHA256,
        expectedSizeBytes: Long = AED_SIZE_BYTES,
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): File {
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Unable to open selected accuracy boost file")
        return inputStream.use { stream ->
            importAedFromStream(
                dir = modelDir(context, version),
                inputStream = stream,
                version = version,
                fileName = fileName,
                expectedSha256 = expectedSha256,
                expectedSizeBytes = expectedSizeBytes,
                onProgress = onProgress,
                isCancelled = isCancelled,
            )
        }
    }

    internal fun importAedFromStream(
        dir: File,
        inputStream: InputStream,
        version: String = MODEL_VERSION,
        fileName: String = AED_FILE,
        expectedSha256: String = AED_SHA256,
        expectedSizeBytes: Long = AED_SIZE_BYTES,
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): File = importFileFromStream(
        dir = dir,
        target = File(dir, fileName),
        marker = File(dir, ".aed.ready"),
        version = version,
        inputStream = inputStream,
        expectedSha256 = expectedSha256,
        expectedSizeBytes = expectedSizeBytes,
        onProgress = onProgress,
        isCancelled = isCancelled,
    )

    internal fun importFileFromStream(
        dir: File,
        target: File,
        marker: File,
        version: String,
        inputStream: InputStream,
        expectedSha256: String,
        expectedSizeBytes: Long,
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): File {
        dir.mkdirs()
        val tmpFile = File(dir, "${target.name}.import.tmp")
        runCatching { if (tmpFile.exists()) tmpFile.delete() }
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            var copied = 0L
            var lastReported = 0L
            onProgress(0L, expectedSizeBytes)

            FileOutputStream(tmpFile, false).use { output ->
                while (true) {
                    if (isCancelled()) {
                        throw CancellationException("Model import cancelled")
                    }
                    val read = inputStream.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    output.write(buffer, 0, read)
                    digest.update(buffer, 0, read)
                    copied += read
                    if (copied - lastReported >= PROGRESS_EMIT_STEP_BYTES) {
                        lastReported = copied
                        onProgress(copied, maxOf(expectedSizeBytes, copied))
                    }
                }
                output.flush()
            }

            if (isCancelled()) {
                throw CancellationException("Model import cancelled")
            }
            if (copied <= 0L) {
                throw AsrDownloadException(
                    errorCode = VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED,
                    message = "Selected model file is empty",
                )
            }
            onProgress(copied, copied)

            val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
            if (expectedSha256.isNotBlank() && !actualSha256.equals(expectedSha256, ignoreCase = true)) {
                throw AsrDownloadException(
                    errorCode = VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED,
                    message = "Imported model failed SHA-256 integrity check",
                )
            }

            val promoted = promoteTempFile(tmpFile, target, marker, version)
            // Clear any stale partial network download now that a verified file is installed.
            runCatching { File(dir, "${target.name}.tmp").delete() }
            return promoted
        } catch (error: Throwable) {
            runCatching { tmpFile.delete() }
            throw error
        }
    }

    internal fun parseContentRangeTotal(contentRange: String?): Long? {
        if (contentRange.isNullOrBlank()) return null
        val slash = contentRange.lastIndexOf('/')
        if (slash < 0 || slash + 1 >= contentRange.length) return null
        return contentRange.substring(slash + 1).trim().toLongOrNull()?.takeIf { it > 0L }
    }

    internal fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun verifySha256(file: File, expectedSha256: String): Boolean =
        computeSha256(file).equals(expectedSha256, ignoreCase = true)

    private fun promoteTempFile(tmpFile: File, target: File, marker: File, version: String): File {
        if (target.exists()) target.delete()
        if (!tmpFile.renameTo(target)) {
            tmpFile.copyTo(target, overwrite = true)
            tmpFile.delete()
        }
        marker.writeText(version)
        return target
    }
}
