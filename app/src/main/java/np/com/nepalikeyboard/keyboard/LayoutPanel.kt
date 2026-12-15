package np.com.nepalikeyboard.keyboard

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import np.com.nepalikeyboard.R
import np.com.nepalikeyboard.data.OneHandedSide
import np.com.nepalikeyboard.data.SettingsRepository
import np.com.nepalikeyboard.ime.ImePanel
import np.com.nepalikeyboard.ime.ImeRuntime
import np.com.nepalikeyboard.ime.ImeUiState
import np.com.nepalikeyboard.ime.KeyboardActionSink
import np.com.nepalikeyboard.ime.KeyboardMode
import np.com.nepalikeyboard.ui.theme.KeyboardTokens
import np.com.nepalikeyboard.ui.theme.LocalKeyboardTokens
import np.com.nepalikeyboard.ui.theme.devanagariStyle
import np.com.nepalikeyboard.ui.theme.latinStyle

/**
 * The in-keyboard layout sheet.
 *
 * Holds the handful of controls people change while typing: script, one-handed
 * mode, keyboard height, and the suggestion/toolbar/feedback toggles. Everything
 * else lives in the settings app; this sheet is not a second settings app, it is
 * the top of the funnel.
 *
 * Toggles write straight to [SettingsRepository] through a private writer. The
 * controller observes the same repository, so a tap here updates the very
 * keyboard the user is looking at without any extra plumbing - and the settings
 * app shows the same new value the next time it renders.
 */
@Composable
fun LayoutPanel(
    state: ImeUiState,
    sink: KeyboardActionSink,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalKeyboardTokens.current
    val writer = rememberPanelSettingsWriter()

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(tokens.panelBackground),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(tokens.toolbarHeight)
                .padding(horizontal = tokens.sidePadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            PanelAction(
                label = stringResource(R.string.key_letters),
                tokens = tokens,
                onClick = { sink.onPanelRequested(ImePanel.LAYOUT) },
            )
            Text(
                text = stringResource(R.string.layout_sheet_title),
                style = latinStyle(14.sp, FontWeight.Medium),
                color = tokens.iconTintActive,
                maxLines = 1,
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = tokens.sidePadding + 2.dp, vertical = 2.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SectionTitle(stringResource(R.string.setting_default_layout), tokens)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                ModeChip(KeyboardMode.ROMAN, state, sink, tokens, Modifier.weight(1f))
                ModeChip(KeyboardMode.NATIVE, state, sink, tokens, Modifier.weight(1f))
                ModeChip(KeyboardMode.ENGLISH, state, sink, tokens, Modifier.weight(1f))
            }

            SectionTitle(stringResource(R.string.transliteration_title), tokens)
            ToggleChip(
                label = stringResource(R.string.transliteration_title),
                checked = state.autoTransliterate,
                tokens = tokens,
                onClick = { writer.write { setAutoTransliterate(!state.autoTransliterate) } },
            )

            SectionTitle(stringResource(R.string.setting_one_handed), tokens)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                OneHandedChip(OneHandedSide.OFF, state, sink, tokens, Modifier.weight(1f))
                OneHandedChip(OneHandedSide.LEFT, state, sink, tokens, Modifier.weight(1f))
                OneHandedChip(OneHandedSide.RIGHT, state, sink, tokens, Modifier.weight(1f))
            }
            if (state.oneHanded != OneHandedSide.OFF) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val maxWidthFraction = (1f - 48.dp / maxWidth).coerceIn(0.6f, 0.92f)
                    LabeledSlider(
                        title = stringResource(R.string.one_handed_width),
                        value = state.oneHandedWidthFraction.coerceIn(0.6f, maxWidthFraction),
                        valueRange = 0.6f..maxWidthFraction,
                        tokens = tokens,
                        onValueChangeFinished = { value -> writer.write { setOneHandedWidthFraction(value) } },
                    )
                }
            }

            SectionTitle(stringResource(R.string.setting_keyboard_height), tokens)
            LabeledSlider(
                title = stringResource(R.string.setting_keyboard_height),
                value = state.keyboardHeightScale.coerceIn(SettingsRepository.MIN_HEIGHT_SCALE, SettingsRepository.MAX_HEIGHT_SCALE),
                valueRange = SettingsRepository.MIN_HEIGHT_SCALE..SettingsRepository.MAX_HEIGHT_SCALE,
                tokens = tokens,
                onValueChangeFinished = { value ->
                    writer.write { setKeyboardHeightScale(value) }
                },
                // Height is applied through the sink so the input view resizes
                // immediately; the completed value is what gets persisted.
                onValueChange = { value -> sink.onKeyboardHeightRequested(value) },
            )

            SectionTitle(stringResource(R.string.nav_layout), tokens)
            ToggleChip(
                label = stringResource(R.string.setting_number_row),
                checked = state.numberRow,
                tokens = tokens,
                onClick = { writer.write { setNumberRow(!state.numberRow) } },
            )
            ToggleChip(
                label = stringResource(R.string.setting_devanagari_numerals),
                checked = state.devanagariNumerals,
                tokens = tokens,
                onClick = { writer.write { setDevanagariNumerals(!state.devanagariNumerals) } },
            )
            ToggleChip(
                label = stringResource(R.string.setting_suggestions),
                checked = state.suggestionsVisible,
                tokens = tokens,
                onClick = { writer.write { setShowSuggestions(!state.suggestionsVisible) } },
            )
            ToggleChip(
                label = stringResource(R.string.setting_show_toolbar),
                checked = state.toolbarVisible,
                tokens = tokens,
                onClick = { writer.write { setShowToolbar(!state.toolbarVisible) } },
            )

            SectionTitle(stringResource(R.string.setting_haptics), tokens)
            ToggleChip(
                label = stringResource(R.string.setting_haptics),
                checked = state.feedback.hapticsEnabled,
                tokens = tokens,
                onClick = { writer.write { setHapticsEnabled(!state.feedback.hapticsEnabled) } },
            )
            ToggleChip(
                label = stringResource(R.string.setting_sound),
                checked = state.feedback.soundEnabled,
                tokens = tokens,
                onClick = { writer.write { setSoundEnabled(!state.feedback.soundEnabled) } },
            )

            Spacer(Modifier.height(2.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                PanelAction(
                    label = stringResource(R.string.key_language_switch),
                    tokens = tokens,
                    onClick = { sink.onSwitchInputMethod() },
                )
                PanelAction(
                    label = stringResource(R.string.settings_title),
                    tokens = tokens,
                    onClick = { sink.onOpenSettings() },
                )
            }
            Spacer(Modifier.height(4.dp))
        }
    }
}

@Composable
private fun SectionTitle(text: String, tokens: KeyboardTokens) {
    Text(
        text = text,
        style = latinStyle(14.sp, FontWeight.Medium),
        color = tokens.iconTint,
        maxLines = 1,
    )
}

@Composable
private fun ModeChip(
    mode: KeyboardMode,
    state: ImeUiState,
    sink: KeyboardActionSink,
    tokens: KeyboardTokens,
    modifier: Modifier = Modifier,
) {
    val selected = state.mode == mode
    val label = when (mode) {
        KeyboardMode.ROMAN -> stringResource(R.string.roman_short)
        KeyboardMode.NATIVE -> stringResource(R.string.language_nepali)
        KeyboardMode.ENGLISH -> stringResource(R.string.language_english)
    }
    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(tokens.functionCornerRadius))
            .background(if (selected) tokens.suggestionChipSelected else tokens.functionKeyBackground)
            .selectable(selected, role = Role.RadioButton, onClick = { sink.onModeSelected(mode) }),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = if (mode == KeyboardMode.NATIVE) {
                devanagariStyle(14.sp, FontWeight.Medium)
            } else {
                latinStyle(13.sp, FontWeight.Medium)
            },
            color = if (selected) tokens.suggestionChipSelectedText else tokens.functionKeyLabel,
            maxLines = 1,
        )
    }
}

@Composable
private fun OneHandedChip(
    side: OneHandedSide,
    state: ImeUiState,
    sink: KeyboardActionSink,
    tokens: KeyboardTokens,
    modifier: Modifier = Modifier,
) {
    val selected = state.oneHanded == side
    val label = when (side) {
        OneHandedSide.OFF -> stringResource(R.string.one_handed_off)
        OneHandedSide.LEFT -> stringResource(R.string.one_handed_left)
        OneHandedSide.RIGHT -> stringResource(R.string.one_handed_right)
    }
    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(tokens.functionCornerRadius))
            .background(if (selected) tokens.suggestionChipSelected else tokens.functionKeyBackground)
            .selectable(selected, role = Role.RadioButton, onClick = { sink.onOneHandedChanged(side) }),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = latinStyle(13.sp, FontWeight.Medium),
            color = if (selected) tokens.suggestionChipSelectedText else tokens.functionKeyLabel,
            maxLines = 1,
        )
    }
}

@Composable
private fun ToggleChip(
    label: String,
    checked: Boolean,
    tokens: KeyboardTokens,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(tokens.functionCornerRadius))
            .background(tokens.panelSurface)
            .toggleable(checked, role = Role.Switch, onValueChange = { onClick() })
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = latinStyle(13.sp, FontWeight.Medium),
            color = tokens.functionKeyLabel,
            modifier = Modifier.weight(1f),
        )
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun LabeledSlider(
    title: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    tokens: KeyboardTokens,
    onValueChangeFinished: (Float) -> Unit,
    onValueChange: ((Float) -> Unit)? = null,
) {
    val current = remember { mutableFloatStateOf(value) }
    LaunchedEffect(value) { current.floatValue = value }
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = title,
                style = latinStyle(14.sp, FontWeight.Medium),
                color = tokens.functionKeyLabel,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "${(current.floatValue * 100).toInt()}%",
                style = latinStyle(14.sp, FontWeight.Medium),
                color = tokens.iconTintActive,
                maxLines = 1,
            )
        }
        Slider(
            value = current.floatValue,
            onValueChange = { updated ->
                current.floatValue = updated
                onValueChange?.invoke(updated)
            },
            onValueChangeFinished = { onValueChangeFinished(current.floatValue) },
            valueRange = valueRange,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        )
    }
}

@Composable
private fun PanelAction(
    label: String,
    tokens: KeyboardTokens,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .heightIn(min = tokens.toolbarHeight)
            .clip(RoundedCornerShape(tokens.functionCornerRadius))
            .background(tokens.functionKeyBackground)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = latinStyle(13.sp, FontWeight.Medium),
            color = tokens.functionKeyLabel,
            maxLines = 1,
        )
    }
}

/** Minimal settings writer for the keyboard window. */
private class PanelSettingsWriter(
    private val scope: CoroutineScope,
    private val repository: SettingsRepository,
) {
    fun write(block: suspend SettingsRepository.() -> Unit) {
        scope.launch { repository.block() }
    }
}

@Composable
private fun rememberPanelSettingsWriter(): PanelSettingsWriter {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    return remember(context, scope) {
        PanelSettingsWriter(scope, ImeRuntime.get(context).settings)
    }
}
