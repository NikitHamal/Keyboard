package np.com.nepalikeyboard.tlm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32

class TlmLexiconCacheTest {

    private class StubNeural : Neural {
        override fun encode(word: String, lang: String): Any = word
        override fun score(enc: Any, cands: List<String>): FloatArray = FloatArray(cands.size) { -0.5f }
        override fun beam(enc: Any, k: Int): List<Pair<String, Float>> = emptyList()
    }

    private fun assetFile(name: String): File {
        val candidates = listOf(
            File("src/main/assets/tlm/$name"),
            File("app/src/main/assets/tlm/$name"),
        )
        return candidates.first { it.exists() }
    }

    private fun buildEngine(lex: TlmLexicon): HybridEngine {
        val cfg = Json.parseToJsonElement(assetFile("config.json").readText(Charsets.UTF_8)).jsonObject
        val direct = HashMap<String, List<String>>()
        val definitive = HashSet<String>()
        for (line in assetFile("direct_ne.tsv").readText(Charsets.UTF_8).lineSequence()) {
            val p = line.split('\t')
            if (p.size >= 2) {
                val v = p.drop(1).toMutableList()
                if (v[0].startsWith("!")) {
                    v[0] = v[0].substring(1)
                    definitive.add(p[0])
                }
                direct[p[0]] = v
            }
        }
        val keep = cfg["keep"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet()
        val keepTiers = cfg["keep_tiers"]?.jsonObject?.mapValues { (_, v) ->
            v.jsonArray.map { it.jsonPrimitive.content }.toSet()
        }.orEmpty()
        val suffixes = cfg["suffixes"]?.jsonObject?.map { (k, v) -> k to v.jsonPrimitive.content }.orEmpty()
        val join = cfg["join"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet().orEmpty()
        return HybridEngine(
            neural = StubNeural(),
            lex = lex,
            direct = direct,
            keep = keep,
            suffixes = suffixes,
            join = join,
            p = Params(),
            ctx = null,
            keepTiers = keepTiers,
        ).also { it.definitive = definitive }
    }

    private fun computePrefixFingerprint(lexTsvBytes: ByteArray): Long {
        val fp = TlmPrefixTable.Fingerprint()
        fp.add(assetFile("config.json").readBytes())
        fp.add(assetFile("vocab.json").readBytes())
        fp.add(assetFile("s2s.q8_0.gguf").readBytes())
        fp.add(lexTsvBytes)
        fp.add(assetFile("direct_ne.tsv").readBytes())
        fp.add(assetFile("freq_ne.bin").readBytes())
        return fp.value
    }

    private fun buildValidPrefixTableBytes(fingerprint: Long): ByteArray {
        val body = java.io.ByteArrayOutputStream()
        val data = java.io.DataOutputStream(body)
        data.writeLong(fingerprint)
        data.writeInt(1)
        data.writeUTF("ma")
        val row = java.io.ByteArrayOutputStream()
        val rowData = java.io.DataOutputStream(row)
        rowData.writeByte(0) // separate = false
        rowData.writeByte(1) // 1 candidate
        val wordBytes = "म".toByteArray(Charsets.UTF_8)
        rowData.writeShort(wordBytes.size)
        rowData.write(wordBytes)
        rowData.writeDouble(-0.5)
        val kindBytes = "lex".toByteArray(Charsets.UTF_8)
        rowData.writeShort(kindBytes.size)
        rowData.write(kindBytes)
        val rowBytes = row.toByteArray()
        data.writeShort(rowBytes.size)
        data.write(rowBytes)
        data.flush()
        val payload = body.toByteArray()
        val crc = CRC32().apply { update(payload) }.value.toInt()
        val out = java.io.ByteArrayOutputStream(payload.size + 4)
        out.write(payload)
        java.io.DataOutputStream(out).writeInt(crc)
        return out.toByteArray()
    }

    @Test
    fun encodeTlx1RoundTripMatchesFullLexiconAndSuggestions() {
        val tsvBytes = assetFile("lex_ne.tsv").readBytes()
        val sourceCrc = CRC32().apply { update(tsvBytes) }.value.toInt()

        val tsvStart = System.nanoTime()
        val fromTsv = TlmLexicon(tsvBytes.decodeToString())
        val tsvMs = (System.nanoTime() - tsvStart) / 1_000_000

        val encoded = fromTsv.encodeTlx1(tsvBytes.size, sourceCrc)
        assertEquals('T'.code.toByte(), encoded[0])
        assertEquals('L'.code.toByte(), encoded[1])
        assertEquals('X'.code.toByte(), encoded[2])
        assertEquals('1'.code.toByte(), encoded[3])

        val tlxStart = System.nanoTime()
        val fromTlx = TlmLexicon(encoded, tsvBytes.size, sourceCrc)
        val tlxMs = (System.nanoTime() - tlxStart) / 1_000_000

        assertEquals(fromTsv.freq, fromTlx.freq)
        assertEquals(fromTsv.full, fromTlx.full)
        assertEquals(fromTsv.nn, fromTlx.nn)
        assertEquals(fromTsv.snap, fromTlx.snap)
        assertArrayEquals(fromTsv.sortedKeys, fromTlx.sortedKeys)

        for (probe in listOf("n", "k", "m", "nm", "kt", "pr", "gr", "sm", "C", "b", "s", "t")) {
            assertEquals("completions mismatch for $probe", fromTsv.completions(probe, 8), fromTlx.completions(probe, 8))
        }

        val tsvEngine = buildEngine(fromTsv)
        val tlxEngine = buildEngine(fromTlx)
        for (word in listOf("namaste", "kathmandu", "nepal", "ghar", "pani", "sanga", "prabidhiharu", "aauchhu")) {
            for (left in listOf("", "म ", "मेरो ", "घर ")) {
                val a = tsvEngine.suggest(left, word)
                val b = tlxEngine.suggest(left, word)
                assertEquals("suggest words mismatch for $left$word", a.words, b.words)
                assertArrayEquals("suggest joins mismatch for $left$word", a.joins, b.joins)
            }
        }

        println("TlmLexiconCacheTest benchmark: entries=${fromTlx.freq.size}, tlxBytes=${encoded.size}, tsv=${tsvMs}ms, tlx=${tlxMs}ms")
    }

    @Test
    fun coldStartMissWritesAsynchronouslyAndSecondStartHitsCacheWithValidPrefixTable() {
        val tempDir = Files.createTempDirectory("tlm-cache-lifecycle").toFile()
        val cacheFile = File(File(tempDir, "tlm"), TlmLexiconCache.CACHE_FILE_NAME)
        val tsvBytes = assetFile("lex_ne.tsv").readBytes()
        val expectedFingerprint = computePrefixFingerprint(tsvBytes)
        val prefixesBytes = buildValidPrefixTableBytes(expectedFingerprint)
        val reader: (String) -> ByteArray = { name ->
            when (name) {
                "lex_ne.tsv" -> tsvBytes
                "lex_ne.tlx" -> throw FileNotFoundException(name)
                else -> throw FileNotFoundException(name)
            }
        }

        try {
            // Cold start #1: empty cache -> TSV fallback, never blocks on cache write.
            TlmLoader.notes.clear()
            val allowWriteToFinish = CountDownLatch(1)
            val writeStarted = CountDownLatch(1)
            val writeFinished = CountDownLatch(1)
            val writeCount = AtomicInteger(0)

            val (missTsvBytes, missLex) = TlmLoader.loadLexicon(
                read = reader,
                readLexiconCache = { TlmLexiconCache.read(cacheFile) },
                writeLexiconCache = { bytes ->
                    writeStarted.countDown()
                    assertTrue(allowWriteToFinish.await(15, TimeUnit.SECONDS))
                    assertTrue(TlmLexiconCache.writeAtomically(cacheFile, bytes))
                    writeCount.incrementAndGet()
                    writeFinished.countDown()
                },
            )

            // loadLexicon returned BEFORE allowWriteToFinish was released (non-blocking).
            assertTrue(
                "Expected TSV fallback note on empty cache, got: ${TlmLoader.notes}",
                TlmLoader.notes.any { "Binary lexicon unavailable" in it },
            )
            assertEquals(0, writeCount.get())
            allowWriteToFinish.countDown()
            assertTrue("Background cache write did not start", writeStarted.await(15, TimeUnit.SECONDS))
            assertTrue("Background cache write did not finish", writeFinished.await(15, TimeUnit.SECONDS))
            assertEquals(1, writeCount.get())
            assertTrue(cacheFile.isFile && cacheFile.length() > 0L)
            assertFalse(TlmLexiconCache.tempFileFor(cacheFile).exists())

            val missFingerprint = computePrefixFingerprint(missTsvBytes)
            assertNotNull(TlmPrefixTable(prefixesBytes, missFingerprint))

            // Cold start #2: populated cache -> TLX1 cache hit with empty notes and no rewrite.
            TlmLoader.notes.clear()
            val (hitTsvBytes, hitLex) = TlmLoader.loadLexicon(
                read = reader,
                readLexiconCache = { TlmLexiconCache.read(cacheFile) },
                writeLexiconCache = { throw AssertionError("writeLexiconCache must not run on cache hit") },
            )
            assertTrue("Expected empty notes on cache hit, got: ${TlmLoader.notes}", TlmLoader.notes.isEmpty())
            assertEquals(missLex.freq.size, hitLex.freq.size)
            assertArrayEquals(missLex.sortedKeys, hitLex.sortedKeys)

            val hitFingerprint = computePrefixFingerprint(hitTsvBytes)
            assertEquals(missFingerprint, hitFingerprint)
            assertNotNull(TlmPrefixTable(prefixesBytes, hitFingerprint))

            // Regression check: without readLexiconCache, loadLexicon must fall back and emit a note.
            TlmLoader.notes.clear()
            TlmLoader.loadLexicon(read = reader, readLexiconCache = null, writeLexiconCache = null)
            assertTrue(TlmLoader.notes.any { "Binary lexicon unavailable" in it })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun corruptedTruncatedAndModifiedTsvFallbackAndOverwriteCacheAtomically() {
        val tempDir = Files.createTempDirectory("tlm-cache-recovery").toFile()
        val cacheFile = File(File(tempDir, "tlm"), TlmLexiconCache.CACHE_FILE_NAME)
        val sampleTsv1 = "नमस्ते\t5000\nनेपाल\t4000\nघर\t3000\nपानी\t2500\nपनि\t2400\n".toByteArray(Charsets.UTF_8)
        val sampleTsv2 = "नमस्ते\t5000\nनेपाल\t4000\nघर\t3000\nपानी\t2500\nपनि\t2400\nकाठमाडौं\t1800\n".toByteArray(Charsets.UTF_8)

        fun readerFor(tsv: ByteArray): (String) -> ByteArray = { name ->
            if (name == "lex_ne.tsv") tsv else throw FileNotFoundException(name)
        }

        fun loadAndAwaitWrite(tsv: ByteArray): TlmLexicon {
            val done = CountDownLatch(1)
            val (_, lex) = TlmLoader.loadLexicon(
                read = readerFor(tsv),
                readLexiconCache = { TlmLexiconCache.read(cacheFile) },
                writeLexiconCache = { bytes ->
                    assertTrue(TlmLexiconCache.writeAtomically(cacheFile, bytes))
                    done.countDown()
                },
            )
            assertTrue("Timed out awaiting async cache write", done.await(10, TimeUnit.SECONDS))
            return lex
        }

        try {
            // Seed valid cache for sampleTsv1
            TlmLoader.notes.clear()
            loadAndAwaitWrite(sampleTsv1)
            val validBytes = cacheFile.readBytes()

            // Case 1: Corrupted body byte -> fallback + atomic overwrite -> next load hits cache.
            val corrupted = validBytes.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 0xFF).toByte() }
            cacheFile.writeBytes(corrupted)
            TlmLoader.notes.clear()
            loadAndAwaitWrite(sampleTsv1)
            assertTrue(TlmLoader.notes.any { "Binary lexicon unavailable" in it })

            TlmLoader.notes.clear()
            val (_, afterCorruptRecovery) = TlmLoader.loadLexicon(
                read = readerFor(sampleTsv1),
                readLexiconCache = { TlmLexiconCache.read(cacheFile) },
                writeLexiconCache = { throw AssertionError("Should hit repaired cache") },
            )
            assertTrue(TlmLoader.notes.isEmpty())
            assertEquals(5, afterCorruptRecovery.freq.size)

            // Case 2: Truncated cache file -> fallback + atomic overwrite -> next load hits cache.
            cacheFile.writeBytes(validBytes.copyOf(10))
            TlmLoader.notes.clear()
            loadAndAwaitWrite(sampleTsv1)
            assertTrue(TlmLoader.notes.any { "Binary lexicon unavailable" in it })

            TlmLoader.notes.clear()
            TlmLoader.loadLexicon(
                read = readerFor(sampleTsv1),
                readLexiconCache = { TlmLexiconCache.read(cacheFile) },
                writeLexiconCache = { throw AssertionError("Should hit repaired cache after truncation") },
            )
            assertTrue(TlmLoader.notes.isEmpty())

            // Case 3: Modified lex_ne.tsv -> source fingerprint mismatch -> fallback + overwrite -> next load hits cache.
            TlmLoader.notes.clear()
            loadAndAwaitWrite(sampleTsv2)
            assertTrue(TlmLoader.notes.any { "Binary lexicon unavailable" in it })

            TlmLoader.notes.clear()
            val (_, updatedLex) = TlmLoader.loadLexicon(
                read = readerFor(sampleTsv2),
                readLexiconCache = { TlmLexiconCache.read(cacheFile) },
                writeLexiconCache = { throw AssertionError("Should hit updated cache") },
            )
            assertTrue(TlmLoader.notes.isEmpty())
            assertEquals(6, updatedLex.freq.size)
            assertEquals(1800, updatedLex.freq["काठमाडौं"])
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun cleansUpStaleTempFilesAndTreatsIoErrorsAsNonFatal() {
        val tempDir = Files.createTempDirectory("tlm-cache-cleanup").toFile()
        val cacheFile = File(File(tempDir, "tlm"), TlmLexiconCache.CACHE_FILE_NAME)
        val staleTmp = TlmLexiconCache.tempFileFor(cacheFile)

        try {
            cacheFile.parentFile!!.mkdirs()
            cacheFile.writeBytes(byteArrayOf(1, 2, 3, 4))
            staleTmp.writeBytes(byteArrayOf(9, 9, 9))
            assertTrue(staleTmp.exists())

            val bytes = TlmLexiconCache.read(cacheFile)
            assertArrayEquals(byteArrayOf(1, 2, 3, 4), bytes)
            assertFalse("Stale temp file should be removed during read", staleTmp.exists())

            // Unwritable parent (a regular file instead of directory) must fail cleanly without throwing.
            val blockingFile = File(tempDir, "not-a-dir").apply { writeText("x") }
            val impossibleCacheFile = File(blockingFile, TlmLexiconCache.CACHE_FILE_NAME)
            assertFalse(TlmLexiconCache.writeAtomically(impossibleCacheFile, byteArrayOf(1, 2, 3)))
            assertNull(TlmLexiconCache.read(impossibleCacheFile))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
