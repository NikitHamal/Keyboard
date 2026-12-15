import np.com.nepalikeyboard.tlm.*
import java.io.File

private val words = ("namaste mero naam sita ho ma kathmandu ma baschhu timi kaha janchhau hami school jaanchhau " +
    "tapai le k garnu hunchha nepal ko rajdhani gharko kitab padhchhu ramro sanga kaam garna sakchhu " +
    "aaja pani paryo paani khanu parcha bholi bihana bhetumla sanchai chhau sathi dhanyabad dherai " +
    "maya lagchha hajur ahile ke gardai hunuhunchha ghar bata pokhara samma nepali bhasha sundar cha " +
    "pariwarko swasthya bishwavidyalaya swatantrata khushiyali prabidhiko kura garau").split(' ')

fun main(args: Array<String>) {
    val dir = File("app/src/main/assets/tlm")
    val engine = TlmLoader.load({ File(dir, it).readBytes() })
    check(engine.prefixes != null) { TlmLoader.notes }
    val keys = words.flatMap { w -> (1..w.length).map { w.take(it) } }.distinct()
    fun run(name: String, left: String) {
        val times = ArrayList<Long>()
        val out = StringBuilder()
        for (key in keys) {
            val start = System.nanoTime()
            val first = engine.suggest(left, key, deep = false)
            val s = if (first.pending) engine.suggest(left, key, deep = true) else first
            times.add(System.nanoTime() - start)
            out.appendLine("$key\t${s.words}\t${s.joins.toList()}")
        }
        times.sort()
        println("$name n=${times.size} mean=${times.average().toInt()/1000}us p50=${times[times.size/2]/1000}us p95=${times[times.size*95/100]/1000}us hash=${out.toString().hashCode()}")
        if (args.isNotEmpty()) File("${args[0]}-$name.txt").writeText(out.toString())
    }
    for (r in listOf("sundari", "phalful", "barsaat", "pradesh", "sahakari", "sarkar", "bhasa", "jana", "lalitpur", "janakpur")) engine.suggest("तिमी ", r)
    run("initial", "")
    run("context", "मेरो ")
    run("edit", "मेरो ")
}
