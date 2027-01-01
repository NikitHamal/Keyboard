package np.com.nepalikeyboard.asr

import np.com.nepalikeyboard.ime.VoiceErrorCode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class AsrModelStoreDownloadTest {

    private class LocalHttpServer(
        private val handler: (headers: Map<String, String>, out: java.io.OutputStream) -> Unit,
    ) : AutoCloseable {
        private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        val port: Int get() = socket.localPort

        private val thread = Thread({
            while (running.get()) {
                val client = try {
                    socket.accept()
                } catch (_: IOException) {
                    break
                }
                Thread {
                    client.use { conn ->
                        try {
                            val reader = BufferedReader(InputStreamReader(conn.getInputStream()))
                            reader.readLine() // Request line
                            val headers = mutableMapOf<String, String>()
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                val sep = line.indexOf(':')
                                if (sep > 0) {
                                    headers[line.substring(0, sep).trim().lowercase()] =
                                        line.substring(sep + 1).trim()
                                }
                            }
                            handler(headers, conn.getOutputStream())
                        } catch (_: IOException) {
                            // Client cancelled/disconnected mid-stream.
                        }
                    }
                }.apply { isDaemon = true }.start()
            }
        }, "asr-test-http").apply { isDaemon = true }

        init {
            thread.start()
        }

        override fun close() {
            running.set(false)
            runCatching { socket.close() }
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun cancelPreservesTmpAndResumesWithHttpRange206AndVerifiesFullSha256() {
        val payload = ByteArray(256 * 1024) { i -> ((i * 31 + 7) and 0xFF).toByte() }
        val expectedHash = sha256(payload)
        val receivedRangeHeader = AtomicReference<String?>(null)

        LocalHttpServer { headers, out ->
            val range = headers["range"]
            if (range != null) {
                receivedRangeHeader.set(range)
                val offset = range.removePrefix("bytes=").substringBefore("-").toInt()
                val slice = payload.copyOfRange(offset, payload.size)
                val responseHead = buildString {
                    append("HTTP/1.1 206 Partial Content\r\n")
                    append("Content-Range: bytes $offset-${payload.size - 1}/${payload.size}\r\n")
                    append("Content-Length: ${slice.size}\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(responseHead.toByteArray(Charsets.US_ASCII))
                out.write(slice)
                out.flush()
            } else {
                val responseHead = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Length: ${payload.size}\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(responseHead.toByteArray(Charsets.US_ASCII))
                var pos = 0
                val step = 16 * 1024
                while (pos < payload.size) {
                    val len = minOf(step, payload.size - pos)
                    out.write(payload, pos, len)
                    out.flush()
                    pos += len
                }
            }
        }.use { server ->
            val tempDir = Files.createTempDirectory("asr-resume-test").toFile()
            try {
                val url = "http://127.0.0.1:${server.port}/model.onnx"
                val cancelFlag = AtomicBoolean(false)

                try {
                    AsrModelStore.downloadModelToDir(
                        dir = tempDir,
                        url = url,
                        expectedSha256 = expectedHash,
                        expectedSizeBytes = payload.size.toLong(),
                        onProgress = { downloaded, _ ->
                            if (downloaded >= 64 * 1024L) {
                                cancelFlag.set(true)
                            }
                        },
                        isCancelled = { cancelFlag.get() },
                    )
                    fail("Expected CancellationException on first attempt")
                } catch (_: CancellationException) {
                    // Expected.
                }

                val tmpFile = File(tempDir, "${ShrotaAsrEngine.MODEL_FILE}.tmp")
                assertTrue("Partial .tmp file must be preserved after cancellation", tmpFile.isFile)
                val savedPartialLen = tmpFile.length()
                assertTrue("Expected partial bytes > 0, got $savedPartialLen", savedPartialLen > 0L)
                assertTrue("Expected partial bytes < total, got $savedPartialLen", savedPartialLen < payload.size.toLong())

                // Second attempt should send HTTP Range and verify full-file SHA-256.
                val result = AsrModelStore.downloadModelToDir(
                    dir = tempDir,
                    url = url,
                    expectedSha256 = expectedHash,
                    expectedSizeBytes = payload.size.toLong(),
                )

                assertEquals("bytes=$savedPartialLen-", receivedRangeHeader.get())
                assertTrue(result.isFile)
                assertFalse("Temp file should be promoted", tmpFile.exists())
                assertTrue(File(tempDir, ".ready").isFile)
                assertArrayEquals(payload, result.readBytes())
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }

    @Test
    fun serverReturningHttp200OnRangeRequestFallsBackToFullOverwrite() {
        val payload = ByteArray(128 * 1024) { i -> ((i * 17 + 3) and 0xFF).toByte() }
        val expectedHash = sha256(payload)
        val receivedRangeHeader = AtomicReference<String?>(null)

        LocalHttpServer { headers, out ->
            receivedRangeHeader.set(headers["range"])
            val responseHead = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Length: ${payload.size}\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(responseHead.toByteArray(Charsets.US_ASCII))
            out.write(payload)
            out.flush()
        }.use { server ->
            val tempDir = Files.createTempDirectory("asr-http200-test").toFile()
            try {
                val tmpFile = File(tempDir, "${ShrotaAsrEngine.MODEL_FILE}.tmp")
                tmpFile.writeBytes(ByteArray(32 * 1024) { 0x55 })

                val url = "http://127.0.0.1:${server.port}/model.onnx"
                val result = AsrModelStore.downloadModelToDir(
                    dir = tempDir,
                    url = url,
                    expectedSha256 = expectedHash,
                    expectedSizeBytes = payload.size.toLong(),
                )

                assertEquals("bytes=${32 * 1024}-", receivedRangeHeader.get())
                assertArrayEquals(payload, result.readBytes())
                assertTrue(File(tempDir, ".ready").isFile)
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }

    @Test
    fun sha256MismatchDeletesCorruptTmpAndThrows() {
        val payload = ByteArray(16 * 1024) { 0x42 }

        LocalHttpServer { _, out ->
            val responseHead = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Length: ${payload.size}\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(responseHead.toByteArray(Charsets.US_ASCII))
            out.write(payload)
            out.flush()
        }.use { server ->
            val tempDir = Files.createTempDirectory("asr-sha-mismatch-test").toFile()
            try {
                val url = "http://127.0.0.1:${server.port}/model.onnx"
                try {
                    AsrModelStore.downloadModelToDir(
                        dir = tempDir,
                        url = url,
                        expectedSha256 = "0".repeat(64),
                        expectedSizeBytes = payload.size.toLong(),
                    )
                    fail("Expected IOException for SHA-256 mismatch")
                } catch (e: IOException) {
                    assertTrue(e.message.orEmpty().contains("integrity", ignoreCase = true))
                }
                val tmpFile = File(tempDir, "${ShrotaAsrEngine.MODEL_FILE}.tmp")
                assertFalse("Corrupt completed .tmp file must be deleted", tmpFile.exists())
                assertFalse(File(tempDir, ".ready").exists())
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }

    @Test
    fun permanentDenialLogicMatchesPersistedFlagAndRationale() {
        assertFalse(
            VoicePermissionActivity.isPermanentlyDenied(
                granted = true,
                requestedBefore = true,
                shouldShowRationale = false,
            ),
        )
        assertFalse(
            VoicePermissionActivity.isPermanentlyDenied(
                granted = false,
                requestedBefore = false,
                shouldShowRationale = false,
            ),
        )
        assertFalse(
            VoicePermissionActivity.isPermanentlyDenied(
                granted = false,
                requestedBefore = true,
                shouldShowRationale = true,
            ),
        )
        assertTrue(
            VoicePermissionActivity.isPermanentlyDenied(
                granted = false,
                requestedBefore = true,
                shouldShowRationale = false,
            ),
        )
    }

    @Test
    fun parseContentRangeTotalHandlesValidAndInvalidHeaders() {
        assertEquals(30_987_538L, AsrModelStore.parseContentRangeTotal("bytes 1024-30987537/30987538"))
        assertEquals(null, AsrModelStore.parseContentRangeTotal("bytes 0-100/*"))
        assertEquals(null, AsrModelStore.parseContentRangeTotal(null))
    }

    @Test
    fun importModelFromStream_validPayloadVerifiesSha256AndWritesReadyMarker() {
        val payload = ByteArray(192 * 1024) { i -> ((i * 29 + 11) and 0xFF).toByte() }
        val expectedHash = sha256(payload)
        val tempDir = Files.createTempDirectory("asr-import-model-ok").toFile()
        try {
            // Simulate a leftover partial download that should be cleaned up on verified import.
            val stalePartial = File(tempDir, "${ShrotaAsrEngine.MODEL_FILE}.tmp")
            stalePartial.writeBytes(ByteArray(1024) { 0x11 })

            val progressEvents = mutableListOf<Pair<Long, Long>>()
            val result = AsrModelStore.importModelFromStream(
                dir = tempDir,
                inputStream = ByteArrayInputStream(payload),
                expectedSha256 = expectedHash,
                expectedSizeBytes = payload.size.toLong(),
                onProgress = { copied, total -> progressEvents.add(copied to total) },
            )

            assertEquals(File(tempDir, ShrotaAsrEngine.MODEL_FILE), result)
            assertTrue(result.isFile)
            assertArrayEquals(payload, result.readBytes())
            val marker = File(tempDir, ".ready")
            assertTrue(".ready marker must be written after verified import", marker.isFile)
            assertEquals(AsrModelStore.MODEL_VERSION, marker.readText())
            assertFalse("Import temp file must not remain after promotion", File(tempDir, "${ShrotaAsrEngine.MODEL_FILE}.import.tmp").exists())
            assertFalse("Stale partial .tmp file must be removed after verified import", stalePartial.exists())
            assertTrue("Expected progress callbacks during import", progressEvents.isNotEmpty())
            assertEquals(payload.size.toLong() to payload.size.toLong(), progressEvents.last())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun importAedFromStream_validPayloadVerifiesSha256AndWritesAedReadyMarker() {
        val payload = ByteArray(96 * 1024) { i -> ((i * 13 + 5) and 0xFF).toByte() }
        val expectedHash = sha256(payload)
        val tempDir = Files.createTempDirectory("asr-import-aed-ok").toFile()
        try {
            val result = AsrModelStore.importAedFromStream(
                dir = tempDir,
                inputStream = ByteArrayInputStream(payload),
                expectedSha256 = expectedHash,
                expectedSizeBytes = payload.size.toLong(),
            )

            assertEquals(File(tempDir, AsrModelStore.AED_FILE), result)
            assertTrue(result.isFile)
            assertArrayEquals(payload, result.readBytes())
            val marker = File(tempDir, ".aed.ready")
            assertTrue(".aed.ready marker must be written after verified import", marker.isFile)
            assertEquals(AsrModelStore.MODEL_VERSION, marker.readText())
            assertFalse(File(tempDir, "${AsrModelStore.AED_FILE}.import.tmp").exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun importModelFromStream_mismatchedSha256DeletesTempFileAndThrowsIntegrityError() {
        val payload = ByteArray(32 * 1024) { 0x33 }
        val tempDir = Files.createTempDirectory("asr-import-model-bad").toFile()
        try {
            try {
                AsrModelStore.importModelFromStream(
                    dir = tempDir,
                    inputStream = ByteArrayInputStream(payload),
                    expectedSha256 = "f".repeat(64),
                    expectedSizeBytes = payload.size.toLong(),
                )
                fail("Expected AsrDownloadException for SHA-256 mismatch")
            } catch (e: AsrDownloadException) {
                assertEquals(VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED, e.errorCode)
            }

            assertFalse(File(tempDir, ShrotaAsrEngine.MODEL_FILE).exists())
            assertFalse(File(tempDir, "${ShrotaAsrEngine.MODEL_FILE}.import.tmp").exists())
            assertFalse(File(tempDir, ".ready").exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun importAedFromStream_mismatchedSha256DeletesTempFileAndThrowsIntegrityError() {
        val payload = ByteArray(24 * 1024) { 0x77 }
        val tempDir = Files.createTempDirectory("asr-import-aed-bad").toFile()
        try {
            try {
                AsrModelStore.importAedFromStream(
                    dir = tempDir,
                    inputStream = ByteArrayInputStream(payload),
                    expectedSha256 = "0".repeat(64),
                    expectedSizeBytes = payload.size.toLong(),
                )
                fail("Expected AsrDownloadException for AED SHA-256 mismatch")
            } catch (e: AsrDownloadException) {
                assertEquals(VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED, e.errorCode)
            }

            assertFalse(File(tempDir, AsrModelStore.AED_FILE).exists())
            assertFalse(File(tempDir, "${AsrModelStore.AED_FILE}.import.tmp").exists())
            assertFalse(File(tempDir, ".aed.ready").exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun importModelFromStream_emptyStreamDeletesTempFileAndThrowsIntegrityError() {
        val tempDir = Files.createTempDirectory("asr-import-empty").toFile()
        try {
            try {
                AsrModelStore.importModelFromStream(
                    dir = tempDir,
                    inputStream = ByteArrayInputStream(ByteArray(0)),
                    expectedSha256 = AsrModelStore.MODEL_SHA256,
                    expectedSizeBytes = AsrModelStore.MODEL_SIZE_BYTES,
                )
                fail("Expected AsrDownloadException for empty file")
            } catch (e: AsrDownloadException) {
                assertEquals(VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED, e.errorCode)
            }

            assertFalse(File(tempDir, "${ShrotaAsrEngine.MODEL_FILE}.import.tmp").exists())
            assertFalse(File(tempDir, ".ready").exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
