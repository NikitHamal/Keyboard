package np.com.nepalikeyboard.tlm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32

class MappedTlmLexiconTest {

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

    private fun buildEngine(lex: TlmLexiconLookup): HybridEngine {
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

    private fun buildValidPrefixTableBytes(fingerprint: Long): ByteArray {
        val body = java.io.ByteArrayOutputStream()
        val data = java.io.DataOutputStream(body)
        data.writeLong(fingerprint)
        data.writeInt(1)
        data.writeUTF("ma")
        val row = java.io.ByteArrayOutputStream()
        val rowData = java.io.DataOutputStream(row)
        rowData.writeByte(0)
        rowData.writeByte(1)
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
    fun tlx2V2MmapParityWithTlmLexiconTextToolsAndEngine() {
        val tsvBytes = assetFile("lex_ne.tsv").readBytes()
        val sourceCrc = CRC32().apply { update(tsvBytes) }.value.toInt()
        val tempDir = Files.createTempDirectory("tlx2-v2-parity").toFile()
        try {
            val rt = Runtime.getRuntime()
            System.gc()
            val heapBeforeTsv = rt.totalMemory() - rt.freeMemory()
            val tsvStart = System.nanoTime()
            val fromTsv = TlmLexicon(tsvBytes.decodeToString())
            val tsvMs = (System.nanoTime() - tsvStart) / 1_000_000.0
            System.gc()
            val heapAfterTsv = rt.totalMemory() - rt.freeMemory()

            val tlx1Bytes = fromTsv.encodeTlx1(tsvBytes.size, sourceCrc)
            val tlx1Start = System.nanoTime()
            val fromTlx1 = TlmLexicon(tlx1Bytes, tsvBytes.size, sourceCrc)
            val tlx1Ms = (System.nanoTime() - tlx1Start) / 1_000_000.0
            assertEquals(fromTsv.wordCount, fromTlx1.wordCount)

            val tlx2Bytes = Tlx2Format.encode(fromTsv)
            assertTrue(Tlx2Format.isTlx2V2(tlx2Bytes))
            val tlx2File = File(tempDir, TlmLexiconCache.CACHE_FILE_NAME_V2)
            tlx2File.writeBytes(tlx2Bytes)

            System.gc()
            val heapBeforeMmap = rt.totalMemory() - rt.freeMemory()
            val mmapStart = System.nanoTime()
            val mapped = MappedTlmLexicon.openMmap(tlx2File)
            val mmapUs = (System.nanoTime() - mmapStart) / 1_000.0
            System.gc()
            val heapAfterMmap = rt.totalMemory() - rt.freeMemory()

            assertEquals(fromTsv.wordCount, mapped.wordCount)

            // Verify frequency, fullWords, nnWords, snapWord, completions parity
            val sampleWords = listOf(
                "नमस्ते", "जान्छु", "तपाईं", "नेपाल", "घर", "पानी", "पनि", "काठमाडौं",
                "असम्भवशब्द", "बिकास", "विकास", "मान्छे", "हुन्छ", "गर्छु", "सङ्ग", "संग",
            )
            for (word in sampleWords) {
                assertEquals("freq mismatch for $word", fromTsv.frequency(word), mapped.frequency(word))
                val dk = Keys.dkey(word)
                assertEquals("fullWords mismatch for $dk", fromTsv.fullWords(dk, 16), mapped.fullWords(dk, 16))
                val nk = Keys.nokey(dk)
                assertEquals("nnWords mismatch for $nk", fromTsv.nnWords(nk, 6), mapped.nnWords(nk, 6))
                val hk = Keys.hdkey(word)
                assertEquals("snapWord mismatch for $hk", fromTsv.snapWord(hk), mapped.snapWord(hk))
            }
            for (probe in listOf("n", "k", "m", "nm", "kt", "pr", "gr", "sm", "C", "b", "s", "t")) {
                assertEquals("completions mismatch for $probe", fromTsv.completions(probe, 8), mapped.completions(probe, 8))
            }

            // Verify HybridEngine suggest parity
            val tsvEngine = buildEngine(fromTsv)
            val mappedEngine = buildEngine(mapped)
            for (word in listOf("namaste", "kathmandu", "nepal", "ghar", "pani", "sanga", "prabidhiharu", "aauchhu")) {
                for (left in listOf("", "म ", "मेरो ", "घर ")) {
                    val a = tsvEngine.suggest(left, word)
                    val b = mappedEngine.suggest(left, word)
                    assertEquals("suggest words mismatch for $left$word", a.words, b.words)
                    assertArrayEquals("suggest joins mismatch for $left$word", a.joins, b.joins)
                }
            }

            // Verify TextTools parity (mapped lookup vs eager HashMap)
            val rulesJson = assetFile("texttools.json").readText(Charsets.UTF_8)
            val toolsHeap = TextTools(rulesJson, fromTsv.freq)
            val toolsMapped = TextTools(rulesJson, mapped)
            for (sentence in listOf(
                "म घर जान्छु ।",
                "नेपाल को राजधानी काठमाडौ हो ।",
                "तिमिले राम्रो काम गर्यौ ।",
                "उनि हरु बजार गए ।",
            )) {
                assertEquals("TextTools.fix mismatch for $sentence", toolsHeap.fix(sentence), toolsMapped.fix(sentence))
            }

            // Optional cross-platform byte-exact parity check against ios/Scripts/pack_tlx2.py
            val iosTlx = File("/tmp/test_ios_lex_ne.tlx")
            if (iosTlx.isFile) {
                val iosBytes = iosTlx.readBytes()
                assertEquals("Android TLX2 size must match iOS pack_tlx2.py", iosBytes.size, tlx2Bytes.size)
                assertArrayEquals("Android TLX2 bytes must match iOS pack_tlx2.py byte-for-byte", iosBytes, tlx2Bytes)
                println("TLX2_IOS_PARITY_EXACT bytes=${tlx2Bytes.size}")
            }

            println(
                "TLX2_BENCHMARK entries=${mapped.wordCount} tlx2Bytes=${tlx2Bytes.size} " +
                    "tsvMs=${"%.2f".format(tsvMs)} tlx1Ms=${"%.2f".format(tlx1Ms)} mmapMs=${"%.3f".format(mmapUs / 1000.0)} " +
                    "tsvHeapMB=${"%.2f".format((heapAfterTsv - heapBeforeTsv) / (1024.0 * 1024.0))} " +
                    "mmapHeapKB=${"%.1f".format((heapAfterMmap - heapBeforeMmap) / 1024.0)}"
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun tlx2V2HeaderCrc32AndBoundsRejection() {
        val sample = TlmLexicon("नमस्ते\t5000\nनेपाल\t4000\nघर\t3000\nपानी\t2500\n")
        val valid = Tlx2Format.encode(sample)
        val ok = MappedTlmLexicon(ByteBuffer.wrap(valid))
        assertEquals(4, ok.wordCount)

        fun assertRejects(label: String, bytes: ByteArray) {
            try {
                MappedTlmLexicon(ByteBuffer.wrap(bytes))
                fail("Expected MappedTlmLexicon to reject $label")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }

        // Bad magic
        assertRejects("bad magic", valid.copyOf().apply { this[3] = '1'.code.toByte() })
        // Bad header CRC32
        assertRejects("bad header CRC32", valid.copyOf().apply { this[Tlx2Format.HEADER_CRC_OFF] = (this[Tlx2Format.HEADER_CRC_OFF].toInt() xor 0x01).toByte() })
        // Corrupt header body
        assertRejects("corrupt header body", valid.copyOf().apply { this[0x10] = (this[0x10].toInt() xor 0x01).toByte() })
        // Truncated file
        assertRejects("truncated file", valid.copyOf(valid.size - 8))
        // Too small for header
        assertRejects("too small", valid.copyOf(64))
    }

    @Test
    fun bundleStampWarmStartOpensMmapWithoutReadingTsv() {
        val tempDir = Files.createTempDirectory("tlx2-warm-start").toFile()
        val cacheFile = File(File(tempDir, "tlm"), TlmLexiconCache.CACHE_FILE_NAME_V2)
        val sampleTsv = "नमस्ते\t5000\nनेपाल\t4000\nघर\t3000\nपानी\t2500\nपनि\t2400\n".toByteArray(Charsets.UTF_8)
        val prefixesBytes = buildValidPrefixTableBytes(123456789L)
        try {
            // Cold start #1: cache absent -> reads TSV and writes TLX2 v2 + stamp asynchronously
            val writeDone = CountDownLatch(1)
            TlmLoader.notes.clear()
            val (tsv1, lex1) = TlmLoader.loadLexiconLookup(
                read = { name ->
                    if (name == "lex_ne.tsv") sampleTsv else throw FileNotFoundException(name)
                },
                lexiconCacheFile = cacheFile,
                bundleStamp = "100:1.0.0",
                writeLexiconCache = { bytes ->
                    assertTrue(TlmLexiconCache.writeAtomically(cacheFile, bytes, "100:1.0.0"))
                    writeDone.countDown()
                },
            )
            assertNotNull(tsv1)
            assertTrue(lex1 is TlmLexicon)
            assertTrue("TLX2 background write did not complete", writeDone.await(15, TimeUnit.SECONDS))
            assertTrue(cacheFile.isFile)

            // Cold start #2: warm cache + matching bundleStamp -> mmap hit, NEVER reads lex_ne.tsv!
            TlmLoader.notes.clear()
            val (tsv2, lex2) = TlmLoader.loadLexiconLookup(
                read = { name ->
                    if (name == "lex_ne.tsv") {
                        fail("lex_ne.tsv must NEVER be read on warm TLX2 v2 cache hit with bundleStamp")
                    }
                    throw FileNotFoundException(name)
                },
                lexiconCacheFile = cacheFile,
                bundleStamp = "100:1.0.0",
                writeLexiconCache = { fail("writeLexiconCache must not run on warm TLX2 v2 hit") },
            )
            assertEquals(null, tsv2)
            assertTrue("Expected MappedTlmLexicon on warm start, got ${lex2.javaClass.simpleName}", lex2 is MappedTlmLexicon)
            assertTrue("Expected empty notes on warm start, got ${TlmLoader.notes}", TlmLoader.notes.isEmpty())
            assertEquals(5000, lex2.frequency("नमस्ते"))

            // Prefix table loads in fast mode (verifyChecksum = false, expectedFingerprint = null)
            val prefixTable = TlmPrefixTable(prefixesBytes, expectedFingerprint = null, verifyChecksum = false)
            assertEquals(123456789L, prefixTable.fingerprint)
            assertNotNull(prefixTable.lookup("ma", false))

            // Cold start #3: app updated (new bundleStamp) -> cache invalidated, TSV re-read & rebuilt
            val rebuildDone = CountDownLatch(1)
            TlmLoader.notes.clear()
            val (tsv3, lex3) = TlmLoader.loadLexiconLookup(
                read = { name ->
                    if (name == "lex_ne.tsv") sampleTsv else throw FileNotFoundException(name)
                },
                lexiconCacheFile = cacheFile,
                bundleStamp = "101:1.0.1",
                writeLexiconCache = { bytes ->
                    assertTrue(TlmLexiconCache.writeAtomically(cacheFile, bytes, "101:1.0.1"))
                    rebuildDone.countDown()
                },
            )
            assertNotNull(tsv3)
            assertTrue(lex3 is TlmLexicon)
            assertTrue("TLX2 rebuild write did not complete", rebuildDone.await(15, TimeUnit.SECONDS))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
