import np.com.nepalikeyboard.tlm.*
import java.io.File
import java.util.zip.CRC32

/**
 * Compiles `app/src/main/assets/tlm/lex_ne.tsv` into the versioned `TLX1` binary index
 * (`app/src/main/assets/tlm/lex_ne.tlx`) and verifies full round-trip parity before writing.
 */
fun main(args: Array<String>) {
    val dir = File("app/src/main/assets/tlm")
    val srcFile = args.getOrNull(0)?.let(::File) ?: File(dir, "lex_ne.tsv")
    val dstFile = args.getOrNull(1)?.let(::File) ?: File(dir, "lex_ne.tlx")

    val raw = srcFile.readBytes()
    val text = raw.decodeToString()
    val sourceCrc = CRC32().apply { update(raw) }.value.toInt()

    val reference = TlmLexicon(text)
    val encoded = reference.encodeTlx1(raw.size, sourceCrc)

    // Full round-trip verification against the reference TSV parser before saving.
    val decoded = TlmLexicon(encoded, raw.size, sourceCrc)
    check(decoded.freq == reference.freq) { "freq mismatch" }
    check(decoded.full == reference.full) { "full mismatch" }
    check(decoded.nn == reference.nn) { "nn mismatch" }
    check(decoded.snap == reference.snap) { "snap mismatch" }
    check(decoded.sortedKeys.contentEquals(reference.sortedKeys)) { "sortedKeys mismatch" }

    dstFile.writeBytes(encoded)
    println(
        "Generated ${dstFile.path}: ${reference.freq.size} words, ${reference.full.size} full, " +
            "${reference.nn.size} nn, ${reference.snap.size} snap, ${encoded.size} bytes",
    )
}
