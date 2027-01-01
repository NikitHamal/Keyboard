package np.com.nepalikeyboard.ime

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import np.com.nepalikeyboard.asr.AsrEnglishKeepPostprocessor
import np.com.nepalikeyboard.asr.TlmKeepWordsConfig
import np.com.nepalikeyboard.data.ClipboardRepository
import np.com.nepalikeyboard.data.EmojiHistoryRepository
import np.com.nepalikeyboard.data.LearningRepository
import np.com.nepalikeyboard.data.SettingsRepository
import np.com.nepalikeyboard.engine.EnglishLexicon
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
    private val context: Context,
) {

    val scope: CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            kotlinx.coroutines.CoroutineExceptionHandler { _, error ->
                // A failing background job must never take the keyboard down; keep a record instead.
                np.com.nepalikeyboard.util.CrashLog.note(context, "background coroutine failed", error)
            },
    )

    val settings: SettingsRepository = SettingsRepository.get(context)
    val clipboard: ClipboardRepository = ClipboardRepository.get(context)
    val emoji: EmojiHistoryRepository = EmojiHistoryRepository.get(context)
    val learning: LearningRepository = LearningRepository.get(context)

    private val asrEnglishKeep = DynamicAsrEnglishKeepProvider(
        scope = scope,
        loadConfig = ::loadTlmKeepWordsConfigOffMainThread,
        chatKeepFlow = settings.snapshotState.map { it.nepanglishChatKeep }.distinctUntilChanged(),
        learnedLatinWordsFlow = learning.keptLatinWordsState,
        currentChatKeep = { settings.current.nepanglishChatKeep },
        currentLearnedLatinWords = { learning.keptLatinWordsSnapshot() },
    )

    init {
        scope.launch {
            settings.snapshotState.collect { snapshot ->
                tlm?.chatKeepEnabled = snapshot.nepanglishChatKeep
            }
        }
    }

    /**
     * Returns the current cached [AsrEnglishKeepPostprocessor] backed by `assets/tlm/config.json`
     * (`keep` + optional `keep_tiers.chat`) and [LearningRepository.keptLatinWordsSnapshot].
     * Non-blocking volatile read; safe to call from any thread.
     */
    fun asrEnglishKeepPostprocessor(): AsrEnglishKeepPostprocessor = asrEnglishKeep.current()

    private fun loadTlmKeepWordsConfigOffMainThread(): TlmKeepWordsConfig =
        try {
            val raw = context.assets.open("tlm/config.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
            AsrEnglishKeepPostprocessor.parseTlmKeepWordsConfig(raw)
        } catch (error: Throwable) {
            KeyboardLog.w("Failed to parse tlm/config.json for ASR keep words: ${error.message}")
            TlmKeepWordsConfig()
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
        if (lexicon != null || loading) return
        synchronized(loadingLock) {
            if (lexicon != null || loading) return
            loading = true
        }
        scope.launch {
            val started = android.os.SystemClock.elapsedRealtime()
            try {
                val loaded = Lexicon.load(context)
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

    @Volatile
    var englishLexicon: EnglishLexicon? = null
        private set

    private val _englishLexiconReady = MutableStateFlow(false)
    val englishLexiconReady: StateFlow<Boolean> = _englishLexiconReady.asStateFlow()

    @Volatile
    private var englishLexiconLoading = false

    /**
     * Starts the one-time offline English lexicon parse off the main thread.
     * Safe to call from every keystroke; the guard is a volatile read.
     */
    fun ensureEnglishLexicon() {
        if (englishLexicon != null || englishLexiconLoading) return
        synchronized(loadingLock) {
            if (englishLexicon != null || englishLexiconLoading) return
            englishLexiconLoading = true
        }
        scope.launch {
            val started = android.os.SystemClock.elapsedRealtime()
            try {
                val loaded = EnglishLexicon.load(context)
                englishLexicon = loaded
                _englishLexiconReady.value = true
                KeyboardLog.d(
                    "English lexicon loaded: ${loaded.size} words in " +
                        "${android.os.SystemClock.elapsedRealtime() - started} ms",
                )
            } catch (error: Exception) {
                KeyboardLog.e("English lexicon load failed", error)
                _englishLexiconReady.value = false
            } finally {
                englishLexiconLoading = false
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
                val reader: (String) -> ByteArray = { name -> context.assets.open("tlm/$name").use { it.readBytes() } }
                val lexiconCacheFile = runCatching {
                    context.noBackupFilesDir?.let { dir ->
                        java.io.File(java.io.File(dir, "tlm"), np.com.nepalikeyboard.tlm.TlmLexiconCache.CACHE_FILE_NAME)
                    }
                }.getOrNull()
                val engine = TlmLoader.load(
                    read = reader,
                    readLexiconCache = lexiconCacheFile?.let { file ->
                        { np.com.nepalikeyboard.tlm.TlmLexiconCache.read(file) }
                    },
                    writeLexiconCache = lexiconCacheFile?.let { file ->
                        { bytes -> np.com.nepalikeyboard.tlm.TlmLexiconCache.writeAtomically(file, bytes) }
                    },
                )
                engine.chatKeepEnabled = settings.current.nepanglishChatKeep
                tlm = engine
                _tlmReady.value = true
                KeyboardLog.d("TinyLM ready in ${android.os.SystemClock.elapsedRealtime() - started} ms")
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
                np.com.nepalikeyboard.util.CrashLog.note(context, "TinyLM load failed", error)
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
        textTools?.let { return it }
        val engine = tlm
        if (engine == null) {
            ensureTlm()
            return null
        }
        return synchronized(this) {
            textTools ?: try {
                val rules = context.assets.open("tlm/texttools.json").use { String(it.readBytes(), Charsets.UTF_8) }
                val freqTab = engine.freqTab?.let { ft -> TextTools.FreqTab { w -> ft.logf(w) } }
                TextTools(rules, engine.lexicon.freq, freqTab = freqTab).also { textTools = it }
            } catch (error: Throwable) {
                KeyboardLog.e("Text tools load failed", error)
                null
            }
        }
    }

    private val asrHolder = np.com.nepalikeyboard.asr.AsrEngineHolder<np.com.nepalikeyboard.asr.ShrotaAsrEngine>()

    /** True when the Shrota Swara metadata assets are packaged in the APK (model weights download on demand). */
    val hasAsrSupport: Boolean by lazy {
        np.com.nepalikeyboard.asr.AsrModelStore.hasMetadataAssets(context)
    }

    /** True when the Shrota Swara GGUF weights are already downloaded on disk (or bundled in assets). */
    fun isAsrModelReady(): Boolean =
        np.com.nepalikeyboard.asr.AsrModelStore.isModelReady(context)

    /** Size in bytes of the downloaded Shrota Swara GGUF weights on disk (0 if not downloaded). */
    fun downloadedAsrModelSizeBytes(): Long =
        np.com.nepalikeyboard.asr.AsrModelStore.downloadedModelSizeBytes(context)

    /** Size in bytes of any paused/partial `.tmp` download on disk. */
    fun partialAsrDownloadBytes(): Long =
        np.com.nepalikeyboard.asr.AsrModelStore.partialDownloadBytes(context)

    /** True if either the completed model or a partial download exists on disk. */
    fun hasDownloadedOrPartialAsrModel(): Boolean =
        np.com.nepalikeyboard.asr.AsrModelStore.hasDownloadedOrPartialModel(context)

    /** Observes the persistent WorkManager download progress for the Shrota Swara model. */
    fun observeVoiceDownload(): kotlinx.coroutines.flow.Flow<np.com.nepalikeyboard.asr.ModelDownloadProgress> =
        np.com.nepalikeyboard.asr.AsrModelDownloadWorker.observeProgress(context)

    /** Enqueues (or keeps/replaces) the unique WorkManager job to download the Shrota Swara model. */
    fun startVoiceModelDownload(
        wifiOnly: Boolean = settings.current.voiceDownloadWifiOnly,
        replaceExisting: Boolean = false,
    ) {
        np.com.nepalikeyboard.asr.AsrModelDownloadWorker.enqueue(
            context,
            wifiOnly = wifiOnly,
            replaceExisting = replaceExisting,
        )
    }

    /** Explicitly cancels the unique WorkManager download job. */
    fun cancelVoiceModelDownload() {
        np.com.nepalikeyboard.asr.AsrModelDownloadWorker.cancel(context)
    }

    /** Cancels any active downloads, releases the native GGUF engine (deferred if active), and deletes model files on disk. */
    fun deleteVoiceModel() {
        cancelVoiceModelDownload()
        cancelAedModelDownload()
        releaseAsr()
        np.com.nepalikeyboard.asr.AsrModelStore.deleteDownloadedModel(context)
    }

    /** True when the optional accuracy boost pack (`aed.q8_0.gguf`) is cached on disk. */
    fun isAedRescorerReady(): Boolean =
        np.com.nepalikeyboard.asr.AsrModelStore.isAedReady(context)

    /** Size in bytes of the downloaded accuracy boost pack on disk (0 if not downloaded). */
    fun downloadedAedModelSizeBytes(): Long =
        np.com.nepalikeyboard.asr.AsrModelStore.downloadedAedSizeBytes(context)

    /** Size in bytes of any paused/partial `.tmp` accuracy boost download on disk. */
    fun partialAedDownloadBytes(): Long =
        np.com.nepalikeyboard.asr.AsrModelStore.partialAedDownloadBytes(context)

    /** Observes the persistent WorkManager download progress for the accuracy boost pack. */
    fun observeAedDownload(): kotlinx.coroutines.flow.Flow<np.com.nepalikeyboard.asr.ModelDownloadProgress> =
        np.com.nepalikeyboard.asr.AedModelDownloadWorker.observeProgress(context)

    /** Enqueues (or keeps/replaces) the unique WorkManager job to download the accuracy boost pack. */
    fun startAedModelDownload(
        wifiOnly: Boolean = settings.current.voiceDownloadWifiOnly,
        replaceExisting: Boolean = false,
    ) {
        np.com.nepalikeyboard.asr.AedModelDownloadWorker.enqueue(
            context,
            wifiOnly = wifiOnly,
            replaceExisting = replaceExisting,
        )
    }

    /** Explicitly cancels the unique WorkManager accuracy boost download job. */
    fun cancelAedModelDownload() {
        np.com.nepalikeyboard.asr.AedModelDownloadWorker.cancel(context)
    }

    /**
     * Cancels any active accuracy boost download, removes only the accuracy boost pack files
     * (leaving the primary voice model intact), and defers ASR engine reload until idle.
     */
    fun deleteAedModel() {
        cancelAedModelDownload()
        np.com.nepalikeyboard.asr.AsrModelStore.deleteDownloadedAed(context)
        markAsrReloadPending()
    }

    /** Downloads and verifies the Shrota Swara GGUF weights (~30.6 MB) into app internal storage. */
    fun downloadAsrModel(
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
        isCancelled: () -> Boolean,
    ): java.io.File = np.com.nepalikeyboard.asr.AsrModelStore.downloadModel(
        context = context,
        onProgress = onProgress,
        isCancelled = isCancelled,
    )

    /** Downloads and verifies the optional accuracy boost pack (~4.8 MB) into app internal storage. */
    fun downloadAedRescorer(
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): java.io.File = np.com.nepalikeyboard.asr.AsrModelStore.downloadAedRescorer(
        context = context,
        onProgress = onProgress,
        isCancelled = isCancelled,
    )

    /** Imports and SHA-256 verifies a local `model.q8_0.gguf` selected via Storage Access Framework. */
    fun importAsrModel(
        uri: android.net.Uri,
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): java.io.File {
        cancelVoiceModelDownload()
        val file = np.com.nepalikeyboard.asr.AsrModelStore.importModelFromUri(
            context = context,
            uri = uri,
            onProgress = onProgress,
            isCancelled = isCancelled,
        )
        markAsrReloadPending()
        return file
    }

    /** Imports and SHA-256 verifies a local `aed.q8_0.gguf` selected via Storage Access Framework. */
    fun importAedModel(
        uri: android.net.Uri,
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): java.io.File {
        cancelAedModelDownload()
        val file = np.com.nepalikeyboard.asr.AsrModelStore.importAedFromUri(
            context = context,
            uri = uri,
            onProgress = onProgress,
            isCancelled = isCancelled,
        )
        markAsrReloadPending()
        return file
    }

    /** Marks a streaming ASR session as active so the engine is never closed mid-dictation. */
    fun onAsrSessionStarted() {
        asrHolder.onSessionStarted()
    }

    /** Marks a streaming ASR session as finished and releases any stale engine waiting for reload. */
    fun onAsrSessionEnded() {
        asrHolder.onSessionEnded()
    }

    /**
     * Marks the cached ASR engine stale so the next session reloads with updated model files.
     * Closes the engine immediately if idle, or defers until active dictation finishes.
     */
    fun markAsrReloadPending() {
        asrHolder.markReloadPending()
    }

    /**
     * Loads the on-device Shrota Swara GGUF streaming engine once, off the main thread.
     * If the cached engine is stale (e.g. accuracy boost was downloaded or deleted) and no
     * session is active, safely reloads it. Returns null if weights are not downloaded yet
     * or initialization fails.
     */
    fun getOrLoadAsr(): np.com.nepalikeyboard.asr.ShrotaAsrEngine? {
        if (!hasAsrSupport || !isAsrModelReady()) return null
        return asrHolder.getOrLoad(
            isStale = { loaded -> loaded.hasAedRescorer != isAedRescorerReady() },
            loader = {
                try {
                    val started = android.os.SystemClock.elapsedRealtime()
                    asrEnglishKeep.ensureInitializedOffMainThread()
                    val vocabBooster = np.com.nepalikeyboard.asr.LocalVocabularyBooster(
                        isPersonalWord = { word -> learning.isPersonal(word) },
                        isKeptLatinWord = { word -> learning.keepsLatin(word) },
                        learnedHitCount = { word -> learning.hitCount(word) },
                    )
                    np.com.nepalikeyboard.asr.ShrotaAsrEngine.loadFromAssets(
                        context = context,
                        userVocabularyBoost = vocabBooster::score,
                        englishKeepPostprocessorProvider = ::asrEnglishKeepPostprocessor,
                    ).also { loaded ->
                        KeyboardLog.d(
                            "Shrota Swara (${loaded.meta.version}, aed=${loaded.hasAedRescorer}) ready in " +
                                "${android.os.SystemClock.elapsedRealtime() - started} ms",
                        )
                    }
                } catch (error: Throwable) {
                    KeyboardLog.e("Shrota Swara load failed", error)
                    np.com.nepalikeyboard.util.CrashLog.note(context, "Shrota Swara load failed", error)
                    null
                }
            },
        )
    }

    /**
     * Releases the streaming ASR engine and accuracy rescorer to reclaim native memory
     * if idle, or defers release until any active streaming session finishes.
     */
    fun releaseAsr() {
        asrHolder.release()
    }

    /** Deletes any legacy downloaded handwriting model files left on disk from earlier versions. */
    fun deleteHandwritingModel() {
        runCatching { java.io.File(context.filesDir, "handwriting").deleteRecursively() }
    }

    // -----------------------------------------------------------------------
    // Byakaran v0.1 on-demand Nepali neural grammar & spelling correction
    // -----------------------------------------------------------------------

    private val byakaranLock = Any()

    @Volatile
    private var byakaranEngine: np.com.nepalikeyboard.byakaran.ByakaranEngine? = null

    /** True when both Byakaran v0.1 artifacts (`byakaran_v0.1_q4_b128_embq8.byk4` + `tokenizer.json`) are verified on disk. */
    fun isByakaranReady(): Boolean =
        np.com.nepalikeyboard.byakaran.ByakaranModelStore.isReady(context)

    /** Total bytes of the downloaded Byakaran v0.1 bundle on disk (0 if not ready). */
    fun downloadedByakaranSizeBytes(): Long =
        np.com.nepalikeyboard.byakaran.ByakaranModelStore.downloadedSizeBytes(context)

    /** Bytes of any partial or in-progress Byakaran v0.1 download on disk. */
    fun partialByakaranDownloadBytes(): Long =
        np.com.nepalikeyboard.byakaran.ByakaranModelStore.partialDownloadBytes(context)

    /** Observes persistent WorkManager download progress for the Byakaran v0.1 bundle. */
    fun observeByakaranDownload(): kotlinx.coroutines.flow.Flow<np.com.nepalikeyboard.asr.ModelDownloadProgress> =
        np.com.nepalikeyboard.byakaran.ByakaranModelDownloadWorker.observeProgress(context)

    /** Enqueues (or keeps/replaces) the unique WorkManager job to download Byakaran v0.1. */
    fun startByakaranDownload(
        wifiOnly: Boolean = settings.current.voiceDownloadWifiOnly,
        replaceExisting: Boolean = false,
    ) {
        np.com.nepalikeyboard.byakaran.ByakaranModelDownloadWorker.enqueue(
            context,
            wifiOnly = wifiOnly,
            replaceExisting = replaceExisting,
        )
    }

    /** Explicitly cancels the unique WorkManager download job for Byakaran v0.1. */
    fun cancelByakaranDownload() {
        np.com.nepalikeyboard.byakaran.ByakaranModelDownloadWorker.cancel(context)
    }

    /** Cancels any active download, releases the loaded Byakaran v0.1 engine, and removes cached files. */
    fun deleteByakaranModel() {
        cancelByakaranDownload()
        releaseByakaran()
        np.com.nepalikeyboard.byakaran.ByakaranModelStore.deleteDownloadedModel(context)
    }

    /** Imports and SHA-256 verifies a local `byakaran_v0.1_q4_b128_embq8.byk4` via SAF. */
    fun importByakaranModel(
        uri: android.net.Uri,
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): java.io.File {
        cancelByakaranDownload()
        releaseByakaran()
        return np.com.nepalikeyboard.byakaran.ByakaranModelStore.importModelFromUri(
            context = context,
            uri = uri,
            onProgress = onProgress,
            isCancelled = isCancelled,
        )
    }

    /** Imports and SHA-256 verifies a local `tokenizer.json` via SAF. */
    fun importByakaranTokenizer(
        uri: android.net.Uri,
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): java.io.File {
        cancelByakaranDownload()
        releaseByakaran()
        return np.com.nepalikeyboard.byakaran.ByakaranModelStore.importTokenizerFromUri(
            context = context,
            uri = uri,
            onProgress = onProgress,
            isCancelled = isCancelled,
        )
    }

    /**
     * Loads the on-device Byakaran v0.1 engine once, off the main thread.
     * Returns null if the bundle has not been downloaded yet or fails to load.
     */
    fun getOrLoadByakaran(): np.com.nepalikeyboard.byakaran.ByakaranEngine? {
        if (!isByakaranReady()) return null
        byakaranEngine?.let { return it }
        return synchronized(byakaranLock) {
            byakaranEngine?.let { return@synchronized it }
            if (!isByakaranReady()) return@synchronized null
            try {
                val started = android.os.SystemClock.elapsedRealtime()
                np.com.nepalikeyboard.byakaran.ByakaranEngine.loadFromStore(context).also { loaded ->
                    byakaranEngine = loaded
                    KeyboardLog.d(
                        "Byakaran v0.1 ready in ${android.os.SystemClock.elapsedRealtime() - started} ms",
                    )
                }
            } catch (error: Throwable) {
                KeyboardLog.e("Byakaran v0.1 load failed", error)
                np.com.nepalikeyboard.util.CrashLog.note(context, "Byakaran v0.1 load failed", error)
                null
            }
        }
    }

    /** Releases the cached Byakaran v0.1 engine to reclaim memory. */
    fun releaseByakaran() {
        synchronized(byakaranLock) {
            byakaranEngine = null
        }
    }

    /**
     * Fixes Nepali grammar & spelling for [text].
     *
     * Uses the downloaded on-device Byakaran v0.1 neural model when enabled and ready,
     * falling back gracefully to rule-based [textTools] when not downloaded, disabled,
     * or if neural inference fails.
     */
    fun fixText(text: String, fallbackTools: TextTools? = textTools()): String? {
        val snapshot = settings.current
        if (snapshot.byakaranEnabled && isByakaranReady()) {
            val engine = getOrLoadByakaran()
            if (engine != null) {
                try {
                    return engine.fix(text, preset = snapshot.byakaranPreset.wireName).text
                } catch (error: Throwable) {
                    KeyboardLog.e("Byakaran v0.1 inference failed; falling back to rule-based fix", error)
                }
            }
        }
        return fallbackTools?.fix(text)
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
    }
}

/**
 * Maintains a cached [AsrEnglishKeepPostprocessor] off the main thread, rebuilding whenever
 * `nepanglishChatKeep` or `LearningRepository.keptLatinWordsState` changes.
 */
internal class DynamicAsrEnglishKeepProvider(
    scope: CoroutineScope,
    private val loadConfig: () -> TlmKeepWordsConfig,
    chatKeepFlow: Flow<Boolean>,
    learnedLatinWordsFlow: Flow<Set<String>>,
    private val currentChatKeep: () -> Boolean,
    private val currentLearnedLatinWords: () -> Set<String>,
) {
    private val buildLock = Any()

    @Volatile
    private var cachedConfig: TlmKeepWordsConfig? = null

    @Volatile
    private var cachedPostprocessor: AsrEnglishKeepPostprocessor = AsrEnglishKeepPostprocessor.DEFAULT

    @Volatile
    private var lastBuiltChatKeep: Boolean? = null

    @Volatile
    private var lastBuiltLearned: Set<String>? = null

    init {
        scope.launch {
            combine(
                chatKeepFlow.distinctUntilChanged(),
                learnedLatinWordsFlow.distinctUntilChanged(),
            ) { includeChatKeep, learnedLatinWords ->
                includeChatKeep to learnedLatinWords
            }.collect { (includeChatKeep, learnedLatinWords) ->
                rebuildIfNeededOffMainThread(includeChatKeep, learnedLatinWords)
            }
        }
    }

    fun current(): AsrEnglishKeepPostprocessor = cachedPostprocessor

    fun ensureInitializedOffMainThread(): AsrEnglishKeepPostprocessor =
        rebuildIfNeededOffMainThread(
            includeChatKeep = currentChatKeep(),
            learnedLatinWords = currentLearnedLatinWords(),
        )

    private fun rebuildIfNeededOffMainThread(
        includeChatKeep: Boolean,
        learnedLatinWords: Set<String>,
    ): AsrEnglishKeepPostprocessor {
        if (lastBuiltChatKeep == includeChatKeep && lastBuiltLearned == learnedLatinWords && cachedConfig != null) {
            return cachedPostprocessor
        }
        return synchronized(buildLock) {
            if (lastBuiltChatKeep == includeChatKeep && lastBuiltLearned == learnedLatinWords && cachedConfig != null) {
                return@synchronized cachedPostprocessor
            }
            val config = cachedConfig ?: loadConfig().also { cachedConfig = it }
            val rebuilt = AsrEnglishKeepPostprocessor.fromConfigAndLearned(
                config = config,
                includeChatKeep = includeChatKeep,
                learnedLatinWords = learnedLatinWords,
            )
            cachedPostprocessor = rebuilt
            lastBuiltChatKeep = includeChatKeep
            lastBuiltLearned = learnedLatinWords
            rebuilt
        }
    }
}
