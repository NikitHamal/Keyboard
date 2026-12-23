package np.com.nepalikeyboard.tlm

import java.io.File

/**
 * Pure-JVM on-device cache helper for the compiled `TLX1` binary lexicon index.
 *
 * All I/O, rename, and delete failures are treated as non-fatal so callers always
 * fall back cleanly to parsing `lex_ne.tsv`.
 */
object TlmLexiconCache {
    const val CACHE_FILE_NAME = "lex_ne.tlx"
    private const val TEMP_SUFFIX = ".tmp"

    fun tempFileFor(cacheFile: File): File = File(cacheFile.parentFile, "${cacheFile.name}$TEMP_SUFFIX")

    /** Deletes any stale temporary file left behind by a failed or interrupted write. */
    fun cleanupStaleTempFiles(cacheFile: File) {
        runCatching {
            val tmp = tempFileFor(cacheFile)
            if (tmp.exists()) tmp.delete()
        }
    }

    /**
     * Reads cached `TLX1` bytes if present and non-empty, cleaning up any stale temp file first.
     * Returns `null` on cache miss or any I/O error.
     */
    fun read(cacheFile: File): ByteArray? {
        cleanupStaleTempFiles(cacheFile)
        return runCatching {
            if (!cacheFile.isFile || cacheFile.length() <= 0L) return null
            cacheFile.readBytes()
        }.getOrNull()
    }

    /**
     * Writes `TLX1` bytes to a sibling temporary file and atomically renames it into place,
     * matching the staging pattern used by `AsrModelStore`. Returns `true` on success.
     */
    fun writeAtomically(cacheFile: File, bytes: ByteArray): Boolean {
        val dir = cacheFile.parentFile
        val tmpFile = tempFileFor(cacheFile)
        return try {
            if (dir != null && !dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
                return false
            }
            if (tmpFile.exists()) tmpFile.delete()
            tmpFile.outputStream().use { output ->
                output.write(bytes)
                output.flush()
            }
            if (!tmpFile.renameTo(cacheFile)) {
                if (cacheFile.exists()) cacheFile.delete()
                if (!tmpFile.renameTo(cacheFile)) {
                    tmpFile.copyTo(cacheFile, overwrite = true)
                    tmpFile.delete()
                }
            }
            true
        } catch (_: Throwable) {
            runCatching { tmpFile.delete() }
            false
        }
    }
}
