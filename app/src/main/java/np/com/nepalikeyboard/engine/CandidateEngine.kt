package np.com.nepalikeyboard.engine

import android.os.Handler
import android.os.Looper
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import np.com.nepalikeyboard.data.LearningRepository
import np.com.nepalikeyboard.engine.utility.UtilityEngine
import np.com.nepalikeyboard.tlm.ContextualReranker
import np.com.nepalikeyboard.tlm.HybridEngine
import np.com.nepalikeyboard.tlm.SpatialQwerty
import np.com.nepalikeyboard.tlm.TlmStale
import np.com.nepalikeyboard.util.EmojiCatalog
import np.com.nepalikeyboard.util.WorkerThreads

/**
 * Asynchronous candidate pipeline.
 *
 * The keystroke path never computes anything here: it calls [submitRoman] or
 * [submitPrediction], which only enqueue a request on a `CONFLATED` channel
 * (lock free, drops stale work when the user types faster than the worker can
 * rank). A single worker coroutine consumes requests on
 * [Dispatchers.Default], builds the candidate list and hands it back on the main
 * dispatcher.
 *
 * Ranking blends four signals, all offline:
 *  1. bundled relative frequency (log-scaled);
 *  2. bundled bigram score for `previousWord -> candidate`;
 *  3. learned bigram/unigram counts from [LearningRepository];
 *  4. exact-key match bonus, so a fully typed word wins over its completions.
 *
 * Sensitive editors never reach this class; the IME stops submitting entirely.
 */
class CandidateEngine(
    scope: CoroutineScope,
    private val learning: LearningRepository,
    private val lexiconProvider: () -> Lexicon?,
    private val tlmProvider: () -> HybridEngine? = { null },
    private val englishLexiconProvider: () -> EnglishLexicon? = { null },
    private val emojiRecentsProvider: () -> List<String> = { emptyList() },
    private val callback: Callback,
    private val postToMain: ((() -> Unit) -> Unit)? = null,
) {

    /** Implemented by the IME controller; always invoked on the main thread. */
    interface Callback {
        fun onCandidatesReady(generation: Long, candidates: List<Candidate>, predictionOnly: Boolean, isFinal: Boolean)

        fun onGlideCandidatesReady(generation: Long, candidates: List<Candidate>, topRomanKey: String? = null) = Unit
    }

    private sealed interface Request {
        data class Roman(
            val generation: Long,
            val buffer: String,
            val previousWord: String?,
            val devanagariDigits: Boolean,
            val leftContext: String,
            val smartUtilitiesEnabled: Boolean = true,
            val emojiSuggestionsEnabled: Boolean = true,
            val tapXs: FloatArray? = null,
            val tapYs: FloatArray? = null,
            val submittedAt: Long = System.nanoTime(),
        ) : Request

        data class English(
            val generation: Long,
            val buffer: String,
            val previousWord: String?,
            val leftContext: String = "",
            val smartUtilitiesEnabled: Boolean = true,
            val emojiSuggestionsEnabled: Boolean = true,
            val autoCorrectEnabled: Boolean = false,
        ) : Request

        data class Prediction(
            val generation: Long,
            val previousWord: String?,
            val devanagariPrefix: String?,
            val devanagariDigits: Boolean = false,
            val leftContext: String = "",
            val smartUtilitiesEnabled: Boolean = true,
            val emojiSuggestionsEnabled: Boolean = true,
            val englishMode: Boolean = false,
        ) : Request

        data class Glide(
            val generation: Long,
            val path: GlidePath,
            val englishMode: Boolean,
            val autoTransliterate: Boolean,
            val devanagariDigits: Boolean,
            val previousWord: String?,
            val leftContext: String = "",
            val shiftMode: Int = GLIDE_SHIFT_OFF,
        ) : Request
    }

    private val requests = Channel<Request>(Channel.CONFLATED)
    private val latestGeneration = java.util.concurrent.atomic.AtomicLong(0)

    private val mainHandler = Handler(Looper.getMainLooper())

    /** The newest result the worker finished, readable from any thread (see [awaitPublished]). */
    private class Published(
        val generation: Long,
        val candidates: List<Candidate>,
        val isFinal: Boolean,
        val englishAutoCorrection: String? = null,
    )

    @Volatile
    private var published: Published? = null
    private val publishLock = ReentrantLock()
    private val publishedChanged = publishLock.newCondition()

    init {
        scope.launch(WorkerThreads.inference) {
            for (request in requests) {
                try {
                    when (request) {
                        is Request.Roman -> processRoman(request)
                        is Request.English -> processEnglish(request)
                        is Request.Prediction -> if (latestGeneration.get() == request.generation) {
                            post(request.generation, handlePrediction(request), predictionOnly = true, isFinal = true)
                        }
                        is Request.Glide -> processGlide(request)
                    }
                } catch (error: kotlinx.coroutines.CancellationException) {
                    throw error
                } catch (error: TlmStale) {
                    // A newer keystroke superseded this request mid-flight; its own request is already queued.
                } catch (error: Throwable) {
                    // One bad request must not kill the worker for the rest of the session.
                    np.com.nepalikeyboard.util.KeyboardLog.e("candidate worker request failed", error)
                }
            }
        }
    }

    private fun processRoman(request: Request.Roman) {
        if (latestGeneration.get() != request.generation) return
        val candidates = handleRoman(request)
        np.com.nepalikeyboard.util.TlmStats.record(System.nanoTime() - request.submittedAt)
        publish(request.generation, candidates, isFinal = true)
        post(request.generation, candidates, predictionOnly = false, isFinal = true)
    }

    private fun publish(
        generation: Long,
        candidates: List<Candidate>,
        isFinal: Boolean,
        englishAutoCorrection: String? = null,
    ) {
        publishLock.lock()
        try {
            published = Published(generation, candidates, isFinal, englishAutoCorrection)
            publishedChanged.signalAll()
        } finally {
            publishLock.unlock()
        }
    }

    /**
     * The candidates the worker computed for [generation], waiting at most [timeoutMs]. Used by Space so it commits the
     * model's pick for the word on screen without ever running the model on the main thread. Null on timeout.
     */
    /** True when the worker has finished EVERYTHING (including any beam search) for [generation]. */
    fun isFinal(generation: Long): Boolean {
        val p = published ?: return false
        return p.generation == generation && p.isFinal
    }

    /**
     * Returns the precomputed case-preserved English fuzzy autocorrect target for [generation]
     * if the worker has already published a final result for that generation, or null otherwise.
     * Lock-free and non-blocking; safe to read on the main thread.
     */
    fun publishedEnglishAutoCorrection(generation: Long): String? {
        val p = published ?: return null
        return if (p.generation == generation && p.isFinal) p.englishAutoCorrection else null
    }

    fun awaitPublished(generation: Long, timeoutMs: Long): List<Candidate>? {
        published?.let { if (it.generation == generation) return it.candidates }
        if (timeoutMs <= 0L) return null
        var nanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        publishLock.lock()
        try {
            while (true) {
                val p = published
                if (p != null && p.generation == generation) return p.candidates
                if (nanos <= 0L) return null
                nanos = publishedChanged.awaitNanos(nanos)
            }
        } finally {
            publishLock.unlock()
        }
    }

    /** Queues work for a romanized buffer. Never blocks, never allocates lists. */
    fun submitRoman(
        generation: Long,
        buffer: String,
        previousWord: String?,
        devanagariDigits: Boolean,
        leftContext: String = "",
        smartUtilitiesEnabled: Boolean = true,
        emojiSuggestionsEnabled: Boolean = true,
        tapXs: FloatArray? = null,
        tapYs: FloatArray? = null,
    ) {
        latestGeneration.set(generation)
        np.com.nepalikeyboard.tlm.TlmTuning.setGeneration(generation)
        np.com.nepalikeyboard.tlm.TlmTuning.lastKeystrokeNanos = System.nanoTime()
        requests.trySend(
            Request.Roman(
                generation = generation,
                buffer = buffer,
                previousWord = previousWord,
                devanagariDigits = devanagariDigits,
                leftContext = leftContext,
                smartUtilitiesEnabled = smartUtilitiesEnabled,
                emojiSuggestionsEnabled = emojiSuggestionsEnabled,
                tapXs = tapXs,
                tapYs = tapYs,
            ),
        )
    }

    private fun processEnglish(request: Request.English) {
        if (latestGeneration.get() != request.generation) return
        val result = handleEnglish(request)
        publish(
            generation = request.generation,
            candidates = result.candidates,
            isFinal = true,
            englishAutoCorrection = result.autoCorrection,
        )
        post(request.generation, result.candidates, predictionOnly = false, isFinal = true)
    }

    /** Queues work for an English buffer (offline English lexicon + personal shortcuts). Never blocks. */
    fun submitEnglish(
        generation: Long,
        buffer: String,
        previousWord: String?,
        leftContext: String = "",
        smartUtilitiesEnabled: Boolean = true,
        emojiSuggestionsEnabled: Boolean = true,
        autoCorrectEnabled: Boolean = false,
    ) {
        latestGeneration.set(generation)
        requests.trySend(
            Request.English(
                generation = generation,
                buffer = buffer,
                previousWord = previousWord,
                leftContext = leftContext,
                smartUtilitiesEnabled = smartUtilitiesEnabled,
                emojiSuggestionsEnabled = emojiSuggestionsEnabled,
                autoCorrectEnabled = autoCorrectEnabled,
            ),
        )
    }

    /** Queues offline spatial glide decoding on [WorkerThreads.inference]. Never blocks. */
    fun submitGlide(
        generation: Long,
        path: GlidePath,
        englishMode: Boolean,
        autoTransliterate: Boolean = true,
        devanagariDigits: Boolean = false,
        previousWord: String? = null,
        leftContext: String = "",
        shiftMode: Int = GLIDE_SHIFT_OFF,
    ) {
        latestGeneration.set(generation)
        np.com.nepalikeyboard.tlm.TlmTuning.setGeneration(generation)
        requests.trySend(
            Request.Glide(
                generation = generation,
                path = path,
                englishMode = englishMode,
                autoTransliterate = autoTransliterate,
                devanagariDigits = devanagariDigits,
                previousWord = previousWord,
                leftContext = leftContext,
                shiftMode = shiftMode,
            ),
        )
    }

    private fun processGlide(request: Request.Glide) {
        if (latestGeneration.get() != request.generation) return
        val result = handleGlide(request)
        if (latestGeneration.get() != request.generation) return
        postGlide(request.generation, result.candidates, result.topRomanKey)
    }

    private fun postGlide(generation: Long, candidates: List<Candidate>, topRomanKey: String?) {
        val deliver = { callback.onGlideCandidatesReady(generation, candidates, topRomanKey) }
        val customPoster = postToMain
        if (customPoster != null) {
            customPoster(deliver)
        } else {
            mainHandler.post(deliver)
        }
    }

    private data class GlideDecodeResult(
        val candidates: List<Candidate>,
        val topRomanKey: String?,
    )

    private fun handleGlide(request: Request.Glide): GlideDecodeResult {
        if (request.englishMode) {
            val matches = SpatialGlideDecoder.decodeEnglish(
                path = request.path,
                englishLexicon = englishLexiconProvider(),
                limit = MAX_CANDIDATES,
            )
            if (matches.isEmpty()) return GlideDecodeResult(emptyList(), null)
            val result = ArrayList<Candidate>(matches.size)
            val seen = HashSet<String>(matches.size * 2)
            for (index in matches.indices) {
                val match = matches[index]
                val cased = applyGlideShiftCase(match.word, request.shiftMode)
                if (!seen.add(cased.lowercase())) continue
                val score = (match.score * 1_000f).toInt() +
                    englishBigramScore(learning, request.previousWord, cased, match.word)
                result += Candidate(
                    text = cased,
                    kind = CandidateKind.LEXICAL,
                    score = if (index == 0) Int.MAX_VALUE - 1 else score,
                )
            }
            return GlideDecodeResult(result, matches[0].key)
        }

        val tlm = tlmProvider()
        val leftWords = ContextualReranker.extractLeftWords(request.leftContext, maxWords = 4)

        // Phase 4: Use HybridEngine's 2D path-to-key-sequence GlideIndex + contextual homograph
        // reranker first for Romanized Nepali glide gestures.
        if (request.autoTransliterate && tlm != null) {
            val normalizedPath = toNormalizedQwertyPath(request.path)
            if (normalizedPath.size >= 2) {
                try {
                    val glideWords = tlm.glideSuggest(
                        path = normalizedPath,
                        leftWords = leftWords,
                        limit = MAX_CANDIDATES - 1,
                        normalized = true,
                    )
                    if (glideWords.isNotEmpty()) {
                        val result = ArrayList<Candidate>(MAX_CANDIDATES)
                        val seen = HashSet<String>(MAX_CANDIDATES * 2)
                        val topRoman = SpatialQwerty.devaToRoman(glideWords[0]).ifEmpty {
                            SpatialGlideDecoder.decodeRoman(request.path, lexiconProvider(), 1).firstOrNull()?.key
                        }
                        for (i in glideWords.indices) {
                            val w = glideWords[i]
                            if (w.isEmpty() || !seen.add(w)) continue
                            result += Candidate(
                                text = w,
                                hint = if (i == 0) topRoman else null,
                                kind = if (result.isEmpty()) CandidateKind.TRANSLITERATION else CandidateKind.LEXICAL,
                                score = Int.MAX_VALUE - 1 - result.size,
                            )
                            if (result.size >= MAX_CANDIDATES - 1) break
                        }
                        if (topRoman != null && result.size < MAX_CANDIDATES && seen.add(topRoman)) {
                            result += Candidate(
                                text = topRoman,
                                kind = CandidateKind.LITERAL,
                                score = 0,
                            )
                        }
                        return GlideDecodeResult(result, topRoman)
                    }
                } catch (error: TlmStale) {
                    throw error
                } catch (error: Throwable) {
                    np.com.nepalikeyboard.util.KeyboardLog.e("TinyLM glideDecode failed", error)
                }
            }
        }

        val matches = SpatialGlideDecoder.decodeRoman(
            path = request.path,
            lexicon = lexiconProvider(),
            limit = MAX_CANDIDATES,
        )
        if (matches.isEmpty()) return GlideDecodeResult(emptyList(), null)
        val topRoman = matches[0].key

        if (!request.autoTransliterate) {
            val literalList = ArrayList<Candidate>(matches.size)
            val seen = HashSet<String>(matches.size * 2)
            for (index in matches.indices) {
                val key = matches[index].key
                if (!seen.add(key)) continue
                literalList += Candidate(
                    text = key,
                    kind = CandidateKind.LITERAL,
                    score = Int.MAX_VALUE - index,
                )
            }
            return GlideDecodeResult(literalList, topRoman)
        }

        val result = ArrayList<Candidate>(MAX_CANDIDATES)
        val seen = HashSet<String>(MAX_CANDIDATES * 2)
        val keepLatin = (tlm?.keepsLatin(topRoman) == true) || learning.keepsLatin(topRoman)

        if (!keepLatin && tlm != null && isTlmWord(topRoman)) {
            try {
                val suggestion = tlm.suggest(
                    request.leftContext,
                    topRoman,
                    3,
                    stale = { latestGeneration.get() != request.generation },
                    cancelFlagPtr = np.com.nepalikeyboard.tlm.TlmTuning.cancelFlagPtr,
                    expectedGen = request.generation,
                )
                for (i in suggestion.words.indices) {
                    val word = suggestion.words[i]
                    if (word.isEmpty() || !seen.add(word)) continue
                    val join = i < suggestion.joins.size && suggestion.joins[i]
                    result += Candidate(
                        text = word,
                        hint = topRoman,
                        kind = if (result.isEmpty()) CandidateKind.TRANSLITERATION else CandidateKind.LEXICAL,
                        score = Int.MAX_VALUE - 1 - result.size,
                        joinPrev = join,
                    )
                    if (result.size >= MAX_CANDIDATES - 1) break
                }
            } catch (error: TlmStale) {
                throw error
            } catch (error: Throwable) {
                np.com.nepalikeyboard.util.KeyboardLog.e("TinyLM glide suggest failed", error)
            }
        }

        if (keepLatin && seen.add(topRoman)) {
            result += Candidate(
                text = topRoman,
                kind = CandidateKind.LITERAL,
                score = Int.MAX_VALUE - 1,
            )
        }

        for (index in matches.indices) {
            if (result.size >= MAX_CANDIDATES - 1) break
            val match = matches[index]
            val devanagari = match.word.ifEmpty {
                PhoneticEngine.transliterate(match.key, request.devanagariDigits)
            }
            if (devanagari.isEmpty() || !seen.add(devanagari)) continue
            result += Candidate(
                text = devanagari,
                hint = match.key,
                kind = if (result.isEmpty()) CandidateKind.TRANSLITERATION else CandidateKind.LEXICAL,
                score = if (result.isEmpty()) Int.MAX_VALUE - 1 else (match.score * 1_000f).toInt(),
            )
        }

        // Offer the Romanized Latin key as an alternate chip in SuggestionStrip.
        if (result.size < MAX_CANDIDATES && seen.add(topRoman)) {
            result += Candidate(
                text = topRoman,
                kind = CandidateKind.LITERAL,
                score = 0,
            )
        }

        return GlideDecodeResult(result, topRoman)
    }

    /** Queues next-word prediction work for an empty composition. */
    fun submitPrediction(
        generation: Long,
        previousWord: String?,
        devanagariPrefix: String? = null,
        devanagariDigits: Boolean = false,
        leftContext: String = "",
        smartUtilitiesEnabled: Boolean = true,
        emojiSuggestionsEnabled: Boolean = true,
        englishMode: Boolean = false,
    ) {
        latestGeneration.set(generation)
        np.com.nepalikeyboard.tlm.TlmTuning.setGeneration(generation)
        requests.trySend(
            Request.Prediction(
                generation = generation,
                previousWord = previousWord,
                devanagariPrefix = devanagariPrefix,
                devanagariDigits = devanagariDigits,
                leftContext = leftContext,
                smartUtilitiesEnabled = smartUtilitiesEnabled,
                emojiSuggestionsEnabled = emojiSuggestionsEnabled,
                englishMode = englishMode,
            ),
        )
    }

    // -----------------------------------------------------------------------
    // Worker
    // -----------------------------------------------------------------------

    /** Hands a result to the main thread without making the worker wait for it. */
    private fun post(generation: Long, candidates: List<Candidate>, predictionOnly: Boolean, isFinal: Boolean) {
        val deliver = { callback.onCandidatesReady(generation, candidates, predictionOnly, isFinal) }
        val customPoster = postToMain
        if (customPoster != null) {
            customPoster(deliver)
        } else {
            mainHandler.post(deliver)
        }
    }

    private fun handleRoman(request: Request.Roman): List<Candidate> {
        val buffer = request.buffer
        if (buffer.isEmpty()) return emptyList()

        val utilityCandidates = if (request.smartUtilitiesEnabled) {
            UtilityEngine.match(
                buffer = buffer,
                leftContext = request.leftContext,
                devanagariDigits = request.devanagariDigits,
            )
        } else {
            emptyList()
        }

        val tlm = tlmProvider()
        if (tlm != null && isTlmWord(buffer)) {
            try {
                return mergeUtilityCandidates(handleTlm(tlm, request), utilityCandidates)
            } catch (error: TlmStale) {
                throw error
            } catch (error: Throwable) {
                // fall through to the deterministic path
                np.com.nepalikeyboard.util.KeyboardLog.e("TinyLM suggest failed", error)
            }
        }

        val lexicon = lexiconProvider()
        val lowercase = PhoneticEngine.asciiLowercase(buffer)
        val transliteration = PhoneticEngine.transliterate(buffer, request.devanagariDigits)
        val exactEntry = lexicon?.entryForRoman(lowercase)

        val result = ArrayList<Candidate>(MAX_CANDIDATES)

        // (1) Literal romanized input - tap to keep the Latin text as typed.
        result += Candidate(text = buffer, kind = CandidateKind.LITERAL, score = Int.MAX_VALUE)

        // (2) The Devanagari word the keyboard would insert.
        //
        // Deterministic transliteration cannot recover information the
        // romanization threw away: "nepal" transliterates to नेपल because the
        // written form has a long ा that the ASCII key does not mark. When the
        // buffer is the exact key of a bundled word, the dictionary spelling *is*
        // the intended transliteration, so it is pinned here - which makes the
        // strip, the space bar and auto-correct all agree on one word. Unknown
        // words (names, transliterated English) keep the literal rendering.
        val keepLatin = learning.keepsLatin(buffer)
        val devanagari = exactEntry?.word ?: transliteration
        if (devanagari.isNotEmpty() && devanagari != buffer && !learning.isSuppressed(devanagari)) {
            result += Candidate(
                text = devanagari,
                hint = if (keepLatin) null else buffer,
                kind = if (keepLatin) CandidateKind.LEXICAL else CandidateKind.TRANSLITERATION,
                score = LITERAL_TRANSLITERATION_SCORE,
            )
        }

        // (3) Lexical + personal alternatives, ranked.
        val ranked = ArrayList<Candidate>(MAX_CANDIDATES)
        val seen = HashSet<String>(MAX_CANDIDATES * 2)

        val personal = learning.personalState.value
        for (word in personal) {
            if (learning.isSuppressed(word.word)) continue
            val romanKey = word.roman
            val matchesRoman = romanKey.isNotEmpty() && romanKey.lowercase().startsWith(lowercase)
            val matchesDevanagari = transliteration.isNotEmpty() && word.word.startsWith(transliteration)
            if (!matchesRoman && !matchesDevanagari) continue
            if (!seen.add(word.word)) continue
            ranked += Candidate(
                text = word.word,
                hint = romanKey.takeIf { it.isNotEmpty() },
                kind = CandidateKind.PERSONAL,
                score = scoreOf(
                    frequency = lexicon?.frequencyOf(word.word) ?: 0,
                    bigram = bigramScore(request.previousWord, word.word),
                    boost = learning.personalBoost(word.word),
                    exactKey = false,
                ),
            )
        }

        if (lexicon != null) {
            val prefixNode = lexicon.candidatesForRoman(lowercase, LIMIT)
            for (entry in prefixNode) {
                if (learning.isSuppressed(entry.word)) continue
                if (!seen.add(entry.word)) continue
                val isExact = exactEntry?.word == entry.word
                ranked += Candidate(
                    text = entry.word,
                    hint = entry.roman,
                    kind = CandidateKind.LEXICAL,
                    score = scoreOf(
                        frequency = entry.frequency,
                        bigram = bigramScore(request.previousWord, entry.word),
                        boost = learning.personalBoost(entry.word),
                        exactKey = isExact,
                    ),
                )
            }
        }

        ranked.sortWith(BY_SCORE_DESCENDING)
        for (candidate in ranked) {
            if (result.size >= MAX_CANDIDATES) break
            // Never repeat the literal or the transliteration chip.
            if (candidate.text == buffer || candidate.text == devanagari) continue
            result += candidate
        }
        val withEmojis = if (request.emojiSuggestionsEnabled) {
            val tokens = if (devanagari.isNotEmpty() && devanagari != buffer) {
                listOf(devanagari, buffer)
            } else {
                listOf(buffer)
            }
            mergeEmojiCandidates(
                base = result,
                emojis = buildEmojiCandidates(tokens, emojiRecentsProvider()),
            )
        } else {
            result
        }
        return mergeUtilityCandidates(withEmojis, utilityCandidates)
    }

    private fun isTlmWord(buffer: String): Boolean {
        for (c in buffer) if (!(c in 'a'..'z' || c in 'A'..'Z' || c == '\'')) return false
        return buffer.length <= 34
    }

    /**
     * Converts an isotropic [GlidePath] (`x/widthPx`, `y/widthPx`) into `[0..1] x [0..1]`
     * normalized 3-row QWERTY grid coordinates expected by [SpatialQwerty.GlideIndex].
     */
    private fun toNormalizedQwertyPath(path: GlidePath): List<Pair<Double, Double>> {
        val n = minOf(path.xs.size, path.ys.size)
        if (n < 2) return emptyList()
        val qY = path.keyCentersY['q' - 'a']
        val zY = path.keyCentersY['z' - 'a']
        val rowHeight = if (!qY.isNaN() && !zY.isNaN() && zY > qY + 1e-4f) {
            (zY - qY) * 0.5f
        } else {
            0.12f
        }
        val topY = (if (!qY.isNaN()) qY else rowHeight * 0.5f) - rowHeight * 0.5f
        val spanY = (rowHeight * 3f).coerceAtLeast(1e-4f)
        val out = ArrayList<Pair<Double, Double>>(n)
        for (i in 0 until n) {
            val nx = path.xs[i].toDouble().coerceIn(0.0, 1.0)
            val ny = ((path.ys[i] - topY) / spanY).toDouble().coerceIn(0.0, 1.0)
            out.add(nx to ny)
        }
        return out
    }

    /** TinyLM path: stage-1 ranked words, stage-2 context rerank, 2D spatial correction on off-center taps, Padayog flags; literal chip first. */
    private fun handleTlm(tlm: HybridEngine, request: Request.Roman): List<Candidate> {
        val buffer = request.buffer
        val generation = request.generation
        val keepLatin = tlm.keepsLatin(buffer) || learning.keepsLatin(buffer)
        val preferredOverride = if (keepLatin) null else learning.preferredRomanOverride(buffer)

        var words: List<String>? = null
        var joins: BooleanArray? = null
        val tapXs = request.tapXs
        val tapYs = request.tapYs
        if (!keepLatin && tapXs != null && tapYs != null && tapXs.size == buffer.length && tapYs.size == buffer.length) {
            var allValid = true
            for (i in tapXs.indices) {
                if (tapXs[i].isNaN() || tapYs[i].isNaN()) {
                    allValid = false
                    break
                }
            }
            if (allValid) {
                val taps = List(buffer.length) { tapXs[it].toDouble() to tapYs[it].toDouble() }
                val (isClean, _) = SpatialQwerty.QwertyLayout.standard().isCleanTapSequence(taps, normalized = true, eps = 1e-4)
                if (!isClean) {
                    val leftWords = ContextualReranker.extractLeftWords(request.leftContext, maxWords = 4)
                    val spatialWords = tlm.spatialSuggest(
                        taps = taps,
                        leftWords = leftWords,
                        limit = MAX_CANDIDATES - 1,
                        normalized = true,
                    )
                    if (spatialWords.isNotEmpty()) {
                        words = spatialWords
                        joins = BooleanArray(spatialWords.size)
                    }
                }
            }
        }
        if (words == null || joins == null) {
            val suggestion = tlm.suggest(
                request.leftContext, buffer, MAX_CANDIDATES - 1,
                stale = { latestGeneration.get() != generation },
                cancelFlagPtr = np.com.nepalikeyboard.tlm.TlmTuning.cancelFlagPtr,
                expectedGen = generation,
            )
            words = suggestion.words
            joins = suggestion.joins
        }
        val base = buildTlmCandidates(
            buffer = buffer,
            words = words,
            joins = joins,
            keepLatin = keepLatin,
            personalWords = learning.personalState.value,
            preferredOverride = preferredOverride,
            isSuppressed = learning::isSuppressed,
        )
        if (!request.emojiSuggestionsEnabled) return base
        val primary = base.firstOrNull { it.kind == CandidateKind.TRANSLITERATION }?.text
        val tokens = if (!primary.isNullOrEmpty() && primary != buffer) {
            listOf(primary, buffer)
        } else {
            listOf(buffer)
        }
        return mergeEmojiCandidates(
            base = base,
            emojis = buildEmojiCandidates(tokens, emojiRecentsProvider()),
        )
    }

    private fun handleEnglish(request: Request.English): EnglishCandidateResult {
        val buffer = request.buffer
        if (buffer.isEmpty()) return EnglishCandidateResult(emptyList(), autoCorrection = null)
        val utilityCandidates = if (request.smartUtilitiesEnabled) {
            UtilityEngine.match(
                buffer = buffer,
                leftContext = request.leftContext,
                devanagariDigits = false,
            )
        } else {
            emptyList()
        }
        val base = buildEnglishCandidateResult(
            buffer = buffer,
            previousWord = request.previousWord,
            lexicon = englishLexiconProvider(),
            learning = learning,
            autoCorrectEnabled = request.autoCorrectEnabled,
        )
        val withEmojis = if (request.emojiSuggestionsEnabled) {
            mergeEmojiCandidates(
                base = base.candidates,
                emojis = buildEmojiCandidates(listOf(buffer), emojiRecentsProvider()),
            )
        } else {
            base.candidates
        }
        return EnglishCandidateResult(
            candidates = mergeUtilityCandidates(withEmojis, utilityCandidates),
            autoCorrection = base.autoCorrection,
        )
    }

    private fun handlePrediction(request: Request.Prediction): List<Candidate> {
        val utilityCandidates = if (request.smartUtilitiesEnabled) {
            UtilityEngine.match(
                buffer = "",
                leftContext = request.leftContext,
                devanagariDigits = request.devanagariDigits,
            )
        } else {
            emptyList()
        }
        val base = if (request.englishMode) {
            computeEnglishPredictions(request)
        } else {
            computePredictions(request)
        }
        val withEmojis = if (request.emojiSuggestionsEnabled) {
            val activeToken = request.devanagariPrefix?.takeIf { it.isNotEmpty() }
                ?: request.previousWord?.takeIf { it.isNotEmpty() }
            if (activeToken != null) {
                mergeEmojiCandidates(
                    base = base,
                    emojis = buildEmojiCandidates(listOf(activeToken), emojiRecentsProvider()),
                )
            } else {
                base
            }
        } else {
            base
        }
        return mergeUtilityCandidates(withEmojis, utilityCandidates)
    }

    private fun computeEnglishPredictions(request: Request.Prediction): List<Candidate> {
        val prefix = request.devanagariPrefix
        if (!prefix.isNullOrEmpty()) {
            return buildEnglishCandidates(
                buffer = prefix,
                previousWord = request.previousWord,
                lexicon = englishLexiconProvider(),
                learning = learning,
            )
        }
        val previous = request.previousWord ?: return emptyList()
        val lexicon = englishLexiconProvider()
        val result = ArrayList<Candidate>(MAX_CANDIDATES)
        val seen = HashSet<String>(MAX_CANDIDATES * 2)
        val successors = learning.nextWords(previous, LIMIT) +
            if (previous != previous.lowercase()) learning.nextWords(previous.lowercase(), LIMIT) else emptyList()
        for (word in successors) {
            if (learning.isSuppressed(word.word)) continue
            if (word.word.any { np.com.nepalikeyboard.engine.unicode.Devanagari.isDevanagariBlock(it) }) continue
            if (!seen.add(word.word.lowercase())) continue
            result += Candidate(
                text = word.word,
                kind = CandidateKind.PREDICTION,
                score = scoreOf(
                    frequency = lexicon?.frequencyOf(word.word) ?: 0,
                    bigram = word.hits * LEARNED_BIGRAM_WEIGHT,
                    boost = learning.personalBoost(word.word),
                    exactKey = false,
                ),
            )
        }
        result.sortWith(BY_SCORE_DESCENDING)
        return if (result.size > MAX_CANDIDATES) ArrayList(result.subList(0, MAX_CANDIDATES)) else result
    }

    private fun computePredictions(request: Request.Prediction): List<Candidate> {
        val lexicon = lexiconProvider()
        val previous = request.previousWord
        val prefix = request.devanagariPrefix
        val result = ArrayList<Candidate>(MAX_CANDIDATES)
        val seen = HashSet<String>(MAX_CANDIDATES * 2)

        if (!prefix.isNullOrEmpty() && lexicon != null) {
            // Completing/replacing a Devanagari word left of caret (e.g. after Backspace).
            val exact = lexicon.entryForWord(prefix)
            if (exact != null && exact.roman.isNotEmpty()) {
                result += Candidate(
                    text = exact.roman,
                    hint = prefix,
                    kind = CandidateKind.LITERAL,
                    score = Int.MAX_VALUE,
                )
            }
            if (lexicon.isKnownWord(prefix) && !learning.isSuppressed(prefix) && seen.add(prefix)) {
                result += Candidate(
                    text = prefix,
                    hint = exact?.roman,
                    kind = CandidateKind.TRANSLITERATION,
                    score = LITERAL_TRANSLITERATION_SCORE,
                )
            }
            for (entry in lexicon.candidatesForDevanagari(prefix, LIMIT)) {
                if (learning.isSuppressed(entry.word)) continue
                if (!seen.add(entry.word)) continue
                result += Candidate(
                    text = entry.word,
                    hint = entry.roman,
                    kind = CandidateKind.LEXICAL,
                    score = scoreOf(entry.frequency, 0, learning.personalBoost(entry.word), false),
                )
            }
            val sorted = result.sortedWith(BY_SCORE_DESCENDING)
            if (sorted.isNotEmpty()) {
                return if (sorted.size > MAX_CANDIDATES) ArrayList(sorted.subList(0, MAX_CANDIDATES)) else sorted
            }
        }

        if (previous.isNullOrEmpty()) {
            // Cold start: offer the highest-frequency words of the lexicon.
            val top = lexicon?.topWords(COLD_START_LIMIT).orEmpty()
            for (entry in top) {
                if (learning.isSuppressed(entry.word)) continue
                if (!seen.add(entry.word)) continue
                result += Candidate(
                    text = entry.word,
                    hint = entry.roman,
                    kind = CandidateKind.PREDICTION,
                    score = scoreOf(entry.frequency, 0, learning.personalBoost(entry.word), false),
                )
            }
            return result
        }

        // Phase 4: Top-3 contextual spacebar next-word predictions from HybridEngine.
        val tlm = tlmProvider()
        if (tlm != null) {
            val leftWords = ContextualReranker.extractLeftWords(request.leftContext, maxWords = 4)
                .ifEmpty { listOf(previous) }
            val predicted = tlm.predictNext(leftWords, topK = 3)
            for (idx in predicted.indices) {
                val word = predicted[idx]
                if (learning.isSuppressed(word)) continue
                if (!seen.add(word)) continue
                result += Candidate(
                    text = word,
                    hint = lexicon?.entryForWord(word)?.roman,
                    kind = CandidateKind.PREDICTION,
                    score = Int.MAX_VALUE - 10 - idx,
                )
            }
        }

        if (lexicon != null) {
            for ((word, count) in lexicon.bigrams.successors(previous, LIMIT)) {
                if (learning.isSuppressed(word)) continue
                if (!seen.add(word)) continue
                result += Candidate(
                    text = word,
                    // Bigram keys and values are Devanagari, so the romanization
                    // hint comes from the Devanagari index, not the roman trie.
                    hint = lexicon.entryForWord(word)?.roman,
                    kind = CandidateKind.PREDICTION,
                    score = scoreOf(
                        frequency = lexicon.frequencyOf(word),
                        bigram = count * BUNDLED_BIGRAM_WEIGHT,
                        boost = learning.personalBoost(word),
                        exactKey = false,
                    ),
                )
            }
        }

        for (word in learning.nextWords(previous, LIMIT)) {
            if (learning.isSuppressed(word.word)) continue
            if (!seen.add(word.word)) continue
            result += Candidate(
                text = word.word,
                kind = CandidateKind.PREDICTION,
                score = scoreOf(
                    frequency = lexicon?.frequencyOf(word.word) ?: 0,
                    bigram = word.hits * LEARNED_BIGRAM_WEIGHT,
                    boost = learning.personalBoost(word.word),
                    exactKey = false,
                ),
            )
        }

        result.sortWith(BY_SCORE_DESCENDING)
        return if (result.size > MAX_CANDIDATES) ArrayList(result.subList(0, MAX_CANDIDATES)) else result
    }

    private fun bigramScore(previousWord: String?, candidate: String): Int {
        if (previousWord.isNullOrEmpty()) return 0
        val bundled = lexiconProvider()?.bigrams?.score(previousWord, candidate) ?: 0
        val learned = learning.bigramScore(previousWord, candidate)
        return bundled * BUNDLED_BIGRAM_WEIGHT + learned * LEARNED_BIGRAM_WEIGHT
    }

    private fun scoreOf(frequency: Int, bigram: Int, boost: Int, exactKey: Boolean): Int {
        val frequencyScore = if (frequency <= 0) 0 else (Math.log(frequency.toDouble() + 1.0) * FREQUENCY_SCALE).toInt()
        return frequencyScore + bigram + boost + if (exactKey) EXACT_KEY_BONUS else 0
    }

    companion object {
        const val MAX_CANDIDATES = 8
        const val GLIDE_SHIFT_OFF = 0
        const val GLIDE_SHIFT_TITLE = 1
        const val GLIDE_SHIFT_LOCKED = 2
        private const val LIMIT = 8
        private const val COLD_START_LIMIT = 6
        private const val FREQUENCY_SCALE = 1_000.0
        private const val EXACT_KEY_BONUS = 2_000
        private const val BUNDLED_BIGRAM_WEIGHT = 40
        private const val LEARNED_BIGRAM_WEIGHT = 35
        private const val LITERAL_TRANSLITERATION_SCORE = Int.MAX_VALUE - 1
        private const val OVERRIDE_SCORE = 10_001
        private const val PERSONAL_EXACT_SHORTCUT_SCORE = 1_000_000
        private const val PERSONAL_PREFIX_SHORTCUT_SCORE = 500_000
        private const val ENGLISH_CORRECTION_BASE_BONUS = 15_000
        internal const val MAX_EMOJI_CANDIDATES = 2
        private const val EMOJI_BASE_SCORE = 5_000

        internal fun applyGlideShiftCase(word: String, shiftMode: Int): String {
            if (word.isEmpty()) return word
            return when (shiftMode) {
                GLIDE_SHIFT_LOCKED -> word.uppercase(java.util.Locale.US)
                GLIDE_SHIFT_TITLE -> {
                    val first = word[0]
                    if (first in 'a'..'z') (first - 32) + word.substring(1) else word
                }
                else -> word
            }
        }

        private val BY_SCORE_DESCENDING = Comparator<Candidate> { a, b -> b.score.compareTo(a.score) }

        internal data class EnglishCandidateResult(
            val candidates: List<Candidate>,
            val autoCorrection: String?,
        )

        /**
         * Pure offline English candidate builder combining:
         *  1. literal input pinned in slot 0;
         *  2. matching [np.com.nepalikeyboard.data.PersonalWord] shortcuts ahead of dictionary completions;
         *  3. [EnglishLexicon] prefix completions with learned unigram/bigram boosts and case preservation;
         *  4. bounded edit-distance spelling corrections (1–2 edits including adjacent transpositions) for unknown words.
         */
        internal fun buildEnglishCandidates(
            buffer: String,
            previousWord: String?,
            lexicon: EnglishLexicon?,
            learning: LearningRepository,
            personalWords: List<np.com.nepalikeyboard.data.PersonalWord> = learning.personalState.value,
            maxCandidates: Int = MAX_CANDIDATES,
            autoCorrectEnabled: Boolean = false,
        ): List<Candidate> = buildEnglishCandidateResult(
            buffer = buffer,
            previousWord = previousWord,
            lexicon = lexicon,
            learning = learning,
            personalWords = personalWords,
            maxCandidates = maxCandidates,
            autoCorrectEnabled = autoCorrectEnabled,
        ).candidates

        /**
         * Builds the English candidate list and captures the top case-preserved fuzzy correction target
         * from a single [EnglishLexicon.fuzzyCorrections] traversal so Space/punctuation commits can
         * reuse it without touching the trie on the main thread.
         */
        internal fun buildEnglishCandidateResult(
            buffer: String,
            previousWord: String?,
            lexicon: EnglishLexicon?,
            learning: LearningRepository,
            personalWords: List<np.com.nepalikeyboard.data.PersonalWord> = learning.personalState.value,
            maxCandidates: Int = MAX_CANDIDATES,
            autoCorrectEnabled: Boolean = false,
        ): EnglishCandidateResult {
            if (buffer.isEmpty()) return EnglishCandidateResult(emptyList(), autoCorrection = null)
            val lowercase = EnglishLexicon.asciiLowercase(buffer)
            val result = ArrayList<Candidate>(maxCandidates)
            val seen = HashSet<String>(maxCandidates * 2)

            // (1) Literal buffer always leads the strip.
            result += Candidate(text = buffer, kind = CandidateKind.LITERAL, score = Int.MAX_VALUE)
            seen.add(buffer.lowercase())

            val ranked = ArrayList<Candidate>(maxCandidates * 2)
            var hasExactPersonalWord = learning.isPersonal(buffer) || learning.isPersonal(lowercase)

            // (2) Personal shortcuts / dictionary entries rank ahead of general dictionary completions.
            for (word in personalWords) {
                if (learning.isSuppressed(word.word)) continue
                val romanKey = word.roman.trim()
                val romanLower = EnglishLexicon.asciiLowercase(romanKey)
                val wordLower = EnglishLexicon.asciiLowercase(word.word)
                if (wordLower == lowercase) hasExactPersonalWord = true

                val exactShortcut = romanLower.isNotEmpty() && romanLower == lowercase
                val prefixShortcut = romanLower.isNotEmpty() && romanLower.startsWith(lowercase)
                val prefixWord = !word.word.any { np.com.nepalikeyboard.engine.unicode.Devanagari.isDevanagariBlock(it) } &&
                    wordLower.startsWith(lowercase)

                if (!exactShortcut && !prefixShortcut && !prefixWord) continue
                if (word.word.equals(buffer, ignoreCase = true)) continue
                if (!seen.add(wordLower)) continue

                val baseScore = when {
                    exactShortcut -> PERSONAL_EXACT_SHORTCUT_SCORE
                    prefixShortcut -> PERSONAL_PREFIX_SHORTCUT_SCORE
                    else -> PERSONAL_PREFIX_SHORTCUT_SCORE - 50_000
                }
                ranked += Candidate(
                    text = word.word,
                    hint = romanKey.takeIf { it.isNotEmpty() },
                    kind = CandidateKind.PERSONAL,
                    score = baseScore + word.hits * 100 + learning.personalBoost(word.word),
                )
            }

            var autoCorrection: String? = null
            if (lexicon != null) {
                val isKnown = hasExactPersonalWord || lexicon.isKnownWord(lowercase)

                // (3) Bounded edit-distance corrections for unknown words (1–2 edits + transpositions).
                //     A single fuzzyCorrections traversal feeds both the slot-1 autocorrect pill
                //     (when autoCorrectEnabled) and the precomputed async commit target.
                if (!isKnown && lowercase.length >= 2) {
                    val corrections = lexicon.fuzzyCorrections(lowercase, maxDistance = 2, limit = LIMIT)
                    autoCorrection = corrections
                        .firstOrNull { !learning.isSuppressed(it.word) }
                        ?.let { EnglishLexicon.applyCase(buffer, it.word) }
                    if (autoCorrectEnabled && autoCorrection != null && !autoCorrection.equals(buffer, ignoreCase = true)) {
                        val targetLower = EnglishLexicon.asciiLowercase(autoCorrection)
                        seen.add(targetLower)
                        ranked.removeAll { EnglishLexicon.asciiLowercase(it.text) == targetLower }
                        if (result.size < maxCandidates) {
                            result += Candidate(
                                text = autoCorrection,
                                kind = CandidateKind.LEXICAL,
                                score = Int.MAX_VALUE - 1,
                                autoCorrect = true,
                            )
                        }
                    }
                    for (correction in corrections) {
                        if (learning.isSuppressed(correction.word)) continue
                        val cased = EnglishLexicon.applyCase(buffer, correction.word)
                        if (cased.equals(buffer, ignoreCase = true)) continue
                        if (!seen.add(correction.word)) continue
                        val learnedBoost = maxOf(
                            learning.personalBoost(cased),
                            learning.personalBoost(correction.word),
                        )
                        val learnedBigram = englishBigramScore(learning, previousWord, cased, correction.word)
                        ranked += Candidate(
                            text = cased,
                            kind = CandidateKind.LEXICAL,
                            score = ENGLISH_CORRECTION_BASE_BONUS + correction.score + learnedBoost + learnedBigram,
                        )
                    }
                }

                // (4) Frequency-ranked prefix completions from CompactTrie.
                for (entry in lexicon.prefixCompletions(lowercase, LIMIT)) {
                    if (learning.isSuppressed(entry.word)) continue
                    val cased = EnglishLexicon.applyCase(buffer, entry.word)
                    if (cased.equals(buffer, ignoreCase = true)) continue
                    if (!seen.add(entry.word)) continue
                    val learnedBoost = maxOf(
                        learning.personalBoost(cased),
                        learning.personalBoost(entry.word),
                    )
                    val learnedBigram = englishBigramScore(learning, previousWord, cased, entry.word)
                    val freqScore = if (entry.frequency <= 0) 0 else (Math.log(entry.frequency.toDouble() + 1.0) * FREQUENCY_SCALE).toInt()
                    ranked += Candidate(
                        text = cased,
                        kind = CandidateKind.LEXICAL,
                        score = freqScore + learnedBoost + learnedBigram,
                    )
                }
            }

            ranked.sortWith(BY_SCORE_DESCENDING)
            for (candidate in ranked) {
                if (result.size >= maxCandidates) break
                result += candidate
            }
            return EnglishCandidateResult(candidates = result, autoCorrection = autoCorrection)
        }

        private fun englishBigramScore(
            learning: LearningRepository,
            previousWord: String?,
            casedCandidate: String,
            lowerCandidate: String,
        ): Int {
            if (previousWord.isNullOrEmpty()) return 0
            val prevLower = EnglishLexicon.asciiLowercase(previousWord)
            val hits = maxOf(
                learning.bigramScore(previousWord, casedCandidate),
                learning.bigramScore(previousWord, lowerCandidate),
                learning.bigramScore(prevLower, lowerCandidate),
                learning.bigramScore(prevLower, casedCandidate),
            )
            return hits * LEARNED_BIGRAM_WEIGHT
        }

        internal fun buildTlmCandidates(
            buffer: String,
            words: List<String>,
            joins: BooleanArray,
            keepLatin: Boolean,
            personalWords: List<np.com.nepalikeyboard.data.PersonalWord>,
            preferredOverride: String? = null,
            isSuppressed: (String) -> Boolean = { false },
        ): List<Candidate> {
            val result = ArrayList<Candidate>(MAX_CANDIDATES)
            val seen = HashSet<String>()
            val lowercase = PhoneticEngine.asciiLowercase(buffer)
            // The letters exactly as typed always lead the strip (Gboard order); the TinyLM pick is the highlighted chip right after it unless kept Latin.
            result += Candidate(text = buffer, kind = CandidateKind.LITERAL, score = Int.MAX_VALUE)
            seen.add(buffer)
            seen.add(lowercase)

            val activeOverride = if (
                !keepLatin &&
                !preferredOverride.isNullOrBlank() &&
                !preferredOverride.equals(buffer, ignoreCase = true) &&
                !isSuppressed(preferredOverride)
            ) {
                preferredOverride
            } else {
                null
            }

            var hasPrimaryTransliteration = false
            if (activeOverride != null && seen.add(activeOverride)) {
                val overrideIndex = words.indexOf(activeOverride)
                val overrideJoin = if (overrideIndex >= 0) joins.getOrElse(overrideIndex) { false } else false
                result += Candidate(
                    text = activeOverride,
                    hint = buffer,
                    kind = CandidateKind.TRANSLITERATION,
                    score = OVERRIDE_SCORE,
                    joinPrev = overrideJoin,
                )
                hasPrimaryTransliteration = true
            }

            for ((index, word) in words.withIndex()) {
                if (isSuppressed(word)) continue
                if (word.equals(buffer, ignoreCase = true) || !seen.add(word)) continue
                val isPrimaryTransliteration = !keepLatin && !hasPrimaryTransliteration
                result += Candidate(
                    text = word,
                    hint = if (isPrimaryTransliteration) buffer else null,
                    kind = if (isPrimaryTransliteration) CandidateKind.TRANSLITERATION else CandidateKind.LEXICAL,
                    score = 10_000 - index,
                    joinPrev = joins.getOrElse(index) { false },
                )
                if (isPrimaryTransliteration) hasPrimaryTransliteration = true
            }
            // A word the user taught the keyboard for exactly this roman key goes right behind the top pick,
            // except when the literal Latin chip itself is the promoted target or matches the personal word.
            if (!keepLatin) {
                val personal = personalWords.firstOrNull {
                    it.roman.isNotEmpty() &&
                        it.roman.lowercase() == lowercase &&
                        !it.word.equals(buffer, ignoreCase = true) &&
                        !isSuppressed(it.word) &&
                        it.word !in seen
                }
                if (personal != null) {
                    val insertIndex = if (activeOverride != null) minOf(2, result.size) else minOf(1, result.size)
                    result.add(
                        insertIndex,
                        Candidate(text = personal.word, hint = personal.roman, kind = CandidateKind.PERSONAL, score = 9_000),
                    )
                }
            }
            return if (result.size > MAX_CANDIDATES) ArrayList(result.subList(0, MAX_CANDIDATES)) else result
        }

        /**
         * Builds up to [maxEmojis] deduplicated [CandidateKind.EMOJI] chips for [tokens],
         * boosting emojis present in [recentEmojis] ahead of unused matches.
         */
        internal fun buildEmojiCandidates(
            tokens: List<String>,
            recentEmojis: List<String> = emptyList(),
            maxEmojis: Int = MAX_EMOJI_CANDIDATES,
        ): List<Candidate> {
            val matches = EmojiCatalog.suggest(
                tokens = tokens,
                recentEmojis = recentEmojis,
                limit = maxEmojis,
            )
            if (matches.isEmpty()) return emptyList()
            val result = ArrayList<Candidate>(matches.size)
            for (index in matches.indices) {
                val entry = matches[index]
                result += Candidate(
                    text = entry.emoji,
                    display = entry.emoji,
                    hint = EmojiCatalog.labelFor(entry),
                    kind = CandidateKind.EMOJI,
                    score = EMOJI_BASE_SCORE - index,
                )
            }
            return result
        }

        /**
         * Inserts up to [MAX_EMOJI_CANDIDATES] deduplicated [emojis] right after the primary
         * literal and transliteration (or active autocorrect) candidates without exceeding
         * [maxCandidates].
         */
        internal fun mergeEmojiCandidates(
            base: List<Candidate>,
            emojis: List<Candidate>,
            maxCandidates: Int = MAX_CANDIDATES,
        ): List<Candidate> {
            if (emojis.isEmpty()) return base
            val insertAt = when {
                base.size >= 2 &&
                    base[0].kind == CandidateKind.LITERAL &&
                    (base[1].kind == CandidateKind.TRANSLITERATION || base[1].autoCorrect) -> 2
                base.isNotEmpty() &&
                    (base[0].kind == CandidateKind.LITERAL || base[0].kind == CandidateKind.TRANSLITERATION) -> 1
                else -> 0
            }
            val merged = ArrayList<Candidate>(minOf(base.size + emojis.size, maxCandidates))
            val seen = HashSet<String>(maxCandidates * 2)
            for (i in 0 until insertAt) {
                if (merged.size >= maxCandidates) break
                val c = base[i]
                if (seen.add(c.text)) merged += c
            }
            var emojiCount = 0
            for (e in emojis) {
                if (merged.size >= maxCandidates || emojiCount >= MAX_EMOJI_CANDIDATES) break
                if (seen.add(e.text)) {
                    merged += e
                    emojiCount++
                }
            }
            for (i in insertAt until base.size) {
                if (merged.size >= maxCandidates) break
                val c = base[i]
                if (seen.add(c.text)) merged += c
            }
            return merged
        }

        /**
         * Inserts [utilities] right after the primary transliteration pick (keeping literal and
         * transliteration first) without duplicating existing candidates or exceeding [maxCandidates].
         */
        internal fun mergeUtilityCandidates(
            base: List<Candidate>,
            utilities: List<Candidate>,
            maxCandidates: Int = MAX_CANDIDATES,
        ): List<Candidate> {
            if (utilities.isEmpty()) return base
            val insertAt = when {
                base.size >= 2 &&
                    base[0].kind == CandidateKind.LITERAL &&
                    (base[1].kind == CandidateKind.TRANSLITERATION || base[1].autoCorrect) -> 2
                base.isNotEmpty() &&
                    (base[0].kind == CandidateKind.LITERAL || base[0].kind == CandidateKind.TRANSLITERATION) -> 1
                else -> 0
            }
            val merged = ArrayList<Candidate>(minOf(base.size + utilities.size, maxCandidates))
            val seen = HashSet<String>(maxCandidates * 2)
            for (i in 0 until insertAt) {
                val c = base[i]
                if (seen.add(c.text)) merged += c
            }
            for (u in utilities) {
                if (merged.size >= maxCandidates) break
                if (seen.add(u.text)) merged += u
            }
            for (i in insertAt until base.size) {
                if (merged.size >= maxCandidates) break
                val c = base[i]
                if (seen.add(c.text)) merged += c
            }
            return merged
        }
    }
}
