package np.com.nepalikeyboard.settings

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import np.com.nepalikeyboard.R
import np.com.nepalikeyboard.data.AppLanguage
import np.com.nepalikeyboard.data.SettingsRepository
import np.com.nepalikeyboard.ime.ImeRuntime
import np.com.nepalikeyboard.ui.theme.*
import np.com.nepalikeyboard.util.AppLocaleManager

@Stable
class SettingsWriter(
    private val context: Context,
    private val scope: CoroutineScope,
    private val runtime: ImeRuntime,
) {
    val repository: SettingsRepository get() = runtime.settings

    fun write(block: suspend (SettingsRepository) -> Unit) {
        val repo = runtime.settings
        scope.launch { block(repo) }
    }

    fun setAppLanguage(language: AppLanguage) {
        scope.launch {
            runtime.settings.setAppLanguage(language)
            AppLocaleManager.applySystemAppLocale(context, language)
        }
    }

    fun setOnboardingCompleted(value: Boolean) = write { it.setOnboardingCompleted(value) }

    fun resetAll() {
        scope.launch {
            runtime.settings.resetToDefaults()
            AppLocaleManager.applySystemAppLocale(context, AppLanguage.SYSTEM)
        }
    }

    fun addPersonalWord(word: String, roman: String) {
        runtime.learning.addPersonalWord(word.trim(), roman.trim())
        scope.launch { runtime.learning.flush() }
    }

    fun removePersonalWord(word: String) {
        runtime.learning.removePersonalWord(word)
        scope.launch { runtime.learning.flush() }
    }

    fun clearLearning() {
        runtime.learning.clearLearning()
        scope.launch { runtime.learning.flush() }
    }
}

@Composable
fun rememberSettingsWriter(): SettingsWriter {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    return remember(context, scope) {
        val appContext = context.applicationContext
        SettingsWriter(appContext, scope, ImeRuntime.get(appContext))
    }
}

@Composable
internal fun SettingsList(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, bottom = 32.dp),
        content = content,
    )
}

@Composable
fun SettingsSection(title: String, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(modifier.fillMaxWidth()) {
        Text(
            title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 12.dp, top = 20.dp, bottom = 8.dp).semantics { heading() },
        )
        ConnectedGroup(content = content)
    }
}

@Composable
internal fun ConnectedGroup(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) { content() }
}

@Composable
fun SettingsCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    content: @Composable () -> Unit,
) {
    Box(
        modifier.fillMaxWidth().clip(RoundedCornerShape(5.dp)).background(containerColor)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = 18.dp, vertical = 15.dp),
    ) { content() }
}

@Composable
internal fun RowCopy(title: String, description: String?, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        if (!description.isNullOrBlank()) {
            Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp))
        }
    }
}

@Composable
internal fun DestinationRow(icon: ImageVector, title: String, description: String, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    SettingsCard(onClick = onClick) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Icon(icon, null, tint = colors.primary)
            RowCopy(title, description, Modifier.weight(1f))
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = colors.onSurfaceVariant)
        }
    }
}

@Composable
fun SettingSwitchRow(
    title: String, description: String? = null, checked: Boolean,
    onCheckedChange: (Boolean) -> Unit, modifier: Modifier = Modifier,
) {
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(5.dp)).background(MaterialTheme.colorScheme.surfaceContainerLow)
            .toggleable(checked, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        RowCopy(title, description, Modifier.weight(1f))
        Switch(checked, onCheckedChange = null, thumbContent = if (checked) {
            { Icon(Icons.Rounded.Check, null, Modifier.size(SwitchDefaults.IconSize)) }
        } else null)
    }
}

@Composable
fun SettingInfoRow(title: String, value: String, description: String? = null, modifier: Modifier = Modifier) {
    SettingsCard(modifier) {
        Column {
            RowCopy(title, description)
            if (value.isNotBlank()) Text(value, style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 4.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun <T> SettingChoiceRow(
    options: List<T>, selected: T, labelOf: @Composable (T) -> String, onSelect: (T) -> Unit,
    modifier: Modifier = Modifier, devanagari: (T) -> Boolean = { false },
) {
    val scheme = MaterialTheme.colorScheme
    FlowRow(
        modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (option in options) {
            val active = option == selected
            val corner by animateDpAsState(if (active) 24.dp else 6.dp, ExpressiveMotion.snappy(), label = "choice")
            val bg by animateColorAsState(if (active) scheme.primary else scheme.surfaceContainer, label = "choiceColor")
            Row(
                Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(corner)).background(bg)
                    .selectable(active, role = Role.RadioButton, onClick = { onSelect(option) })
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
            ) {
                val color = if (active) scheme.onPrimary else scheme.onSurface
                if (active) {
                    Icon(Icons.Rounded.Check, null, Modifier.size(16.dp), tint = color)
                    Spacer(Modifier.width(5.dp))
                }
                Text(labelOf(option), color = color, maxLines = 1,
                    style = if (devanagari(option)) devanagariStyle(16.sp, FontWeight.Medium) else MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
fun SettingActionRow(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, emphasised: Boolean = false) {
    val bounds = modifier.fillMaxWidth().heightIn(min = 52.dp)
    if (emphasised) Button(onClick, bounds) { Text(label) }
    else FilledTonalButton(onClick, bounds) { Text(label) }
}

@Composable
internal fun ConfirmErase(title: String, message: String, onCancel: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel, title = { Text(title) }, text = { Text(message) },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(title, color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.common_cancel)) } },
    )
}
