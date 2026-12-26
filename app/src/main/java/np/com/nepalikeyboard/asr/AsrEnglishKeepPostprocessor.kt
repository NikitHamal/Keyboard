package np.com.nepalikeyboard.asr

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import np.com.nepalikeyboard.tlm.Keys
import kotlin.math.min

/**
 * Parsed English-keep lists from `assets/tlm/config.json`.
 */
data class TlmKeepWordsConfig(
    val keep: List<String> = emptyList(),
    val chatKeep: List<String> = emptyList(),
) {
    fun words(includeChatKeep: Boolean): List<String> =
        if (includeChatKeep && chatKeep.isNotEmpty()) keep + chatKeep else keep
}

/**
 * Single Devanagari-to-Latin restoration performed by [AsrEnglishKeepPostprocessor].
 */
data class EnglishKeepReplacement(
    val originalDevanagari: String,
    val restoredLatin: String,
)

/**
 * Result of applying [AsrEnglishKeepPostprocessor] to an ASR hypothesis or transcript.
 */
data class EnglishKeepResult(
    val originalText: String,
    val text: String,
    val replacements: List<EnglishKeepReplacement>,
) {
    val hasReplacements: Boolean get() = replacements.isNotEmpty()
    val replacementCount: Int get() = replacements.size
}

/**
 * Lightweight, offline, on-device code-switching post-processor for mixed Nepali-English
 * (Nepanglish) voice dictation.
 *
 * Shrota Swara ASR outputs Devanagari-only tokens even when speakers mix English tech,
 * brand, academic, or workplace terms into Nepali sentences (e.g. `वाइफाइ`, `क्युआर`,
 * `इसेवा`, `असाइनमेन्ट`, `मीटिङ`). This processor uses [Keys.hdkey] and [Keys.dkey]
 * phonetic keys from `TlmEngine` to recognize those Devanagari spellings (including
 * vowel-length, sibilant, retroflex, and attached Nepali postposition variants) and
 * restore them to canonical Latin script.
 *
 * Precision guard:
 * - Short phonetic keys (`dkey.length < MIN_FUZZY_DKEY_LEN`) match only via exact
 *   [Keys.hdkey] (preserving vowels and consonant places) to prevent collisions with
 *   native Nepali words (e.g. `पालन` vs `प्लान`, `काम` vs `कम`).
 * - Common native Nepali words are explicitly protected in [NEPALI_PROTECTED_HDKEYS].
 */
open class AsrEnglishKeepPostprocessor(
    extraKeepWords: Collection<String> = emptyList(),
) {
    private val exactHdMap: HashMap<String, String>
    private val fuzzyDkeyMap: HashMap<String, String>
    private val phraseHdMap: HashMap<String, String>
    private val phraseDkeyMap: HashMap<String, String>

    init {
        val exact = HashMap<String, String>(SINGLE_WORD_ENTRIES.size * 3)
        val fuzzy = HashMap<String, String>(SINGLE_WORD_ENTRIES.size * 2)

        for (entry in SINGLE_WORD_ENTRIES) {
            for (seed in entry.devaSeeds) {
                val hd = Keys.hdkey(seed)
                if (hd.isNotEmpty() && hd !in NEPALI_PROTECTED_HDKEYS) {
                    exact.putIfAbsent(hd, entry.latin)
                }
                val dk = Keys.dkey(seed)
                if (dk.length >= MIN_FUZZY_DKEY_LEN && dk !in NEPALI_PROTECTED_DKEYS) {
                    fuzzy.putIfAbsent(dk, entry.latin)
                }
            }
        }

        // Optional dynamic Latin keep words (e.g. user-kept Latin terms or TLM keep list)
        // indexed via Keys.rkey only when long enough to avoid native Nepali collisions.
        for (rawWord in extraKeepWords) {
            val word = rawWord.trim()
            if (word.length < MIN_DYNAMIC_LATIN_LEN) continue
            if (!isPlainAsciiWord(word)) continue
            val rk = Keys.rkey(word)
            if (rk.length >= MIN_DYNAMIC_RKEY_LEN && rk !in NEPALI_PROTECTED_DKEYS) {
                fuzzy.putIfAbsent(rk, word)
            }
            val dynamicSeeds = DYNAMIC_DEVANAGARI_SEEDS[word.lowercase()]
            if (dynamicSeeds != null) {
                for (seed in dynamicSeeds) {
                    val hd = Keys.hdkey(seed)
                    if (hd.isNotEmpty() && hd !in NEPALI_PROTECTED_HDKEYS) {
                        exact.putIfAbsent(hd, word)
                    }
                    val dk = Keys.dkey(seed)
                    if (dk.length >= MIN_FUZZY_DKEY_LEN && dk !in NEPALI_PROTECTED_DKEYS) {
                        fuzzy.putIfAbsent(dk, word)
                    }
                }
            }
        }

        val pHd = HashMap<String, String>(PHRASE_ENTRIES.size * 2)
        val pDk = HashMap<String, String>(PHRASE_ENTRIES.size * 2)
        for (entry in PHRASE_ENTRIES) {
            for (seed in entry.devaSeeds) {
                val parts = seed.split(' ')
                if (parts.size != 2) continue
                val hk = "${Keys.hdkey(parts[0])} ${Keys.hdkey(parts[1])}"
                pHd.putIfAbsent(hk, entry.latin)
                val dk0 = Keys.dkey(parts[0])
                val dk1 = Keys.dkey(parts[1])
                if (dk0.isNotEmpty() && dk1.isNotEmpty() && dk0.length + dk1.length >= MIN_FUZZY_DKEY_LEN) {
                    pDk.putIfAbsent("$dk0 $dk1", entry.latin)
                }
            }
        }

        exactHdMap = exact
        fuzzyDkeyMap = fuzzy
        phraseHdMap = pHd
        phraseDkeyMap = pDk
    }

    /**
     * Restores phonetically transliterated English words in [text] to Latin script while
     * preserving punctuation, spacing, newlines, and attached Nepali postpositions.
     */
    open fun apply(text: String): EnglishKeepResult {
        if (text.isBlank()) {
            return EnglishKeepResult(originalText = text, text = text, replacements = emptyList())
        }
        val tokens = tokenizePreservingWhitespace(text)
        val out = StringBuilder(text.length + 16)
        val replacements = ArrayList<EnglishKeepReplacement>(4)

        var i = 0
        while (i < tokens.size) {
            val tok = tokens[i]
            if (tok.isWhitespace) {
                out.append(tok.raw)
                i++
                continue
            }

            // Try 2-word Devanagari phrase match when separated by a single space (no newline).
            if (i + 2 < tokens.size &&
                tokens[i + 1].isWhitespace &&
                !tokens[i + 1].raw.contains('\n') &&
                !tokens[i + 2].isWhitespace
            ) {
                val w1 = splitEdgePunctuation(tok.raw)
                val w2 = splitEdgePunctuation(tokens[i + 2].raw)
                if (w1.trailing.isEmpty() && w2.leading.isEmpty() &&
                    containsDevanagari(w1.core) && containsDevanagari(w2.core)
                ) {
                    val phraseMatch = lookupTwoWordPhrase(w1.core, w2.core)
                    if (phraseMatch != null) {
                        out.append(w1.leading).append(phraseMatch).append(w2.trailing)
                        replacements.add(
                            EnglishKeepReplacement(
                                originalDevanagari = "${w1.core} ${w2.core}",
                                restoredLatin = phraseMatch,
                            ),
                        )
                        i += 3
                        continue
                    }
                }
            }

            val parts = splitEdgePunctuation(tok.raw)
            if (parts.core.isNotEmpty() && containsDevanagari(parts.core)) {
                val match = lookupSingleWord(parts.core)
                if (match != null) {
                    out.append(parts.leading).append(match).append(parts.trailing)
                    replacements.add(
                        EnglishKeepReplacement(
                            originalDevanagari = parts.core,
                            restoredLatin = match,
                        ),
                    )
                    i++
                    continue
                }
            }

            out.append(tok.raw)
            i++
        }

        val finalText = if (replacements.isEmpty()) text else out.toString()
        return EnglishKeepResult(
            originalText = text,
            text = finalText,
            replacements = replacements,
        )
    }

    /**
     * Computes a small bounded log-score bonus for top-K beam hypothesis rescoring.
     * Helps promote hypotheses that form valid English-keep words (e.g. `वाइफाइ` -> `WiFi`)
     * over acoustically similar garbled Devanagari splits (`बाइ भाइ`).
     */
    fun scoreBoost(result: EnglishKeepResult): Float {
        if (!result.hasReplacements) return 0f
        return min(MAX_RESCORE_BOOST, result.replacementCount * PER_WORD_RESCORE_BOOST)
    }

    internal fun lookupSingleWord(devaWord: String): String? {
        val hd = Keys.hdkey(devaWord)
        if (hd.isEmpty() || hd in NEPALI_PROTECTED_HDKEYS) return null

        // 1. Direct exact hdkey match (highest precision).
        exactHdMap[hd]?.let { return it }

        // 2. Fuzzy phonetic dkey match for words with sufficiently long skeleton.
        val dk = Keys.dkey(devaWord)
        if (dk.length >= MIN_FUZZY_DKEY_LEN && dk !in NEPALI_PROTECTED_DKEYS) {
            fuzzyDkeyMap[dk]?.let { return it }
        }

        // 3. Attached Nepali postposition / plural suffix (e.g. `वाइफाइको` -> `WiFiको`, `इसेवामा` -> `eSewaमा`).
        for (suffix in ATTACHABLE_NEPALI_SUFFIXES) {
            if (devaWord.length > suffix.length + 1 && devaWord.endsWith(suffix)) {
                val stem = devaWord.substring(0, devaWord.length - suffix.length)
                val stemHd = Keys.hdkey(stem)
                if (stemHd.isEmpty() || stemHd in NEPALI_PROTECTED_HDKEYS) continue
                val restoredStem = exactHdMap[stemHd] ?: run {
                    val stemDk = Keys.dkey(stem)
                    if (stemDk.length >= MIN_FUZZY_DKEY_LEN && stemDk !in NEPALI_PROTECTED_DKEYS) {
                        fuzzyDkeyMap[stemDk]
                    } else {
                        null
                    }
                }
                if (restoredStem != null) {
                    return restoredStem + suffix
                }
            }
        }

        return null
    }

    private fun lookupTwoWordPhrase(w1: String, w2: String): String? {
        val hd1 = Keys.hdkey(w1)
        val hd2 = Keys.hdkey(w2)
        phraseHdMap["$hd1 $hd2"]?.let { return it }

        // Also handle attached postposition on second word of phrase (e.g. `वाइ फाइको` -> `WiFiको`).
        for (suffix in ATTACHABLE_NEPALI_SUFFIXES) {
            if (w2.length > suffix.length + 1 && w2.endsWith(suffix)) {
                val stem2 = w2.substring(0, w2.length - suffix.length)
                val stemHd2 = Keys.hdkey(stem2)
                phraseHdMap["$hd1 $stemHd2"]?.let { return it + suffix }
                val dk1 = Keys.dkey(w1)
                val stemDk2 = Keys.dkey(stem2)
                if (dk1.isNotEmpty() && stemDk2.isNotEmpty()) {
                    phraseDkeyMap["$dk1 $stemDk2"]?.let { return it + suffix }
                }
            }
        }

        val dk1 = Keys.dkey(w1)
        val dk2 = Keys.dkey(w2)
        if (dk1.isNotEmpty() && dk2.isNotEmpty()) {
            phraseDkeyMap["$dk1 $dk2"]?.let { return it }
        }
        return null
    }

    private data class RawToken(
        val raw: String,
        val isWhitespace: Boolean,
    )

    private data class PunctSplit(
        val leading: String,
        val core: String,
        val trailing: String,
    )

    private data class SeedEntry(
        val latin: String,
        val devaSeeds: List<String>,
    )

    @Serializable
    private data class TlmConfigKeepTiersJson(
        val chat: List<String> = emptyList(),
    )

    @Serializable
    private data class TlmConfigKeepJson(
        val keep: List<String> = emptyList(),
        @SerialName("keep_tiers") val keepTiers: TlmConfigKeepTiersJson = TlmConfigKeepTiersJson(),
    )

    companion object {
        const val PER_WORD_RESCORE_BOOST = 0.45f
        const val MAX_RESCORE_BOOST = 1.80f

        private const val MIN_FUZZY_DKEY_LEN = 4
        private const val MIN_DYNAMIC_LATIN_LEN = 5
        private const val MIN_DYNAMIC_RKEY_LEN = 5

        private val configJson = Json { ignoreUnknownKeys = true }

        /** Default singleton backed by the curated Nepal tech / English-keep phonetic table. */
        val DEFAULT: AsrEnglishKeepPostprocessor by lazy { AsrEnglishKeepPostprocessor() }

        /**
         * Parses `keep` and `keep_tiers.chat` lists from `assets/tlm/config.json`.
         * Call off the main thread.
         */
        fun parseTlmKeepWordsConfig(jsonText: String): TlmKeepWordsConfig {
            if (jsonText.isBlank()) return TlmKeepWordsConfig()
            val decoded = configJson.decodeFromString(TlmConfigKeepJson.serializer(), jsonText)
            return TlmKeepWordsConfig(
                keep = decoded.keep,
                chatKeep = decoded.keepTiers.chat,
            )
        }

        /**
         * Builds a dynamic [AsrEnglishKeepPostprocessor] combining the curated table with
         * `config.json` keep words, optional `keep_tiers.chat` words gated by [includeChatKeep],
         * and user-learned Latin words from [np.com.nepalikeyboard.data.LearningRepository].
         */
        fun fromConfigAndLearned(
            config: TlmKeepWordsConfig,
            includeChatKeep: Boolean,
            learnedLatinWords: Collection<String> = emptyList(),
        ): AsrEnglishKeepPostprocessor {
            val extra = ArrayList<String>(
                config.keep.size +
                    (if (includeChatKeep) config.chatKeep.size else 0) +
                    learnedLatinWords.size,
            )
            extra.addAll(config.keep)
            if (includeChatKeep) {
                extra.addAll(config.chatKeep)
            }
            extra.addAll(learnedLatinWords)
            return AsrEnglishKeepPostprocessor(extraKeepWords = extra)
        }

        /**
         * Longest-first Nepali postpositions and plural markers that [BoundaryPostprocessor]
         * or speakers frequently attach to English nouns.
         */
        private val ATTACHABLE_NEPALI_SUFFIXES: List<String> = listOf(
            "हरूलाई", "हरुलाई",
            "हरूमा", "हरुमा",
            "हरूको", "हरुको",
            "हरूका", "हरुका",
            "हरूकी", "हरुकी",
            "हरूले", "हरुले",
            "हरूबाट", "हरुबाट",
            "हरूसँग", "हरुसँग",
            "हरू", "हरु",
            "लाई", "बाट", "सँग", "देखि", "सम्म",
            "को", "का", "की", "मा", "ले",
        )

        /**
         * Common native Nepali words whose phonetic keys must never be hijacked by English
         * restorations (either curated or dynamic user vocabulary).
         */
        private val NEPALI_PROTECTED_WORDS: List<String> = listOf(
            "नेपाल", "नेपाली", "काठमाडौँ", "काठमाडौं", "पोखरा", "ललितपुर", "भक्तपुर",
            "पालन", "दत्त", "खल्ती", "दराज", "नागरिक", "लोकसेवा", "कल", "कम", "काम",
            "नाम", "राम", "घर", "दिन", "रात", "पानी", "पनि", "मेरो", "तिम्रो", "हाम्रो",
            "तपाईं", "तिमी", "उनी", "हामी", "के", "कहाँ", "कहिले", "किन", "कस्तो", "हो",
            "छ", "छन्", "छु", "थियो", "भने", "तर", "अनि", "र", "वा", "मा", "को", "ले",
            "बाट", "लाई", "सँग", "पर्छ", "पर्ने", "गर्ने", "गरेको", "गर्न", "भन्नु", "लेख्न",
            "पढ्न", "जान", "आउन", "खान", "बस्न", "हेर्न", "सुन्न", "बोल्न", "ठिक", "राम्रो",
            "नराम्रो", "धेरै", "थोरै", "आज", "भोलि", "हिजो", "अहिले", "पछि", "अघि",
            "समय", "पैसा", "सडक", "बजार", "विद्यालय", "अस्पताल", "सरकार", "देश", "भाषा",
        )

        private val NEPALI_PROTECTED_HDKEYS: Set<String> =
            NEPALI_PROTECTED_WORDS.map { Keys.hdkey(it) }.toHashSet()

        private val NEPALI_PROTECTED_DKEYS: Set<String> =
            NEPALI_PROTECTED_WORDS.map { Keys.dkey(it) }.filter { it.isNotEmpty() }.toHashSet()

        /**
         * Devanagari phonetic seeds activated ONLY when the corresponding Latin term is
         * supplied in `extraKeepWords` (e.g. from `tlm/config.json` `keep` or `keep_tiers.chat`),
         * bridging English orthography where `Keys.rkey` diverges from Devanagari pronunciation.
         */
        private val DYNAMIC_DEVANAGARI_SEEDS: Map<String, List<String>> = mapOf(
            "answer" to listOf("आन्सर", "एन्सर"),
            "cringe" to listOf("क्रिन्ज", "क्रिञ्ज"),
            "electron" to listOf("इलेक्ट्रोन", "इलेक्ट्रन"),
            "lowkey" to listOf("लोकी", "लोकि"),
            "maths" to listOf("म्याथ्स", "मैथ्स"),
            "paper" to listOf("पेपर"),
        )

        private fun e(latin: String, vararg deva: String) = SeedEntry(latin, deva.toList())

        /**
         * Two-word Devanagari ASR outputs that correspond to a single English tech/brand term.
         */
        private val PHRASE_ENTRIES: List<SeedEntry> = listOf(
            e("WiFi", "वाइ फाइ", "वाई फाई", "वाइ फाई", "वाई फाइ"),
            e("QR", "क्यु आर", "क्यू आर", "क्यु आर्"),
            e("eSewa", "इ सेवा", "ई सेवा"),
            e("email", "इ मेल", "ई मेल"),
            e("YouTube", "यु ट्युब", "यू ट्युब", "यु टुब"),
            e("ChatGPT", "च्याट जिपिटी", "च्याट जीपीटी", "च्याट जिपिटि"),
            e("Google Meet", "गुगल मिट", "गुगल मीट"),
            e("screenshot", "स्क्रिन सट", "स्क्रीन सट", "स्क्रिन शट", "स्क्रीन शट"),
            e("homework", "होम वर्क", "होम वर्क्"),
            e("login", "लग इन", "लग इन्"),
            e("logout", "लग आउट", "लग आउत्"),
            e("signup", "साइन अप", "साईन अप"),
            e("iPhone", "आइ फोन", "आई फोन"),
            e("iPad", "आइ प्याड", "आई प्याड"),
            e("WorldLink", "वर्ल्ड लिंक", "वर्ड लिंक", "वर्ल्ड लिङ्क", "वर्ड लिङ्क"),
            e("Ncell", "एन सेल"),
            e("NTC", "एन टि सी", "एन टी सी"),
            e("Fonepay", "फोन पे"),
            e("ConnectIPS", "कनेक्ट आइपिएस", "कनेक्ट आईपीएस"),
            e("video call", "भिडियो कल", "भिडिओ कल"),
            e("voice typing", "भ्वाइस टाइपिङ", "भ्वाइस टाइपिंग"),
            e("mobile banking", "मोबाइल बैंकिङ", "मोबाइल बैंकिंग"),
            e("dark mode", "डार्क मोड"),
            e("live transcribe", "लाइभ ट्रान्सक्राइब", "लाईभ ट्रान्सक्राइब"),
        )

        /**
         * Compact phonetic table of English `keep` / Nepal tech / academic / workplace terms.
         * Each Devanagari seed is indexed by [Keys.hdkey] (exact) and, when `dkey.length >= 4`,
         * by [Keys.dkey] (phonetic skeleton covering vowel-length, retroflex/dental, and
         * sibilant spelling variants produced by streaming CTC ASR).
         */
        private val SINGLE_WORD_ENTRIES: List<SeedEntry> = listOf(
            // Core prompt examples & Nepal fintech / telecom / platforms
            e("WiFi", "वाइफाइ", "वाईफाई", "वाइफाई", "वाईफाइ", "वाइफाय"),
            e("QR", "क्युआर", "क्यूआर", "क्युआर्"),
            e("eSewa", "इसेवा", "ईसेवा"),
            e("assignment", "असाइनमेन्ट", "असाईनमेन्ट", "असाइनमेंट", "असाइन्मेन्ट"),
            e("meeting", "मीटिङ", "मिटिङ", "मीटिंग", "मिटिंग", "मिटिङ्ग", "मीटिङ्ग"),
            e("Fonepay", "फोनपे", "फोनपेय"),
            e("WorldLink", "वर्ल्डलिंक", "वर्ल्डलिङ्क", "वर्डलिंक", "वर्डलिङ्क"),
            e("Vianet", "भायानेट", "भयानेट"),
            e("Ncell", "एनसेल"),
            e("NTC", "एनटीसी", "एनटिसि"),
            e("Pathao", "पठाओ"),
            e("inDrive", "इनड्राइभ", "इन्ड्राइभ"),
            e("ConnectIPS", "कनेक्टआइपीएस", "कनेक्टआइपिएस"),
            e("IOE", "आइओई", "आईओई", "आइओइ"),
            e("NEB", "एनइबी", "एनईबी", "एनइबि"),
            e("CEE", "सीईई", "सिइइ"),

            // Global apps, brands & platforms
            e("YouTube", "युट्युब", "यूट्युब", "युटुब", "यूट्यूब"),
            e("Facebook", "फेसबुक", "फेस्बुक"),
            e("Instagram", "इन्स्टाग्राम", "इन्सटाग्राम", "इंस्टाग्राम"),
            e("Messenger", "मेसेन्जर", "म्यासेन्जर", "मेसेञ्जर"),
            e("WhatsApp", "ह्वाट्सएप", "वाट्सएप", "व्हाट्सएप", "ह्वाट्सएप्प"),
            e("TikTok", "टिकटक", "टिकटोक", "टीकटक"),
            e("Google", "गुगल", "गूगल"),
            e("Gmail", "जिमेल", "जीमेल"),
            e("GitHub", "गिटहब", "गीटहब"),
            e("ChatGPT", "च्याटजिपिटी", "च्याटजीपीटी", "च्याटजिपिटि"),
            e("Zoom", "जुम", "जूम"),
            e("Reddit", "रेडिट", "रेडीट"),
            e("Twitter", "ट्विटर", "टुइटर"),
            e("LinkedIn", "लिंक्डइन", "लिङ्क्डइन"),
            e("Discord", "डिस्कर्ड", "डीस्कर्ड"),
            e("Telegram", "टेलिग्राम", "टेलीग्राम"),
            e("Viber", "भाइबर", "भाईबर"),
            e("Android", "एन्ड्रोइड", "एंड्रोइड", "एन्ड्रोएड"),
            e("iOS", "आइओएस", "आईओएस"),
            e("iPhone", "आइफोन", "आईफोन"),
            e("iPad", "आइप्याड", "आईप्याड"),
            e("Windows", "विन्डोज", "विंडोज", "उइन्डोज"),
            e("Linux", "लिनक्स", "लीनक्स"),
            e("Chrome", "क्रोम"),
            e("Gboard", "जिबोर्ड", "जीबोर्ड"),
            e("Teams", "टिम्स", "टीम्स"),

            // Internet, software, hardware & dev terms (aligned with TLM config.json `keep`)
            e("internet", "इन्टरनेट", "इंटरनेट"),
            e("router", "राउटर", "राऊटर"),
            e("Bluetooth", "ब्लुटुथ", "ब्लूटूथ"),
            e("hotspot", "हटस्पट", "होटस्पट"),
            e("password", "पासवर्ड", "पास्वर्ड"),
            e("username", "युजरनेम", "यूजरनेम"),
            e("login", "लगइन", "लोगिन"),
            e("logout", "लगआउट", "लोगआउट"),
            e("signup", "साइनअप", "साईनअप"),
            e("OTP", "ओटीपी", "ओटिप", "ओटिपी"),
            e("ATM", "एटीएम", "एटिएम"),
            e("email", "इमेल", "ईमेल"),
            e("message", "मेसेज", "म्यासेज"),
            e("download", "डाउनलोड", "डाऊनलोड"),
            e("upload", "अपलोड"),
            e("update", "अपडेट", "अप्डेट"),
            e("install", "इन्स्टल", "इंस्टल", "इन्स्टोल"),
            e("software", "सफ्टवेयर", "सोफ्टवेयर", "सफ्टवेर"),
            e("hardware", "हार्डवेयर", "हार्डवेर"),
            e("browser", "ब्राउजर", "ब्राऊजर"),
            e("application", "एप्लिकेसन", "एप्लीकेसन", "एप्लिकेशन"),
            e("app", "एप", "एप्प", "ऐप"),
            e("apps", "एप्स", "ऐप्स"),
            e("website", "वेबसाइट", "वेबसाईट", "वेभसाइट"),
            e("link", "लिंक", "लिङ्क", "लींक"),
            e("screenshot", "स्क्रिनसट", "स्क्रीनसट", "स्क्रिनशट", "स्क्रीनशट"),
            e("photo", "फोटो"),
            e("video", "भिडियो", "भिडिओ", "विडियो"),
            e("audio", "अडियो", "अडिओ"),
            e("file", "फाइल", "फाईल"),
            e("folder", "फोल्डर"),
            e("PDF", "पीडीएफ", "पिडिएफ", "पिडीएफ"),
            e("URL", "युआरएल", "यूआरएल"),
            e("USB", "युएसबी", "यूएसबी", "युएसबि"),
            e("CPU", "सिपियु", "सीपीयू", "सिपीयु"),
            e("GPU", "जिपियु", "जीपीयू", "जिपीयु"),
            e("SSD", "एसएसडी", "एसएसडि"),
            e("HDD", "एचडीडी", "एचडिडि"),
            e("API", "एपीआई", "एपिआइ", "एपीआइ"),
            e("coding", "कोडिङ", "कोडिंग", "कोडिङ्ग"),
            e("programming", "प्रोग्रामिङ", "प्रोग्रामिंग", "प्रोग्रामिङ्ग"),
            e("Python", "पाइथन", "पाईथन", "पायथन"),
            e("Java", "जाभा", "जावा"),
            e("Kotlin", "कटलिन", "कोटलिन"),
            e("React", "रियाक्ट", "रिएक्ट"),
            e("HTML", "एचटिएमएल", "एचटीएमएल"),
            e("CSS", "सिएसएस", "सीएसएस"),
            e("JSON", "जेसन", "जेसोन"),
            e("SQL", "एसक्युएल", "एसक्यूएल"),
            e("Unicode", "युनिकोड", "यूनिकोड"),
            e("Preeti", "प्रिटी", "प्रिति", "प्रीति"),
            e("keyboard", "किबोर्ड", "कीबोर्ड"),
            e("laptop", "ल्यापटप", "लैपटप"),
            e("computer", "कम्प्युटर", "कंप्युटर"),
            e("mobile", "मोबाइल", "मोबाईल"),
            e("smartphone", "स्मार्टफोन"),
            e("charger", "चार्जर"),
            e("battery", "ब्याट्री", "ब्याटरी", "बैटरी"),
            e("network", "नेटवर्क"),
            e("data", "डाटा"),
            e("server", "सर्भर", "सर्वर"),
            e("cloud", "क्लाउड", "क्लाऊड"),
            e("account", "अकाउन्ट", "एकाउन्ट", "अकाउंट"),
            e("profile", "प्रोफाइल", "प्रोफाईल"),
            e("notification", "नोटिफिकेसन", "नोटिफिकेशन"),
            e("setting", "सेटिङ", "सेटिंग", "सेटिङ्ग"),
            e("settings", "सेटिङ्स", "सेटिंग्स"),
            e("version", "भर्सन", "वर्जन"),
            e("backup", "ब्याकअप", "बैकअप"),
            e("storage", "स्टोरेज"),
            e("memory", "मेमोरी", "मेमोरि"),
            e("display", "डिस्प्ले"),
            e("camera", "क्यामेरा", "कैमरा"),
            e("microphone", "माइक्रोफोन", "माईक्रोफोन"),
            e("speaker", "स्पिकर", "स्पीकर"),
            e("headphone", "हेडफोन"),
            e("online", "अनलाइन", "अनलाईन", "ओनलाइन"),
            e("offline", "अफलाइन", "अफ्लाईन", "अफलाईन"),

            // Education, college & lectures
            e("homework", "होमवर्क", "होम्वर्क"),
            e("exam", "एक्जाम", "इक्जाम"),
            e("exams", "एक्जाम्स"),
            e("syllabus", "सिलेबस", "सिल्याबस"),
            e("project", "प्रोजेक्ट"),
            e("presentation", "प्रेजेन्टेसन", "प्रेजेन्टेशन"),
            e("lecture", "लेक्चर"),
            e("notes", "नोट्स"),
            e("class", "क्लास"),
            e("college", "कलेज", "कोलेज"),
            e("university", "युनिभर्सिटी", "यूनिभर्सिटी", "युनिभर्सिटि"),
            e("campus", "क्याम्पस", "कैंपस"),
            e("library", "लाइब्रेरी", "लाईब्रेरी", "लाइब्रेरि"),
            e("lab", "ल्याब", "लैब"),
            e("result", "रिजल्ट"),
            e("grade", "ग्रेड"),
            e("GPA", "जिपिए", "जीपीए"),
            e("CGPA", "सिजिपिए", "सीजीपीए"),
            e("certificate", "सर्टिफिकेट", "सर्टिफ़िकेट"),
            e("scholarship", "स्कलरसिप", "स्कलरशिप"),
            e("semester", "सेमेस्टर", "सिमेस्टर"),
            e("chapter", "च्याप्टर", "चैप्टर"),
            e("topic", "टपिक", "टोपिक"),
            e("quiz", "क्विज"),
            e("theorem", "थ्योरम", "थियोरम"),
            e("formula", "फर्मुला", "फर्मूला"),
            e("equation", "इक्वेसन", "इक्वेशन"),
            e("physics", "फिजिक्स", "फीजिक्स"),
            e("chemistry", "केमिस्ट्री", "केमेस्ट्री"),
            e("biology", "बायोलोजी", "बायोलोजि"),
            e("calculus", "क्याल्कुलस", "कैल्कुलस"),
            e("algebra", "अल्जेब्रा", "एलजेब्रा"),
            e("geometry", "ज्योमेट्री", "जियोमेट्री"),
            e("matrix", "म्याट्रिक्स", "मैट्रिक्स"),
            e("vector", "भेक्टर", "भ्याक्टर"),
            e("science", "साइन्स", "साईन्स"),
            e("English", "इंग्लिस", "इङ्लिस", "इङ्ग्लिस", "इङ्ग्लिश", "इंग्लिश"),
            e("Nepanglish", "नेपाङ्लिस", "नेपांग्लिस", "नेपाङ्ग्लिस", "नेपाङ्लिश"),

            // Workplace & everyday Nepanglish
            e("office", "अफिस", "ओफिस"),
            e("deadline", "डेडलाइन", "डेडलाईन"),
            e("schedule", "सेड्युल", "सेड्यूल", "स्केड्युल"),
            e("budget", "बजेट"),
            e("report", "रिपोर्ट"),
            e("document", "डकुमेन्ट", "डकुमेंट"),
            e("contact", "कन्ट्याक्ट", "कन्टैक्ट"),
            e("team", "टिम", "टीम"),
            e("problem", "प्रब्लम", "प्रोब्लम"),
            e("solution", "सलुसन", "सोलुसन", "सोल्यूशन"),
            e("idea", "आइडिया", "आईडिया"),
            e("plan", "प्लान"),
            e("feedback", "फिडब्याक", "फीडब्याक"),
            e("request", "रिक्वेस्ट"),
            e("approval", "अप्रुभल", "एप्रुभल"),
            e("payment", "पेमेन्ट", "पेमेंट"),
            e("balance", "ब्यालेन्स", "बैलेन्स"),
            e("transfer", "ट्रान्सफर", "ट्रान्सफ़र"),
            e("recharge", "रिचार्ज", "रीचार्ज"),
            e("ticket", "टिकट"),
            e("booking", "बुकिङ", "बुकिंग", "बुकिङ्ग"),
            e("delivery", "डेलिभरी", "डेलिभरि"),
            e("order", "अर्डर", "ओर्डर"),
            e("location", "लोकेसन", "लोकेशन"),
            e("address", "एड्रेस"),
            e("parking", "पार्किङ", "पार्किंग", "पार्किङ्ग"),
            e("traffic", "ट्राफिक", "ट्रैफिक"),
            e("hospital", "हस्पिटल", "होस्पिटल"),
            e("appointment", "अपइन्टमेन्ट", "अपोइन्टमेन्ट"),
            e("doctor", "डाक्टर", "डक्टर"),
            e("medicine", "मेडिसिन", "मेडीसिन"),
            e("interview", "इन्टरभ्यु", "इंटरभ्यु", "इन्टरभ्यू"),
            e("resume", "रिज्युमे", "रेज्युमे"),
            e("salary", "स्यालरी", "सैलरी", "स्यालरि"),
            e("remote", "रिमोट"),
            e("podcast", "पोडकास्ट", "पडकास्ट"),
            e("vlog", "भ्लग", "व्लग"),
            e("channel", "च्यानल", "चैनल"),
            e("subscribe", "सब्सक्राइब", "सब्स्क्राइब"),
            e("comment", "कमेन्ट", "कमेंट"),
            e("share", "सेयर", "शेयर"),
            e("status", "स्टेटस"),
            e("group", "ग्रुप"),
            e("voice", "भ्वाइस", "भ्वाईस"),
            e("typing", "टाइपिङ", "टाइपिंग", "टाईपिङ"),
            e("caption", "क्याप्सन", "कैप्सन"),
            e("subtitle", "सबटाइटल", "सबटाईटल"),
            e("translate", "ट्रान्सलेट", "ट्रान्सलेत्"),
        )

        private fun tokenizePreservingWhitespace(text: String): List<RawToken> {
            val result = ArrayList<RawToken>(16)
            var i = 0
            val n = text.length
            while (i < n) {
                val isWs = text[i].isWhitespace()
                val start = i
                i++
                while (i < n && text[i].isWhitespace() == isWs) {
                    i++
                }
                result.add(RawToken(text.substring(start, i), isWs))
            }
            return result
        }

        private fun splitEdgePunctuation(token: String): PunctSplit {
            var start = 0
            var end = token.length
            while (start < end && isEdgePunctuation(token[start])) start++
            while (end > start && isEdgePunctuation(token[end - 1])) end--
            return PunctSplit(
                leading = token.substring(0, start),
                core = token.substring(start, end),
                trailing = token.substring(end),
            )
        }

        private fun isEdgePunctuation(c: Char): Boolean =
            c == '।' || c == '॥' || c == ',' || c == '.' || c == '?' || c == '!' ||
                c == ';' || c == ':' || c == '"' || c == '\'' || c == '(' || c == ')' ||
                c == '[' || c == ']' || c == '—' || c == '-' || c == '“' || c == '”' ||
                c == '‘' || c == '’'

        private fun containsDevanagari(s: String): Boolean {
            for (i in s.indices) {
                if (s[i] in '\u0900'..'\u097F') return true
            }
            return false
        }

        private fun isPlainAsciiWord(s: String): Boolean {
            for (i in s.indices) {
                val c = s[i]
                if (c !in 'a'..'z' && c !in 'A'..'Z') return false
            }
            return true
        }
    }
}
