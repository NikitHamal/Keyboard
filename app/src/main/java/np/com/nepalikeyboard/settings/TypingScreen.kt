package np.com.nepalikeyboard.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import np.com.nepalikeyboard.R
import np.com.nepalikeyboard.keyboard.KeyboardHost
import np.com.nepalikeyboard.ui.theme.devanagariStyle

@Composable
fun TypingScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val controller = remember { SandboxController(context.applicationContext, scope) }
    val state by controller.state.collectAsStateWithLifecycle()
    val sandbox by controller.sandbox.collectAsStateWithLifecycle()
    val scroll = rememberScrollState()
    DisposableEffect(controller) { onDispose { controller.clear() } }
    val caret = sandbox.caret.coerceIn(0, sandbox.text.length)
    val preview = state.composingPreview.ifEmpty { state.romanBuffer }
    val empty = sandbox.text.isEmpty() && preview.isEmpty()
    LaunchedEffect(sandbox.text, preview) { if (sandbox.caretAtEnd) scroll.scrollTo(scroll.maxValue) }
    BoxWithConstraints(modifier.fillMaxSize()) {
        val compact = maxHeight < 380.dp
        val height = minOf((264 * state.keyboardHeightScale).dp, maxHeight * if (compact) 0.72f else 0.64f)
        Column(Modifier.fillMaxSize()) {
            if (!compact) Text(stringResource(R.string.sandbox_body), Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Surface(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Row(Modifier.padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (empty) stringResource(R.string.sandbox_hint) else buildString {
                            append(sandbox.text, 0, caret)
                            append(preview)
                            append('│')
                            append(sandbox.text, caret, sandbox.text.length)
                        },
                        modifier = Modifier.weight(1f).verticalScroll(scroll).padding(vertical = 8.dp),
                        style = if (empty) MaterialTheme.typography.bodyLarge else devanagariStyle(20.sp),
                        color = if (empty) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    )
                    TextButton(onClick = controller::clear, enabled = !empty) { Text(stringResource(R.string.sandbox_clear)) }
                }
            }
            if (!compact && state.romanBuffer.isNotEmpty()) {
                Text(stringResource(R.string.practice_details, state.romanBuffer, state.candidates.size),
                    Modifier.padding(horizontal = 20.dp, vertical = 6.dp), style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary, maxLines = 1)
            }
            KeyboardHost(state, controller, Modifier.fillMaxWidth().height(height))
        }
    }
}
