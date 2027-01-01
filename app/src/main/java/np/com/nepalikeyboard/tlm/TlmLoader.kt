package np.com.nepalikeyboard.tlm

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32

/**
 * Builds the on-device TinyLM [HybridEngine] from `assets/tlm/`:
 *
 *  * `s2s.q8_0.gguf` - v8 Compact character transducer (GGUF v3 Q8_0) for `TlmNet.kt`
 *  * `ctx.q8_0.gguf` + `ctx_vocab.txt` - stage 2 sentence-context scorer (GGUF v3 Q8_0; homophones, म/मा, पनि/पानी ...)
 *  * `lex_ne.tlx` - pre-compiled binary lexicon index (falls back to `lex_ne.tsv` if missing or invalid)
 *  * `direct_ne.tsv` - slang / direct table
 *  * `prefixes.bin` - optional precomputed first-word and sentence rankings for common prefixes
 *
 * Call [load] once per process from a background thread.
 */
object TlmLoader {

    private fun ((String) -> ByteArray).text(name: String): String = String(this(name), Charsets.UTF_8)

    private fun JSONArray.strings(): List<String> = List(length()) { getString(it) }

    internal fun parseKeepTiers(cfg: JSONObject): Map<String, Set<String>> {
        val tiersObj = cfg.optJSONObject("keep_tiers") ?: return emptyMap()
        val out = HashMap<String, Set<String>>()
        val keys = tiersObj.keys()
        while (keys.hasNext()) {
            val tier = keys.next()
            val arr = tiersObj.optJSONArray(tier) ?: continue
            out[tier] = arr.strings().toSet()
        }
        return out
    }

    private fun <T> Future<T>.await(): T = try {
        get()
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    }

    internal var cacheWriteExecutor: (Runnable) -> Unit = { task ->
        Thread(task, "tlm-lex-cache").apply { isDaemon = true }.start()
    }

    private fun scheduleLexiconCacheWrite(
        lex: TlmLexicon,
        sourceSize: Int,
        sourceCrc32: Int,
        writeLexiconCache: (ByteArray) -> Unit,
    ) {
        try {
            cacheWriteExecutor(
                Runnable {
                    try {
                        val encoded = lex.encodeTlx1(sourceSize, sourceCrc32)
                        writeLexiconCache(encoded)
                    } catch (error: Throwable) {
                        notes.add("Binary lexicon cache write failed: $error")
                    }
                },
            )
        } catch (error: Throwable) {
            notes.add("Binary lexicon cache scheduling failed: $error")
        }
    }

    private fun scheduleLexiconTlx2CacheWrite(
        lex: TlmLexicon,
        writeLexiconCache: (ByteArray) -> Unit,
    ) {
        try {
            cacheWriteExecutor(
                Runnable {
                    try {
                        val encoded = Tlx2Format.encode(lex)
                        writeLexiconCache(encoded)
                    } catch (error: Throwable) {
                        notes.add("Binary TLX2 lexicon cache write failed: $error")
                    }
                },
            )
        } catch (error: Throwable) {
            notes.add("Binary TLX2 lexicon cache scheduling failed: $error")
        }
    }

    private fun scheduleLexiconTlx2CacheWrite(
        lex: TlmLexicon,
        cacheFile: File,
        bundleStamp: String?,
    ) {
        scheduleLexiconTlx2CacheWrite(lex) { encoded ->
            TlmLexiconCache.writeAtomically(cacheFile, encoded, stamp = bundleStamp)
        }
    }

    internal data class LexiconLoadOutcome(
        val tsvBytes: ByteArray?,
        val lexicon: TlmLexiconLookup,
    )

    internal fun loadLexiconLookup(
        read: (String) -> ByteArray,
        readLexiconCache: (() -> ByteArray?)? = null,
        writeLexiconCache: ((ByteArray) -> Unit)? = null,
        lexiconCacheFile: File? = null,
        bundleStamp: String? = null,
    ): LexiconLoadOutcome {
        // Fast path 1: zero-copy mmap of on-device TLX2 v2 cache validated by bundleStamp + O(1) header CRC32.
        // Never opens or scans lex_ne.tsv (4.06 MB) and allocates zero heap word/bucket objects.
        if (lexiconCacheFile != null) {
            val mapped = TlmLexiconCache.openMapped(lexiconCacheFile, expectedStamp = bundleStamp)
            if (mapped != null) {
                return LexiconLoadOutcome(tsvBytes = null, lexicon = mapped)
            }
        }

        // Fast path 2: byte-array cache hook returning canonical TLX2 v2 bytes.
        var cacheError: Exception? = null
        var cachedBytes: ByteArray? = null
        if (readLexiconCache != null) {
            try {
                cachedBytes = readLexiconCache()
                if (cachedBytes != null && Tlx2Format.isTlx2V2(cachedBytes)) {
                    return LexiconLoadOutcome(tsvBytes = null, lexicon = MappedTlmLexicon.fromBytes(cachedBytes))
                }
            } catch (error: Exception) {
                cacheError = error
                cachedBytes = null
            }
        }

        // Fast path 3: bundled lex_ne.tlx2 (if present in assets) without touching lex_ne.tsv.
        if (bundleStamp != null) {
            try {
                val bundledTlx2 = read("lex_ne.tlx2")
                if (Tlx2Format.isTlx2V2(bundledTlx2)) {
                    return LexiconLoadOutcome(tsvBytes = null, lexicon = MappedTlmLexicon.fromBytes(bundledTlx2))
                }
            } catch (_: Exception) {
                // Bundled lex_ne.tlx2 is optional; fall through to TSV/cache build.
            }
        }

        // Fallback: read lex_ne.tsv once.
        val tsvBytes = read("lex_ne.tsv")
        val sourceCrc = if (cachedBytes != null || writeLexiconCache != null || lexiconCacheFile == null) {
            CRC32().apply { update(tsvBytes) }.value.toInt()
        } else {
            0
        }

        if (cachedBytes != null) {
            try {
                return LexiconLoadOutcome(tsvBytes, TlmLexicon(cachedBytes, tsvBytes.size, sourceCrc))
            } catch (error: Exception) {
                cacheError = error
            }
        }
        if (lexiconCacheFile == null) {
            try {
                val bundled = read("lex_ne.tlx")
                if (Tlx2Format.isTlx2V2(bundled)) {
                    return LexiconLoadOutcome(tsvBytes, MappedTlmLexicon.fromBytes(bundled))
                }
                return LexiconLoadOutcome(tsvBytes, TlmLexicon(bundled, tsvBytes.size, sourceCrc))
            } catch (error: Exception) {
                val reason = cacheError ?: error
                notes.add("Binary lexicon unavailable, using TSV fallback: $reason")
            }
        } else {
            notes.add("Binary lexicon unavailable, using TSV fallback: ${cacheError ?: "cache miss"}")
        }

        val lex = TlmLexicon(tsvBytes.decodeToString())
        if (lexiconCacheFile != null) {
            if (writeLexiconCache != null) {
                scheduleLexiconTlx2CacheWrite(lex, writeLexiconCache)
            } else {
                scheduleLexiconTlx2CacheWrite(lex, lexiconCacheFile, bundleStamp)
            }
        } else if (writeLexiconCache != null) {
            scheduleLexiconCacheWrite(lex, tsvBytes.size, sourceCrc, writeLexiconCache)
        }
        return LexiconLoadOutcome(tsvBytes, lex)
    }

    internal fun loadLexicon(
        read: (String) -> ByteArray,
        readLexiconCache: (() -> ByteArray?)? = null,
        writeLexiconCache: ((ByteArray) -> Unit)? = null,
    ): Pair<ByteArray, TlmLexicon> {
        val tsvBytes = read("lex_ne.tsv")
        val sourceCrc = CRC32().apply { update(tsvBytes) }.value.toInt()
        var cacheError: Exception? = null
        if (readLexiconCache != null) {
            try {
                val cachedBytes = readLexiconCache()
                if (cachedBytes != null) {
                    return tsvBytes to TlmLexicon(cachedBytes, tsvBytes.size, sourceCrc)
                }
            } catch (error: Exception) {
                cacheError = error
            }
        }
        try {
            return tsvBytes to TlmLexicon(read("lex_ne.tlx"), tsvBytes.size, sourceCrc)
        } catch (error: Exception) {
            val reason = cacheError ?: error
            notes.add("Binary lexicon unavailable, using TSV fallback: $reason")
        }
        val lex = TlmLexicon(tsvBytes.decodeToString())
        if (writeLexiconCache != null) {
            scheduleLexiconCacheWrite(lex, tsvBytes.size, sourceCrc, writeLexiconCache)
        }
        return tsvBytes to lex
    }

    private fun parseDirect(bytes: ByteArray): Pair<HashMap<String, List<String>>, HashSet<String>> {
        val direct = HashMap<String, List<String>>()
        val definitive = HashSet<String>()
        for (line in bytes.decodeToString().lineSequence()) {
            val p = line.split('\t')
            if (p.size >= 2) {
                val v = p.drop(1).toMutableList()
                // '!' = definitive entry (Stage 2 never overrides it)
                if (v[0].startsWith("!")) {
                    v[0] = v[0].substring(1)
                    definitive.add(p[0])
                }
                direct[p[0]] = v
            }
        }
        return direct to definitive
    }

    /**
     * [read] returns the bytes of a file under `assets/tlm/` (Android assets in the app, plain files in the JVM harness).
     * Disable [usePrefixes] when regenerating the table so every score comes from the current model.
     * Pass [lexiconCacheFile] and [bundleStamp] in production for zero-copy `TLX2` v2 `mmap` loading
     * and fast immutable-bundle validation (eliminating ~17 MB full-asset CRC32 scanning on cold start).
     */
    fun load(
        read: (String) -> ByteArray,
        usePrefixes: Boolean = true,
        readLexiconCache: (() -> ByteArray?)? = null,
        writeLexiconCache: ((ByteArray) -> Unit)? = null,
        lexiconCacheFile: File? = null,
        bundleStamp: String? = null,
    ): HybridEngine {
        val threadCounter = AtomicInteger(1)
        val pool = Executors.newFixedThreadPool(3) { r ->
            Thread(r, "tlm-load-${threadCounter.getAndIncrement()}").apply { isDaemon = true }
        }
        val cfgBytes: ByteArray
        val vocabBytes: ByteArray
        val cfg: JSONObject
        val s2sBytes: ByteArray
        val neural: KtNeural
        val lexTsvBytes: ByteArray?
        val lex: TlmLexiconLookup
        val directBytes: ByteArray
        val direct: HashMap<String, List<String>>
        val definitive: HashSet<String>
        val ctx: CtxScorer?
        var prefixesBytes: ByteArray? = null
        var prefixesReadError: Exception? = null
        try {
            // Start the lexicon immediately so its I/O overlaps with JSON/neural/ctx setup.
            val lexFuture = pool.submit(Callable {
                loadLexiconLookup(read, readLexiconCache, writeLexiconCache, lexiconCacheFile, bundleStamp)
            })

            cfgBytes = read("config.json")
            vocabBytes = read("vocab.json")
            cfg = JSONObject(cfgBytes.decodeToString())
            val vocab = JSONObject(vocabBytes.decodeToString())
            val m = cfg.getJSONObject("cfg")
            val srcVocab = vocab.getJSONArray("src").strings()
            val tgtVocab = vocab.getJSONArray("tgt").strings()
            val maxSrc = cfg.getInt("max_src")
            val d = m.getInt("d")
            val h = m.getInt("h")
            val enc = m.getInt("enc")
            val dec = m.getInt("dec")
            val lower = srcVocab.size < 50
            val hasCtx = cfg.optBoolean("ctx", false)
            val ctxHeads = cfg.optInt("ctx_heads", 4)

            val neuralFuture = pool.submit(Callable {
                val bytes = read("s2s.q8_0.gguf")
                bytes to KtNeural(bytes, srcVocab, tgtVocab, maxSrc, d, h, enc, dec, lower = lower)
            })
            val ctxFuture = if (hasCtx) {
                pool.submit(Callable<CtxScorer> {
                    val words = read.text("ctx_vocab.txt").lines().dropLastWhile { it.isEmpty() }
                    val ctxBytes = read("ctx.q8_0.gguf")
                    KtCtx(ctxBytes, words, ctxHeads)
                })
            } else {
                null
            }

            // Load direct table and optional prefix bytes on the calling thread while workers run.
            directBytes = read("direct_ne.tsv")
            val parsedDirect = parseDirect(directBytes)
            direct = parsedDirect.first
            definitive = parsedDirect.second
            if (usePrefixes) {
                try {
                    prefixesBytes = read("prefixes.bin")
                } catch (error: Exception) {
                    prefixesReadError = error
                }
            }

            val neuralResult = neuralFuture.await()
            s2sBytes = neuralResult.first
            neural = neuralResult.second
            val lexResult = lexFuture.await()
            lexTsvBytes = lexResult.tsvBytes
            lex = lexResult.lexicon
            ctx = ctxFuture?.await()
        } finally {
            pool.shutdown()
        }

        val hybridCfg = cfg.optJSONObject("hybrid") ?: JSONObject()
        val fastBundleMode = bundleStamp != null
        val fingerprint = if (!fastBundleMode) {
            TlmPrefixTable.Fingerprint().apply {
                add(cfgBytes)
                add(vocabBytes)
                add(s2sBytes)
                add(lexTsvBytes ?: read("lex_ne.tsv"))
                add(directBytes)
            }
        } else {
            null
        }
        val freqTab = hybridCfg.optString("freq_tab", "").takeIf { it.isNotEmpty() }?.let { name ->
            try {
                val bytes = read(name)
                TlmFreqTab(bytes).also { fingerprint?.add(bytes) }
            } catch (error: Exception) {
                notes.add("Frequency table unavailable, scoring with the lexicon: $error")
                null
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
        val keepTiers = parseKeepTiers(cfg)
        val params = paramsFromConfig(hybridCfg)

        val engine = HybridEngine(neural, lex, direct, keep, suffixes, join, params, ctx, keepTiers)
        if (fingerprint != null) {
            engine.modelFingerprint = fingerprint.value
        }
        engine.freqTab = freqTab
        if (usePrefixes) {
            try {
                prefixesReadError?.let { throw it }
                val table = if (fastBundleMode) {
                    TlmPrefixTable(prefixesBytes!!, expectedFingerprint = null, verifyChecksum = false)
                } else {
                    TlmPrefixTable(prefixesBytes!!, fingerprint!!.value)
                }
                engine.prefixes = table
                if (fastBundleMode) {
                    engine.modelFingerprint = table.fingerprint
                }
            } catch (error: Exception) {
                notes.add("Prefix table unavailable, using live inference: $error")
            }
        }
        engine.definitive = definitive
        // Exercise context scoring and both ranking modes before the first real keystroke.
        engine.suggest("राम ", "namaste")
        engine.suggest("", "ma")
        return engine
    }

    /** Load problems of the optional parts (prefix table, lexicon cache); empty when everything loaded. */
    val notes: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())

    internal val WARMUP_WORDS = listOf(
        "ma", "ho", "chha", "ra", "ko", "ka", "ki", "le", "lai", "ma", "hami", "timi", "tapai", "k", "ke", "kina", "kasari",
        "ramro", "namaste", "dhanyabad", "nepal", "ghar", "school", "aaja", "bholi", "hijo", "pani", "tara", "ani", "yo", "tyo",
        "jaane", "garne", "bhayo", "hunchha", "chhaina", "xa", "xaina", "khana", "kaam", "dherai", "thorai", "maya", "sathi",
        "bhai", "dai", "didi", "aama", "buwa", "kati", "kahile", "kaha", "kun", "kasto", "mero", "timro", "hamro", "tapaiko",
        "usle", "maile", "sanga", "bata", "dekhi", "samma", "sabai", "kehi", "aru", "naya", "thulo", "sano", "thik", "hajur",
        "ok", "hello", "thank", "you", "please", "sorry", "love", "friend", "good", "morning", "night", "bye", "kathmandu",
        "pokhara", "computer", "mobile", "phone", "internet", "facebook", "message", "call", "video", "photo", "gaun", "sahar",
        "desh", "bhasha", "kitab", "paisa", "gari", "bari", "paani", "dudh", "chiya", "bhat", "dal", "tarkari", "garnu",
        "hunuhunchha", "bhanera", "chahinchha", "pardaina", "sakchhu", "janchhu", "aauchhu", "khanchhu", "padhchhu",
    )

    /**
     * Populate the in-memory ranking cache and exercise context scoring while the keyboard is idle.
     */
    fun warmup(engine: HybridEngine, pauseMs: Long = 6L, stop: () -> Boolean = { false }) {
        var left = ""
        for (word in WARMUP_WORDS) {
            if (stop()) return
            // Never hold the engine lock against a real keystroke: wait until the user pauses.
            while (TlmTuning.userIsTyping()) {
                if (stop()) return
                try {
                    Thread.sleep(150L)
                } catch (_: InterruptedException) {
                    return
                }
            }
            try {
                engine.suggest(left, word, 6, true)
            } catch (_: Throwable) {
                // Warm-up is best effort.
            }
            left = if (left.isEmpty()) "म " else ""
            try {
                Thread.sleep(pauseMs)
            } catch (_: InterruptedException) {
                return
            }
        }
    }
}
