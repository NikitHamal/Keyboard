package np.com.nepalikeyboard.settings

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import np.com.nepalikeyboard.R
import np.com.nepalikeyboard.data.*
import np.com.nepalikeyboard.keyboard.*
import np.com.nepalikeyboard.ui.theme.*

@Composable
fun ThemeScreen(snapshot: SettingsSnapshot, writer: SettingsWriter, modifier: Modifier = Modifier) {
    val dynamic = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val dark = if (snapshot.themeMode == ThemeMode.SYSTEM) isSystemInDarkTheme() else snapshot.isDark
    SettingsList(modifier) {
        Spacer(Modifier.height(8.dp))
        KeyPreview(snapshot)
        SettingsSection(stringResource(R.string.setting_theme_mode)) {
            SettingChoiceRow(
                options = ThemeMode.entries, selected = snapshot.themeMode,
                labelOf = { mode -> stringResource(when (mode) {
                    ThemeMode.SYSTEM -> R.string.theme_system
                    ThemeMode.LIGHT -> R.string.theme_light
                    ThemeMode.DARK -> R.string.theme_dark
                    ThemeMode.AMOLED -> R.string.theme_amoled
                }) },
                onSelect = { mode -> writer.write { it.setThemeMode(mode) } },
            )
        }
        SettingsSection(stringResource(R.string.setting_palette)) {
            if (dynamic) SettingSwitchRow(
                stringResource(R.string.setting_dynamic_color), stringResource(R.string.setting_dynamic_color_desc),
                snapshot.dynamicColor, { value -> writer.write { it.setDynamicColor(value) } },
            )
            BoxWithConstraints(Modifier.fillMaxWidth().selectableGroup()) {
                val columns = if (maxWidth < 320.dp || androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.25f) 1 else 2
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    for (pair in PaletteId.entries.chunked(columns)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            for (id in pair) PaletteSwatch(id, (!dynamic || !snapshot.dynamicColor) && snapshot.palette == id,
                                dark, { writer.write { it.setPalette(id) } }, Modifier.weight(1f))
                        }
                    }
                }
            }
        }
        SettingsSection(stringResource(R.string.key_shape)) {
            KeyRoundnessSlider(title = stringResource(R.string.setting_key_rounding), scale = snapshot.keyRoundnessScale,
                onCommit = { value -> writer.write { it.setKeyRoundnessScale(value) } })
        }
    }
}

@Composable
private fun KeyPreview(snapshot: SettingsSnapshot) {
    val tokens = LocalKeyboardTokens.current
    val id = when (snapshot.defaultLayout) {
        LayoutPreference.ROMAN -> LayoutId.ROMAN
        LayoutPreference.NATIVE -> LayoutId.DEVANAGARI
        LayoutPreference.ENGLISH -> LayoutId.ENGLISH
    }
    val layout = remember(id, snapshot.numberRow, snapshot.devanagariNumerals) {
        LayoutCatalog.resolve(id, numberRow = snapshot.numberRow, devanagariNumerals = snapshot.devanagariNumerals)
    }
    val description = stringResource(R.string.key_preview)
    val script = stringResource(preferenceLabel(snapshot.defaultLayout))
    val enter = stringResource(R.string.action_default)
    Column(Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = description }
        .clip(RoundedCornerShape(24.dp)).background(tokens.keyboardBackground).padding(8.dp)) {
        for (row in layout.rows) {
            Row(Modifier.fillMaxWidth().height(36.dp)) {
                if (row.indentLeft > 0f) Spacer(Modifier.weight(row.indentLeft))
                for (key in row.keys) {
                    Box(Modifier.weight(key.weight)) {
                        KeyCap(key, false, false, tokens, 14.sp, 10.sp, enter, script)
                    }
                }
                if (row.indentRight > 0f) Spacer(Modifier.weight(row.indentRight))
            }
        }
    }
}

@Composable
private fun PaletteSwatch(palette: PaletteId, selected: Boolean, dark: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val scheme = remember(palette, dark) { schemeFrom(paletteAnchors(palette), dark) }
    val shape = RoundedCornerShape(6.dp)
    Row(
        modifier.heightIn(min = 76.dp).clip(shape).background(scheme.surfaceContainer)
            .then(if (selected) Modifier.border(2.dp, scheme.primary, shape) else Modifier)
            .selectable(selected, role = Role.RadioButton, onClick = onClick).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(36.dp).clip(CircleShape).background(scheme.primary), contentAlignment = Alignment.Center) {
            if (selected) Icon(Icons.Rounded.Check, null, tint = scheme.onPrimary)
            else Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(14.dp).background(scheme.tertiaryContainer))
        }
        Text(paletteLabel(palette), style = MaterialTheme.typography.labelLarge, color = scheme.onSurface)
    }
}

@Composable
private fun paletteLabel(palette: PaletteId): String = stringResource(
    when (palette) {
        PaletteId.HIMALAYA -> R.string.palette_himalaya
        PaletteId.RHODODENDRON -> R.string.palette_rhododendron
        PaletteId.MUSTARD -> R.string.palette_mustard
        PaletteId.INDIGO -> R.string.palette_indigo
    },
)
