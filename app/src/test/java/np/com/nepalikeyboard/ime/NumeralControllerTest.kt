package np.com.nepalikeyboard.ime

import android.view.inputmethod.InputConnection
import java.lang.reflect.Proxy
import np.com.nepalikeyboard.keyboard.LayoutId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NumeralControllerTest {

    private val devanagariDigits = listOf("१", "२", "३", "४", "५", "६", "७", "८", "९", "०")
    private val asciiDigits = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")

    private fun editor(
        kind: EditorKind,
        sensitive: Boolean = false,
        noPersonalizedLearning: Boolean = false,
    ): EditorDescriptor =
        EditorDescriptor.Text.copy(
            kind = kind,
            sensitive = sensitive,
            noPersonalizedLearning = noPersonalizedLearning,
        )

    @Test
    fun incognitoTextEditorKeepsNepaliLayoutsAndDevanagariNumerals() {
        val incognito = editor(EditorKind.TEXT, sensitive = false, noPersonalizedLearning = true)

        assertTrue(KeyboardController.allowsDevanagariNumerals(incognito, KeyboardMode.ROMAN))
        assertTrue(KeyboardController.allowsDevanagariNumerals(incognito, KeyboardMode.NATIVE))

        val roman = KeyboardController.resolveLayout(
            editor = incognito,
            mode = KeyboardMode.ROMAN,
            showingSymbols = false,
            symbolsAlt = false,
            devanagariAlt = false,
            shifted = false,
            numberRow = true,
            devanagariNumerals = true,
        )
        assertEquals(LayoutId.ROMAN, roman.id)
        assertEquals(devanagariDigits, roman.rows.first().keys.map { it.output })

        val nativeLayout = KeyboardController.resolveLayout(
            editor = incognito,
            mode = KeyboardMode.NATIVE,
            showingSymbols = false,
            symbolsAlt = false,
            devanagariAlt = false,
            shifted = false,
            numberRow = true,
            devanagariNumerals = true,
        )
        assertEquals(LayoutId.DEVANAGARI, nativeLayout.id)
        assertEquals(devanagariDigits, nativeLayout.rows.first().keys.map { it.output })
    }

    @Test
    fun allowsDevanagariNumeralsOnlyForNepaliModesOnPlainTextFields() {
        assertTrue(KeyboardController.allowsDevanagariNumerals(editor(EditorKind.TEXT), KeyboardMode.ROMAN))
        assertTrue(KeyboardController.allowsDevanagariNumerals(editor(EditorKind.TEXT), KeyboardMode.NATIVE))
        assertTrue(KeyboardController.allowsDevanagariNumerals(editor(EditorKind.MULTILINE), KeyboardMode.ROMAN))
        assertTrue(KeyboardController.allowsDevanagariNumerals(editor(EditorKind.MULTILINE), KeyboardMode.NATIVE))

        assertFalse(KeyboardController.allowsDevanagariNumerals(editor(EditorKind.TEXT), KeyboardMode.ENGLISH))
        assertFalse(KeyboardController.allowsDevanagariNumerals(editor(EditorKind.TEXT, sensitive = true), KeyboardMode.ROMAN))
        assertFalse(KeyboardController.allowsDevanagariNumerals(editor(EditorKind.TEXT, sensitive = true), KeyboardMode.NATIVE))

        val asciiOnlyKinds = listOf(
            EditorKind.EMAIL,
            EditorKind.URI,
            EditorKind.PASSWORD,
            EditorKind.NUMBER,
            EditorKind.DECIMAL,
            EditorKind.PHONE,
            EditorKind.DATE,
            EditorKind.TIME,
        )
        for (kind in asciiOnlyKinds) {
            for (mode in KeyboardMode.entries) {
                assertFalse(
                    "Expected ASCII-only numerals for kind=$kind mode=$mode",
                    KeyboardController.allowsDevanagariNumerals(editor(kind), mode),
                )
            }
        }
    }

    @Test
    fun resolveLayoutUsesDevanagariNumeralsForRomanNativeAndTheirSymbolsLayers() {
        val textEditor = editor(EditorKind.TEXT)

        val roman = KeyboardController.resolveLayout(
            editor = textEditor,
            mode = KeyboardMode.ROMAN,
            showingSymbols = false,
            symbolsAlt = false,
            devanagariAlt = false,
            shifted = false,
            numberRow = true,
            devanagariNumerals = true,
        )
        assertEquals(LayoutId.ROMAN, roman.id)
        assertEquals(devanagariDigits, roman.rows.first().keys.map { it.output })

        val romanSymbols = KeyboardController.resolveLayout(
            editor = textEditor,
            mode = KeyboardMode.ROMAN,
            showingSymbols = true,
            symbolsAlt = false,
            devanagariAlt = false,
            shifted = false,
            numberRow = true,
            devanagariNumerals = true,
        )
        assertEquals(LayoutId.SYMBOLS, romanSymbols.id)
        assertEquals(devanagariDigits, romanSymbols.rows.first().keys.map { it.output })

        val nativeLayout = KeyboardController.resolveLayout(
            editor = textEditor,
            mode = KeyboardMode.NATIVE,
            showingSymbols = false,
            symbolsAlt = false,
            devanagariAlt = false,
            shifted = false,
            numberRow = true,
            devanagariNumerals = true,
        )
        assertEquals(LayoutId.DEVANAGARI, nativeLayout.id)
        assertEquals(devanagariDigits, nativeLayout.rows.first().keys.map { it.output })

        val nativeSymbols = KeyboardController.resolveLayout(
            editor = textEditor,
            mode = KeyboardMode.NATIVE,
            showingSymbols = true,
            symbolsAlt = false,
            devanagariAlt = false,
            shifted = false,
            numberRow = false,
            devanagariNumerals = true,
        )
        assertEquals(LayoutId.SYMBOLS, nativeSymbols.id)
        assertEquals(devanagariDigits, nativeSymbols.rows.first().keys.map { it.output })
    }

    @Test
    fun resolveLayoutKeepsAsciiDigitsForEnglishEmailUriNumericPhoneAndSensitiveFields() {
        val englishSymbols = KeyboardController.resolveLayout(
            editor = editor(EditorKind.TEXT),
            mode = KeyboardMode.ENGLISH,
            showingSymbols = true,
            symbolsAlt = false,
            devanagariAlt = false,
            shifted = false,
            numberRow = true,
            devanagariNumerals = true,
        )
        assertEquals(LayoutId.SYMBOLS, englishSymbols.id)
        assertEquals(asciiDigits, englishSymbols.rows.first().keys.map { it.output })

        val emailSymbols = KeyboardController.resolveLayout(
            editor = editor(EditorKind.EMAIL),
            mode = KeyboardMode.ROMAN,
            showingSymbols = true,
            symbolsAlt = false,
            devanagariAlt = false,
            shifted = false,
            numberRow = true,
            devanagariNumerals = true,
        )
        assertEquals(LayoutId.SYMBOLS, emailSymbols.id)
        assertEquals(asciiDigits, emailSymbols.rows.first().keys.map { it.output })

        val uriSymbols = KeyboardController.resolveLayout(
            editor = editor(EditorKind.URI),
            mode = KeyboardMode.NATIVE,
            showingSymbols = true,
            symbolsAlt = false,
            devanagariAlt = false,
            shifted = false,
            numberRow = true,
            devanagariNumerals = true,
        )
        assertEquals(LayoutId.SYMBOLS, uriSymbols.id)
        assertEquals(asciiDigits, uriSymbols.rows.first().keys.map { it.output })

        val sensitive = KeyboardController.resolveLayout(
            editor = editor(EditorKind.TEXT, sensitive = true),
            mode = KeyboardMode.ROMAN,
            showingSymbols = false,
            symbolsAlt = false,
            devanagariAlt = false,
            shifted = false,
            numberRow = true,
            devanagariNumerals = true,
        )
        assertEquals(LayoutId.ENGLISH, sensitive.id)
        assertEquals(asciiDigits, sensitive.rows.first().keys.map { it.output })

        val numeric = KeyboardController.resolveLayout(
            editor = editor(EditorKind.NUMBER),
            mode = KeyboardMode.ROMAN,
            showingSymbols = false,
            symbolsAlt = false,
            devanagariAlt = false,
            shifted = false,
            numberRow = true,
            devanagariNumerals = true,
        )
        assertEquals(LayoutId.NUMERIC, numeric.id)
        assertEquals(asciiDigits, numeric.keys.map { it.output }.filter { it.length == 1 && it[0] in '0'..'9' })

        val phone = KeyboardController.resolveLayout(
            editor = editor(EditorKind.PHONE),
            mode = KeyboardMode.ROMAN,
            showingSymbols = false,
            symbolsAlt = false,
            devanagariAlt = false,
            shifted = false,
            numberRow = true,
            devanagariNumerals = true,
        )
        assertEquals(LayoutId.PHONE, phone.id)
        assertEquals(asciiDigits, phone.keys.map { it.output }.filter { it.length == 1 && it[0] in '0'..'9' })
    }

    @Test
    fun compositionControllerCommitsLiteralDigitsAndRupeeVerbatim() {
        val committed = mutableListOf<String>()
        val ic = Proxy.newProxyInstance(
            InputConnection::class.java.classLoader,
            arrayOf(InputConnection::class.java),
        ) { _, method, args ->
            when (method.name) {
                "commitText" -> {
                    committed += args[0].toString()
                    true
                }
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    else -> null
                }
            }
        } as InputConnection

        val host = object : ImeHost {
            override val inputConnection: InputConnection = ic
            override val editorDescriptor: EditorDescriptor = EditorDescriptor.Text
            override fun performEditorAction() = Unit
            override fun hideInputView() = Unit
            override fun openSettings() = Unit
            override fun applyKeyboardHeightScale(scale: Float) = Unit
            override fun switchToNextInputMethod() = Unit
        }
        val composer = CompositionController(host)

        // Exact keycap output from Roman/Symbols when devanagariNumerals=true
        composer.commitText(ic, "२", addSpaceAfter = false, devanagariDigits = false)
        composer.commitText(ic, "०", addSpaceAfter = false, devanagariDigits = false)
        composer.commitText(ic, "८", addSpaceAfter = false, devanagariDigits = false)
        composer.commitText(ic, "३", addSpaceAfter = false, devanagariDigits = false)
        // Explicit ASCII alternate selected on long-press (must NOT be rewritten to Devanagari)
        composer.commitText(ic, "9", addSpaceAfter = false, devanagariDigits = false)
        composer.commitText(ic, "8", addSpaceAfter = false, devanagariDigits = false)
        // Nepali Rupee symbol from Symbols / Symbols Alt
        composer.commitText(ic, "\u0930\u0942", addSpaceAfter = false, devanagariDigits = false)

        assertEquals(listOf("२", "०", "८", "३", "9", "8", "रू"), committed)
    }
}
