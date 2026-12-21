package np.com.nepalikeyboard.ime

import android.os.Build
import np.com.nepalikeyboard.keyboard.KeyKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceImeHandoffTest {

    private data class FakeIme(
        val id: String,
        val packageName: String,
        val subtypes: List<FakeSubtype>,
    )

    private data class FakeSubtype(
        val id: String,
        val mode: String?,
    )

    @Test
    fun findFirstVoiceTarget_returnsFirstEnabledVoiceSubtype() {
        val imes = listOf(
            FakeIme(
                id = "np.com.nepalikeyboard/.ime.NepaliImeService",
                packageName = "np.com.nepalikeyboard",
                subtypes = listOf(FakeSubtype("ne-roman", "keyboard")),
            ),
            FakeIme(
                id = "com.google.android.tts/.VoiceIme",
                packageName = "com.google.android.tts",
                subtypes = listOf(
                    FakeSubtype("en-kbd", "keyboard"),
                    FakeSubtype("en-voice", "voice"),
                    FakeSubtype("ne-voice", "voice"),
                ),
            ),
        )

        val target = VoiceImeHandoff.findFirstVoiceTarget(
            enabledImes = imes,
            ownPackageName = "np.com.nepalikeyboard",
            imeIdOf = { it.id },
            packageNameOf = { it.packageName },
            subtypesOf = { it.subtypes },
            modeOf = { it.mode },
        )

        assertNotNull(target)
        assertEquals("com.google.android.tts/.VoiceIme", target!!.imeId)
        assertEquals("en-voice", target.subtype.id)
    }

    @Test
    fun findFirstVoiceTarget_skipsOwnPackageEvenIfVoiceModePresent() {
        val imes = listOf(
            FakeIme(
                id = "np.com.nepalikeyboard/.ime.NepaliImeService",
                packageName = "np.com.nepalikeyboard",
                subtypes = listOf(FakeSubtype("self-voice", "voice")),
            ),
        )

        val target = VoiceImeHandoff.findFirstVoiceTarget(
            enabledImes = imes,
            ownPackageName = "np.com.nepalikeyboard",
            imeIdOf = { it.id },
            packageNameOf = { it.packageName },
            subtypesOf = { it.subtypes },
            modeOf = { it.mode },
        )

        assertNull(target)
    }

    @Test
    fun findFirstVoiceTarget_returnsNullWhenNoVoiceSubtypeEnabled() {
        val imes = listOf(
            FakeIme(
                id = "com.example.kbd/.Ime",
                packageName = "com.example.kbd",
                subtypes = listOf(FakeSubtype("en", "keyboard"), FakeSubtype("null-mode", null)),
            ),
        )

        val target = VoiceImeHandoff.findFirstVoiceTarget(
            enabledImes = imes,
            ownPackageName = "np.com.nepalikeyboard",
            imeIdOf = { it.id },
            packageNameOf = { it.packageName },
            subtypesOf = { it.subtypes },
            modeOf = { it.mode },
        )

        assertNull(target)
    }

    @Test
    fun switchToVoiceSubtype_usesApi28PathOnPieAndAbove() {
        val target = VoiceImeHandoff.Target("com.voice/.Ime", FakeSubtype("v1", "voice"))
        var api28Called = false
        var legacyCalled = false
        var pickerCalled = false

        val switched = VoiceImeHandoff.switchToVoiceSubtype(
            sdkInt = Build.VERSION_CODES.P,
            target = target,
            windowToken = "token",
            switchApi28 = { id, subtype ->
                api28Called = true
                assertEquals("com.voice/.Ime", id)
                assertEquals("v1", subtype.id)
            },
            switchLegacy = { _, _, _ -> legacyCalled = true },
            showPicker = { pickerCalled = true },
        )

        assertTrue(switched)
        assertTrue(api28Called)
        assertFalse(legacyCalled)
        assertFalse(pickerCalled)
    }

    @Test
    fun switchToVoiceSubtype_usesLegacyPathOnApi26And27() {
        val target = VoiceImeHandoff.Target("com.voice/.Ime", FakeSubtype("v1", "voice"))
        var api28Called = false
        var legacyCalled = false
        var pickerCalled = false

        val switched = VoiceImeHandoff.switchToVoiceSubtype(
            sdkInt = Build.VERSION_CODES.O_MR1,
            target = target,
            windowToken = "ime-window-token",
            switchApi28 = { _, _ -> api28Called = true },
            switchLegacy = { token, id, subtype ->
                legacyCalled = true
                assertEquals("ime-window-token", token)
                assertEquals("com.voice/.Ime", id)
                assertEquals("v1", subtype.id)
            },
            showPicker = { pickerCalled = true },
        )

        assertTrue(switched)
        assertFalse(api28Called)
        assertTrue(legacyCalled)
        assertFalse(pickerCalled)
    }

    @Test
    fun switchToVoiceSubtype_fallsBackToPickerWhenLegacyTokenMissing() {
        val target = VoiceImeHandoff.Target("com.voice/.Ime", FakeSubtype("v1", "voice"))
        var legacyCalled = false
        var pickerCalled = false

        val switched = VoiceImeHandoff.switchToVoiceSubtype(
            sdkInt = Build.VERSION_CODES.O,
            target = target,
            windowToken = null,
            switchApi28 = { _, _ -> },
            switchLegacy = { _, _, _ -> legacyCalled = true },
            showPicker = { pickerCalled = true },
        )

        assertFalse(switched)
        assertFalse(legacyCalled)
        assertTrue(pickerCalled)
    }

    @Test
    fun switchToVoiceSubtype_fallsBackToPickerOnRuntimeException() {
        val target = VoiceImeHandoff.Target("com.voice/.Ime", FakeSubtype("v1", "voice"))
        var pickerCalled = false
        var errorCaptured: RuntimeException? = null

        val switched = VoiceImeHandoff.switchToVoiceSubtype(
            sdkInt = Build.VERSION_CODES.P,
            target = target,
            windowToken = "token",
            switchApi28 = { _, _ -> throw SecurityException("OEM blocked switch") },
            switchLegacy = { _, _, _ -> },
            showPicker = { pickerCalled = true },
            onError = { errorCaptured = it },
        )

        assertFalse(switched)
        assertTrue(pickerCalled)
        assertTrue(errorCaptured is SecurityException)
    }

    @Test
    fun switchToVoiceSubtype_fallsBackToPickerWhenNoTarget() {
        var pickerCalled = false

        val switched = VoiceImeHandoff.switchToVoiceSubtype<FakeSubtype, String>(
            sdkInt = Build.VERSION_CODES.P,
            target = null,
            windowToken = "token",
            switchApi28 = { _, _ -> },
            switchLegacy = { _, _, _ -> },
            showPicker = { pickerCalled = true },
        )

        assertFalse(switched)
        assertTrue(pickerCalled)
    }

    @Test
    fun uiStateDefaults_andKeyKindContract() {
        val defaultState = ImeUiState()
        assertFalse(defaultState.voiceInputAvailable)
        assertFalse(defaultState.isSecure)
        assertTrue(KeyKind.entries.contains(KeyKind.VOICE))
    }
}
