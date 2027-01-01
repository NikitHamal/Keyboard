package np.com.nepalikeyboard.data

import androidx.compose.runtime.Immutable

/**
 * Immutable, fully validated settings snapshot.
 *
 * The IME never reads DataStore directly on the keystroke path: it reads the
 * `@Volatile` snapshot cached by [SettingsRepository] so that no coroutine or
 * suspension is ever required to answer "is haptics on?" mid-typing.
 */
@Immutable
data class SettingsSnapshot(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = true,
    val palette: PaletteId = PaletteId.HIMALAYA,
    val keyboardHeightScale: Float = 1.0f,
    val keyRoundnessScale: Float = 1.0f,
    val defaultLayout: LayoutPreference = LayoutPreference.ROMAN,
    val autoTransliterate: Boolean = true,
    val numberRow: Boolean = false,
    val oneHanded: OneHandedSide = OneHandedSide.OFF,
    val oneHandedWidthFraction: Float = 0.78f,
    val showSuggestions: Boolean = true,
    val emojiSuggestionsEnabled: Boolean = true,
    val smartUtilitiesEnabled: Boolean = true,
    val showToolbar: Boolean = true,
    val autoCapitalize: Boolean = true,
    val autoCorrect: Boolean = false,
    /** Padayog: glue को/मा/ले/बाट ... to the previous word automatically. */
    val joinPadayog: Boolean = true,
    /** Keep English Gen-Z chat slang and abbreviations (lmao, idk, ngl, bro, lol, msg...) in Latin script. */
    val nepanglishChatKeep: Boolean = true,
    val devanagariNumerals: Boolean = false,
    val hapticsEnabled: Boolean = true,
    val hapticStrength: FeedbackStrength = FeedbackStrength.MEDIUM,
    val soundEnabled: Boolean = false,
    val cursorDragEnabled: Boolean = true,
    val swipeDeleteEnabled: Boolean = true,
    val glideTypingEnabled: Boolean = true,
    val glideTrailEnabled: Boolean = true,
    val cursorGlideSpeed: Float = 1.0f,
    val longPressSymbols: Boolean = true,
    val clipboardEnabled: Boolean = true,
    val voiceDownloadWifiOnly: Boolean = false,
    /** Restore phonetically transliterated English words (WiFi, QR, eSewa, meeting...) to Latin script during voice typing. */
    val voiceKeepEnglish: Boolean = true,
    /** Use downloaded Byakaran v0.1 neural grammar model when running Fix. */
    val byakaranEnabled: Boolean = true,
    /** Precision/recall preset for Byakaran v0.1 neural grammar correction. */
    val byakaranPreset: ByakaranPreset = ByakaranPreset.BALANCED,
    val appLanguage: AppLanguage = AppLanguage.SYSTEM,
    val onboardingCompleted: Boolean = false,
    val schemaVersion: Int = SETTINGS_SCHEMA_VERSION,
) {
    val isDark: Boolean
        get() = themeMode == ThemeMode.DARK || themeMode == ThemeMode.AMOLED

    val isAmoled: Boolean
        get() = themeMode == ThemeMode.AMOLED

    companion object {
        /** Bump when a preference key is renamed or its semantics change. */
        const val SETTINGS_SCHEMA_VERSION: Int = 1

        val Default: SettingsSnapshot = SettingsSnapshot()
    }
}

enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK,
    AMOLED,
}

enum class PaletteId {
    HIMALAYA,
    RHODODENDRON,
    MUSTARD,
    INDIGO,
}

enum class OneHandedSide {
    OFF,
    LEFT,
    RIGHT,
}

enum class FeedbackStrength(val amplitudeFraction: Float, val durationMs: Long) {
    LIGHT(0.35f, 12L),
    MEDIUM(0.6f, 18L),
    STRONG(1.0f, 26L),
}

/** Which script the keyboard opens with in a plain text field. */
enum class LayoutPreference {
    /** Romanized Nepali -> Devanagari (the primary USP). */
    ROMAN,

    /** Direct Devanagari key layout. */
    NATIVE,

    /** Plain ASCII QWERTY. */
    ENGLISH,
}

/** Display language for companion app menus, settings, and IME panels. */
enum class AppLanguage(val languageTag: String?) {
    SYSTEM(null),
    ENGLISH("en"),
    NEPALI("ne");

    companion object {
        fun fromLanguageTag(tag: String?): AppLanguage {
            if (tag.isNullOrBlank()) return SYSTEM
            val lower = tag.trim().lowercase()
            return when {
                lower == "ne" || lower.startsWith("ne-") || lower.startsWith("ne_") -> NEPALI
                lower == "en" || lower.startsWith("en-") || lower.startsWith("en_") -> ENGLISH
                else -> SYSTEM
            }
        }
    }
}

/** Precision/recall preset for Byakaran v0.1 Nepali grammar & spelling correction. */
enum class ByakaranPreset(val wireName: String) {
    BALANCED("balanced"),
    HIGH_PREC_90("high_prec_90"),
    STRICT_95("strict_95"),
    ULTRA_SAFE_97("ultra_safe_97"),
    MAX_SAFE_98("max_safe_98"),
}

/** Reusable, allocation-free enum decoding for DataStore string values. */
internal inline fun <reified T : Enum<T>> String?.toEnumOr(default: T): T {
    if (this == null) return default
    return try {
        enumValueOf<T>(this)
    } catch (_: IllegalArgumentException) {
        default
    }
}
