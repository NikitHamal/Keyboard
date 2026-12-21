package np.com.nepalikeyboard

import android.view.inputmethod.InputConnection
import java.lang.reflect.Proxy
import np.com.nepalikeyboard.ime.CompositionController
import np.com.nepalikeyboard.ime.EditorDescriptor
import np.com.nepalikeyboard.ime.ImeHost
import np.com.nepalikeyboard.ime.KeyboardController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpaceOnlyTransliterationTest {

    private class FakeEditor {
        val composingHistory = mutableListOf<String>()
        val committedHistory = mutableListOf<String>()
        var composingText: String = ""
        val committedText = StringBuilder()

        val inputConnection: InputConnection = Proxy.newProxyInstance(
            InputConnection::class.java.classLoader,
            arrayOf(InputConnection::class.java),
        ) { _, method, args ->
            when (method.name) {
                "setComposingText" -> {
                    val text = (args?.get(0) as? CharSequence)?.toString().orEmpty()
                    composingText = text
                    composingHistory.add(text)
                    true
                }
                "finishComposingText" -> {
                    if (composingText.isNotEmpty()) {
                        committedText.append(composingText)
                        composingText = ""
                    }
                    true
                }
                "commitText" -> {
                    val text = (args?.get(0) as? CharSequence)?.toString().orEmpty()
                    composingText = ""
                    committedText.append(text)
                    committedHistory.add(text)
                    true
                }
                "beginBatchEdit", "endBatchEdit", "deleteSurroundingText" -> true
                "getTextBeforeCursor" -> committedText.toString() + composingText
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    else -> null
                }
            }
        } as InputConnection

        val host: ImeHost = object : ImeHost {
            override val inputConnection: InputConnection get() = this@FakeEditor.inputConnection
            override val editorDescriptor: EditorDescriptor = EditorDescriptor.Text
            override fun performEditorAction() = Unit
            override fun hideInputView() = Unit
            override fun openSettings() = Unit
            override fun applyKeyboardHeightScale(scale: Float) = Unit
            override fun switchToNextInputMethod() = Unit
        }
    }

    @Test
    fun typingAndBackspacingKeepLiteralRomanInEditorUntilCommit() {
        val editor = FakeEditor()
        val composer = CompositionController(editor.host, uptimeMillis = { 1_000L })

        for (ch in "namaste") {
            composer.typeRoman(editor.inputConnection, ch.toString())
        }

        // Editor composing region stays literal Roman on every keystroke, never Devanagari.
        assertEquals(listOf("n", "na", "nam", "nama", "namas", "namast", "namaste"), editor.composingHistory)
        assertEquals("namaste", editor.composingText)
        assertEquals("namaste", composer.romanText())
        assertTrue(composer.hasComposition)

        // Preview transliteration is still available for the suggestion strip without mutating the editor.
        val preview = composer.previewTransliteration(devanagariDigits = false)
        assertEquals("नमस्ते", preview)
        assertEquals("namaste", editor.composingText)

        // Backspace updates the literal Roman composing text without transliterating.
        composer.backspaceRoman(editor.inputConnection)
        assertEquals("namast", editor.composingText)
        assertEquals("namast", composer.romanText())

        // Replacing on Space / suggestion tap commits the Devanagari word cleanly.
        composer.typeRoman(editor.inputConnection, "e")
        val committed = composer.commitComposition(editor.inputConnection, "नमस्ते")
        assertEquals("नमस्ते", committed)
        assertEquals("नमस्ते", editor.committedText.toString())
        assertEquals("", editor.composingText)
        assertFalse(composer.hasComposition)
    }

    @Test
    fun resolveRomanCommitPayloadTransliteratesOnlyOnSpaceOrSuggestionTap() {
        // Space with autoTransliterate=true replaces Roman with TLM / lexicon / phonetic Devanagari.
        assertEquals(
            "नमस्ते",
            KeyboardController.resolveRomanCommitPayload(
                roman = "namaste",
                composingFieldText = "namaste",
                correctedWord = null,
                transliterate = true,
                autoTransliterate = true,
                keepLatin = false,
                tlmBestText = "नमस्ते",
                bestCommitForm = null,
                phoneticFallback = "नमस्ते",
            ),
        )

        // Space falls back to bestCommitForm / phoneticFallback when TLM has no pick.
        assertEquals(
            "नेपाल",
            KeyboardController.resolveRomanCommitPayload(
                roman = "nepal",
                composingFieldText = "nepal",
                correctedWord = null,
                transliterate = true,
                autoTransliterate = true,
                keepLatin = false,
                tlmBestText = null,
                bestCommitForm = "नेपाल",
                phoneticFallback = "नेपल",
            ),
        )
        assertEquals(
            "नेपल",
            KeyboardController.resolveRomanCommitPayload(
                roman = "nepal",
                composingFieldText = "nepal",
                correctedWord = null,
                transliterate = true,
                autoTransliterate = true,
                keepLatin = false,
                tlmBestText = null,
                bestCommitForm = null,
                phoneticFallback = "नेपल",
            ),
        )

        // Space respects autoTransliterate=false and keepsLatin=true (commits literal Roman).
        assertEquals(
            "namaste",
            KeyboardController.resolveRomanCommitPayload(
                roman = "namaste",
                composingFieldText = "namaste",
                correctedWord = null,
                transliterate = true,
                autoTransliterate = false,
                keepLatin = false,
                tlmBestText = "नमस्ते",
                bestCommitForm = "नमस्ते",
                phoneticFallback = "नमस्ते",
            ),
        )
        assertEquals(
            "docker",
            KeyboardController.resolveRomanCommitPayload(
                roman = "docker",
                composingFieldText = "docker",
                correctedWord = null,
                transliterate = true,
                autoTransliterate = true,
                keepLatin = true,
                tlmBestText = "डकर",
                bestCommitForm = null,
                phoneticFallback = "डकर",
            ),
        )

        // Non-transliterating triggers (Enter, mode switch, emoji, clipboard, URL suffixes) keep literal Roman.
        assertEquals(
            "namaste",
            KeyboardController.resolveRomanCommitPayload(
                roman = "namaste",
                composingFieldText = "namaste",
                correctedWord = null,
                transliterate = false,
                autoTransliterate = true,
                keepLatin = false,
                tlmBestText = "नमस्ते",
                bestCommitForm = "नमस्ते",
                phoneticFallback = "नमस्ते",
            ),
        )

        // Selecting a suggestion chip always commits that candidate, even when autoTransliterate=false.
        assertEquals(
            "नमस्कार",
            KeyboardController.resolveRomanCommitPayload(
                roman = "namaste",
                composingFieldText = "namaste",
                correctedWord = "नमस्कार",
                transliterate = false,
                autoTransliterate = false,
                keepLatin = true,
                tlmBestText = "नमस्ते",
                bestCommitForm = null,
                phoneticFallback = "नमस्ते",
            ),
        )
    }
}
