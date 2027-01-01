package np.com.nepalikeyboard.asr

import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.workDataOf
import np.com.nepalikeyboard.ime.VoiceErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.UUID

class AedModelDownloadWorkerTest {

    @Test
    fun failureOutputData_preservesTypedAsrDownloadExceptionCodes() {
        val httpError = AsrDownloadException(
            errorCode = VoiceErrorCode.DOWNLOAD_HTTP_ERROR,
            httpStatusCode = 503,
            message = "Download failed (HTTP 503)",
        )
        val httpData = AedModelDownloadWorker.failureOutputData(httpError)
        assertEquals("Download failed (HTTP 503)", httpData.getString(AedModelDownloadWorker.KEY_ERROR))
        assertEquals(
            VoiceErrorCode.DOWNLOAD_HTTP_ERROR.name,
            httpData.getString(AedModelDownloadWorker.KEY_ERROR_CODE),
        )

        val integrityError = AsrDownloadException(
            errorCode = VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED,
            message = "Downloaded model failed integrity check",
        )
        val integrityData = AedModelDownloadWorker.failureOutputData(integrityError)
        assertEquals(
            "Downloaded model failed integrity check",
            integrityData.getString(AedModelDownloadWorker.KEY_ERROR),
        )
        assertEquals(
            VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED.name,
            integrityData.getString(AedModelDownloadWorker.KEY_ERROR_CODE),
        )
    }

    @Test
    fun failureOutputData_defaultsToNetworkErrorForIoAndUnexpectedErrors() {
        val ioData = AedModelDownloadWorker.failureOutputData(IOException("Connection reset"))
        assertEquals("Connection reset", ioData.getString(AedModelDownloadWorker.KEY_ERROR))
        assertEquals(
            VoiceErrorCode.DOWNLOAD_NETWORK_ERROR.name,
            ioData.getString(AedModelDownloadWorker.KEY_ERROR_CODE),
        )

        val unexpectedData = AedModelDownloadWorker.failureOutputData(IllegalStateException("Disk full"))
        assertEquals("Disk full", unexpectedData.getString(AedModelDownloadWorker.KEY_ERROR))
        assertEquals(
            VoiceErrorCode.DOWNLOAD_NETWORK_ERROR.name,
            unexpectedData.getString(AedModelDownloadWorker.KEY_ERROR_CODE),
        )
    }

    @Test
    fun mapWorkInfo_parsesTypedErrorCodeOnFailure() {
        val httpInfo = workInfo(
            state = WorkInfo.State.FAILED,
            outputData = AedModelDownloadWorker.failureOutputData(
                AsrDownloadException(
                    errorCode = VoiceErrorCode.DOWNLOAD_HTTP_ERROR,
                    httpStatusCode = 502,
                    message = "Download failed (HTTP 502)",
                ),
            ),
        )
        val httpProgress = AedModelDownloadWorker.mapWorkInfo(
            info = httpInfo,
            ready = false,
            downloadedModelSizeBytes = 0L,
            partialOnDisk = 0L,
        )
        assertEquals(ModelDownloadPhase.FAILED, httpProgress.phase)
        assertEquals(VoiceErrorCode.DOWNLOAD_HTTP_ERROR, httpProgress.errorCode)

        val ioInfo = workInfo(
            state = WorkInfo.State.FAILED,
            outputData = AedModelDownloadWorker.failureOutputData(IOException("Timeout")),
        )
        val ioProgress = AedModelDownloadWorker.mapWorkInfo(
            info = ioInfo,
            ready = false,
            downloadedModelSizeBytes = 0L,
            partialOnDisk = 512_000L,
        )
        assertEquals(ModelDownloadPhase.FAILED, ioProgress.phase)
        assertEquals(VoiceErrorCode.DOWNLOAD_NETWORK_ERROR, ioProgress.errorCode)
        assertEquals(512_000L, ioProgress.downloadedBytes)

        val integrityInfo = workInfo(
            state = WorkInfo.State.FAILED,
            outputData = AedModelDownloadWorker.failureOutputData(
                AsrDownloadException(
                    errorCode = VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED,
                    message = "SHA-256 mismatch",
                ),
            ),
        )
        val integrityProgress = AedModelDownloadWorker.mapWorkInfo(
            info = integrityInfo,
            ready = false,
            downloadedModelSizeBytes = 0L,
            partialOnDisk = 0L,
        )
        assertEquals(ModelDownloadPhase.FAILED, integrityProgress.phase)
        assertEquals(VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED, integrityProgress.errorCode)
    }

    @Test
    fun mapWorkInfo_handlesMissingOrUnknownErrorCodeSafely() {
        val legacyFailed = workInfo(
            state = WorkInfo.State.FAILED,
            outputData = workDataOf(
                AedModelDownloadWorker.KEY_ERROR to "Legacy English failure",
            ),
        )
        val legacyProgress = AedModelDownloadWorker.mapWorkInfo(
            info = legacyFailed,
            ready = false,
            downloadedModelSizeBytes = 0L,
            partialOnDisk = 0L,
        )
        assertEquals(ModelDownloadPhase.FAILED, legacyProgress.phase)
        assertNull(legacyProgress.errorCode)

        val unknownFailed = workInfo(
            state = WorkInfo.State.FAILED,
            outputData = workDataOf(
                AedModelDownloadWorker.KEY_ERROR to "Unknown failure",
                AedModelDownloadWorker.KEY_ERROR_CODE to "UNKNOWN_FUTURE_CODE",
            ),
        )
        val unknownProgress = AedModelDownloadWorker.mapWorkInfo(
            info = unknownFailed,
            ready = false,
            downloadedModelSizeBytes = 0L,
            partialOnDisk = 0L,
        )
        assertEquals(ModelDownloadPhase.FAILED, unknownProgress.phase)
        assertNull(unknownProgress.errorCode)
    }

    @Test
    fun buildWorkRequest_andResolveWorkPolicy_supportReplaceExistingAndMobileData() {
        val wifiOnlyRequest = AedModelDownloadWorker.buildWorkRequest(wifiOnly = true)
        assertEquals(NetworkType.UNMETERED, wifiOnlyRequest.workSpec.constraints.requiredNetworkType)

        val mobileDataRequest = AedModelDownloadWorker.buildWorkRequest(wifiOnly = false)
        assertEquals(NetworkType.CONNECTED, mobileDataRequest.workSpec.constraints.requiredNetworkType)

        assertEquals(
            ExistingWorkPolicy.KEEP,
            AedModelDownloadWorker.resolveWorkPolicy(replaceExisting = false),
        )
        assertEquals(
            ExistingWorkPolicy.REPLACE,
            AedModelDownloadWorker.resolveWorkPolicy(replaceExisting = true),
        )
    }

    @Test
    fun mapWorkInfo_propagatesUnmeteredAndConnectedConstraints() {
        val unmetered = AedModelDownloadWorker.mapWorkInfo(
            info = workInfo(
                state = WorkInfo.State.ENQUEUED,
                constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build(),
            ),
            ready = false,
            downloadedModelSizeBytes = 0L,
            partialOnDisk = 0L,
        )
        assertEquals(true, unmetered.requiresUnmeteredNetwork)
        assertTrue(unmetered.isWaitingForWifi(wifiOnlyFallback = false))

        val connected = AedModelDownloadWorker.mapWorkInfo(
            info = workInfo(
                state = WorkInfo.State.ENQUEUED,
                constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
            ),
            ready = false,
            downloadedModelSizeBytes = 0L,
            partialOnDisk = 0L,
        )
        assertEquals(false, connected.requiresUnmeteredNetwork)
        assertFalse(connected.isWaitingForWifi(wifiOnlyFallback = true))
        assertTrue(connected.isWaitingForNetwork(wifiOnlyFallback = true))
    }

    private fun workInfo(
        state: WorkInfo.State,
        outputData: Data = Data.EMPTY,
        progress: Data = Data.EMPTY,
        constraints: Constraints = Constraints.NONE,
    ): WorkInfo = WorkInfo(
        id = UUID.randomUUID(),
        state = state,
        tags = emptySet(),
        outputData = outputData,
        progress = progress,
        runAttemptCount = 1,
        generation = 0,
        constraints = constraints,
    )
}
