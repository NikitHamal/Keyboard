package np.com.nepalikeyboard.byakaran

import android.content.Context
import android.net.Uri
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import np.com.nepalikeyboard.asr.AsrDownloadException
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

@Serializable
data class ByakaranManifestArtifact(
    val filename: String,
    @SerialName("size_bytes") val sizeBytes: Long,
    val sha256: String,
)

@Serializable
data class ByakaranManifest(
    val version: String,
    val artifacts: List<ByakaranManifestArtifact> = emptyList(),
)

/**
 * Manages on-demand download, HTTP Range resume, SHA-256 verification, and local
 * caching of Byakaran v0.1 (`byakaran_v0.1_q4_b128_embq8.byk4` + `tokenizer.json`)
 * in app-private storage (`filesDir/byakaran-v0.1/`).
 */
object ByakaranModelStore {
    const val MODEL_VERSION = "v0.1"
    const val STORAGE_DIR_NAME = "byakaran-v0.1"
    const val BASE_URL = "https://huggingface.co/NikitHamal/transliteration-lm/resolve/main/byakaran-v0.1/"

    const val MODEL_FILE = "byakaran_v0.1_q4_b128_embq8.byk4"
    const val MODEL_URL = "${BASE_URL}$MODEL_FILE"
    const val MODEL_SIZE_BYTES = 26_812_288L
    const val MODEL_SHA256 = "1a1e99f51dd9dd9082eb9fe731a9ebdf2e1998e059a24885b192815cb502c39b"

    const val TOKENIZER_FILE = "tokenizer.json"
    const val TOKENIZER_URL = "${BASE_URL}$TOKENIZER_FILE"
    const val TOKENIZER_SIZE_BYTES = 2_551_655L
    const val TOKENIZER_SHA256 = "c07180056992c20d81be7fcc8485a347dced4497bd808d83211e1389a5f94703"

    const val MANIFEST_FILE = "manifest.json"
    const val MANIFEST_URL = "${BASE_URL}$MANIFEST_FILE"
    const val MANIFEST_SIZE_BYTES = 1_080L
    const val MANIFEST_SHA256 = "03ef85648d3ba74bc288652b0be28e9ad4c476a1f36a74c420a16c991894e234"

    const val TOTAL_BUNDLE_SIZE_BYTES = MODEL_SIZE_BYTES + TOKENIZER_SIZE_BYTES

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val PROGRESS_EMIT_STEP_BYTES = 128 * 1024L
    private const val HTTP_RANGE_NOT_SATISFIABLE = 416

    private val json = Json { ignoreUnknownKeys = true }

    fun modelDir(context: Context): File = File(context.filesDir, STORAGE_DIR_NAME)

    fun modelFile(context: Context): File = File(modelDir(context), MODEL_FILE)

    fun tokenizerFile(context: Context): File = File(modelDir(context), TOKENIZER_FILE)

    fun readyMarker(context: Context): File = File(modelDir(context), ".ready")

    fun isReady(context: Context): Boolean = isReadyInDir(modelDir(context))

    internal fun isReadyInDir(dir: File): Boolean {
        val model = File(dir, MODEL_FILE)
        val tok = File(dir, TOKENIZER_FILE)
        val marker = File(dir, ".ready")
        return model.isFile && model.length() > 0L &&
            tok.isFile && tok.length() > 0L &&
            marker.isFile
    }

    fun downloadedSizeBytes(context: Context): Long = downloadedSizeBytesInDir(modelDir(context))

    internal fun downloadedSizeBytesInDir(dir: File): Long {
        if (!isReadyInDir(dir)) return 0L
        return File(dir, MODEL_FILE).length() + File(dir, TOKENIZER_FILE).length()
    }

    fun partialDownloadBytes(context: Context): Long = partialDownloadBytesInDir(modelDir(context))

    internal fun partialDownloadBytesInDir(dir: File): Long {
        var total = 0L
        val model = File(dir, MODEL_FILE)
        val modelTmp = File(dir, "$MODEL_FILE.tmp")
        val tok = File(dir, TOKENIZER_FILE)
        val tokTmp = File(dir, "$TOKENIZER_FILE.tmp")
        if (model.isFile) total += model.length() else if (modelTmp.isFile) total += modelTmp.length()
        if (tok.isFile) total += tok.length() else if (tokTmp.isFile) total += tokTmp.length()
        return total
    }

    fun deleteDownloadedModel(context: Context) {
        runCatching { modelDir(context).deleteRecursively() }
    }

    /**
     * Downloads and SHA-256 verifies both `tokenizer.json` and `byakaran_v0.1_q4_b128_embq8.byk4`,
     * writing `.ready` only after both files pass integrity checks.
     */
    fun downloadBundle(
        context: Context,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): File = downloadBundleToDir(
        dir = modelDir(context),
        onProgress = onProgress,
        isCancelled = isCancelled,
    )

    internal fun downloadBundleToDir(
        dir: File,
        modelUrl: String = MODEL_URL,
        modelSha256: String = MODEL_SHA256,
        modelSizeBytes: Long = MODEL_SIZE_BYTES,
        tokenizerUrl: String = TOKENIZER_URL,
        tokenizerSha256: String = TOKENIZER_SHA256,
        tokenizerSizeBytes: Long = TOKENIZER_SIZE_BYTES,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): File {
        val totalBundle = modelSizeBytes + tokenizerSizeBytes
        if (isReadyInDir(dir)) {
            val existing = downloadedSizeBytesInDir(dir)
            onProgress(existing, existing)
            return File(dir, MODEL_FILE)
        }
        dir.mkdirs()

        val tokTarget = File(dir, TOKENIZER_FILE)
        val tokMarker = File(dir, ".tokenizer.ready")
        downloadFileToDir(
            dir = dir,
            target = tokTarget,
            marker = tokMarker,
            url = tokenizerUrl,
            expectedSha256 = tokenizerSha256,
            expectedSizeBytes = tokenizerSizeBytes,
            onProgress = { dl, _ -> onProgress(dl.coerceAtMost(totalBundle), totalBundle) },
            isCancelled = isCancelled,
        )

        val tokBytes = tokTarget.length()
        val modelTarget = File(dir, MODEL_FILE)
        val modelMarker = File(dir, ".model.ready")
        downloadFileToDir(
            dir = dir,
            target = modelTarget,
            marker = modelMarker,
            url = modelUrl,
            expectedSha256 = modelSha256,
            expectedSizeBytes = modelSizeBytes,
            onProgress = { dl, _ -> onProgress((tokBytes + dl).coerceAtMost(totalBundle), totalBundle) },
            isCancelled = isCancelled,
        )

        val ready = File(dir, ".ready")
        ready.writeText("$MODEL_VERSION\n", Charsets.UTF_8)
        onProgress(totalBundle, totalBundle)
        return modelTarget
    }

    /** Imports and verifies `byakaran_v0.1_q4_b128_embq8.byk4` from a local SAF URI (offline flavor). */
    fun importModelFromUri(
        context: Context,
        uri: Uri,
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): File {
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Unable to open selected Byakaran model file")
        return stream.use { input ->
            importFileFromStream(
                dir = modelDir(context),
                target = modelFile(context),
                marker = File(modelDir(context), ".model.ready"),
                inputStream = input,
                expectedSha256 = MODEL_SHA256,
                expectedSizeBytes = MODEL_SIZE_BYTES,
                onProgress = onProgress,
                isCancelled = isCancelled,
            ).also { maybeWriteBundleReadyMarker(modelDir(context)) }
        }
    }

    /** Imports and verifies `tokenizer.json` from a local SAF URI (offline flavor). */
    fun importTokenizerFromUri(
        context: Context,
        uri: Uri,
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): File {
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Unable to open selected Byakaran tokenizer file")
        return stream.use { input ->
            importFileFromStream(
                dir = modelDir(context),
                target = tokenizerFile(context),
                marker = File(modelDir(context), ".tokenizer.ready"),
                inputStream = input,
                expectedSha256 = TOKENIZER_SHA256,
                expectedSizeBytes = TOKENIZER_SIZE_BYTES,
                onProgress = onProgress,
                isCancelled = isCancelled,
            ).also { maybeWriteBundleReadyMarker(modelDir(context)) }
        }
    }

    private fun maybeWriteBundleReadyMarker(dir: File) {
        if (File(dir, ".model.ready").isFile && File(dir, ".tokenizer.ready").isFile) {
            File(dir, ".ready").writeText("$MODEL_VERSION\n", Charsets.UTF_8)
        }
    }

    internal fun importFileFromStream(
        dir: File,
        target: File,
        marker: File,
        inputStream: InputStream,
        expectedSha256: String,
        expectedSizeBytes: Long,
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): File {
        dir.mkdirs()
        val tmpFile = File(dir, "${target.name}.import.tmp")
        var copied = 0L
        var lastReported = 0L
        val buffer = ByteArray(64 * 1024)
        try {
            FileOutputStream(tmpFile, false).use { output ->
                while (true) {
                    if (isCancelled()) throw CancellationException("Import cancelled")
                    val read = inputStream.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    output.write(buffer, 0, read)
                    copied += read
                    if (copied - lastReported >= PROGRESS_EMIT_STEP_BYTES) {
                        lastReported = copied
                        onProgress(copied, expectedSizeBytes.coerceAtLeast(copied))
                    }
                }
                output.flush()
            }
            onProgress(copied, expectedSizeBytes.coerceAtLeast(copied))
            if (expectedSha256.isNotBlank() && !verifySha256(tmpFile, expectedSha256)) {
                runCatching { tmpFile.delete() }
                throw AsrDownloadException(
                    errorCode = VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED,
                    message = "Imported file failed SHA-256 verification",
                )
            }
            return promoteTempFile(tmpFile, target, marker)
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            throw t
        }
    }

    internal fun downloadFileToDir(
        dir: File,
        target: File,
        marker: File,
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
                return promoteTempFile(tmpFile, target, marker)
            } else {
                runCatching { tmpFile.delete() }
                existingBytes = 0L
            }
        }

        var attempt = 0
        while (attempt < 2) {
            attempt++
            if (isCancelled()) throw CancellationException("Byakaran download cancelled")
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
                        return promoteTempFile(tmpFile, target, marker)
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
                                throw CancellationException("Byakaran download cancelled")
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

                if (isCancelled()) throw CancellationException("Byakaran download cancelled")
                onProgress(downloaded, totalBytes)

                if (expectedSha256.isNotBlank() && !verifySha256(tmpFile, expectedSha256)) {
                    runCatching { tmpFile.delete() }
                    throw AsrDownloadException(
                        errorCode = VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED,
                        message = "Downloaded Byakaran file failed SHA-256 verification",
                    )
                }

                return promoteTempFile(tmpFile, target, marker)
            } finally {
                connection?.disconnect()
            }
        }
        throw AsrDownloadException(
            errorCode = VoiceErrorCode.DOWNLOAD_NETWORK_ERROR,
            message = "Download failed after range reset",
        )
    }

    private fun promoteTempFile(tmpFile: File, target: File, marker: File): File {
        if (target.exists()) target.delete()
        if (!tmpFile.renameTo(target)) {
            tmpFile.copyTo(target, overwrite = true)
            tmpFile.delete()
        }
        marker.writeText("$MODEL_VERSION\n", Charsets.UTF_8)
        return target
    }

    fun parseManifest(rawJson: String): ByakaranManifest = json.decodeFromString(rawJson)

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    fun verifySha256(file: File, expectedHex: String): Boolean =
        sha256Hex(file).equals(expectedHex.trim(), ignoreCase = true)

    private fun parseContentRangeTotal(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        val slash = header.lastIndexOf('/')
        if (slash < 0 || slash >= header.length - 1) return null
        return header.substring(slash + 1).trim().toLongOrNull()
    }
}
