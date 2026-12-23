package np.com.nepalikeyboard.util

import android.app.LocaleManager
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.LocaleList
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import np.com.nepalikeyboard.data.AppLanguage
import java.util.Locale

/**
 * Synchronizes the in-app language preference across Android 13+ ([LocaleManager])
 * and Android 8–12 (configuration context wrapping) without requiring `androidx.appcompat`
 * or blocking the IME keystroke hot path.
 */
object AppLocaleManager {

    /**
     * Returns a [Context] whose [Resources] resolve strings in [language] while still
     * delegating activity / service operations (such as `startActivity`) to [base].
     */
    fun wrapContext(base: Context, language: AppLanguage): Context {
        val tag = language.languageTag ?: return base
        val targetLocale = Locale.forLanguageTag(tag)
        val config = Configuration(base.resources.configuration).apply {
            setLocale(targetLocale)
            setLocales(LocaleList(targetLocale))
        }
        val localizedResources = base.createConfigurationContext(config).resources
        return LocalizedContextWrapper(base, localizedResources)
    }

    /**
     * Applies [language] to Android 13+ per-app locale settings ([LocaleManager]).
     * No-op on API 26–32, where DataStore + [wrapContext] / [ProvideAppLocale] drive localization.
     */
    fun applySystemAppLocale(context: Context, language: AppLanguage) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        try {
            val manager = context.getSystemService(LocaleManager::class.java) ?: return
            val targetLocales = language.languageTag?.let { LocaleList.forLanguageTags(it) }
                ?: LocaleList.getEmptyLocaleList()
            if (manager.applicationLocales != targetLocales) {
                manager.applicationLocales = targetLocales
            }
        } catch (error: RuntimeException) {
            KeyboardLog.w("LocaleManager update failed: ${error.message}")
        }
    }

    /**
     * Reads the current Android 13+ per-app locale from [LocaleManager], or returns `null`
     * on API 26–32 or if unavailable.
     */
    fun readSystemAppLocale(context: Context): AppLanguage? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        return try {
            val manager = context.getSystemService(LocaleManager::class.java) ?: return null
            val locales = manager.applicationLocales
            if (locales.isEmpty) {
                AppLanguage.SYSTEM
            } else {
                AppLanguage.fromLanguageTag(locales[0]?.toLanguageTag())
            }
        } catch (error: RuntimeException) {
            KeyboardLog.w("LocaleManager read failed: ${error.message}")
            null
        }
    }

    private class LocalizedContextWrapper(
        base: Context,
        private val localizedResources: Resources,
    ) : ContextWrapper(base) {
        override fun getResources(): Resources = localizedResources
    }
}

/**
 * Provides localized [LocalContext] and [LocalConfiguration] to a Compose tree
 * so `stringResource(...)` updates immediately when [language] changes on API 26–35.
 */
@Composable
fun ProvideAppLocale(
    language: AppLanguage,
    content: @Composable () -> Unit,
) {
    val baseContext = LocalContext.current
    val baseConfiguration = LocalConfiguration.current
    val localizedContext = remember(baseContext, baseConfiguration, language) {
        AppLocaleManager.wrapContext(baseContext, language)
    }
    CompositionLocalProvider(
        LocalContext provides localizedContext,
        LocalConfiguration provides localizedContext.resources.configuration,
        content = content,
    )
}
