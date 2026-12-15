package np.com.nepalikeyboard.settings

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import np.com.nepalikeyboard.BuildConfig
import np.com.nepalikeyboard.R

@Composable
fun AboutScreen(modifier: Modifier = Modifier) {
    SettingsList(modifier) {
        Spacer(Modifier.height(24.dp))
        Box(Modifier.align(Alignment.CenterHorizontally)) { KeyMark() }
        Text(stringResource(R.string.app_name), Modifier.align(Alignment.CenterHorizontally).padding(top = 16.dp),
            style = MaterialTheme.typography.headlineSmall)
        Text(stringResource(R.string.about_version, BuildConfig.VERSION_NAME), Modifier.align(Alignment.CenterHorizontally),
            style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary)
        SettingsSection(stringResource(R.string.about_summary)) {
            SettingInfoRow(stringResource(R.string.settings_subtitle), stringResource(R.string.about_build, BuildConfig.BUILD_TYPE))
            SettingInfoRow(stringResource(R.string.app_id), BuildConfig.APPLICATION_ID)
        }
    }
}
