package np.com.nepalikeyboard.ime

import android.content.pm.PackageManager
import android.view.inputmethod.InputConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import np.com.nepalikeyboard.asr.VoiceAudioCapture
import np.com.nepalikeyboard.asr.VoicePermissionActivity
import np.com.nepalikeyboard.asr.VoicePermissionBridge
import np.com.nepalikeyboard.asr.VoicePermissionResult
import np.com.nepalikeyboard.asr.VoiceTypingManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoicePermissionFlowTest {

    private class FakeVoiceImeHost(
        var granted: Boolean = false,
        var fallbackAvailable: Boolean = true,
        var nextPermissionResult: VoicePermissionResult = VoicePermissionResult.DENIED,
    ) : ImeHost {
        override val inputConnection: InputConnection? = null
        override val editorDescriptor: EditorDescriptor = EditorDescriptor.Text
        override fun performEditorAction() = Unit
        override fun hideInputView() = Unit
        override fun openSettings() = Unit
        override fun applyKeyboardHeightScale(scale: Float) = Unit
        override fun switchToNextInputMethod() = Unit
        override fun hasVoiceInputMethod(): Boolean = fallbackAvailable
        override fun hasRecordAudioPermission(): Boolean = granted

        var requestPermissionCalls = 0
        var openAppPermissionSettingsCalls = 0

        override fun requestRecordAudioPermission(onResult: (VoicePermissionResult) -> Unit) {
            requestPermissionCalls++
            onResult(nextPermissionResult)
        }

        override fun openAppPermissionSettings() {
            openAppPermissionSettingsCalls++
        }
    }

    private class NoopCapture : VoiceAudioCapture {
        override val isRecording: Boolean = false
        override fun start(listener: VoiceAudioCapture.Listener): Boolean = true
        override fun stop() = Unit
    }

    @Test
    fun resolvePermissionResult_mapsGrantTempDenialPermanentDenialAndEmptyResults() {
        assertEquals(
            VoicePermissionResult.GRANTED,
            VoicePermissionActivity.resolvePermissionResult(
                grantResults = intArrayOf(PackageManager.PERMISSION_GRANTED),
                shouldShowRationale = { false },
            ),
        )
        assertEquals(
            VoicePermissionResult.DENIED,
            VoicePermissionActivity.resolvePermissionResult(
                grantResults = intArrayOf(PackageManager.PERMISSION_DENIED),
                shouldShowRationale = { true },
            ),
        )
        assertEquals(
            VoicePermissionResult.PERMANENTLY_DENIED,
            VoicePermissionActivity.resolvePermissionResult(
                grantResults = intArrayOf(PackageManager.PERMISSION_DENIED),
                shouldShowRationale = { false },
            ),
        )
        assertEquals(
            VoicePermissionResult.DENIED,
            VoicePermissionActivity.resolvePermissionResult(
                grantResults = intArrayOf(),
                shouldShowRationale = { false },
            ),
        )
    }

    @Test
    fun voicePermissionBridge_deliversResultOnceAndClearsListener() {
        val received = mutableListOf<VoicePermissionResult>()
        VoicePermissionBridge.setListener { received.add(it) }

        VoicePermissionBridge.notifyResult(VoicePermissionResult.PERMANENTLY_DENIED)
        VoicePermissionBridge.notifyResult(VoicePermissionResult.GRANTED)

        assertEquals(listOf(VoicePermissionResult.PERMANENTLY_DENIED), received)
    }

    @Test
    fun permanentDenial_updatesStateAndLaunchesAppSettingsOnNextTap() {
        val host = FakeVoiceImeHost(
            granted = false,
            fallbackAvailable = true,
            nextPermissionResult = VoicePermissionResult.PERMANENTLY_DENIED,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val manager = VoiceTypingManager(
            scope = scope,
            loadEngine = { null },
            onStateChanged = {},
            onFinalTranscript = {},
            recorderFactory = { NoopCapture() },
        )
        try {
            var startVoiceCalls = 0
            fun requestPermission() {
                val fallback = host.hasVoiceInputMethod()
                host.requestRecordAudioPermission { result ->
                    KeyboardController.handleVoicePermissionResult(
                        result = result,
                        voicePanelOpen = true,
                        fallbackAvailable = fallback,
                        onStartVoice = { startVoiceCalls++ },
                        onShowPermissionRequired = { fb, permanentlyDenied ->
                            manager.showPermissionRequired(
                                systemFallbackAvailable = fb,
                                permanentlyDenied = permanentlyDenied,
                            )
                        },
                    )
                }
            }

            // Initial tap requests runtime permission and receives PERMANENTLY_DENIED.
            KeyboardController.handleVoicePermissionAction(
                host = host,
                permanentlyDenied = manager.state.permissionPermanentlyDenied,
                onStartVoice = { startVoiceCalls++ },
                onRequestPermission = { requestPermission() },
            )

            assertEquals(1, host.requestPermissionCalls)
            assertEquals(0, host.openAppPermissionSettingsCalls)
            assertEquals(0, startVoiceCalls)
            assertEquals(VoiceStatus.PERMISSION_REQUIRED, manager.state.status)
            assertTrue(manager.state.permissionPermanentlyDenied)
            assertTrue(manager.state.systemFallbackAvailable)

            // Next tap while still denied launches app settings instead of looping permission prompt.
            KeyboardController.handleVoicePermissionAction(
                host = host,
                permanentlyDenied = manager.state.permissionPermanentlyDenied,
                onStartVoice = { startVoiceCalls++ },
                onRequestPermission = { requestPermission() },
            )

            assertEquals(1, host.requestPermissionCalls)
            assertEquals(1, host.openAppPermissionSettingsCalls)
            assertEquals(0, startVoiceCalls)
        } finally {
            manager.destroy()
            scope.cancel()
        }
    }

    @Test
    fun postSettingsGrant_startsVoiceImmediatelyInsteadOfReopeningSettings() {
        val host = FakeVoiceImeHost(granted = false, fallbackAvailable = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val manager = VoiceTypingManager(
            scope = scope,
            loadEngine = { null },
            onStateChanged = {},
            onFinalTranscript = {},
            recorderFactory = { NoopCapture() },
        )
        try {
            manager.showPermissionRequired(
                systemFallbackAvailable = true,
                permanentlyDenied = true,
            )
            assertTrue(manager.state.permissionPermanentlyDenied)

            // User enables microphone in Android app settings and returns to tap Open settings.
            host.granted = true
            var startVoiceCalls = 0
            KeyboardController.handleVoicePermissionAction(
                host = host,
                permanentlyDenied = manager.state.permissionPermanentlyDenied,
                onStartVoice = {
                    startVoiceCalls++
                    manager.start(systemFallbackAvailable = host.hasVoiceInputMethod())
                },
                onRequestPermission = { error("Should not re-request permission when already granted") },
            )

            assertEquals(1, startVoiceCalls)
            assertEquals(0, host.openAppPermissionSettingsCalls)
            assertEquals(0, host.requestPermissionCalls)
            assertFalse(manager.state.permissionPermanentlyDenied)
        } finally {
            manager.destroy()
            scope.cancel()
        }
    }

    @Test
    fun temporaryDenial_keepsPermanentlyDeniedFalseAndAllowsRetryingPrompt() {
        val host = FakeVoiceImeHost(
            granted = false,
            fallbackAvailable = false,
            nextPermissionResult = VoicePermissionResult.DENIED,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val manager = VoiceTypingManager(
            scope = scope,
            loadEngine = { null },
            onStateChanged = {},
            onFinalTranscript = {},
            recorderFactory = { NoopCapture() },
        )
        try {
            fun requestPermission() {
                host.requestRecordAudioPermission { result ->
                    KeyboardController.handleVoicePermissionResult(
                        result = result,
                        voicePanelOpen = true,
                        fallbackAvailable = host.hasVoiceInputMethod(),
                        onStartVoice = {},
                        onShowPermissionRequired = { fb, permanentlyDenied ->
                            manager.showPermissionRequired(
                                systemFallbackAvailable = fb,
                                permanentlyDenied = permanentlyDenied,
                            )
                        },
                    )
                }
            }

            KeyboardController.handleVoicePermissionAction(
                host = host,
                permanentlyDenied = manager.state.permissionPermanentlyDenied,
                onStartVoice = {},
                onRequestPermission = { requestPermission() },
            )
            assertEquals(VoiceStatus.PERMISSION_REQUIRED, manager.state.status)
            assertFalse(manager.state.permissionPermanentlyDenied)
            assertEquals(1, host.requestPermissionCalls)
            assertEquals(0, host.openAppPermissionSettingsCalls)

            // Second tap retries runtime permission request rather than jumping to settings.
            KeyboardController.handleVoicePermissionAction(
                host = host,
                permanentlyDenied = manager.state.permissionPermanentlyDenied,
                onStartVoice = {},
                onRequestPermission = { requestPermission() },
            )
            assertEquals(2, host.requestPermissionCalls)
            assertEquals(0, host.openAppPermissionSettingsCalls)
        } finally {
            manager.destroy()
            scope.cancel()
        }
    }

    @Test
    fun permissionResult_isIgnoredWhenVoicePanelClosed() {
        var started = false
        var shown = false
        KeyboardController.handleVoicePermissionResult(
            result = VoicePermissionResult.PERMANENTLY_DENIED,
            voicePanelOpen = false,
            fallbackAvailable = true,
            onStartVoice = { started = true },
            onShowPermissionRequired = { _, _ -> shown = true },
        )
        assertFalse(started)
        assertFalse(shown)
    }
}
