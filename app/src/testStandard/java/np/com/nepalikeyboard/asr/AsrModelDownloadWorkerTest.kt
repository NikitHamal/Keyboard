package np.com.nepalikeyboard.asr

import androidx.work.BackoffPolicy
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

class AsrModelDownloadWorkerTest {

    @Test
    fun failureOutputData_preservesTypedAsrDownloadExceptionCodes() {
        val httpError = AsrDownloadException(
            errorCode = VoiceErrorCode.DOWNLOAD_HTTP_ERROR,
            httpStatusCode = 503,
            message = "Download failed (HTTP 503)",
        )
        val httpData = AsrModelDownloadWorker.failureOutputData(httpError)
        assertEquals("Download failed (HTTP 503)", httpData.getString(AsrModelDownloadWorker.KEY_ERROR))
        assertEquals(
            VoiceErrorCode.DOWNLOAD_HTTP_ERROR.name,
            httpData.getString(AsrModelDownloadWorker.KEY_ERROR_CODE),
        )

        val integrityError = AsrDownloadException(
            errorCode = VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED,
            message = "Downloaded model failed integrity check",
        )
        val integrityData = AsrModelDownloadWorker.failureOutputData(integrityError)
        assertEquals(
            "Downloaded model failed integrity check",
            integrityData.getString(AsrModelDownloadWorker.KEY_ERROR),
        )
        assertEquals(
            VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED.name,
            integrityData.getString(AsrModelDownloadWorker.KEY_ERROR_CODE),
        )
    }

    @Test
    fun failureOutputData_defaultsToNetworkErrorForGenericIoAndUnexpectedErrors() {
        val ioData = AsrModelDownloadWorker.failureOutputData(IOException("Connection reset"))
        assertEquals("Connection reset", ioData.getString(AsrModelDownloadWorker.KEY_ERROR))
        assertEquals(
            VoiceErrorCode.DOWNLOAD_NETWORK_ERROR.name,
            ioData.getString(AsrModelDownloadWorker.KEY_ERROR_CODE),
        )

        val unexpectedData = AsrModelDownloadWorker.failureOutputData(IllegalStateException("Disk full"))
        assertEquals("Disk full", unexpectedData.getString(AsrModelDownloadWorker.KEY_ERROR))
        assertEquals(
            VoiceErrorCode.DOWNLOAD_NETWORK_ERROR.name,
            unexpectedData.getString(AsrModelDownloadWorker.KEY_ERROR_CODE),
        )
    }

    @Test
    fun mapWorkInfo_parsesTypedErrorCodeOnFailure() {
        val httpInfo = workInfo(
            state = WorkInfo.State.FAILED,
            outputData = workDataOf(
                AsrModelDownloadWorker.KEY_ERROR to "HTTP 503",
                AsrModelDownloadWorker.KEY_ERROR_CODE to VoiceErrorCode.DOWNLOAD_HTTP_ERROR.name,
            ),
        )
        val httpProgress = AsrModelDownloadWorker.mapWorkInfo(
            info = httpInfo,
            ready = false,
            downloadedModelSizeBytes = 0L,
            partialOnDisk = 0L,
        )
        assertEquals(ModelDownloadPhase.FAILED, httpProgress.phase)
        assertEquals("HTTP 503", httpProgress.errorMessage)
        assertEquals(VoiceErrorCode.DOWNLOAD_HTTP_ERROR, httpProgress.errorCode)

        val integrityInfo = workInfo(
            state = WorkInfo.State.FAILED,
            outputData = workDataOf(
                AsrModelDownloadWorker.KEY_ERROR to "SHA-256 mismatch",
                AsrModelDownloadWorker.KEY_ERROR_CODE to VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED.name,
            ),
        )
        val integrityProgress = AsrModelDownloadWorker.mapWorkInfo(
            info = integrityInfo,
            ready = false,
            downloadedModelSizeBytes = 0L,
            partialOnDisk = 1_048_576L,
        )
        assertEquals(ModelDownloadPhase.FAILED, integrityProgress.phase)
        assertEquals("SHA-256 mismatch", integrityProgress.errorMessage)
        assertEquals(VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED, integrityProgress.errorCode)
        assertEquals(1_048_576L, integrityProgress.downloadedBytes)
    }

    @Test
    fun mapWorkInfo_handlesMissingOrInvalidErrorCodeSafely() {
        val legacyFailed = workInfo(
            state = WorkInfo.State.FAILED,
            outputData = workDataOf(
                AsrModelDownloadWorker.KEY_ERROR to "Legacy failure",
            ),
        )
        val legacyProgress = AsrModelDownloadWorker.mapWorkInfo(
            info = legacyFailed,
            ready = false,
            downloadedModelSizeBytes = 0L,
            partialOnDisk = 0L,
        )
        assertEquals(ModelDownloadPhase.FAILED, legacyProgress.phase)
        assertEquals("Legacy failure", legacyProgress.errorMessage)
        assertNull(legacyProgress.errorCode)

        val unknownCodeFailed = workInfo(
            state = WorkInfo.State.FAILED,
            outputData = workDataOf(
                AsrModelDownloadWorker.KEY_ERROR to "Unknown failure",
                AsrModelDownloadWorker.KEY_ERROR_CODE to "FUTURE_UNKNOWN_CODE",
            ),
        )
        val unknownProgress = AsrModelDownloadWorker.mapWorkInfo(
            info = unknownCodeFailed,
            ready = false,
            downloadedModelSizeBytes = 0L,
            partialOnDisk = 0L,
        )
        assertEquals(ModelDownloadPhase.FAILED, unknownProgress.phase)
        assertNull(unknownProgress.errorCode)
    }

    @Test
    fun mapWorkInfo_mapsEnqueuedAndRunningPhases() {
        val enqueued = workInfo(state = WorkInfo.State.ENQUEUED)
        val enqueuedProgress = AsrModelDownloadWorker.mapWorkInfo(
            info = enqueued,
            ready = false,
            downloadedModelSizeBytes = 0L,
            partialOnDisk = 0L,
        )
        assertEquals(ModelDownloadPhase.ENQUEUED, enqueuedProgress.phase)
        assertEquals(0L, enqueuedProgress.downloadedBytes)
        assertNull(enqueuedProgress.errorCode)

        val running = workInfo(
            state = WorkInfo.State.RUNNING,
            progress = workDataOf(
                AsrModelDownloadWorker.KEY_DOWNLOADED_BYTES to 10_485_760L,
                AsrModelDownloadWorker.KEY_TOTAL_BYTES to AsrModelStore.MODEL_SIZE_BYTES,
            ),
        )
        val runningProgress = AsrModelDownloadWorker.mapWorkInfo(
            info = running,
            ready = false,
            downloadedModelSizeBytes = 0L,
            partialOnDisk = 0L,
        )
        assertEquals(ModelDownloadPhase.RUNNING, runningProgress.phase)
        assertEquals(10_485_760L, runningProgress.downloadedBytes)
        assertNull(runningProgress.errorCode)
    }

    @Test
    fun buildWorkRequest_andResolveWorkPolicy_supportOneTimeMobileDataOverride() {
        val wifiOnlyRequest = AsrModelDownloadWorker.buildWorkRequest(wifiOnly = true)
        assertEquals(
            NetworkType.UNMETERED,
            wifiOnlyRequest.workSpec.constraints.requiredNetworkType,
        )
        assertEquals(BackoffPolicy.EXPONENTIAL, wifiOnlyRequest.workSpec.backoffPolicy)
        assertEquals(15_000L, wifiOnlyRequest.workSpec.backoffDelayDuration)

        val mobileDataRequest = AsrModelDownloadWorker.buildWorkRequest(wifiOnly = false)
        assertEquals(
            NetworkType.CONNECTED,
            mobileDataRequest.workSpec.constraints.requiredNetworkType,
        )

        assertEquals(
            ExistingWorkPolicy.KEEP,
            AsrModelDownloadWorker.resolveWorkPolicy(replaceExisting = false),
        )
        assertEquals(
            ExistingWorkPolicy.REPLACE,
            AsrModelDownloadWorker.resolveWorkPolicy(replaceExisting = true),
        )
    }

    @Test
    fun aedFailureOutputData_preservesTypedAsrDownloadExceptionCodesAndDefaultsToNetworkError() {
        val httpError = AsrDownloadException(
            errorCode = VoiceErrorCode.DOWNLOAD_HTTP_ERROR,
            httpStatusCode = 502,
            message = "Download failed (HTTP 502)",
        )
        val httpData = AedModelDownloadWorker.failureOutputData(httpError)
        assertEquals("Download failed (HTTP 502)", httpData.getString(AedModelDownloadWorker.KEY_ERROR))
        assertEquals(
            VoiceErrorCode.DOWNLOAD_HTTP_ERROR.name,
            httpData.getString(AedModelDownloadWorker.KEY_ERROR_CODE),
        )

        val integrityError = AsrDownloadException(
            errorCode = VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED,
            message = "Downloaded accuracy boost failed integrity check",
        )
        val integrityData = AedModelDownloadWorker.failureOutputData(integrityError)
        assertEquals(
            "Downloaded accuracy boost failed integrity check",
            integrityData.getString(AedModelDownloadWorker.KEY_ERROR),
        )
        assertEquals(
            VoiceErrorCode.DOWNLOAD_INTEGRITY_FAILED.name,
            integrityData.getString(AedModelDownloadWorker.KEY_ERROR_CODE),
        )

        val ioData = AedModelDownloadWorker.failureOutputData(IOException("Connection timed out"))
        assertEquals("Connection timed out", ioData.getString(AedModelDownloadWorker.KEY_ERROR))
        assertEquals(
            VoiceErrorCode.DOWNLOAD_NETWORK_ERROR.name,
            ioData.getString(AedModelDownloadWorker.KEY_ERROR_CODE),
        )
    }

    @Test
    fun aedMapWorkInfo_parsesTypedErrorCodeAndHandlesLegacyRecordsSafely() {
        val httpInfo = workInfo(
            state = WorkInfo.State.FAILED,
            outputData = workDataOf(
                AedModelDownloadWorker.KEY_ERROR to "HTTP 502",
                AedModelDownloadWorker.KEY_ERROR_CODE to VoiceErrorCode.DOWNLOAD_HTTP_ERROR.name,
            ),
        )
        val httpProgress = AedModelDownloadWorker.mapWorkInfo(
            info = httpInfo,
            ready = false,
            downloadedModelSizeBytes = 0L,
            partialOnDisk = 512_000L,
        )
        assertEquals(ModelDownloadPhase.FAILED, httpProgress.phase)
        assertEquals("HTTP 502", httpProgress.errorMessage)
        assertEquals(VoiceErrorCode.DOWNLOAD_HTTP_ERROR, httpProgress.errorCode)
        assertEquals(512_000L, httpProgress.downloadedBytes)
        assertEquals(AsrModelStore.AED_SIZE_BYTES, httpProgress.totalBytes)

        val legacyInfo = workInfo(
            state = WorkInfo.State.FAILED,
            outputData = workDataOf(
                AedModelDownloadWorker.KEY_ERROR to "Legacy AED failure",
            ),
        )
        val legacyProgress = AedModelDownloadWorker.mapWorkInfo(
            info = legacyInfo,
            ready = false,
            downloadedModelSizeBytes = 0L,
            partialOnDisk = 0L,
        )
        assertEquals(ModelDownloadPhase.FAILED, legacyProgress.phase)
        assertEquals("Legacy AED failure", legacyProgress.errorMessage)
        assertNull(legacyProgress.errorCode)

        val unknownCodeInfo = workInfo(
            state = WorkInfo.State.FAILED,
            outputData = workDataOf(
                AedModelDownloadWorker.KEY_ERROR to "Unknown AED failure",
                AedModelDownloadWorker.KEY_ERROR_CODE to "FUTURE_UNKNOWN_CODE",
            ),
        )
        val unknownProgress = AedModelDownloadWorker.mapWorkInfo(
            info = unknownCodeInfo,
            ready = false,
            downloadedModelSizeBytes = 0L,
            partialOnDisk = 0L,
        )
        assertEquals(ModelDownloadPhase.FAILED, unknownProgress.phase)
        assertNull(unknownProgress.errorCode)
    }

    @Test
    fun aedMapWorkInfo_mapsIdleEnqueuedAndRunningPhasesWithAedExpectedSize() {
        val idleProgress = AedModelDownloadWorker.mapWorkInfo(
            info = null,
            ready = false,
            downloadedModelSizeBytes = 0L,
            partialOnDisk = 128_000L,
        )
        assertEquals(ModelDownloadPhase.IDLE, idleProgress.phase)
        assertEquals(128_000L, idleProgress.downloadedBytes)
        assertEquals(AsrModelStore.AED_SIZE_BYTES, idleProgress.totalBytes)

        val runningInfo = workInfo(
            state = WorkInfo.State.RUNNING,
            progress = workDataOf(
                AedModelDownloadWorker.KEY_DOWNLOADED_BYTES to 2_000_000L,
                AedModelDownloadWorker.KEY_TOTAL_BYTES to AsrModelStore.AED_SIZE_BYTES,
            ),
        )
        val runningProgress = AedModelDownloadWorker.mapWorkInfo(
            info = runningInfo,
            ready = false,
            downloadedModelSizeBytes = 0L,
            partialOnDisk = 0L,
        )
        assertEquals(ModelDownloadPhase.RUNNING, runningProgress.phase)
        assertEquals(2_000_000L, runningProgress.downloadedBytes)
        assertEquals(AsrModelStore.AED_SIZE_BYTES, runningProgress.totalBytes)
        assertNull(runningProgress.errorCode)
    }

    @Test
    fun mapWorkInfo_propagatesQueuedNetworkConstraint() {
        val unmeteredInfo = workInfo(
            state = WorkInfo.State.ENQUEUED,
            constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build(),
        )
        val unmeteredProgress = AsrModelDownloadWorker.mapWorkInfo(
            info = unmeteredInfo,
            ready = false,
            downloadedModelSizeBytes = 0L,
            partialOnDisk = 0L,
        )
        assertEquals(true, unmeteredProgress.requiresUnmeteredNetwork)
        assertTrue(unmeteredProgress.isWaitingForWifi(wifiOnlyFallback = false))
        assertFalse(unmeteredProgress.isWaitingForNetwork(wifiOnlyFallback = false))

        val connectedInfo = workInfo(
            state = WorkInfo.State.ENQUEUED,
            constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
        )
        val connectedProgress = AsrModelDownloadWorker.mapWorkInfo(
            info = connectedInfo,
            ready = false,
            downloadedModelSizeBytes = 0L,
            partialOnDisk = 0L,
        )
        assertEquals(false, connectedProgress.requiresUnmeteredNetwork)
        assertFalse(connectedProgress.isWaitingForWifi(wifiOnlyFallback = true))
        assertTrue(connectedProgress.isWaitingForNetwork(wifiOnlyFallback = true))

        val unspecifiedInfo = workInfo(state = WorkInfo.State.ENQUEUED)
        val unspecifiedProgress = AsrModelDownloadWorker.mapWorkInfo(
            info = unspecifiedInfo,
            ready = false,
            downloadedModelSizeBytes = 0L,
            partialOnDisk = 0L,
        )
        assertNull(unspecifiedProgress.requiresUnmeteredNetwork)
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
