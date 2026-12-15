import np.com.nepalikeyboard.tlm.*
import java.io.File

fun main() {
    val dir = File("app/src/main/assets/tlm")
    val engine = TlmLoader.load({ File(dir, it).readBytes() })
    check(engine.prefixes != null) { TlmLoader.notes }
    val data = File(dir, "prefixes.bin").readBytes()
    check(runCatching { TlmPrefixTable(data, engine.modelFingerprint + 1) }.isFailure)
    data[data.lastIndex] = (data.last().toInt() xor 1).toByte()
    check(runCatching { TlmPrefixTable(data, engine.modelFingerprint) }.isFailure)
    check(engine.transliterate("ghar ko") == "घरको")
    check(engine.suggest("घर ", "ko").joins.first())
    for (sep in listOf("\n", "\r", "\r\n", "\t", "  ", "\u00a0", "\u2028")) {
        val source = "ghar${sep}ko"
        val segments = engine.analyze(source)
        check(segments.joinToString("") { it.src } == source)
        check(segments.joinToString("") { it.out } == "घर${sep}को") { segments }
        check(engine.suggest("घर$sep", "ko").joins.none { it })
    }
    val literal = "HtTpS://abc.io/123 WWW.abc.org @नेपाली42 #नेपाली123 me+1@abc.com"
    check(engine.transliterate("'ghar' $literal") == "'घर' $literal")
    check(engine.transliterate("ghar .") == "घर ।")
    check(engine.transliterate("ghar\n.") == "घर\n.")
    // The first engine has the table. The second deliberately loads a corrupt one and must
    // still produce identical ordered chips and join decisions via live inference.
    val live = TlmLoader.load({ if (it == "prefixes.bin") data else File(dir, it).readBytes() })
    check(live.prefixes == null)
    for (word in listOf("ghar", "pani", "sanga", "nepal", "ma", "ko", "aauchhu", "yeha", "kathmandubata", "vayena")) {
        for (left in listOf("म ", "", "घर ", "हामी ", "तातो ", "तपाईं ")) {
            val actual = engine.suggest(left, word)
            val expected = live.suggest(left, word)
            check(actual.words == expected.words && actual.joins.contentEquals(expected.joins)) { "$left$word" }
        }
    }
    // A superseded request must leave no partial ranking or stale callback behind.
    val unseen = "prabidhiharu"
    check(engine.prefixes?.lookup(unseen, true) == null)
    var checks = 0
    val cancelled = runCatching { engine.suggest("मेरो ", unseen, stale = { ++checks >= 2 }) }
    check(cancelled.exceptionOrNull() is TlmStale)
    val retried = engine.suggest("मेरो ", unseen)
    val reference = live.suggest("मेरो ", unseen)
    check(retried.words.isNotEmpty() && retried.words == reference.words && retried.joins.contentEquals(reference.joins))
    println("Table fallback, live rankings, cancellation and text boundary checks passed")
}
