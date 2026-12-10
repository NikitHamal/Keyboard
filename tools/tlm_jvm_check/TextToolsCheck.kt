import np.com.nepalikeyboard.tlm.TextTools
import java.io.File

/** Runs the shared text-tools vectors through the Kotlin engine; exits 1 on any mismatch. */
fun main(args: Array<String>) {
    val dir = (args.firstOrNull() ?: "app/src/main/assets/tlm") + "/"
    val freq = HashMap<String, Int>()
    File(dir + "lex_ne.tsv").forEachLine { l -> val p = l.split('\t'); if (p.size >= 2) p[1].toIntOrNull()?.let { freq[p[0]] = it } }
    val t0 = System.nanoTime()
    val tt = TextTools(File(dir + "texttools.json").readText(), freq)
    println("init ms = ${(System.nanoTime() - t0) / 1_000_000}")
    @Suppress("UNCHECKED_CAST")
    val cases = (np.com.nepalikeyboard.tlm.MiniJsonAccess.parse(File(args.getOrElse(1) { "tools/tlm_jvm_check/texttools_vectors.json" }).readText()) as Map<String, Any?>)["cases"] as List<Map<String, String>>
    var bad = 0
    val a = System.nanoTime()
    for (c in cases) {
        val input = c.getValue("in")
        val got = when (c["tool"]) { "fix" -> tt.fix(input); "formal" -> tt.formal(input); else -> tt.summary(input) }
        if (got != c["out"]) { bad++; if (bad <= 10) println("MISMATCH ${c["tool"]}\n  in : $input\n  exp: ${c["out"]}\n  got: $got") }
    }
    println("cases ${cases.size}, mismatches $bad, avg ${(System.nanoTime() - a) / cases.size / 1000} us/case")
    if (bad > 0) kotlin.system.exitProcess(1)
}
