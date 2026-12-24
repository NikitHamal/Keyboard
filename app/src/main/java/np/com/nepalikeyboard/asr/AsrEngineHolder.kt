package np.com.nepalikeyboard.asr

/**
 * Thread-safe lifecycle holder for the cached ASR engine that guarantees
 * the engine is never closed while any streaming session is active.
 *
 * If a model change (such as downloading or deleting the optional accuracy
 * pack) or release request arrives during an active session, the engine is
 * marked stale and closed automatically as soon as the last active session
 * finishes, so the next session loads a fresh engine instance.
 */
internal class AsrEngineHolder<T : AutoCloseable> {
    private val lock = Any()

    @Volatile
    private var engine: T? = null

    private var activeSessions: Int = 0
    private var reloadPending: Boolean = false

    val isReloadPending: Boolean
        get() = synchronized(lock) { reloadPending }

    val hasActiveSession: Boolean
        get() = synchronized(lock) { activeSessions > 0 }

    val currentEngine: T?
        get() = engine

    /**
     * Returns the cached engine if present and fresh, or loads a new instance via [loader].
     *
     * When no session is active and either [reloadPending] is set or [isStale] returns true,
     * the cached engine is safely closed before invoking [loader].
     */
    fun getOrLoad(
        isStale: (T) -> Boolean = { false },
        loader: () -> T?,
    ): T? {
        val existing = engine
        if (existing != null && !reloadPending && !isStale(existing)) {
            return existing
        }
        return synchronized(lock) {
            val current = engine
            if (current != null) {
                if ((reloadPending || isStale(current)) && activeSessions == 0) {
                    runCatching { current.close() }
                    engine = null
                    reloadPending = false
                } else {
                    return@synchronized current
                }
            } else if (activeSessions == 0) {
                reloadPending = false
            }
            loader()?.also { loaded ->
                engine = loaded
                reloadPending = false
            }
        }
    }

    /** Marks a streaming session as active so the underlying engine cannot be closed mid-stream. */
    fun onSessionStarted() {
        synchronized(lock) {
            activeSessions++
        }
    }

    /**
     * Marks a streaming session as ended. If no sessions remain active and a reload
     * or release was deferred, closes the stale engine immediately.
     */
    fun onSessionEnded() {
        synchronized(lock) {
            if (activeSessions > 0) {
                activeSessions--
            }
            if (activeSessions == 0 && reloadPending) {
                runCatching { engine?.close() }
                engine = null
                reloadPending = false
            }
        }
    }

    /**
     * Marks the cached engine stale so the next session reloads with updated model files.
     * Closes the engine immediately if idle, or defers closing until all active sessions end.
     */
    fun markReloadPending() {
        synchronized(lock) {
            if (activeSessions > 0) {
                reloadPending = true
            } else {
                runCatching { engine?.close() }
                engine = null
                reloadPending = false
            }
        }
    }

    /**
     * Releases the cached engine if no streaming session is active; otherwise defers
     * release until the active session ends so live dictation is never aborted.
     */
    fun release() {
        markReloadPending()
    }
}
