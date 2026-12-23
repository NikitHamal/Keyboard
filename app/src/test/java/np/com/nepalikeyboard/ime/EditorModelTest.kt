package np.com.nepalikeyboard.ime

import android.text.InputType
import android.view.inputmethod.EditorInfo
import np.com.nepalikeyboard.keyboard.LayoutId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorModelTest {

    private fun editorInfo(inputType: Int, imeOptions: Int = 0): EditorInfo =
        EditorInfo().apply {
            this.inputType = inputType
            this.imeOptions = imeOptions
        }

    @Test
    fun plainTextEditorAllowsLearningAndUsesRomanLayout() {
        val descriptor = EditorDescriptor.from(
            editorInfo(inputType = InputType.TYPE_CLASS_TEXT),
        )

        assertEquals(EditorKind.TEXT, descriptor.kind)
        assertFalse(descriptor.sensitive)
        assertFalse(descriptor.noPersonalizedLearning)
        assertTrue(descriptor.learningAllowed)
        assertTrue(descriptor.autoCorrectAllowed)
        assertEquals(LayoutId.ROMAN, descriptor.suggestedLayout)
        assertFalse(ImeUiState(editor = descriptor).isSecure)
        assertTrue(ImeUiState(editor = descriptor, suggestionsVisible = true).suggestionsEnabled)
    }

    @Test
    fun incognitoTextEditorDisablesLearningWithoutPasswordSensitivity() {
        val descriptor = EditorDescriptor.from(
            editorInfo(
                inputType = InputType.TYPE_CLASS_TEXT,
                imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING,
            ),
        )

        assertEquals(EditorKind.TEXT, descriptor.kind)
        assertFalse(descriptor.sensitive)
        assertTrue(descriptor.noPersonalizedLearning)
        assertFalse(descriptor.learningAllowed)
        assertFalse(descriptor.autoCorrectAllowed)
        assertEquals(LayoutId.ROMAN, descriptor.suggestedLayout)
        assertFalse(ImeUiState(editor = descriptor).isSecure)
        assertTrue(ImeUiState(editor = descriptor, suggestionsVisible = true).suggestionsEnabled)
    }

    @Test
    fun incognitoEmailAndUriPreserveTheirEditorKind() {
        val email = EditorDescriptor.from(
            editorInfo(
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING,
            ),
        )
        assertEquals(EditorKind.EMAIL, email.kind)
        assertFalse(email.sensitive)
        assertTrue(email.noPersonalizedLearning)
        assertFalse(email.learningAllowed)
        assertEquals(LayoutId.EMAIL, email.suggestedLayout)

        val uri = EditorDescriptor.from(
            editorInfo(
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
                imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING,
            ),
        )
        assertEquals(EditorKind.URI, uri.kind)
        assertFalse(uri.sensitive)
        assertTrue(uri.noPersonalizedLearning)
        assertFalse(uri.learningAllowed)
        assertEquals(LayoutId.URI, uri.suggestedLayout)
    }

    @Test
    fun passwordVariationsRemainSensitiveAndDisableLearning() {
        val textPasswordVariations = listOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        )
        for (variation in textPasswordVariations) {
            val descriptor = EditorDescriptor.from(
                editorInfo(inputType = InputType.TYPE_CLASS_TEXT or variation),
            )
            assertEquals(EditorKind.PASSWORD, descriptor.kind)
            assertTrue(descriptor.sensitive)
            assertFalse(descriptor.noPersonalizedLearning)
            assertFalse(descriptor.learningAllowed)
            assertFalse(descriptor.autoCorrectAllowed)
            assertEquals(LayoutId.ENGLISH, descriptor.suggestedLayout)
            assertTrue(ImeUiState(editor = descriptor).isSecure)
            assertFalse(ImeUiState(editor = descriptor, suggestionsVisible = true).suggestionsEnabled)
        }

        val numberPassword = EditorDescriptor.from(
            editorInfo(inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD),
        )
        assertEquals(EditorKind.PASSWORD, numberPassword.kind)
        assertTrue(numberPassword.sensitive)
        assertFalse(numberPassword.noPersonalizedLearning)
        assertFalse(numberPassword.learningAllowed)
        assertFalse(numberPassword.autoCorrectAllowed)
        assertEquals(LayoutId.NUMERIC, numberPassword.suggestedLayout)
    }

    @Test
    fun passwordWithIncognitoFlagSetsBothFlagsAndStaysPassword() {
        val textPasswordIncognito = EditorDescriptor.from(
            editorInfo(
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
                imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING,
            ),
        )
        assertEquals(EditorKind.PASSWORD, textPasswordIncognito.kind)
        assertTrue(textPasswordIncognito.sensitive)
        assertTrue(textPasswordIncognito.noPersonalizedLearning)
        assertFalse(textPasswordIncognito.learningAllowed)
        assertEquals(LayoutId.ENGLISH, textPasswordIncognito.suggestedLayout)

        val numberPasswordIncognito = EditorDescriptor.from(
            editorInfo(
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
                imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING,
            ),
        )
        assertEquals(EditorKind.PASSWORD, numberPasswordIncognito.kind)
        assertTrue(numberPasswordIncognito.sensitive)
        assertTrue(numberPasswordIncognito.noPersonalizedLearning)
        assertFalse(numberPasswordIncognito.learningAllowed)
        assertEquals(LayoutId.NUMERIC, numberPasswordIncognito.suggestedLayout)
    }
}
