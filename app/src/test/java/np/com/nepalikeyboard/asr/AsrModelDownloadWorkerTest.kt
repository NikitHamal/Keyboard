package np.com.nepalikeyboard.asr

import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.workDataOf
import np.com.nepalikeyboard.ime.VoiceErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    private fun workInfo(
        state: WorkInfo.State,
        outputData: Data = Data.EMPTY,
        progress: Data = Data.EMPTY,
    ): WorkInfo = WorkInfo(
        id = UUID.randomUUID(),
        state = state,
        tags = emptySet(),
        outputData = outputData,
        progress = progress,
        runAttemptCount = 1,
        generation = 0,
    )
}
