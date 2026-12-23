package np.com.nepalikeyboard.data

import android.os.Build
import np.com.nepalikeyboard.ime.KeyboardController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardGatingTest {

    @Test
    fun sensitiveExtraKeyMatchesCompatKeyAcrossMinAndTargetSdks() {
        for (sdk in 26..32) {
            assertEquals(
                "API $sdk should use compat IS_SENSITIVE key",
                ClipboardRepository.EXTRA_IS_SENSITIVE_COMPAT,
                ClipboardRepository.sensitiveExtraKey(sdk),
            )
        }
        for (sdk in Build.VERSION_CODES.TIRAMISU..35) {
            assertEquals(
                "API $sdk should use EXTRA_IS_SENSITIVE key",
                "android.content.extra.IS_SENSITIVE",
                ClipboardRepository.sensitiveExtraKey(sdk),
            )
        }
    }

    @Test
    fun nullClipDescriptionIsNotSensitive() {
        assertFalse(ClipboardRepository.isSensitiveDescription(null))
    }

    @Test
    fun observationRequiresVisibleEnabledAndNonSensitiveEditor() {
        assertTrue(
            KeyboardController.shouldObserveClipboard(
                inputViewVisible = true,
                clipboardEnabled = true,
                editorSensitive = false,
            ),
        )
        assertFalse(
            KeyboardController.shouldObserveClipboard(
                inputViewVisible = false,
                clipboardEnabled = true,
                editorSensitive = false,
            ),
        )
        assertFalse(
            KeyboardController.shouldObserveClipboard(
                inputViewVisible = true,
                clipboardEnabled = false,
                editorSensitive = false,
            ),
        )
        assertFalse(
            KeyboardController.shouldObserveClipboard(
                inputViewVisible = true,
                clipboardEnabled = true,
                editorSensitive = true,
            ),
        )
        assertFalse(
            KeyboardController.shouldObserveClipboard(
                inputViewVisible = false,
                clipboardEnabled = false,
                editorSensitive = true,
            ),
        )
        assertFalse(
            KeyboardController.shouldObserveClipboard(
                inputViewVisible = true,
                clipboardEnabled = true,
                editorSensitive = false,
                noPersonalizedLearning = true,
            ),
        )
        assertFalse(
            KeyboardController.shouldObserveClipboard(
                inputViewVisible = true,
                clipboardEnabled = true,
                editorSensitive = true,
                noPersonalizedLearning = true,
            ),
        )
    }
}
