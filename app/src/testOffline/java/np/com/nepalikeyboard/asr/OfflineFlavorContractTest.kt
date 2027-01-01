package np.com.nepalikeyboard.asr

import np.com.nepalikeyboard.BuildConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class OfflineFlavorContractTest {

    @Test
    fun buildConfig_disablesNetworkDownloadsAndUsesOfflineSuffix() {
        assertFalse(BuildConfig.ALLOW_NETWORK_DOWNLOADS)
        assertTrue(
            "Offline flavor applicationId should include .offline suffix, got ${BuildConfig.APPLICATION_ID}",
            BuildConfig.APPLICATION_ID.contains(".offline"),
        )
    }

    @Test
    fun offlineManifest_stripsInternetPermission() {
        val manifest = listOf(
            File("src/offline/AndroidManifest.xml"),
            File("app/src/offline/AndroidManifest.xml"),
        ).first { it.isFile }.readText()

        assertTrue(manifest.contains("android.permission.INTERNET"))
        assertTrue(manifest.contains("tools:node=\"remove\""))
    }
}
