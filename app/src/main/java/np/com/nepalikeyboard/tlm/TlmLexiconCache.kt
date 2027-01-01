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
    const val CACHE_FILE_NAME_V2 = "lex_ne.tlx2"
    private const val TEMP_SUFFIX = ".tmp"
    private const val STAMP_SUFFIX = ".stamp"

    fun tempFileFor(cacheFile: File): File = File(cacheFile.parentFile, "${cacheFile.name}$TEMP_SUFFIX")
    fun stampFileFor(cacheFile: File): File = File(cacheFile.parentFile, "${cacheFile.name}$STAMP_SUFFIX")

    /** Deletes any stale temporary file left behind by a failed or interrupted write. */
    fun cleanupStaleTempFiles(cacheFile: File) {
        runCatching {
            val tmp = tempFileFor(cacheFile)
            if (tmp.exists()) tmp.delete()
            val stampTmp = tempFileFor(stampFileFor(cacheFile))
            if (stampTmp.exists()) stampTmp.delete()
        }
    }

    /**
     * Opens a cached `TLX2` v2 file via zero-copy `FileChannel.map(READ_ONLY)`.
     * When [expectedStamp] is provided, verifies the tiny sibling `.stamp` file in O(1)
     * without reading `lex_ne.tsv`. Returns `null` on miss, stamp mismatch, or corruption.
     */
    fun openMapped(cacheFile: File, expectedStamp: String? = null): MappedTlmLexicon? {
        cleanupStaleTempFiles(cacheFile)
        return runCatching {
            if (!cacheFile.isFile || cacheFile.length() < Tlx2Format.HEADER_SIZE.toLong()) return null
            if (expectedStamp != null) {
                val stampFile = stampFileFor(cacheFile)
                if (!stampFile.isFile) return null
                val actualStamp = stampFile.readText(Charsets.UTF_8).trim()
                if (actualStamp != expectedStamp) return null
            }
            MappedTlmLexicon.openMmap(cacheFile)
        }.getOrNull()
    }

    /**
     * Reads cached binary lexicon bytes if present and non-empty, cleaning up any stale temp file first.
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
     * Writes binary lexicon bytes to a sibling temporary file and atomically renames it into place,
     * matching the staging pattern used by `AsrModelStore`. When [stamp] is provided, also writes
     * the sibling `.stamp` file atomically after the main file is in place. Returns `true` on success.
     */
    fun writeAtomically(cacheFile: File, bytes: ByteArray, stamp: String? = null): Boolean {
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
            if (stamp != null) {
                val stampFile = stampFileFor(cacheFile)
                val stampTmp = tempFileFor(stampFile)
                if (stampTmp.exists()) stampTmp.delete()
                stampTmp.writeText(stamp, Charsets.UTF_8)
                if (!stampTmp.renameTo(stampFile)) {
                    if (stampFile.exists()) stampFile.delete()
                    if (!stampTmp.renameTo(stampFile)) {
                        stampTmp.copyTo(stampFile, overwrite = true)
                        stampTmp.delete()
                    }
                }
            }
            true
        } catch (_: Throwable) {
            runCatching { tmpFile.delete() }
            false
        }
    }
}
