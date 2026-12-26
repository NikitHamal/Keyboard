package np.com.nepalikeyboard.keyboard

import np.com.nepalikeyboard.R
import np.com.nepalikeyboard.ime.VoiceErrorCode
import np.com.nepalikeyboard.ime.VoiceStatus
import np.com.nepalikeyboard.ime.VoiceTypingState
import np.com.nepalikeyboard.settings.resolveAedDownloadErrorMessageRes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
