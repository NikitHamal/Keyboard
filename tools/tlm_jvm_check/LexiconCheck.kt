import np.com.nepalikeyboard.tlm.*
import java.io.File
import java.io.FileNotFoundException
import java.util.zip.CRC32

/**
 * Verifies exact parity between the pre-compiled `lex_ne.tlx` binary lexicon index and the
 * `lex_ne.tsv` parser across all 147,014 entries, tests checksum/version/fingerprint rejection
 * and fallback behavior inside [TlmLoader.load], and prints cold-start load timings.
 */
fun main() {
    val dir = File("app/src/main/assets/tlm")
    val tsvBytes = File(dir, "lex_ne.tsv").readBytes()
    val tlxBytes = File(dir, "lex_ne.tlx").readBytes()
    val sourceCrc = CRC32().apply { update(tsvBytes) }.value.toInt()

    // 1. Direct TlmLexicon construction timing & full parity check.
    val tTsv0 = System.nanoTime()
    val fromTsv = TlmLexicon(tsvBytes.decodeToString())
    val tsvMs = (System.nanoTime() - tTsv0) / 1_000_000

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

    // 2. Direct TlmLexicon rejection tests: bad magic, bad checksum, bad source size/CRC.
    val badMagic = tlxBytes.copyOf().also { it[3] = '2'.code.toByte() }
    check(runCatching { TlmLexicon(badMagic, tsvBytes.size, sourceCrc) }.isFailure)

    val badBody = tlxBytes.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 0xFF).toByte() }
    check(runCatching { TlmLexicon(badBody, tsvBytes.size, sourceCrc) }.isFailure)

    val badChecksum = tlxBytes.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
    check(runCatching { TlmLexicon(badChecksum, tsvBytes.size, sourceCrc) }.isFailure)

    check(runCatching { TlmLexicon(tlxBytes, tsvBytes.size + 1, sourceCrc) }.isFailure)
    check(runCatching { TlmLexicon(tlxBytes, tsvBytes.size, sourceCrc xor 1) }.isFailure)

    // 3. TlmLoader.load() with valid lex_ne.tlx.
    TlmLoader.notes.clear()
    val tLoadTlx0 = System.nanoTime()
    val engTlx = TlmLoader.load({ File(dir, it).readBytes() }, full = false)
    val loadTlxMs = (System.nanoTime() - tLoadTlx0) / 1_000_000
    check(engTlx.prefixes != null) { "prefixes.bin failed on TLX path: ${TlmLoader.notes}" }
    check(TlmLoader.notes.isEmpty()) { "Unexpected notes on TLX path: ${TlmLoader.notes}" }

    // 4. TlmLoader.load() with corrupt lex_ne.tlx -> clean fallback to lex_ne.tsv + valid prefixes.bin.
    TlmLoader.notes.clear()
    val tLoadCorrupt0 = System.nanoTime()
    val engCorrupt = TlmLoader.load(
        { name -> if (name == "lex_ne.tlx") badBody else File(dir, name).readBytes() },
        full = false,
    )
    val loadCorruptMs = (System.nanoTime() - tLoadCorrupt0) / 1_000_000
    check(engCorrupt.prefixes != null) { "prefixes.bin broke after corrupt TLX fallback: ${TlmLoader.notes}" }
    check(engCorrupt.modelFingerprint == engTlx.modelFingerprint) { "modelFingerprint changed on fallback" }
    check(TlmLoader.notes.any { "Binary lexicon unavailable" in it }) {
        "Expected fallback note in TlmLoader.notes, got: ${TlmLoader.notes}"
    }

    // 5. TlmLoader.load() with missing lex_ne.tlx -> clean fallback to lex_ne.tsv + valid prefixes.bin.
    TlmLoader.notes.clear()
    val engMissing = TlmLoader.load(
        { name -> if (name == "lex_ne.tlx") throw FileNotFoundException(name) else File(dir, name).readBytes() },
        full = false,
    )
    check(engMissing.prefixes != null) { "prefixes.bin broke after missing TLX fallback: ${TlmLoader.notes}" }
    check(engMissing.modelFingerprint == engTlx.modelFingerprint) { "modelFingerprint changed on missing TLX" }
    check(TlmLoader.notes.any { "Binary lexicon unavailable" in it }) {
        "Expected fallback note for missing TLX, got: ${TlmLoader.notes}"
    }

    // 6. Suggestion parity between TLX and TSV fallback engines.
    for (word in listOf("namaste", "kathmandu", "nepal", "ghar", "pani", "sanga", "prabidhiharu", "aauchhu")) {
        for (left in listOf("", "म ", "मेरो ", "घर ")) {
            val a = engTlx.suggest(left, word)
            val b = engCorrupt.suggest(left, word)
            val c = engMissing.suggest(left, word)
            check(a.words == b.words && a.joins.contentEquals(b.joins)) { "Corrupt fallback mismatch for $left$word" }
            check(a.words == c.words && a.joins.contentEquals(c.joins)) { "Missing fallback mismatch for $left$word" }
        }
    }

    println(
        "LexiconCheck passed: ${fromTlx.freq.size} words, ${fromTlx.full.size} full, " +
            "${fromTlx.nn.size} nn, ${fromTlx.snap.size} snap | " +
            "TlmLexicon tsv=${tsvMs}ms tlx=${tlxMs}ms | " +
            "TlmLoader.load(full=false) tlx=${loadTlxMs}ms fallback=${loadCorruptMs}ms",
    )
}
