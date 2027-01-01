package np.com.nepalikeyboard.settings

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import np.com.nepalikeyboard.R
import np.com.nepalikeyboard.data.AppLanguage
import np.com.nepalikeyboard.data.SettingsSnapshot
import np.com.nepalikeyboard.ime.ImeRuntime
import np.com.nepalikeyboard.ui.theme.*
import np.com.nepalikeyboard.util.AppLocaleManager
import np.com.nepalikeyboard.util.CrashLog
import np.com.nepalikeyboard.util.ProvideAppLocale
import np.com.nepalikeyboard.util.TlmStats

private enum class Tab(val label: Int, val icon: ImageVector) {
    HOME(R.string.nav_home, Icons.Rounded.Home),
    STYLE(R.string.nav_style, Icons.Rounded.Palette),
    WORDS(R.string.nav_words, Icons.Rounded.Book),
    SETTINGS(R.string.nav_settings, Icons.Rounded.Settings),
}

internal enum class Detail(val label: Int) {
    PRACTICE(R.string.sandbox_title), GUIDE(R.string.nav_guide), LAYOUT(R.string.nav_layout),
    TYPING(R.string.nav_typing), FEEDBACK(R.string.nav_feedback), VOICE(R.string.nav_voice),
    BYAKARAN(R.string.nav_byakaran),
    PRIVACY(R.string.nav_privacy), ABOUT(R.string.nav_about), DIAGNOSTICS(R.string.nav_diagnostics),
}

private data class DetailRouteRequest(
    val detail: Detail,
    val token: Int,
)

class SettingsActivity : ComponentActivity() {
    private var routeToken = 0
    private var pendingDetailRoute by mutableStateOf<DetailRouteRequest?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val initialDetail = if (savedInstanceState == null) {
            resolveInitialDetail(intent)
        } else {
            null
        }
        val runtime = ImeRuntime.get(applicationContext)
        runtime.ensureLexicon()
        runtime.ensureTlm()
        setContent {
            val snapshot by runtime.settings.snapshotState.collectAsStateWithLifecycle()
            ProvideAppLocale(snapshot.appLanguage) {
                NepaliKeyboardTheme(snapshot) {
                    SettingsShell(
                        snapshot = snapshot,
                        initialDetail = initialDetail,
                        pendingDetailRoute = pendingDetailRoute,
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val target = resolveInitialDetail(intent) ?: return
        pendingDetailRoute = DetailRouteRequest(detail = target, token = ++routeToken)
    }

    override fun onResume() {
        super.onResume()
        val systemLocale = AppLocaleManager.readSystemAppLocale(this) ?: return
        val runtime = ImeRuntime.get(applicationContext)
        if (systemLocale != runtime.settings.current.appLanguage) {
            lifecycleScope.launch {
                runtime.settings.setAppLanguage(systemLocale)
            }
        }
    }

    companion object {
        const val EXTRA_INITIAL_DETAIL = "np.com.nepalikeyboard.extra.INITIAL_DETAIL"
        const val DETAIL_VOICE = "voice"
        const val DETAIL_BYAKARAN = "byakaran"

        internal fun resolveInitialDetail(intent: Intent?): Detail? =
            resolveInitialDetail(intent?.getStringExtra(EXTRA_INITIAL_DETAIL))

        internal fun resolveInitialDetail(raw: String?): Detail? = when (raw) {
            DETAIL_VOICE -> Detail.VOICE
            DETAIL_BYAKARAN -> Detail.BYAKARAN
            else -> null
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsShell(
    snapshot: SettingsSnapshot,
    initialDetail: Detail? = null,
    pendingDetailRoute: DetailRouteRequest? = null,
) {
    val writer = rememberSettingsWriter()
    val pages = rememberSaveableStateHolder()
    var tab by rememberSaveable { mutableStateOf(Tab.HOME) }
    var detail by rememberSaveable { mutableStateOf<Detail?>(initialDetail) }
    LaunchedEffect(pendingDetailRoute) {
        pendingDetailRoute?.let { detail = it.detail }
    }
    val open: (Detail) -> Unit = { detail = it }
    val back: () -> Unit = { if (detail != null) detail = null else tab = Tab.HOME }
    BackHandler(detail != null || tab != Tab.HOME, onBack = back)
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxSize(), color = colors.surface) {
        BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            val wide = maxWidth >= 600.dp
            val showNav = detail == null && !WindowInsets.isImeVisible
            Column {
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    if (wide && showNav) {
                        NavigationRail(windowInsets = WindowInsets(0, 0, 0, 0)) {
                            Column(Modifier.verticalScroll(rememberScrollState())) {
                                Tab.entries.forEach { item ->
                                    NavigationRailItem(tab == item, { tab = item }, { Icon(item.icon, null) },
                                        label = { Text(stringResource(item.label)) })
                                }
                            }
                        }
                    }
                    Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
                        Column(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
                            val title = detail?.label ?: when (tab) {
                                Tab.HOME -> R.string.app_name
                                Tab.WORDS -> R.string.dictionary_title
                                else -> tab.label
                            }
                            Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 8.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                if (detail != null) IconButton(onClick = back) {
                                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.onboarding_back))
                                } else Spacer(Modifier.width(12.dp))
                                Text(stringResource(title), Modifier.weight(1f).semantics { heading() },
                                    style = if (detail == null) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleLarge)
                                if (detail == null && (tab == Tab.STYLE || tab == Tab.SETTINGS)) IconButton(onClick = { open(Detail.PRACTICE) }) {
                                    Icon(Icons.Rounded.Keyboard, stringResource(R.string.sandbox_title), tint = colors.primary)
                                }
                            }
                            val page = detail
                            if (page == null) {
                                Crossfade(tab, animationSpec = tween(140), label = "destination") { current ->
                                    pages.SaveableStateProvider(current.name) {
                                        when (current) {
                                            Tab.HOME -> HomeScreen(snapshot, writer, open)
                                            Tab.STYLE -> ThemeScreen(snapshot, writer)
                                            Tab.WORDS -> DictionaryScreen(writer)
                                            Tab.SETTINGS -> SettingsIndex(snapshot, writer, open)
                                        }
                                    }
                                }
                            } else when (page) {
                                Detail.PRACTICE -> TypingScreen(
                                    onOpenSettings = {
                                        detail = null
                                        tab = Tab.SETTINGS
                                    },
                                    onOpenVoiceSettings = {
                                        detail = Detail.VOICE
                                    },
                                )
                                Detail.GUIDE -> PhoneticGuideScreen()
                                Detail.LAYOUT -> LayoutScreen(snapshot, writer)
                                Detail.TYPING -> TypingPreferences(snapshot, writer)
                                Detail.FEEDBACK -> FeedbackScreen(snapshot, writer)
                                Detail.VOICE -> VoiceSettingsScreen(snapshot, writer)
                                Detail.BYAKARAN -> ByakaranSettingsScreen(snapshot, writer)
                                Detail.PRIVACY -> PrivacyScreen(writer, onSetup = { detail = null; tab = Tab.HOME })
                                Detail.ABOUT -> AboutScreen()
                                Detail.DIAGNOSTICS -> DiagnosticsScreen()
                            }
                        }
                    }
                }
                if (!wide && showNav) {
                    NavigationBar(containerColor = colors.surfaceContainer, windowInsets = WindowInsets(0, 0, 0, 0)) {
                        Tab.entries.forEach { item ->
                            NavigationBarItem(tab == item, { tab = item }, { Icon(item.icon, null) },
                                label = { Text(stringResource(item.label)) })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsIndex(
    snapshot: SettingsSnapshot,
    writer: SettingsWriter,
    open: (Detail) -> Unit,
) {
    SettingsList {
        SettingsSection(stringResource(R.string.keyboard_group)) {
            DestinationRow(Icons.AutoMirrored.Rounded.MenuBook, stringResource(R.string.nav_guide), stringResource(R.string.guide_summary)) { open(Detail.GUIDE) }
            DestinationRow(Icons.Rounded.Keyboard, stringResource(R.string.nav_layout), stringResource(R.string.layout_summary)) { open(Detail.LAYOUT) }
            DestinationRow(Icons.Rounded.Tune, stringResource(R.string.nav_typing), stringResource(R.string.typing_summary)) { open(Detail.TYPING) }
            DestinationRow(Icons.Rounded.Vibration, stringResource(R.string.nav_feedback), stringResource(R.string.feedback_summary)) { open(Detail.FEEDBACK) }
            DestinationRow(
                Icons.Rounded.Mic,
                stringResource(R.string.nav_voice),
                stringResource(
                    if (np.com.nepalikeyboard.BuildConfig.ALLOW_NETWORK_DOWNLOADS) {
                        R.string.voice_settings_summary
                    } else {
                        R.string.voice_settings_summary_offline
                    },
                ),
            ) { open(Detail.VOICE) }
            DestinationRow(
                Icons.Rounded.Spellcheck,
                stringResource(R.string.nav_byakaran),
                stringResource(
                    if (np.com.nepalikeyboard.BuildConfig.ALLOW_NETWORK_DOWNLOADS) {
                        R.string.byakaran_settings_summary
                    } else {
                        R.string.byakaran_settings_summary_offline
                    },
                ),
            ) { open(Detail.BYAKARAN) }
        }
        SettingsSection(stringResource(R.string.setting_app_language)) {
            SettingsCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    RowCopy(
                        title = stringResource(R.string.setting_app_language),
                        description = stringResource(R.string.setting_app_language_desc),
                    )
                    SettingChoiceRow(
                        options = AppLanguage.entries.toList(),
                        selected = snapshot.appLanguage,
                        labelOf = { language ->
                            stringResource(
                                when (language) {
                                    AppLanguage.SYSTEM -> R.string.app_language_system
                                    AppLanguage.ENGLISH -> R.string.language_english
                                    AppLanguage.NEPALI -> R.string.language_nepali
                                },
                            )
                        },
                        onSelect = { language -> writer.setAppLanguage(language) },
                        devanagari = { language -> language == AppLanguage.NEPALI },
                    )
                }
            }
        }
        SettingsSection(stringResource(R.string.app_name)) {
            DestinationRow(Icons.Rounded.Lock, stringResource(R.string.nav_privacy), stringResource(R.string.privacy_summary)) { open(Detail.PRIVACY) }
            DestinationRow(Icons.Rounded.Speed, stringResource(R.string.nav_diagnostics), stringResource(R.string.diagnostics_summary)) { open(Detail.DIAGNOSTICS) }
            DestinationRow(Icons.Rounded.Info, stringResource(R.string.nav_about), stringResource(R.string.about_summary)) { open(Detail.ABOUT) }
        }
    }
}

@Composable
private fun HomeScreen(snapshot: SettingsSnapshot, writer: SettingsWriter, open: (Detail) -> Unit) {
    val context = LocalContext.current
    val status by rememberImeStatus()
    val colors = MaterialTheme.colorScheme
    var sample by remember { mutableStateOf("") }
    LaunchedEffect(status.ready) {
        if (status.ready && !snapshot.onboardingCompleted) writer.setOnboardingCompleted(true)
    }
    SettingsList {
        Spacer(Modifier.height(8.dp))
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(32.dp)).background(colors.primaryContainer).padding(22.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.namaste), Modifier.weight(1f), color = colors.onPrimaryContainer,
                    style = devanagariStyle(42.sp, FontWeight.SemiBold))
                KeyMark()
            }
            Spacer(Modifier.height(12.dp))
            if (status.ready) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.CheckCircle, null, tint = colors.onPrimaryContainer, modifier = Modifier.size(20.dp))
                    Text(stringResource(R.string.keyboard_active), Modifier.padding(start = 8.dp),
                        style = MaterialTheme.typography.titleMedium, color = colors.onPrimaryContainer)
                }
                Text(stringResource(R.string.home_hint), Modifier.padding(top = 6.dp), color = colors.onPrimaryContainer,
                    style = MaterialTheme.typography.bodyLarge)
                Text(stringResource(R.string.onboarding_done_body), Modifier.padding(top = 6.dp),
                    color = colors.onPrimaryContainer.copy(alpha = 0.86f),
                    style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(16.dp))
                TextField(
                    value = sample, onValueChange = { sample = it }, modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.try_keyboard)) },
                    placeholder = { Text(stringResource(R.string.try_example)) },
                    textStyle = devanagariStyle(19.sp), maxLines = 4, shape = RoundedCornerShape(18.dp),
                    colors = TextFieldDefaults.colors(focusedContainerColor = colors.surface, unfocusedContainerColor = colors.surface,
                        focusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                        unfocusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent),
                    trailingIcon = if (sample.isEmpty()) null else {
                        { IconButton({ sample = "" }) { Icon(Icons.Rounded.Close, stringResource(R.string.sandbox_clear)) } }
                    },
                )
            } else {
                val enabled = status.enabled
                Text(stringResource(if (enabled) R.string.onboarding_select_title else R.string.onboarding_enable_title),
                    style = MaterialTheme.typography.headlineSmall, color = colors.onPrimaryContainer)
                Text(stringResource(if (enabled) R.string.onboarding_select_body else R.string.onboarding_enable_body),
                    Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyLarge, color = colors.onPrimaryContainer)
                Spacer(Modifier.height(18.dp))
                SettingActionRow(stringResource(if (enabled) R.string.onboarding_select_action else R.string.onboarding_enable_action),
                    onClick = { if (enabled) AppCatalog.showInputMethodPicker(context) else AppCatalog.openInputMethodSettings(context) },
                    emphasised = true)
                Text(stringResource(R.string.onboarding_step_of, if (enabled) 2 else 1, 2),
                    Modifier.align(Alignment.CenterHorizontally).padding(top = 10.dp),
                    color = colors.onPrimaryContainer, style = MaterialTheme.typography.labelLarge)
            }
        }
        Spacer(Modifier.height(14.dp))
        ConnectedGroup {
            DestinationRow(Icons.Rounded.Keyboard, stringResource(R.string.sandbox_title), stringResource(R.string.practice_summary)) { open(Detail.PRACTICE) }
            DestinationRow(Icons.AutoMirrored.Rounded.MenuBook, stringResource(R.string.nav_guide), stringResource(R.string.guide_summary)) { open(Detail.GUIDE) }
            DestinationRow(Icons.Rounded.Translate, stringResource(R.string.nav_layout), stringResource(preferenceLabel(snapshot.defaultLayout))) { open(Detail.LAYOUT) }
            DestinationRow(
                Icons.Rounded.Lock,
                stringResource(
                    if (np.com.nepalikeyboard.BuildConfig.ALLOW_NETWORK_DOWNLOADS) {
                        R.string.home_privacy
                    } else {
                        R.string.home_privacy_offline
                    },
                ),
                stringResource(
                    if (np.com.nepalikeyboard.BuildConfig.ALLOW_NETWORK_DOWNLOADS) {
                        R.string.home_privacy_detail
                    } else {
                        R.string.home_privacy_detail_offline
                    },
                ),
            ) { open(Detail.PRIVACY) }
        }
        if (status.ready) TextButton({ AppCatalog.showInputMethodPicker(context) }, Modifier.align(Alignment.CenterHorizontally)) {
            Text(stringResource(R.string.choose_input))
        }
    }
}

/** Two offset keycaps carry the Latin and Devanagari forms used by the launcher. */
@Composable
internal fun KeyMark() {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.size(86.dp, 68.dp)) {
        Box(Modifier.align(Alignment.TopStart).rotate(-10f).size(52.dp).background(colors.tertiaryContainer, RoundedCornerShape(16.dp)),
            contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.mark_latin), style = displayStyle(26.sp), color = colors.onTertiaryContainer)
        }
        Box(Modifier.align(Alignment.BottomEnd).rotate(8f).size(54.dp).background(colors.primary, RoundedCornerShape(16.dp)),
            contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.mark_nepali), style = devanagariStyle(28.sp, FontWeight.SemiBold), color = colors.onPrimary)
        }
    }
}

@Composable
private fun DiagnosticsScreen() {
    val context = LocalContext.current
    val runtime = remember(context) { ImeRuntime.get(context) }
    val clipboard = LocalClipboardManager.current
    val ready by runtime.tlmReady.collectAsStateWithLifecycle()
    val lexReady by runtime.lexiconReady.collectAsStateWithLifecycle()
    val learned by runtime.learning.learnedCountState.collectAsStateWithLifecycle()
    var log by remember { mutableStateOf<String?>(null) }
    var latency by remember { mutableStateOf(TlmStats.summary()) }
    var revision by remember { mutableIntStateOf(0) }
    LaunchedEffect(revision) {
        log = withContext(Dispatchers.IO) { CrashLog.read(context) }
        latency = TlmStats.summary()
    }
    SettingsList {
        SettingsSection(stringResource(R.string.engine_title)) {
            SettingInfoRow(stringResource(R.string.engine_model), stringResource(
                if (!ready) R.string.engine_waiting else R.string.engine_pro,
            ))
            SettingInfoRow(stringResource(R.string.nav_dictionary), if (lexReady) stringResource(R.string.engine_count, runtime.lexicon?.size ?: 0, learned)
                else stringResource(R.string.sandbox_engine_loading))
            SettingInfoRow(stringResource(R.string.engine_speed), latency ?: stringResource(R.string.engine_no_keys))
        }
        TextButton({ revision++ }) { Text(stringResource(R.string.refresh)) }
        SettingsSection(stringResource(R.string.crash_log)) {
            val text = log
            SettingsCard {
                SelectionContainer {
                    Text(when {
                        text == null -> stringResource(R.string.engine_waiting)
                        text.isBlank() -> stringResource(R.string.crash_empty)
                        else -> text
                    }, style = if (text.isNullOrBlank()) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                }
            }
            if (!text.isNullOrBlank()) {
                SettingActionRow(stringResource(R.string.crash_copy), { clipboard.setText(AnnotatedString(text)) })
                SettingActionRow(stringResource(R.string.crash_share), {
                    val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                    context.startActivity(Intent.createChooser(intent, context.getString(R.string.crash_share)))
                })
                SettingActionRow(stringResource(R.string.crash_clear), { CrashLog.clear(context); log = "" })
            }
        }
    }
}
