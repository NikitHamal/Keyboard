import np.com.nepalikeyboard.tlm.*
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32

/**
 * Verifies exact parity between the compiled `TLX1` binary lexicon cache and the
 * `lex_ne.tsv` parser across all entries, tests on-device cache population/hit,
 * checksum/version/fingerprint rejection and atomic recovery inside [TlmLoader.load],
 * and prints before-and-after cold-start load timings.
 */
fun main() {
    val dir = File("app/src/main/assets/tlm")
    val tsvBytes = File(dir, "lex_ne.tsv").readBytes()
    val sourceCrc = CRC32().apply { update(tsvBytes) }.value.toInt()
    val cacheDir = Files.createTempDirectory("tlm-lex-check").toFile()
    val cacheFile = File(cacheDir, TlmLexiconCache.CACHE_FILE_NAME)

    try {
        // 1. Direct TlmLexicon construction timing & full parity check.
        val tTsv0 = System.nanoTime()
        val fromTsv = TlmLexicon(tsvBytes.decodeToString())
        val tsvMs = (System.nanoTime() - tTsv0) / 1_000_000

        val tlxBytes = fromTsv.encodeTlx1(tsvBytes.size, sourceCrc)

        val tTlx0 = System.nanoTime()
        val fromTlx = TlmLexicon(tlxBytes, tsvBytes.size, sourceCrc)
        val tlxMs = (System.nanoTime() - tTlx0) / 1_000_000

        check(fromTlx.freq.size == fromTsv.freq.size && fromTlx.freq == fromTsv.freq) {
            "freq mismatch: ${fromTlx.freq.size} vs ${fromTsv.freq.size}"
        }
        check(fromTlx.full.size == fromTsv.full.size && fromTlx.full == fromTsv.full) {
            "full mismatch: ${fromTlx.full.size} vs ${fromTsv.full.size}"
        }
        check(fromTlx.nn.size == fromTsv.nn.size && fromTlx.nn == fromTsv.nn) {
            "nn mismatch: ${fromTlx.nn.size} vs ${fromTsv.nn.size}"
        }
        check(fromTlx.snap.size == fromTsv.snap.size && fromTlx.snap == fromTsv.snap) {
            "snap mismatch: ${fromTlx.snap.size} vs ${fromTsv.snap.size}"
        }
        check(fromTlx.sortedKeys.contentEquals(fromTsv.sortedKeys)) {
            "sortedKeys mismatch: ${fromTlx.sortedKeys.size} vs ${fromTsv.sortedKeys.size}"
        }
        for (probe in listOf("n", "k", "m", "nm", "kt", "pr", "gr", "sm", "C", "b", "s", "t")) {
            check(fromTlx.completions(probe, 8) == fromTsv.completions(probe, 8)) {
                "completions mismatch for $probe"
            }
        }

        // 2. Direct TlmLexicon rejection tests: bad magic, bad checksum, truncated, bad source size/CRC.
        val badMagic = tlxBytes.copyOf().also { it[3] = '2'.code.toByte() }
        check(runCatching { TlmLexicon(badMagic, tsvBytes.size, sourceCrc) }.isFailure)

        val badBody = tlxBytes.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 0xFF).toByte() }
        check(runCatching { TlmLexicon(badBody, tsvBytes.size, sourceCrc) }.isFailure)

        val badChecksum = tlxBytes.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        check(runCatching { TlmLexicon(badChecksum, tsvBytes.size, sourceCrc) }.isFailure)

        val truncated = tlxBytes.copyOf(tlxBytes.size / 2)
        check(runCatching { TlmLexicon(truncated, tsvBytes.size, sourceCrc) }.isFailure)

        check(runCatching { TlmLexicon(tlxBytes, tsvBytes.size + 1, sourceCrc) }.isFailure)
        check(runCatching { TlmLexicon(tlxBytes, tsvBytes.size, sourceCrc xor 1) }.isFailure)

        val expectedFingerprint = TlmPrefixTable.Fingerprint().apply {
            add(File(dir, "config.json").readBytes())
            add(File(dir, "vocab.json").readBytes())
            add(File(dir, "s2s.q8_0.gguf").readBytes())
            add(tsvBytes)
            add(File(dir, "direct_ne.tsv").readBytes())
            add(File(dir, "freq_ne.bin").readBytes())
        }.value
        val bundledPrefixes = File(dir, "prefixes.bin").readBytes()
        val prefixesBytes = if (runCatching { TlmPrefixTable(bundledPrefixes, expectedFingerprint) }.isSuccess) {
            bundledPrefixes
        } else {
            val body = java.io.ByteArrayOutputStream()
            val data = java.io.DataOutputStream(body)
            data.writeLong(expectedFingerprint)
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
            java.io.ByteArrayOutputStream(payload.size + 4).apply {
                write(payload)
                java.io.DataOutputStream(this).writeInt(crc)
            }.toByteArray()
        }

        val assetReader: (String) -> ByteArray = { name ->
            when (name) {
                "lex_ne.tlx" -> throw FileNotFoundException(name)
                "prefixes.bin" -> prefixesBytes
                else -> File(dir, name).readBytes()
            }
        }

        // 3. Cold start #1 with empty cache dir -> TSV fallback + async TLX1 cache write.
        TlmLoader.notes.clear()
        val firstWriteDone = CountDownLatch(1)
        val tLoadMiss0 = System.nanoTime()
        val engMiss = TlmLoader.load(
            read = assetReader,
            full = false,
            readLexiconCache = { TlmLexiconCache.read(cacheFile) },
            writeLexiconCache = { bytes ->
                TlmLexiconCache.writeAtomically(cacheFile, bytes)
                firstWriteDone.countDown()
            },
        )
        val loadMissMs = (System.nanoTime() - tLoadMiss0) / 1_000_000
        check(engMiss.prefixes != null) { "prefixes.bin failed on empty-cache TSV fallback: ${TlmLoader.notes}" }
        check(TlmLoader.notes.any { "Binary lexicon unavailable" in it }) {
            "Expected fallback note on empty cache, got: ${TlmLoader.notes}"
        }
        check(firstWriteDone.await(30, TimeUnit.SECONDS)) { "Timed out waiting for async TLX1 cache write" }
        check(cacheFile.isFile && cacheFile.length() == tlxBytes.size.toLong()) {
            "Unexpected cached file size: ${cacheFile.length()} vs ${tlxBytes.size}"
        }
        check(!TlmLexiconCache.tempFileFor(cacheFile).exists()) { "Stale temp file left after write" }

        // 4. Cold start #2 against populated cache -> TLX1 cache hit + empty notes.
        TlmLoader.notes.clear()
        val tLoadHit0 = System.nanoTime()
        val engHit = TlmLoader.load(
            read = assetReader,
            full = false,
            readLexiconCache = { TlmLexiconCache.read(cacheFile) },
            writeLexiconCache = { error("Cache write should not run on cache hit") },
        )
        val loadHitMs = (System.nanoTime() - tLoadHit0) / 1_000_000
        check(engHit.prefixes != null) { "prefixes.bin failed on TLX cache hit: ${TlmLoader.notes}" }
        check(engHit.modelFingerprint == engMiss.modelFingerprint) { "modelFingerprint changed on cache hit" }
        check(TlmLoader.notes.isEmpty()) { "Unexpected notes on TLX cache hit: ${TlmLoader.notes}" }

        // 5. Cold start #3 with corrupted cache -> TSV fallback + atomic cache overwrite -> next start hits cache.
        cacheFile.writeBytes(badBody)
        TlmLoader.notes.clear()
        val repairWriteDone = CountDownLatch(1)
        val engCorrupt = TlmLoader.load(
            read = assetReader,
            full = false,
            readLexiconCache = { TlmLexiconCache.read(cacheFile) },
            writeLexiconCache = { bytes ->
                TlmLexiconCache.writeAtomically(cacheFile, bytes)
                repairWriteDone.countDown()
            },
        )
        check(engCorrupt.prefixes != null) { "prefixes.bin broke after corrupt cache fallback: ${TlmLoader.notes}" }
        check(engCorrupt.modelFingerprint == engHit.modelFingerprint) { "modelFingerprint changed on corrupt fallback" }
        check(TlmLoader.notes.any { "Binary lexicon unavailable" in it }) {
            "Expected fallback note on corrupt cache, got: ${TlmLoader.notes}"
        }
        check(repairWriteDone.await(30, TimeUnit.SECONDS)) { "Timed out waiting for corrupt cache repair write" }

        TlmLoader.notes.clear()
        val engRecovered = TlmLoader.load(
            read = assetReader,
            full = false,
            readLexiconCache = { TlmLexiconCache.read(cacheFile) },
            writeLexiconCache = { error("Cache write should not run after cache recovery") },
        )
        check(engRecovered.prefixes != null) { "prefixes.bin failed after cache recovery: ${TlmLoader.notes}" }
        check(TlmLoader.notes.isEmpty()) { "Unexpected notes after cache recovery: ${TlmLoader.notes}" }

        // 6. Suggestion parity between TLX cache-hit and TSV fallback engines.
        for (word in listOf("namaste", "kathmandu", "nepal", "ghar", "pani", "sanga", "prabidhiharu", "aauchhu", "taw", "mamu", "chodihaleu", "rajniti", "vhanne")) {
            for (left in listOf("", "म ", "मेरो ", "घर ")) {
                val a = engHit.suggest(left, word)
                val b = engMiss.suggest(left, word)
                val c = engCorrupt.suggest(left, word)
                check(a.words == b.words && a.joins.contentEquals(b.joins)) { "Cache-miss parity mismatch for $left$word" }
                check(a.words == c.words && a.joins.contentEquals(c.joins)) { "Corrupt fallback mismatch for $left$word" }
            }
        }
        check(altRoman("vhanne") == "bhanne") { "Expected altRoman(\"vhanne\") == \"bhanne\", got ${altRoman("vhanne")}" }
        check(altRoman("van") == "van") { "Expected altRoman(\"van\") == \"van\", got ${altRoman("van")}" }
        check("taw" in engHit.definitive && engHit.candidates("taw", n = 4).firstOrNull() == "त") { "taw lock check failed" }
        check("मामु" in engHit.candidates("mamu", n = 8)) { "mamu candidate check failed" }
        check("छोडिहाल्यौ" in engHit.candidates("chodihaleu", n = 8)) { "chodihaleu candidate check failed" }
        check("राजनीति" in engHit.candidates("rajniti", n = 8)) { "rajniti candidate check failed" }

        println(
            "LexiconCheck passed: ${fromTlx.freq.size} words, ${fromTlx.full.size} full, " +
                "${fromTlx.nn.size} nn, ${fromTlx.snap.size} snap, ${tlxBytes.size} bytes | " +
                "TlmLexicon tsv=${tsvMs}ms tlx=${tlxMs}ms | " +
                "TlmLoader.load(full=false) tsv_miss=${loadMissMs}ms tlx_hit=${loadHitMs}ms",
        )
    } finally {
        cacheDir.deleteRecursively()
    }
}
