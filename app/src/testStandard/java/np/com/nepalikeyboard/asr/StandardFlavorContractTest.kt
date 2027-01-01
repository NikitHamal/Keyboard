package np.com.nepalikeyboard.asr

import np.com.nepalikeyboard.BuildConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class StandardFlavorContractTest {

    @Test
    fun buildConfig_allowsNetworkDownloads() {
        assertTrue(BuildConfig.ALLOW_NETWORK_DOWNLOADS)
        assertFalse(BuildConfig.APPLICATION_ID.contains(".offline"))
    }

    @Test
    fun networkSecurityConfig_disablesCleartextTraffic() {
        val config = listOf(
            File("src/main/res/xml/network_security_config.xml"),
            File("app/src/main/res/xml/network_security_config.xml"),
        ).first { it.isFile }.readText()

        assertTrue(config.contains("cleartextTrafficPermitted=\"false\""))
    }

    @Test
    fun mainManifest_linksNetworkSecurityConfigAndReferencesHuggingFace() {
        val manifest = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
        ).first { it.isFile }.readText()

        assertTrue(manifest.contains("android:networkSecurityConfig=\"@xml/network_security_config\""))
        assertTrue(manifest.contains("Hugging Face"))
        assertFalse(manifest.contains("from GitHub"))
    }
}
