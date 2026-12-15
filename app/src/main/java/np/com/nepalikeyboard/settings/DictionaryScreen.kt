package np.com.nepalikeyboard.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import np.com.nepalikeyboard.R
import np.com.nepalikeyboard.ime.ImeRuntime
import np.com.nepalikeyboard.ui.theme.devanagariStyle

@Composable
fun DictionaryScreen(writer: SettingsWriter, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val learning = remember(context) { ImeRuntime.get(context).learning }
    val personal by learning.personalState.collectAsStateWithLifecycle()
    val learned by learning.learnedCountState.collectAsStateWithLifecycle()
    val focus = LocalFocusManager.current
    var word by rememberSaveable { mutableStateOf("") }
    var roman by rememberSaveable { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    val valid = word.isNotBlank()
    val add = {
        if (valid) {
            writer.addPersonalWord(word, roman)
            word = ""
            roman = ""
            focus.clearFocus()
        }
    }
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Text(stringResource(R.string.dictionary_body), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        item {
            OutlinedTextField(word, { word = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text(stringResource(R.string.dictionary_word_hint)) },
                textStyle = devanagariStyle(18.sp), shape = MaterialTheme.shapes.medium,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next))
        }
        item {
            OutlinedTextField(roman, { roman = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text(stringResource(R.string.dictionary_roman_hint)) }, shape = MaterialTheme.shapes.medium,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { add() }))
        }
        item {
            Button(add, Modifier.fillMaxWidth().heightIn(min = 52.dp), enabled = valid) {
                Text(stringResource(R.string.dictionary_add))
            }
            Text(stringResource(R.string.saved_words, personal.size), Modifier.padding(start = 8.dp, top = 18.dp, bottom = 4.dp),
                style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        }
        if (personal.isEmpty()) item {
            Text(stringResource(R.string.dictionary_empty), Modifier.padding(8.dp), style = MaterialTheme.typography.bodyMedium)
        }
        items(personal, key = { it.word }) { entry ->
            Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(entry.word, style = devanagariStyle(18.sp))
                        Text(stringResource(R.string.word_hits, entry.roman, entry.hits).trim(),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton({ writer.removePersonalWord(entry.word) }) {
                        Icon(Icons.Rounded.Delete, stringResource(R.string.remove_word, entry.word))
                    }
                }
            }
        }
        item {
            Text(stringResource(R.string.dictionary_learned_header, learned), Modifier.padding(8.dp),
                style = MaterialTheme.typography.titleSmall)
            TextButton({ confirm = true }) {
                Text(stringResource(R.string.dictionary_clear_learning), color = MaterialTheme.colorScheme.error)
            }
        }
    }
    if (confirm) ConfirmErase(stringResource(R.string.dictionary_clear_learning), stringResource(R.string.forget_explanation),
        onCancel = { confirm = false }, onConfirm = { writer.clearLearning(); confirm = false })
}
