package np.com.nepalikeyboard.ime

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import np.com.nepalikeyboard.data.ClipboardRepository
import np.com.nepalikeyboard.data.EmojiHistoryRepository
import np.com.nepalikeyboard.data.LearningRepository
import np.com.nepalikeyboard.data.SettingsRepository
import np.com.nepalikeyboard.engine.Lexicon
import np.com.nepalikeyboard.tlm.HybridEngine
import np.com.nepalikeyboard.tlm.TextTools
import np.com.nepalikeyboard.tlm.TlmLoader
import np.com.nepalikeyboard.tlm.TlmTuning
import np.com.nepalikeyboard.util.WorkerThreads
import np.com.nepalikeyboard.util.KeyboardLog

/**
 * Process-wide services shared by the IME, the settings activity and the
 * sandbox.
 *
 * The lexicon is loaded exactly once per process, lazily, off the main thread.
 * Until it is ready the keyboard still works (deterministic transliteration and
 * literal candidates are produced without the dictionary) and the suggestion
 * strip simply shows fewer chips - it never blocks or shows a spinner.
 */
class ImeRuntime private constructor(
    private val context: Context?,
    testScope: CoroutineScope? = null,
) {

    val scope: CoroutineScope = testScope ?: CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            kotlinx.coroutines.CoroutineExceptionHandler { _, error ->
                // A failing background job must never take the keyboard down; keep a record instead.
                context?.let { np.com.nepalikeyboard.util.CrashLog.note(it, "background coroutine failed", error) }
            },
    )

    val settings: SettingsRepository = if (context != null) {
        SettingsRepository.get(context)
    } else {
        SettingsRepository(context = null, scope = scope)
    }
    val clipboard: ClipboardRepository = if (context != null) {
        ClipboardRepository.get(context)
    } else {
        ClipboardRepository(scope = scope)
    }
    val emoji: EmojiHistoryRepository = if (context != null) {
        EmojiHistoryRepository.get(context)
    } else {
        EmojiHistoryRepository(scope = scope)
    }
    val learning: LearningRepository = if (context != null) {
        LearningRepository.get(context)
    } else {
        LearningRepository(storage = null, scope = scope)
    }

    init {
        if (context != null) {
            scope.launch {
                settings.snapshotState.collect { snapshot ->
                    tlm?.chatKeepEnabled = snapshot.nepanglishChatKeep
                }
            }
        }
    }

    @Volatile
    var lexicon: Lexicon? = null
        private set

    private val _lexiconReady = MutableStateFlow(false)
    val lexiconReady: StateFlow<Boolean> = _lexiconReady.asStateFlow()

    private val loadingLock = Any()
    @Volatile
    private var loading = false

    /**
     * Starts the one-time asset parse if it has not run yet. Safe to call from
     * every keystroke; the guard is a volatile read.
     */
    fun ensureLexicon() {
        val ctx = context ?: return
        if (lexicon != null || loading) return
        synchronized(loadingLock) {
            if (lexicon != null || loading) return
            loading = true
        }
        scope.launch {
            val started = android.os.SystemClock.elapsedRealtime()
            try {
                val loaded = Lexicon.load(ctx)
                lexicon = loaded
                _lexiconReady.value = true
                KeyboardLog.d(
                    "Lexicon loaded: ${loaded.size} words, ${loaded.bigrams.size} bigram heads " +
                        "in ${android.os.SystemClock.elapsedRealtime() - started} ms",
                )
            } catch (error: Exception) {
                // A failure here must not take the keyboard down: transliteration
                // and literal input keep working without the dictionary.
                KeyboardLog.e("Lexicon load failed", error)
                _lexiconReady.value = false
            } finally {
                loading = false
            }
        }
    }

    /** On-device TinyLM engine (stage 1 transducer + stage 2 context scorer). Null until loaded. */
    @Volatile
    var tlm: HybridEngine? = null
        private set

    private val _tlmReady = MutableStateFlow(false)
    val tlmReady: StateFlow<Boolean> = _tlmReady.asStateFlow()

    @Volatile
    private var tlmLoading = false

    /** Loads the TinyLM models once, off the main thread. Safe to call on every keystroke. */
    fun ensureTlm() {
        val ctx = context ?: return
        if (tlm != null || tlmLoading) return
        synchronized(loadingLock) {
            if (tlm != null || tlmLoading) return
            tlmLoading = true
        }
        scope.launch {
            val started = android.os.SystemClock.elapsedRealtime()
            try {
                // Helper threads that split candidate scoring run at display priority, like the inference worker.
                TlmTuning.threadInit = Runnable { WorkerThreads.boost() }
                val reader: (String) -> ByteArray = { name -> ctx.assets.open("tlm/$name").use { it.readBytes() } }
                // Phase 1: main model only, so the keyboard answers as soon as possible.
                val engine = TlmLoader.load(reader, full = false)
                engine.chatKeepEnabled = settings.current.nepanglishChatKeep
                tlm = engine
                _tlmReady.value = true
                KeyboardLog.d("TinyLM (main model) ready in ${android.os.SystemClock.elapsedRealtime() - started} ms")
                // Phase 2: ensemble members (m2, a4kd) + stem-bigram LM, attached in place while the user already types.
                try {
                    TlmLoader.attachExtras(engine, reader)
                } catch (t: Throwable) {
                    KeyboardLog.e("TinyLM extras failed", t)
                }
                KeyboardLog.d("TinyLM ensemble ready in ${android.os.SystemClock.elapsedRealtime() - started} ms")
                // Normal-priority warm-up that yields while the user types (a background-priority thread holding the engine lock would invert priorities): JIT-compiles the kernels and seeds the cache with common words.
                Thread({
                    try {
                        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT)
                    } catch (_: Throwable) {
                    }
                    val t0 = android.os.SystemClock.elapsedRealtime()
                    TlmLoader.warmup(engine)
                    KeyboardLog.d("TinyLM warm-up done in ${android.os.SystemClock.elapsedRealtime() - t0} ms")
                }, "tlm-warmup").also { it.isDaemon = true }.start()
            } catch (error: Throwable) {
                // Never take the keyboard down: the deterministic phonetic engine keeps working.
                KeyboardLog.e("TinyLM load failed", error)
                np.com.nepalikeyboard.util.CrashLog.note(ctx, "TinyLM load failed", error)
            } finally {
                tlmLoading = false
            }
        }
    }

    @Volatile
    private var textTools: TextTools? = null

    /**
     * Writing tools (Fix). Shares the TinyLM lexicon, so it becomes available once the model has
     * loaded; until then this starts the load and returns null. Call off the main thread: the first call builds a small index.
     */
    fun textTools(): TextTools? {
        val ctx = context ?: return null
        textTools?.let { return it }
        val engine = tlm
        if (engine == null) {
            ensureTlm()
            return null
        }
        return synchronized(this) {
            textTools ?: try {
                val rules = ctx.assets.open("tlm/texttools.json").use { String(it.readBytes(), Charsets.UTF_8) }
                TextTools(rules, engine.lexicon.freq).also { textTools = it }
            } catch (error: Throwable) {
                KeyboardLog.e("Text tools load failed", error)
                null
            }
        }
    }

    @Volatile
    private var asrEngine: np.com.nepalikeyboard.asr.ShrotaAsrEngine? = null
    private val asrLock = Any()

    /** True when the Shrota Swara metadata assets are packaged in the APK (model weights download on demand). */
    val hasAsrSupport: Boolean by lazy {
        val ctx = context ?: return@lazy false
        np.com.nepalikeyboard.asr.AsrModelStore.hasMetadataAssets(ctx)
    }

    /** True when the Shrota Swara ONNX weights are already downloaded on disk (or bundled in assets). */
    fun isAsrModelReady(): Boolean {
        val ctx = context ?: return false
        return np.com.nepalikeyboard.asr.AsrModelStore.isModelReady(ctx)
    }

    /** Downloads and verifies the Shrota Swara ONNX weights (~30 MB) into app internal storage. */
    fun downloadAsrModel(
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
        isCancelled: () -> Boolean,
    ): java.io.File {
        val ctx = checkNotNull(context) { "downloadAsrModel requires an Android Context" }
        return np.com.nepalikeyboard.asr.AsrModelStore.downloadModel(
            context = ctx,
            onProgress = onProgress,
            isCancelled = isCancelled,
        )
    }

    /**
     * Loads the on-device Shrota Swara ONNX streaming engine once, off the main thread.
     * Safe to call concurrently; returns null if weights are not downloaded yet or initialization fails.
     */
    fun getOrLoadAsr(): np.com.nepalikeyboard.asr.ShrotaAsrEngine? {
        val ctx = context ?: return null
        asrEngine?.let { return it }
        if (!hasAsrSupport || !isAsrModelReady()) return null
        return synchronized(asrLock) {
            asrEngine ?: try {
                val started = android.os.SystemClock.elapsedRealtime()
                np.com.nepalikeyboard.asr.ShrotaAsrEngine.loadFromAssets(ctx).also { loaded ->
                    asrEngine = loaded
                    KeyboardLog.d(
                        "Shrota Swara (${loaded.meta.version}) ready in " +
                            "${android.os.SystemClock.elapsedRealtime() - started} ms",
                    )
                }
            } catch (error: Throwable) {
                KeyboardLog.e("Shrota Swara load failed", error)
                np.com.nepalikeyboard.util.CrashLog.note(ctx, "Shrota Swara load failed", error)
                null
            }
        }
    }

    /** Releases the ONNX Runtime ASR session to reclaim native memory when idle or destroyed. */
    fun releaseAsr() {
        synchronized(asrLock) {
            asrEngine?.close()
            asrEngine = null
        }
    }

    companion object {
        @Volatile
        private var instance: ImeRuntime? = null

        fun get(context: Context): ImeRuntime {
            val existing = instance
            if (existing != null) return existing
            return synchronized(this) {
                instance ?: ImeRuntime(context.applicationContext).also { instance = it }
            }
        }

        internal fun createForTesting(scope: CoroutineScope): ImeRuntime =
            ImeRuntime(context = null, testScope = scope)
    }
}
