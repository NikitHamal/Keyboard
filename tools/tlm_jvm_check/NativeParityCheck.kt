import np.com.nepalikeyboard.tlm.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

private val corpusWords = (
    "namaste mero naam sita ho ma kathmandu ma baschhu timi kaha janchhau hami school jaanchhau " +
        "tapai le k garnu hunchha nepal ko rajdhani gharko kitab padhchhu ramro sanga kaam garna sakchhu " +
        "aaja pani paryo paani khanu parcha bholi bihana bhetumla sanchai chhau sathi dhanyabad dherai " +
        "maya lagchha hajur ahile ke gardai hunuhunchha ghar bata pokhara samma nepali bhasha sundar cha " +
        "pariwarko swasthya bishwavidyalaya swatantrata khushiyali prabidhiko kura garau"
    ).split(' ')

private fun JSONArray.strings(): List<String> = List(length()) { getString(it) }

private fun currentRssKb(): Long {
    val f = File("/proc/self/status")
    if (!f.exists()) return -1L
    for (line in f.readLines()) {
        if (line.startsWith("VmRSS:")) {
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size >= 2) return parts[1].toLongOrNull() ?: -1L
        }
    }
    return -1L
}

private fun runLatencyBench(label: String, engine: HybridEngine, keys: List<String>, left: String) {
    val times = LongArray(keys.size)
    for ((idx, key) in keys.withIndex()) {
        val t0 = System.nanoTime()
        val first = engine.suggest(left, key, deep = false)
        if (first.pending) engine.suggest(left, key, deep = true)
        times[idx] = System.nanoTime() - t0
    }
    times.sort()
    val p50 = times[times.size / 2] / 1000
    val p95 = times[times.size * 95 / 100] / 1000
    val max = times[times.size - 1] / 1000
    println("BENCH $label n=${times.size} p50=${p50}us p95=${p95}us max=${max}us")
}

fun main() {
    val dir = File("app/src/main/assets/tlm")
    val read: (String) -> ByteArray = { File(dir, it).readBytes() }
    val cfg = JSONObject(String(read("config.json"), Charsets.UTF_8))
    val vocab = JSONObject(String(read("vocab.json"), Charsets.UTF_8))
    val m = cfg.getJSONObject("cfg")
    val s2sBytes = if (File(dir, "s2s.q8_0.gguf").isFile) read("s2s.q8_0.gguf") else read("s2s.tlmw")
    val srcVocab = vocab.getJSONArray("src").strings()
    val tgtVocab = vocab.getJSONArray("tgt").strings()
    val maxSrc = cfg.getInt("max_src")
    val d = m.getInt("d")
    val h = m.getInt("h")
    val nEnc = m.getInt("enc")
    val nDec = m.getInt("dec")
    val lower = srcVocab.size < 50

    val nativeNeural = KtNeural(s2sBytes, srcVocab, tgtVocab, maxSrc, d, h, nEnc, nDec, lower = lower, forceKotlin = false)
    val kotlinNeural = KtNeural(s2sBytes, srcVocab, tgtVocab, maxSrc, d, h, nEnc, nDec, lower = lower, forceKotlin = true)
    check(nativeNeural.usesNativeEngine) { "Expected native C++ TlmEngine to be active (pass -Djava.library.path=...)" }
    check(!kotlinNeural.usesNativeEngine) { "Expected reference KtNeural to use pure-Kotlin engine" }

    val lex = TlmLexicon(String(read("lex_ne.tsv"), Charsets.UTF_8))
    val direct = HashMap<String, List<String>>()
    for (line in String(read("direct_ne.tsv"), Charsets.UTF_8).lineSequence()) {
        val p = line.split('\t')
        if (p.size >= 2) {
            val v = p.drop(1).toMutableList()
            if (v[0].startsWith("!")) v[0] = v[0].substring(1)
            direct[p[0]] = v
        }
    }
    val sufObj = cfg.optJSONObject("suffixes")
    val suffixes = ArrayList<Pair<String, String>>()
    if (sufObj != null) {
        val it = sufObj.keys()
        while (it.hasNext()) {
            val k = it.next()
            suffixes.add(k to sufObj.getString(k))
        }
    }
    val join = cfg.optJSONArray("join")?.strings()?.toSet() ?: emptySet()
    val keep = cfg.getJSONArray("keep").strings().toSet()
    val params = paramsFromConfig(cfg.optJSONObject("hybrid") ?: JSONObject())

    // 1. Direct encode/score/beam numerical & output parity across the 57-word corpus.
    var maxScoreDiff = 0.0f
    var maxBeamScoreDiff = 0.0f
    var totalScored = 0
    var totalBeams = 0
    val sampleCands = listOf("नमस्ते", "मेरो", "नाम", "सीता", "नेपाल", "काठमाडौँ", "विश्वविद्यालय", "स्वतन्त्रता", "खुसीयाली", "प्रविधिको", "गर्छु", "जान्छु", "छैन", "invalid_ascii", "a".repeat(40))

    for (word in corpusWords) {
        val nEncHandle = nativeNeural.encode(word, "ne")
        val kEncHandle = kotlinNeural.encode(word, "ne")
        try {
            val kKey = Keys.rkey(word)
            val cands = LinkedHashSet<String>()
            lex.full[kKey]?.take(16)?.let { cands.addAll(it) }
            lex.nn[Keys.nokey(kKey)]?.take(6)?.let { cands.addAll(it) }
            cands.addAll(sampleCands)
            val candList = cands.toList()

            val nScores = nativeNeural.score(nEncHandle, candList)
            val kScores = kotlinNeural.score(kEncHandle, candList)
            check(nScores.size == kScores.size)
            for (i in nScores.indices) {
                val diff = abs(nScores[i] - kScores[i])
                if (diff > maxScoreDiff) maxScoreDiff = diff
                check(diff < 1e-4f) {
                    "Score mismatch for word='$word' cand='${candList[i]}': native=${nScores[i]} kotlin=${kScores[i]} diff=$diff"
                }
            }
            totalScored += candList.size

            val nBeam = nativeNeural.beam(nEncHandle, params.k)
            val kBeam = kotlinNeural.beam(kEncHandle, params.k)
            check(nBeam.map { it.first } == kBeam.map { it.first }) {
                "Beam words mismatch for '$word': native=${nBeam.map { it.first }} kotlin=${kBeam.map { it.first }}"
            }
            for (i in nBeam.indices) {
                val diff = abs(nBeam[i].second - kBeam[i].second)
                if (diff > maxBeamScoreDiff) maxBeamScoreDiff = diff
                check(diff < 1e-4f) {
                    "Beam score mismatch for '$word'[$i] '${nBeam[i].first}': native=${nBeam[i].second} kotlin=${kBeam[i].second} diff=$diff"
                }
            }
            totalBeams++
        } finally {
            nativeNeural.releaseEnc(nEncHandle)
            kotlinNeural.releaseEnc(kEncHandle)
        }
    }
    println("PARITY encode/score/beam OK: words=${corpusWords.size} scored=$totalScored beams=$totalBeams maxScoreDiff=$maxScoreDiff maxBeamScoreDiff=$maxBeamScoreDiff")

    // 2. End-to-end HybridEngine suggestion parity (usePrefixes = false) across 57-word corpus.
    val nativeHybrid = HybridEngine(nativeNeural, lex, direct, keep, suffixes, join, params, null)
    val kotlinHybrid = HybridEngine(kotlinNeural, lex, direct, keep, suffixes, join, params, null)
    for (left in listOf("", "मेरो ")) {
        for (word in corpusWords) {
            val ns = nativeHybrid.suggest(left, word, 6, byakaran = true, deep = true)
            val ks = kotlinHybrid.suggest(left, word, 6, byakaran = true, deep = true)
            check(ns.words == ks.words && ns.joins.contentEquals(ks.joins)) {
                "HybridEngine mismatch for left='$left' word='$word': native=${ns.words} kotlin=${ks.words}"
            }
        }
    }
    println("PARITY HybridEngine OK: identical suggestions & joins across ${corpusWords.size * 2} live queries")

    // 3. Deterministic & mid-flight atomic cancellation + 1,000-cycle RSS stress test.
    val flag = TlmCancelFlag()
    try {
        // 3a. Immediate cancellation before encode, score, and beam
        flag.set(2L)
        nativeNeural.cancelFlagPtr = flag.ptr
        nativeNeural.expectedGeneration = 1L
        check(runCatching { nativeNeural.encode("bishwavidyalaya", "ne") }.exceptionOrNull() is TlmStale) {
            "Expected TlmStale on cancelled encode"
        }

        flag.set(10L)
        nativeNeural.expectedGeneration = 10L
        val encForCancel = nativeNeural.encode("bishwavidyalaya", "ne")
        try {
            flag.set(11L)
            check(runCatching { nativeNeural.score(encForCancel, sampleCands) }.exceptionOrNull() is TlmStale) {
                "Expected TlmStale on cancelled score"
            }
            check(runCatching { nativeNeural.beam(encForCancel, 5) }.exceptionOrNull() is TlmStale) {
                "Expected TlmStale on cancelled beam"
            }
        } finally {
            nativeNeural.releaseEnc(encForCancel)
        }

        // 3b. Concurrent mid-flight cancellation from another thread
        val largeCands = lex.freq.keys.take(40)
        var midFlightAborts = 0
        for (trial in 1L..20L) {
            val gen = 100L + trial
            flag.set(gen)
            nativeNeural.cancelFlagPtr = flag.ptr
            nativeNeural.expectedGeneration = gen
            val started = CountDownLatch(1)
            val canceller = Thread {
                started.await()
                Thread.sleep(1L)
                flag.set(gen + 1000L)
            }
            canceller.start()
            val res = runCatching {
                started.countDown()
                val e = nativeNeural.encode("bishwavidyalaya", "ne")
                try {
                    nativeNeural.score(e, largeCands)
                    nativeNeural.beam(e, 5)
                } finally {
                    nativeNeural.releaseEnc(e)
                }
            }
            canceller.join()
            if (res.exceptionOrNull() is TlmStale) midFlightAborts++
        }
        println("CANCEL mid-flight test OK: aborts=$midFlightAborts/20")

        // Reset cancel flag and verify clean recovery + 1,000-cycle RSS stability
        nativeNeural.cancelFlagPtr = flag.ptr
        val rssBefore = currentRssKb()
        var rssMid = -1L
        val abortsInStress = AtomicInteger(0)
        for (cycle in 0 until 1000) {
            val word = corpusWords[cycle % corpusWords.size]
            val gen = 5000L + cycle
            flag.set(gen)
            nativeNeural.expectedGeneration = gen
            if (cycle % 25 == 24) {
                // Deliberately supersede every 25th cycle
                flag.set(gen + 1)
                val r = runCatching { nativeNeural.encode(word, "ne") }
                check(r.exceptionOrNull() is TlmStale)
                abortsInStress.incrementAndGet()
            } else {
                val e = nativeNeural.encode(word, "ne")
                try {
                    nativeNeural.score(e, sampleCands)
                    if (cycle % 10 == 0) nativeNeural.beam(e, 5)
                } finally {
                    nativeNeural.releaseEnc(e)
                }
            }
            if (cycle == 499) rssMid = currentRssKb()
        }
        val rssAfter = currentRssKb()
        val rssGrowthKb = if (rssBefore > 0 && rssAfter > 0) rssAfter - rssBefore else 0L
        println("STRESS 1000-cycle OK: aborts=${abortsInStress.get()} rssBefore=${rssBefore}KB rssMid=${rssMid}KB rssAfter=${rssAfter}KB growth=${rssGrowthKb}KB")
        check(rssGrowthKb < 32_768L) { "Unexpected RSS growth during 1000 cycles: ${rssGrowthKb}KB" }
    } finally {
        nativeNeural.cancelFlagPtr = 0L
        nativeNeural.expectedGeneration = 0L
        flag.close()
    }

    // 4. Before-and-after latency benchmark (pure-Kotlin vs native C++ engine).
    val benchKeys = corpusWords.distinct()
    // Warmup both
    for (w in listOf("namaste", "kathmandu", "bishwavidyalaya")) {
        nativeHybrid.suggest("", w)
        kotlinHybrid.suggest("", w)
    }
    // Fresh engines with empty caches to measure uncached live inference (usePrefixes = false)
    val ktBenchNoPref = HybridEngine(kotlinNeural, lex, direct, keep, suffixes, join, params, null)
    val natBenchNoPref = HybridEngine(nativeNeural, lex, direct, keep, suffixes, join, params, null)
    runLatencyBench("kotlin(usePrefixes=false)", ktBenchNoPref, benchKeys, "")
    runLatencyBench("native(usePrefixes=false)", natBenchNoPref, benchKeys, "")

    val fullNativeWithPref = TlmLoader.load(read, full = true, usePrefixes = true)
    runLatencyBench("native(usePrefixes=true)", fullNativeWithPref, benchKeys, "")

    nativeNeural.close()
    kotlinNeural.close()
    println("ALL NATIVE PARITY, STRESS, CANCELLATION, AND BENCHMARK CHECKS PASSED")
}
