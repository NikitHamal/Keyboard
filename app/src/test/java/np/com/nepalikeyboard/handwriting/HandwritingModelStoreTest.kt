package np.com.nepalikeyboard.handwriting

import np.com.nepalikeyboard.asr.AsrDownloadException
import np.com.nepalikeyboard.ime.VoiceErrorCode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class HandwritingModelStoreTest {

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
                            reader.readLine()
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
                            // Client cancelled or disconnected mid-stream.
                        }
                    }
                }.apply { isDaemon = true }.start()
            }
        }, "hw-test-http").apply { isDaemon = true }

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
    fun cancelPreservesTmpAndResumesWithHttpRange206AndVerifiesSha256() {
        val payload = ByteArray(192 * 1024) { i -> ((i * 17 + 3) and 0xFF).toByte() }
        val expectedHash = sha256(payload)
        val receivedRange = AtomicReference<String?>(null)

        LocalHttpServer { headers, out ->
            val range = headers["range"]
            if (range != null) {
                receivedRange.set(range)
                val offset = range.removePrefix("bytes=").substringBefore("-").toInt()
                val slice = payload.copyOfRange(offset, payload.size)
                val head = buildString {
                    append("HTTP/1.1 206 Partial Content\r\n")
                    append("Content-Range: bytes $offset-${payload.size - 1}/${payload.size}\r\n")
                    append("Content-Length: ${slice.size}\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(head.toByteArray(Charsets.US_ASCII))
                out.write(slice)
                out.flush()
            } else {
                val head = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Length: ${payload.size}\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(head.toByteArray(Charsets.US_ASCII))
                var pos = 0
                while (pos < payload.size) {
                    val len = minOf(16 * 1024, payload.size - pos)
                    out.write(payload, pos, len)
                    out.flush()
                    pos += len
                }
            }
        }.use { server ->
            val tempDir = Files.createTempDirectory("hw-resume-test").toFile()
            try {
                val url = "http://127.0.0.1:${server.port}/${HandwritingModelStore.MODEL_FILE}"
                val cancelFlag = AtomicBoolean(false)

                try {
                    HandwritingModelStore.downloadModelToDir(
                        dir = tempDir,
                        url = url,
                        expectedSha256 = expectedHash,
                        expectedSizeBytes = payload.size.toLong(),
                        onProgress = { downloaded, _ ->
                            if (downloaded > 0L) cancelFlag.set(true)
                        },
                        isCancelled = { cancelFlag.get() },
                    )
                    fail("Expected CancellationException on first attempt")
                } catch (_: CancellationException) {
                    // Expected
                }

                val tmpFile = File(tempDir, "${HandwritingModelStore.MODEL_FILE}.tmp")
                assertTrue("Partial .tmp file must be preserved for resume", tmpFile.isFile && tmpFile.length() > 0L)

                val downloaded = HandwritingModelStore.downloadModelToDir(
                    dir = tempDir,
                    url = url,
                    expectedSha256 = expectedHash,
                    expectedSizeBytes = payload.size.toLong(),
                )
                assertTrue(downloaded.isFile)
                assertTrue(File(tempDir, ".ready").isFile)
                assertFalse(tmpFile.exists())
                assertTrue("Expected Range header on resume", receivedRange.get()?.startsWith("bytes=") == true)
                assertArrayEquals(payload, downloaded.readBytes())
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }

    @Test
    fun corruptedSha256DiscardsTmpAndThrowsIntegrityError() {
        val payload = ByteArray(16 * 1024) { 0x2A }
        LocalHttpServer { _, out ->
            val head = "HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
            out.write(head.toByteArray(Charsets.US_ASCII))
            out.write(payload)
            out.flush()
        }.use { server ->
            val tempDir = Files.createTempDirectory("hw-corrupt-test").toFile()
            try {
                val url = "http://127.0.0.1:${server.port}/${HandwritingModelStore.MODEL_FILE}"
                try {
                    HandwritingModelStore.downloadModelToDir(
                        dir = tempDir,
                        url = url,
                        expectedSha256 = "0".repeat(64),
                        expectedSizeBytes = payload.size.toLong(),
                    )
                    fail("Expected integrity failure")
                } catch (error: AsrDownloadException) {
                    assertEquals(VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED, error.errorCode)
                }
                assertFalse(File(tempDir, "${HandwritingModelStore.MODEL_FILE}.tmp").exists())
                assertFalse(File(tempDir, HandwritingModelStore.MODEL_FILE).exists())
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }

    @Test
    fun cachedModelWithReadyMarkerSkipsNetworkRequest() {
        val hits = AtomicInteger(0)
        LocalHttpServer { _, _ -> hits.incrementAndGet() }.use { server ->
            val tempDir = Files.createTempDirectory("hw-cache-test").toFile()
            try {
                val cached = File(tempDir, HandwritingModelStore.MODEL_FILE).apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
                File(tempDir, ".ready").writeText(HandwritingModelStore.MODEL_VERSION)

                val result = HandwritingModelStore.downloadModelToDir(
                    dir = tempDir,
                    url = "http://127.0.0.1:${server.port}/${HandwritingModelStore.MODEL_FILE}",
                    expectedSha256 = "",
                    expectedSizeBytes = 4L,
                )
                assertEquals(cached.absolutePath, result.absolutePath)
                assertEquals(0, hits.get())
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }
}
