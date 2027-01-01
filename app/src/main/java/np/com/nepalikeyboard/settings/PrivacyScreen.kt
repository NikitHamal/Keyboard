package np.com.nepalikeyboard.settings

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import np.com.nepalikeyboard.BuildConfig
import np.com.nepalikeyboard.R
import np.com.nepalikeyboard.ime.ImeRuntime

@Composable
fun PrivacyScreen(writer: SettingsWriter, onSetup: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val runtime = remember(context) { ImeRuntime.get(context) }
    var confirm by remember { mutableStateOf(false) }
    var erased by remember { mutableStateOf(false) }
    val networkTitleRes = if (BuildConfig.ALLOW_NETWORK_DOWNLOADS) {
        R.string.home_privacy
    } else {
        R.string.home_privacy_offline
    }
    val networkBodyRes = if (BuildConfig.ALLOW_NETWORK_DOWNLOADS) {
        R.string.privacy_no_internet
    } else {
        R.string.privacy_no_internet_offline
    }
    SettingsList(modifier) {
        SettingsSection(stringResource(R.string.privacy_title)) {
            SettingInfoRow(stringResource(networkTitleRes), stringResource(networkBodyRes))
            SettingInfoRow(stringResource(R.string.privacy_on_device), stringResource(R.string.privacy_no_retention))
            SettingInfoRow(stringResource(R.string.secure_title), stringResource(R.string.privacy_secure_fields))
        }
        SettingsSection(stringResource(R.string.privacy_reset_title)) {
            SettingsCard {
                Column {
                    Text(stringResource(R.string.privacy_reset_body), style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = { confirm = true }) {
                        Text(stringResource(R.string.privacy_reset_action), color = MaterialTheme.colorScheme.error)
                    }
                    if (erased) Text(stringResource(R.string.privacy_reset_done), color = MaterialTheme.colorScheme.primary)
                }
            }
        }
        TextButton(onSetup, Modifier.padding(top = 12.dp)) { Text(stringResource(R.string.nav_setup)) }
    }
    if (confirm) ConfirmErase(stringResource(R.string.privacy_reset_action), stringResource(R.string.privacy_reset_body),
        onCancel = { confirm = false }, onConfirm = {
            writer.clearLearning()
            runtime.clipboard.clearAll()
            runtime.emoji.clear()
            runtime.deleteVoiceModel()
            runtime.deleteHandwritingModel()
            writer.resetAll()
            confirm = false
            erased = true
        })
}
