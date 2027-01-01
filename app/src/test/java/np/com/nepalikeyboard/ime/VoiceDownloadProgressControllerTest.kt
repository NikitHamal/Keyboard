package np.com.nepalikeyboard.ime

import np.com.nepalikeyboard.asr.AsrModelStore
import np.com.nepalikeyboard.asr.ModelDownloadPhase
import np.com.nepalikeyboard.asr.ModelDownloadProgress
import np.com.nepalikeyboard.ime.KeyboardController.Companion.VoiceDownloadAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceDownloadProgressControllerTest {

    @Test
    fun enqueuedWithWifiOnlyEnabled_setsWaitingForWifiTrue() {
        val enqueued = ModelDownloadProgress(
            phase = ModelDownloadPhase.ENQUEUED,
            downloadedBytes = 0L,
            totalBytes = AsrModelStore.MODEL_SIZE_BYTES,
        )
        assertTrue(KeyboardController.isVoiceDownloadWaitingForWifi(enqueued, wifiOnly = true))

        val action = KeyboardController.resolveVoiceDownloadAction(
            previous = ModelDownloadProgress(),
            progress = enqueued,
            currentVoiceStatus = VoiceStatus.DOWNLOADING_MODEL,
            wifiOnly = true,
            modelReady = false,
        )
        assertTrue(action is VoiceDownloadAction.ShowDownloading)
        val downloading = action as VoiceDownloadAction.ShowDownloading
        assertTrue(downloading.waitingForWifi)
        assertEquals(0, downloading.downloadedMb)
    }

    @Test
    fun enqueuedWithWifiOnlyDisabled_setsWaitingForWifiFalse() {
        val enqueued = ModelDownloadProgress(
            phase = ModelDownloadPhase.ENQUEUED,
            downloadedBytes = 0L,
            totalBytes = AsrModelStore.MODEL_SIZE_BYTES,
        )
        assertFalse(KeyboardController.isVoiceDownloadWaitingForWifi(enqueued, wifiOnly = false))

        val action = KeyboardController.resolveVoiceDownloadAction(
            previous = ModelDownloadProgress(),
            progress = enqueued,
            currentVoiceStatus = VoiceStatus.DOWNLOADING_MODEL,
            wifiOnly = false,
            modelReady = false,
        )
        val downloading = action as VoiceDownloadAction.ShowDownloading
        assertFalse(downloading.waitingForWifi)
    }

    @Test
    fun transitionFromEnqueuedToRunning_clearsWaitingForWifiImmediately() {
        val enqueued = ModelDownloadProgress(
            phase = ModelDownloadPhase.ENQUEUED,
            downloadedBytes = 0L,
            totalBytes = AsrModelStore.MODEL_SIZE_BYTES,
        )
        val running = ModelDownloadProgress(
            phase = ModelDownloadPhase.RUNNING,
            downloadedBytes = 5 * 1_048_576L,
            totalBytes = AsrModelStore.MODEL_SIZE_BYTES,
        )

        val action = KeyboardController.resolveVoiceDownloadAction(
            previous = enqueued,
            progress = running,
            currentVoiceStatus = VoiceStatus.DOWNLOADING_MODEL,
            wifiOnly = true,
            modelReady = false,
        )
        val downloading = action as VoiceDownloadAction.ShowDownloading
        assertFalse(downloading.waitingForWifi)
        assertFalse(downloading.waitingForNetwork)
        assertEquals(5, downloading.downloadedMb)
    }

    @Test
    fun queuedJobConstraint_overridesWifiOnlySettingForWaitingStatus() {
        val unmeteredQueued = ModelDownloadProgress(
            phase = ModelDownloadPhase.ENQUEUED,
            downloadedBytes = 0L,
            totalBytes = AsrModelStore.MODEL_SIZE_BYTES,
            requiresUnmeteredNetwork = true,
        )
        assertTrue(KeyboardController.isVoiceDownloadWaitingForWifi(unmeteredQueued, wifiOnly = false))
        assertFalse(KeyboardController.isVoiceDownloadWaitingForNetwork(unmeteredQueued, wifiOnly = false))

        val unmeteredAction = KeyboardController.resolveVoiceDownloadAction(
            previous = ModelDownloadProgress(),
            progress = unmeteredQueued,
            currentVoiceStatus = VoiceStatus.DOWNLOADING_MODEL,
            wifiOnly = false,
            modelReady = false,
        ) as VoiceDownloadAction.ShowDownloading
        assertTrue(unmeteredAction.waitingForWifi)
        assertFalse(unmeteredAction.waitingForNetwork)

        val connectedQueued = ModelDownloadProgress(
            phase = ModelDownloadPhase.ENQUEUED,
            downloadedBytes = 0L,
            totalBytes = AsrModelStore.MODEL_SIZE_BYTES,
            requiresUnmeteredNetwork = false,
        )
        assertFalse(KeyboardController.isVoiceDownloadWaitingForWifi(connectedQueued, wifiOnly = true))
        assertTrue(KeyboardController.isVoiceDownloadWaitingForNetwork(connectedQueued, wifiOnly = true))

        val connectedAction = KeyboardController.resolveVoiceDownloadAction(
            previous = ModelDownloadProgress(),
            progress = connectedQueued,
            currentVoiceStatus = VoiceStatus.DOWNLOADING_MODEL,
            wifiOnly = true,
            modelReady = false,
        ) as VoiceDownloadAction.ShowDownloading
        assertFalse(connectedAction.waitingForWifi)
        assertTrue(connectedAction.waitingForNetwork)
    }

    @Test
    fun failedProgress_forwardsTypedErrorCodeAndFallsBackToNetworkError() {
        val running = ModelDownloadProgress(phase = ModelDownloadPhase.RUNNING)

        val httpFailed = ModelDownloadProgress(
            phase = ModelDownloadPhase.FAILED,
            errorMessage = "HTTP 503",
            errorCode = VoiceErrorCode.DOWNLOAD_HTTP_ERROR,
        )
        assertEquals(
            VoiceDownloadAction.ShowError(VoiceErrorCode.DOWNLOAD_HTTP_ERROR),
            KeyboardController.resolveVoiceDownloadAction(
                previous = running,
                progress = httpFailed,
                currentVoiceStatus = VoiceStatus.DOWNLOADING_MODEL,
                wifiOnly = true,
                modelReady = false,
            ),
        )

        val integrityFailed = ModelDownloadProgress(
            phase = ModelDownloadPhase.FAILED,
            errorMessage = "SHA-256 mismatch",
            errorCode = VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED,
        )
        assertEquals(
            VoiceDownloadAction.ShowError(VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED),
            KeyboardController.resolveVoiceDownloadAction(
                previous = running,
                progress = integrityFailed,
                currentVoiceStatus = VoiceStatus.DOWNLOADING_MODEL,
                wifiOnly = true,
                modelReady = false,
            ),
        )

        val untypedFailed = ModelDownloadProgress(
            phase = ModelDownloadPhase.FAILED,
            errorMessage = "Socket closed",
            errorCode = null,
        )
        assertEquals(
            VoiceDownloadAction.ShowError(VoiceErrorCode.DOWNLOAD_NETWORK_ERROR),
            KeyboardController.resolveVoiceDownloadAction(
                previous = running,
                progress = untypedFailed,
                currentVoiceStatus = VoiceStatus.DOWNLOADING_MODEL,
                wifiOnly = true,
                modelReady = false,
            ),
        )
    }

    @Test
    fun failedProgressWhenIdle_doesNotOverwriteUnrelatedVoiceState() {
        val failed = ModelDownloadProgress(
            phase = ModelDownloadPhase.FAILED,
            errorCode = VoiceErrorCode.DOWNLOAD_HTTP_ERROR,
        )
        assertEquals(
            VoiceDownloadAction.None,
            KeyboardController.resolveVoiceDownloadAction(
                previous = ModelDownloadProgress(phase = ModelDownloadPhase.IDLE),
                progress = failed,
                currentVoiceStatus = VoiceStatus.MODEL_NOT_DOWNLOADED,
                wifiOnly = true,
                modelReady = false,
            ),
        )
    }

    @Test
    fun shouldRestartViaDownload_routesDownloadErrorsAndUnreadyModelDirectlyToDownload() {
        assertTrue(
            KeyboardController.shouldRestartViaDownload(
                voiceStatus = VoiceStatus.ERROR,
                errorCode = VoiceErrorCode.DOWNLOAD_NETWORK_ERROR,
                modelReady = false,
                downloadActive = false,
            ),
        )
        assertTrue(
            KeyboardController.shouldRestartViaDownload(
                voiceStatus = VoiceStatus.ERROR,
                errorCode = VoiceErrorCode.DOWNLOAD_HTTP_ERROR,
                modelReady = false,
                downloadActive = false,
            ),
        )
        assertTrue(
            KeyboardController.shouldRestartViaDownload(
                voiceStatus = VoiceStatus.ERROR,
                errorCode = VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED,
                modelReady = false,
                downloadActive = false,
            ),
        )
        assertTrue(
            KeyboardController.shouldRestartViaDownload(
                voiceStatus = VoiceStatus.IDLE,
                errorCode = null,
                modelReady = false,
                downloadActive = false,
            ),
        )
        assertFalse(
            KeyboardController.shouldRestartViaDownload(
                voiceStatus = VoiceStatus.ERROR,
                errorCode = VoiceErrorCode.RECOGNITION_FAILED,
                modelReady = true,
                downloadActive = false,
            ),
        )
        assertFalse(
            KeyboardController.shouldRestartViaDownload(
                voiceStatus = VoiceStatus.DOWNLOADING_MODEL,
                errorCode = null,
                modelReady = false,
                downloadActive = true,
            ),
        )
    }
}
