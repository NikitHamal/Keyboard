package np.com.nepalikeyboard.keyboard

import np.com.nepalikeyboard.R
import np.com.nepalikeyboard.asr.ModelDownloadPhase
import np.com.nepalikeyboard.asr.ModelDownloadProgress
import np.com.nepalikeyboard.ime.VoiceErrorCode
import np.com.nepalikeyboard.ime.VoiceStatus
import np.com.nepalikeyboard.ime.VoiceTypingState
import np.com.nepalikeyboard.settings.Detail
import np.com.nepalikeyboard.settings.SettingsActivity
import np.com.nepalikeyboard.settings.resolveAedDownloadErrorMessageRes
import np.com.nepalikeyboard.settings.shouldReenqueueOnWifiOnlyToggle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoicePanelStateTest {

    @Test
    fun resolveVoiceDownloadDisplay_showsWifiWaitStringsAndMutedProgress() {
        val waitingState = VoiceTypingState(
            status = VoiceStatus.DOWNLOADING_MODEL,
            downloadProgress = 0f,
            downloadedMb = 0,
            totalMb = 30,
            waitingForWifi = true,
        )

        val display = resolveVoiceDownloadDisplay(waitingState)
        assertEquals(R.string.voice_status_waiting_wifi, display.headerRes)
        assertFalse(display.headerHasPercentArg)
        assertEquals(R.string.voice_model_status_waiting_wifi, display.bodyRes)
        assertEquals(R.string.voice_waiting_wifi_hint, display.hintRes)
        assertTrue(display.mutedProgress)
        assertTrue(display.showWifiWaitActions)
    }

    @Test
    fun resolveVoiceDownloadDisplay_showsActiveDownloadStringsWhenRunning() {
        val activeState = VoiceTypingState(
            status = VoiceStatus.DOWNLOADING_MODEL,
            downloadProgress = 0.4f,
            downloadedMb = 12,
            totalMb = 30,
            waitingForWifi = false,
        )

        val display = resolveVoiceDownloadDisplay(activeState)
        assertEquals(R.string.voice_status_downloading, display.headerRes)
        assertTrue(display.headerHasPercentArg)
        assertEquals(R.string.voice_downloading_progress, display.bodyRes)
        assertEquals(R.string.voice_downloading_hint, display.hintRes)
        assertFalse(display.mutedProgress)
        assertFalse(display.showWifiWaitActions)
    }

    @Test
    fun resolveVoiceDownloadDisplay_distinguishesOfflineWaitingFromRunning() {
        val offlineState = VoiceTypingState(
            status = VoiceStatus.DOWNLOADING_MODEL,
            downloadProgress = 0f,
            downloadedMb = 0,
            totalMb = 30,
            waitingForWifi = false,
            waitingForNetwork = true,
        )

        val display = resolveVoiceDownloadDisplay(offlineState)
        assertEquals(R.string.voice_status_waiting_network, display.headerRes)
        assertFalse(display.headerHasPercentArg)
        assertEquals(R.string.voice_model_status_waiting_network, display.bodyRes)
        assertEquals(R.string.voice_waiting_network_hint, display.hintRes)
        assertTrue(display.mutedProgress)
        assertFalse(display.showWifiWaitActions)
    }

    @Test
    fun shouldReenqueueOnWifiOnlyToggle_respectsPhaseAndToggleDirection() {
        val idle = ModelDownloadProgress(phase = ModelDownloadPhase.IDLE)
        val enqueued = ModelDownloadProgress(phase = ModelDownloadPhase.ENQUEUED)
        val running = ModelDownloadProgress(phase = ModelDownloadPhase.RUNNING)
        val succeeded = ModelDownloadProgress(phase = ModelDownloadPhase.SUCCEEDED)
        val failed = ModelDownloadProgress(phase = ModelDownloadPhase.FAILED)

        // Turning Wi-Fi-only OFF replaces ENQUEUED jobs, never interrupts RUNNING or inactive jobs
        assertFalse(shouldReenqueueOnWifiOnlyToggle(idle, wifiOnlyEnabled = false))
        assertTrue(shouldReenqueueOnWifiOnlyToggle(enqueued, wifiOnlyEnabled = false))
        assertFalse(shouldReenqueueOnWifiOnlyToggle(running, wifiOnlyEnabled = false))
        assertFalse(shouldReenqueueOnWifiOnlyToggle(succeeded, wifiOnlyEnabled = false))
        assertFalse(shouldReenqueueOnWifiOnlyToggle(failed, wifiOnlyEnabled = false))

        // Turning Wi-Fi-only ON replaces both ENQUEUED and RUNNING jobs, never inactive jobs
        assertFalse(shouldReenqueueOnWifiOnlyToggle(idle, wifiOnlyEnabled = true))
        assertTrue(shouldReenqueueOnWifiOnlyToggle(enqueued, wifiOnlyEnabled = true))
        assertTrue(shouldReenqueueOnWifiOnlyToggle(running, wifiOnlyEnabled = true))
        assertFalse(shouldReenqueueOnWifiOnlyToggle(succeeded, wifiOnlyEnabled = true))
        assertFalse(shouldReenqueueOnWifiOnlyToggle(failed, wifiOnlyEnabled = true))
    }

    @Test
    fun settingsActivityResolveInitialDetail_routesVoiceExtraOnly() {
        assertEquals(Detail.VOICE, SettingsActivity.resolveInitialDetail(SettingsActivity.DETAIL_VOICE))
        assertNull(SettingsActivity.resolveInitialDetail(null as String?))
        assertNull(SettingsActivity.resolveInitialDetail(""))
        assertNull(SettingsActivity.resolveInitialDetail("home"))
    }

    @Test
    fun voiceErrorMessageRes_mapsDownloadServerIntegrityAndNetworkErrors() {
        assertEquals(
            R.string.voice_error_download_server,
            voiceErrorMessageRes(VoiceErrorCode.DOWNLOAD_HTTP_ERROR),
        )
        assertEquals(
            R.string.voice_error_download_integrity,
            voiceErrorMessageRes(VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED),
        )
        assertEquals(
            R.string.voice_error_download_network,
            voiceErrorMessageRes(VoiceErrorCode.DOWNLOAD_NETWORK_ERROR),
        )
    }

    @Test
    fun resolveAedDownloadErrorMessageRes_mapsTypedCodesAndFallsBackToLocalizedDefault() {
        assertEquals(
            R.string.voice_error_download_network,
            resolveAedDownloadErrorMessageRes(VoiceErrorCode.DOWNLOAD_NETWORK_ERROR),
        )
        assertEquals(
            R.string.voice_error_download_server,
            resolveAedDownloadErrorMessageRes(VoiceErrorCode.DOWNLOAD_HTTP_ERROR),
        )
        assertEquals(
            R.string.voice_error_download_integrity,
            resolveAedDownloadErrorMessageRes(VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED),
        )
        assertEquals(
            R.string.voice_accuracy_error_default,
            resolveAedDownloadErrorMessageRes(null),
        )
    }
}
