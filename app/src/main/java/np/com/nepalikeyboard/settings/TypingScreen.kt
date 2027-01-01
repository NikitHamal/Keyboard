package np.com.nepalikeyboard.settings

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import np.com.nepalikeyboard.R
import np.com.nepalikeyboard.ime.ImeRuntime
import np.com.nepalikeyboard.keyboard.KeyboardHost

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
fun TypingScreen(
    modifier: Modifier = Modifier,
    onOpenSettings: () -> Unit = {},
    onOpenVoiceSettings: () -> Unit = onOpenSettings,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val runtime = remember { ImeRuntime.get(context.applicationContext) }
    val latestOpenSettings by rememberUpdatedState(onOpenSettings)
    val latestOpenVoiceSettings by rememberUpdatedState(onOpenVoiceSettings)
    var keyboardVisible by rememberSaveable { mutableStateOf(true) }
    val controller = remember {
        SandboxController(
            context = context.applicationContext,
            scope = scope,
            onOpenSettingsRequested = { latestOpenSettings() },
            onOpenVoiceSettingsRequested = { latestOpenVoiceSettings() },
            onHideKeyboardRequested = { keyboardVisible = false },
        )
    }
    val state by controller.state.collectAsStateWithLifecycle()
    val sandbox by controller.sandbox.collectAsStateWithLifecycle()
    val settings by runtime.settings.snapshotState.collectAsStateWithLifecycle()
    val scroll = rememberScrollState()
    var showGuide by rememberSaveable { mutableStateOf(false) }
    val previewInteraction = remember { MutableInteractionSource() }
    DisposableEffect(controller) { onDispose { controller.clear() } }

    LaunchedEffect(previewInteraction) {
        previewInteraction.interactions.collect { interaction ->
            if (interaction is PressInteraction.Release && !keyboardVisible) {
                keyboardVisible = true
            }
        }
    }

    val caret = sandbox.caret.coerceIn(0, sandbox.text.length)
    val preview = state.composingPreview.ifEmpty { state.romanBuffer }
    val empty = sandbox.text.isEmpty() && preview.isEmpty()
    val displayText = remember(sandbox.text, caret, preview) {
        if (preview.isEmpty()) {
            sandbox.text
        } else {
            buildString(sandbox.text.length + preview.length) {
                append(sandbox.text, 0, caret)
                append(preview)
                append(sandbox.text, caret, sandbox.text.length)
            }
        }
    }
    val displaySelection = remember(sandbox.selectionStart, sandbox.selectionEnd, caret, preview.length, displayText.length) {
        if (preview.isNotEmpty()) {
            val pos = (caret + preview.length).coerceIn(0, displayText.length)
            TextRange(pos, pos)
        } else {
            TextRange(
                start = sandbox.selectionStart.coerceIn(0, displayText.length),
                end = sandbox.selectionEnd.coerceIn(0, displayText.length),
            )
        }
    }
    val displayComposition = remember(caret, preview.length, displayText.length) {
        if (preview.isNotEmpty()) {
            TextRange(
                start = caret.coerceIn(0, displayText.length),
                end = (caret + preview.length).coerceIn(0, displayText.length),
            )
        } else {
            null
        }
    }
    val textFieldValue = remember(displayText, displaySelection, displayComposition) {
        TextFieldValue(
            text = displayText,
            selection = displaySelection,
            composition = displayComposition,
        )
    }
    LaunchedEffect(sandbox.text, preview) { if (sandbox.caretAtEnd) scroll.scrollTo(scroll.maxValue) }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val keyboardHeight = minOf((264 * settings.keyboardHeightScale).dp, maxHeight * 0.52f)
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(R.string.practice_start),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                TextButton(onClick = { showGuide = true }) {
                    Text(stringResource(R.string.guide_button), maxLines = 1)
                }
                TextButton(onClick = controller::clear, enabled = !empty) {
                    Text(stringResource(R.string.sandbox_clear), maxLines = 1)
                }
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(
                    selected = settings.autoTransliterate,
                    onClick = { scope.launch { runtime.settings.setAutoTransliterate(!settings.autoTransliterate) } },
                    label = {
                        Text(
                            stringResource(if (settings.autoTransliterate) R.string.transliteration_on else R.string.transliteration_off),
                            maxLines = 1,
                        )
                    },
                    leadingIcon = if (settings.autoTransliterate) {
                        { Icon(Icons.Rounded.Check, null, Modifier.size(FilterChipDefaults.IconSize)) }
                    } else null,
                )
                FilterChip(
                    selected = settings.nepanglishChatKeep,
                    onClick = { scope.launch { runtime.settings.setNepanglishChatKeep(!settings.nepanglishChatKeep) } },
                    label = {
                        Text(
                            stringResource(if (settings.nepanglishChatKeep) R.string.chat_keep_on else R.string.chat_keep_off),
                            maxLines = 1,
                        )
                    },
                    leadingIcon = if (settings.nepanglishChatKeep) {
                        { Icon(Icons.Rounded.Check, null, Modifier.size(FilterChipDefaults.IconSize)) }
                    } else null,
                )
            }
            Surface(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(bottom = 8.dp),
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Box(Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 16.dp)) {
                    InterceptPlatformTextInput(
                        interceptor = { _, _ -> awaitCancellation() },
                    ) {
                        BasicTextField(
                            value = textFieldValue,
                            onValueChange = { updated ->
                                if (updated.text == displayText) {
                                    controller.onPreviewSelectionChanged(
                                        start = updated.selection.start,
                                        end = updated.selection.end,
                                    )
                                }
                                if (!keyboardVisible) {
                                    keyboardVisible = true
                                }
                            },
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(scroll),
                            textStyle = MaterialTheme.typography.headlineSmall.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            interactionSource = previewInteraction,
                            decorationBox = { innerTextField ->
                                Box(Modifier.fillMaxSize()) {
                                    if (empty) {
                                        Column(Modifier.align(Alignment.CenterStart)) {
                                            Text(
                                                stringResource(R.string.sandbox_hint),
                                                style = MaterialTheme.typography.titleLarge,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            Spacer(Modifier.height(6.dp))
                                            Text(
                                                stringResource(R.string.practice_preview),
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            Spacer(Modifier.height(8.dp))
                                            Text(
                                                stringResource(R.string.onboarding_done_body),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                    innerTextField()
                                }
                            },
                        )
                    }
                }
            }
            if (keyboardVisible) {
                KeyboardHost(state, controller, Modifier.fillMaxWidth().height(keyboardHeight))
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp, bottom = 12.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilledTonalButton(
                        onClick = { keyboardVisible = true },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Rounded.Keyboard, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.sandbox_show_keyboard))
                    }
                }
            }
        }
    }

    if (showGuide) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showGuide = false },
            sheetState = sheetState,
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, bottom = 28.dp),
            ) {
                Text(
                    stringResource(R.string.nav_guide),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                PhoneticGuideContent()
            }
        }
    }
}
