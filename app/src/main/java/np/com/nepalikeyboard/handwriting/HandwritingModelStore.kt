package np.com.nepalikeyboard.handwriting

import android.content.Context
import np.com.nepalikeyboard.asr.AsrModelStore
import java.io.File

/**
 * Manages on-demand download, HTTP Range resume, SHA-256 verification, and local
 * caching of the compact offline Devanagari digital-ink ONNX recognizer
 * (`handwriting_deva.int8.onnx`, ~4 MB) in `filesDir/handwriting/<version>/`.
 *
 * Reuses [AsrModelStore.downloadFileToDir] so the keyboard APK stays under the
 * 20 MB per-ABI budget while supporting full offline Devanagari handwriting once
 * downloaded.
 */
object HandwritingModelStore {
    const val MODEL_VERSION = "deva-ink-1.0"
    const val MODEL_FILE = "handwriting_deva.int8.onnx"
    const val LABELS_FILE = "labels.json"
    const val MODEL_URL =
        "https://raw.githubusercontent.com/NikitHamal/Keyboard/main/models/handwriting/handwriting_deva.int8.onnx"
    const val MODEL_SHA256 = ""
    const val MODEL_SIZE_BYTES = 4_194_304L // ~4 MB

    fun modelDir(context: Context, version: String = MODEL_VERSION): File =
        File(context.filesDir, "handwriting/$version")

    fun modelFile(context: Context, version: String = MODEL_VERSION): File =
        File(modelDir(context, version), MODEL_FILE)

    fun labelsFile(context: Context, version: String = MODEL_VERSION): File =
        File(modelDir(context, version), LABELS_FILE)

    fun tempModelFile(context: Context, version: String = MODEL_VERSION): File =
        File(modelDir(context, version), "$MODEL_FILE.tmp")

    fun readyMarker(context: Context, version: String = MODEL_VERSION): File =
        File(modelDir(context, version), ".ready")

    /** True if the handwriting ONNX model is already cached on disk. */
    fun isModelReady(context: Context, version: String = MODEL_VERSION): Boolean {
        val cached = modelFile(context, version)
        val marker = readyMarker(context, version)
        return cached.isFile && marker.isFile && cached.length() > 0L
    }

    /** Size in bytes of the completed downloaded handwriting model, or 0 if absent. */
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

    /** True if either a completed model or a partial download exists on disk. */
    fun hasDownloadedOrPartialModel(context: Context, version: String = MODEL_VERSION): Boolean =
        downloadedModelSizeBytes(context, version) > 0L || partialDownloadBytes(context, version) > 0L

    /** Removes any downloaded or partial handwriting model files from internal storage. */
    fun deleteDownloadedModel(context: Context, version: String = MODEL_VERSION) {
        runCatching { modelDir(context, version).deleteRecursively() }
    }

    /**
     * Downloads `handwriting_deva.int8.onnx` from [url], resuming any partial `.tmp` file
     * via HTTP `Range`, verifying SHA-256 when [expectedSha256] is non-empty, and atomically
     * promoting it into `filesDir/handwriting/<version>/`.
     */
    fun downloadModel(
        context: Context,
        version: String = MODEL_VERSION,
        url: String = MODEL_URL,
        expectedSha256: String = MODEL_SHA256,
        expectedSizeBytes: Long = MODEL_SIZE_BYTES,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): File = downloadModelToDir(
        dir = modelDir(context, version),
        version = version,
        url = url,
        expectedSha256 = expectedSha256,
        expectedSizeBytes = expectedSizeBytes,
        onProgress = onProgress,
        isCancelled = isCancelled,
    )

    internal fun downloadModelToDir(
        dir: File,
        version: String = MODEL_VERSION,
        url: String = MODEL_URL,
        expectedSha256: String = MODEL_SHA256,
        expectedSizeBytes: Long = MODEL_SIZE_BYTES,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): File = AsrModelStore.downloadFileToDir(
        dir = dir,
        target = File(dir, MODEL_FILE),
        marker = File(dir, ".ready"),
        version = version,
        url = url,
        expectedSha256 = expectedSha256,
        expectedSizeBytes = expectedSizeBytes,
        onProgress = onProgress,
        isCancelled = isCancelled,
    )
}
