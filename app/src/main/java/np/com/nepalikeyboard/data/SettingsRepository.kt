package np.com.nepalikeyboard.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.IOException

// The `preferencesDataStore` delegate must be a top-level property, so it hangs
// off `Context` rather than off the class. That makes every use inside
// [SettingsRepository] an extension access on an explicit `Context` receiver
// (`context.settingsDataStore`) — writing a bare `settingsDataStore` there would
// resolve against the class as dispatch receiver and fail.
private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "nepali_keyboard_settings",
)

/**
 * Preferences owner for the whole app.
 *
 * Two access paths exist on purpose:
 *  - [snapshotFlow] / [snapshotState] for Compose UI (lifecycle aware).
 *  - [current] for the IME keystroke path: a plain `@Volatile` snapshot that can
 *    be read synchronously without touching a coroutine or DataStore.
 */
class SettingsRepository(
    private val context: Context,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {

    @Volatile
    var current: SettingsSnapshot = SettingsSnapshot.Default
        private set

    val snapshotState: StateFlow<SettingsSnapshot> = context.settingsDataStore.data
        .catch { throwable ->
            // A corrupt preferences file must never brick the keyboard: fall back
            // to defaults and keep emitting so the UI stays functional.
            if (throwable is IOException) emit(androidx.datastore.preferences.core.emptyPreferences())
            else throw throwable
        }
        .map { prefs -> read(prefs) }
        .stateIn(
            scope = scope,
            started = SharingStarted.Eagerly,
            initialValue = SettingsSnapshot.Default,
        )

    val snapshotFlow: Flow<SettingsSnapshot> get() = snapshotState

    init {
        // Keep the volatile mirror hot for the IME fast path.
        scope.launch {
            snapshotState.collect { value -> current = value }
        }
    }

    // -----------------------------------------------------------------------
    // Writers. Each is a suspend function so callers control the dispatcher.
    // -----------------------------------------------------------------------

    suspend fun setThemeMode(value: ThemeMode) = write(Keys.THEME_MODE, value.name)

    suspend fun setDynamicColor(value: Boolean) = write(Keys.DYNAMIC_COLOR, value)

    suspend fun setPalette(value: PaletteId) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.PALETTE] = value.name
            prefs[Keys.DYNAMIC_COLOR] = false
        }
    }

    suspend fun setKeyboardHeightScale(value: Float) =
        write(Keys.HEIGHT_SCALE, value.coerceIn(MIN_HEIGHT_SCALE, MAX_HEIGHT_SCALE))

    suspend fun setKeyRoundnessScale(value: Float) =
        write(Keys.ROUNDNESS_SCALE, value.coerceIn(MIN_ROUNDNESS, MAX_ROUNDNESS))

    suspend fun setDefaultLayout(value: LayoutPreference) = write(Keys.DEFAULT_LAYOUT, value.name)

    suspend fun setAutoTransliterate(value: Boolean) = write(Keys.AUTO_TRANSLITERATE, value)

    suspend fun setNumberRow(value: Boolean) = write(Keys.NUMBER_ROW, value)

    suspend fun setOneHanded(value: OneHandedSide) = write(Keys.ONE_HANDED, value.name)

    suspend fun setOneHandedWidthFraction(value: Float) =
        write(Keys.ONE_HANDED_WIDTH, value.coerceIn(0.6f, 0.92f))

    suspend fun setShowSuggestions(value: Boolean) = write(Keys.SHOW_SUGGESTIONS, value)

    suspend fun setEmojiSuggestionsEnabled(value: Boolean) = write(Keys.EMOJI_SUGGESTIONS, value)

    suspend fun setSmartUtilitiesEnabled(value: Boolean) = write(Keys.SMART_UTILITIES, value)

    suspend fun setShowToolbar(value: Boolean) = write(Keys.SHOW_TOOLBAR, value)

    suspend fun setAutoCapitalize(value: Boolean) = write(Keys.AUTO_CAPITALIZE, value)

    suspend fun setAutoCorrect(value: Boolean) = write(Keys.AUTO_CORRECT, value)

    suspend fun setJoinPadayog(value: Boolean) = write(Keys.JOIN_PADAYOG, value)

    suspend fun setNepanglishChatKeep(value: Boolean) = write(Keys.NEPANGLISH_CHAT_KEEP, value)

    suspend fun setDevanagariNumerals(value: Boolean) = write(Keys.DEVANAGARI_NUMERALS, value)

    suspend fun setHapticsEnabled(value: Boolean) = write(Keys.HAPTICS_ENABLED, value)

    suspend fun setHapticStrength(value: FeedbackStrength) = write(Keys.HAPTIC_STRENGTH, value.name)

    suspend fun setSoundEnabled(value: Boolean) = write(Keys.SOUND_ENABLED, value)

    suspend fun setCursorDragEnabled(value: Boolean) = write(Keys.CURSOR_DRAG, value)

    suspend fun setSwipeDeleteEnabled(value: Boolean) = write(Keys.SWIPE_DELETE, value)

    suspend fun setGlideTypingEnabled(value: Boolean) = write(Keys.GLIDE_TYPING, value)

    suspend fun setGlideTrailEnabled(value: Boolean) = write(Keys.GLIDE_TRAIL, value)

    suspend fun setCursorGlideSpeed(value: Float) =
        write(Keys.CURSOR_GLIDE_SPEED, value.coerceIn(0.4f, 2.5f))

    suspend fun setLongPressSymbols(value: Boolean) = write(Keys.LONG_PRESS_SYMBOLS, value)

    suspend fun setClipboardEnabled(value: Boolean) = write(Keys.CLIPBOARD_ENABLED, value)

    suspend fun setVoiceDownloadWifiOnly(value: Boolean) = write(Keys.VOICE_DOWNLOAD_WIFI_ONLY, value)

    suspend fun setVoiceKeepEnglish(value: Boolean) = write(Keys.VOICE_KEEP_ENGLISH, value)

    suspend fun setByakaranEnabled(value: Boolean) = write(Keys.BYAKARAN_ENABLED, value)

    suspend fun setByakaranPreset(value: ByakaranPreset) = write(Keys.BYAKARAN_PRESET, value.name)

    suspend fun setAppLanguage(value: AppLanguage) = write(Keys.APP_LANGUAGE, value.name)

    suspend fun setOnboardingCompleted(value: Boolean) = write(Keys.ONBOARDING_DONE, value)

    /** Restores every preference to its compiled-in default. */
    suspend fun resetToDefaults() {
        context.settingsDataStore.edit { prefs ->
            prefs.clear()
            prefs[Keys.SCHEMA_VERSION] = SettingsSnapshot.SETTINGS_SCHEMA_VERSION
        }
    }

    // -----------------------------------------------------------------------
    // Internals
    // -----------------------------------------------------------------------

    private suspend fun <T> write(key: Preferences.Key<T>, value: T) {
        context.settingsDataStore.edit { prefs -> prefs[key] = value }
    }

    private fun read(prefs: Preferences): SettingsSnapshot {
        val defaults = SettingsSnapshot.Default
        val version = prefs[Keys.SCHEMA_VERSION] ?: SettingsSnapshot.SETTINGS_SCHEMA_VERSION
        return SettingsSnapshot(
            themeMode = prefs[Keys.THEME_MODE].toEnumOr(defaults.themeMode),
            dynamicColor = prefs[Keys.DYNAMIC_COLOR] ?: defaults.dynamicColor,
            palette = prefs[Keys.PALETTE].toEnumOr(defaults.palette),
            keyboardHeightScale = (prefs[Keys.HEIGHT_SCALE] ?: defaults.keyboardHeightScale)
                .coerceIn(MIN_HEIGHT_SCALE, MAX_HEIGHT_SCALE),
            keyRoundnessScale = (prefs[Keys.ROUNDNESS_SCALE] ?: defaults.keyRoundnessScale)
                .coerceIn(MIN_ROUNDNESS, MAX_ROUNDNESS),
            defaultLayout = prefs[Keys.DEFAULT_LAYOUT].toEnumOr(defaults.defaultLayout),
            autoTransliterate = prefs[Keys.AUTO_TRANSLITERATE] ?: defaults.autoTransliterate,
            numberRow = prefs[Keys.NUMBER_ROW] ?: defaults.numberRow,
            oneHanded = prefs[Keys.ONE_HANDED].toEnumOr(defaults.oneHanded),
            oneHandedWidthFraction = (prefs[Keys.ONE_HANDED_WIDTH] ?: defaults.oneHandedWidthFraction)
                .coerceIn(0.6f, 0.92f),
            showSuggestions = prefs[Keys.SHOW_SUGGESTIONS] ?: defaults.showSuggestions,
            emojiSuggestionsEnabled = prefs[Keys.EMOJI_SUGGESTIONS] ?: defaults.emojiSuggestionsEnabled,
            smartUtilitiesEnabled = prefs[Keys.SMART_UTILITIES] ?: defaults.smartUtilitiesEnabled,
            showToolbar = prefs[Keys.SHOW_TOOLBAR] ?: defaults.showToolbar,
            autoCapitalize = prefs[Keys.AUTO_CAPITALIZE] ?: defaults.autoCapitalize,
            autoCorrect = prefs[Keys.AUTO_CORRECT] ?: defaults.autoCorrect,
            joinPadayog = prefs[Keys.JOIN_PADAYOG] ?: defaults.joinPadayog,
            nepanglishChatKeep = prefs[Keys.NEPANGLISH_CHAT_KEEP] ?: defaults.nepanglishChatKeep,
            devanagariNumerals = prefs[Keys.DEVANAGARI_NUMERALS] ?: defaults.devanagariNumerals,
            hapticsEnabled = prefs[Keys.HAPTICS_ENABLED] ?: defaults.hapticsEnabled,
            hapticStrength = prefs[Keys.HAPTIC_STRENGTH].toEnumOr(defaults.hapticStrength),
            soundEnabled = prefs[Keys.SOUND_ENABLED] ?: defaults.soundEnabled,
            cursorDragEnabled = prefs[Keys.CURSOR_DRAG] ?: defaults.cursorDragEnabled,
            swipeDeleteEnabled = prefs[Keys.SWIPE_DELETE] ?: defaults.swipeDeleteEnabled,
            glideTypingEnabled = prefs[Keys.GLIDE_TYPING] ?: defaults.glideTypingEnabled,
            glideTrailEnabled = prefs[Keys.GLIDE_TRAIL] ?: defaults.glideTrailEnabled,
            cursorGlideSpeed = (prefs[Keys.CURSOR_GLIDE_SPEED] ?: defaults.cursorGlideSpeed)
                .coerceIn(0.4f, 2.5f),
            longPressSymbols = prefs[Keys.LONG_PRESS_SYMBOLS] ?: defaults.longPressSymbols,
            clipboardEnabled = prefs[Keys.CLIPBOARD_ENABLED] ?: defaults.clipboardEnabled,
            voiceDownloadWifiOnly = prefs[Keys.VOICE_DOWNLOAD_WIFI_ONLY] ?: defaults.voiceDownloadWifiOnly,
            voiceKeepEnglish = prefs[Keys.VOICE_KEEP_ENGLISH] ?: defaults.voiceKeepEnglish,
            byakaranEnabled = prefs[Keys.BYAKARAN_ENABLED] ?: defaults.byakaranEnabled,
            byakaranPreset = prefs[Keys.BYAKARAN_PRESET].toEnumOr(defaults.byakaranPreset),
            appLanguage = prefs[Keys.APP_LANGUAGE].toEnumOr(defaults.appLanguage),
            onboardingCompleted = prefs[Keys.ONBOARDING_DONE] ?: defaults.onboardingCompleted,
            schemaVersion = version,
        )
    }

    object Keys {
        val SCHEMA_VERSION = intPreferencesKey("schema_version")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val PALETTE = stringPreferencesKey("palette")
        val HEIGHT_SCALE = floatPreferencesKey("height_scale")
        val ROUNDNESS_SCALE = floatPreferencesKey("roundness_scale")
        val DEFAULT_LAYOUT = stringPreferencesKey("default_layout")
        val AUTO_TRANSLITERATE = booleanPreferencesKey("auto_transliterate")
        val NUMBER_ROW = booleanPreferencesKey("number_row")
        val ONE_HANDED = stringPreferencesKey("one_handed")
        val ONE_HANDED_WIDTH = floatPreferencesKey("one_handed_width")
        val SHOW_SUGGESTIONS = booleanPreferencesKey("show_suggestions")
        val EMOJI_SUGGESTIONS = booleanPreferencesKey("emoji_suggestions")
        val SMART_UTILITIES = booleanPreferencesKey("smart_utilities")
        val SHOW_TOOLBAR = booleanPreferencesKey("show_toolbar")
        val AUTO_CAPITALIZE = booleanPreferencesKey("auto_capitalize")
        val AUTO_CORRECT = booleanPreferencesKey("auto_correct")
        val JOIN_PADAYOG = booleanPreferencesKey("join_padayog")
        val NEPANGLISH_CHAT_KEEP = booleanPreferencesKey("nepanglish_chat_keep")
        val DEVANAGARI_NUMERALS = booleanPreferencesKey("devanagari_numerals")
        val HAPTICS_ENABLED = booleanPreferencesKey("haptics_enabled")
        val HAPTIC_STRENGTH = stringPreferencesKey("haptic_strength")
        val SOUND_ENABLED = booleanPreferencesKey("sound_enabled")
        val CURSOR_DRAG = booleanPreferencesKey("cursor_drag")
        val SWIPE_DELETE = booleanPreferencesKey("swipe_delete")
        val GLIDE_TYPING = booleanPreferencesKey("glide_typing")
        val GLIDE_TRAIL = booleanPreferencesKey("glide_trail")
        val CURSOR_GLIDE_SPEED = floatPreferencesKey("cursor_glide_speed")
        val LONG_PRESS_SYMBOLS = booleanPreferencesKey("long_press_symbols")
        val CLIPBOARD_ENABLED = booleanPreferencesKey("clipboard_enabled")
        val VOICE_DOWNLOAD_WIFI_ONLY = booleanPreferencesKey("voice_download_wifi_only")
        val VOICE_KEEP_ENGLISH = booleanPreferencesKey("voice_keep_english")
        val BYAKARAN_ENABLED = booleanPreferencesKey("byakaran_enabled")
        val BYAKARAN_PRESET = stringPreferencesKey("byakaran_preset")
        val APP_LANGUAGE = stringPreferencesKey("app_language")
        val ONBOARDING_DONE = booleanPreferencesKey("onboarding_done")
    }

    companion object {
        const val MIN_HEIGHT_SCALE = 0.70f
        const val MAX_HEIGHT_SCALE = 1.30f
        const val MIN_ROUNDNESS = 0.5f
        const val MAX_ROUNDNESS = 1.6f

        @Volatile
        private var instance: SettingsRepository? = null

        fun get(context: Context): SettingsRepository {
            val existing = instance
            if (existing != null) return existing
            return synchronized(this) {
                instance ?: SettingsRepository(context.applicationContext).also { instance = it }
            }
        }
    }
}
