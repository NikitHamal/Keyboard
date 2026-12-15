import np.com.nepalikeyboard.tlm.*
import java.io.File
import org.json.JSONObject

/** Replay every prefix, using the previous accepted suggestion as the next word's context. */
fun main(args: Array<String>) {
    val sentences = JSONObject(File(args[0]).readText()).getJSONArray("ne_sentences")
    val engine = TlmLoader.load({ File("app/src/main/assets/tlm", it).readBytes() })
    val output = StringBuilder()
    val times = ArrayList<Long>()
    val word = Regex("[A-Za-z]+(?:'[A-Za-z]+)*")
    for (i in 0 until sentences.length()) {
        var left = ""
        for (match in word.findAll(sentences.getJSONObject(i).getString("roman"))) {
            val roman = match.value
            for (j in 1..roman.length) {
                val prefix = roman.take(j)
                val start = System.nanoTime()
                val first = engine.suggest(left, prefix, deep = false)
                val s = if (first.pending) engine.suggest(left, prefix, deep = true) else first
                times.add(System.nanoTime() - start)
                output.appendLine("$left\t$prefix\t${s.words}\t${s.joins.toList()}")
                if (j == roman.length) {
                    val literal = engine.keepsLatin(roman)
                    if (!literal && s.joins.firstOrNull() == true && left.endsWith(' ')) left = left.dropLast(1)
                    left += (if (literal) roman else s.words.firstOrNull() ?: roman) + " "
                }
            }
        }
    }
    times.sort()
    println("sentences=${sentences.length()} n=${times.size} mean=${times.average().toInt()/1000}us p50=${times[times.size/2]/1000}us p95=${times[times.size*95/100]/1000}us p99=${times[times.size*99/100]/1000}us hash=${output.toString().hashCode()}")
    if (args.size > 1) File(args[1]).writeText(output.toString())
}
