package np.com.nepalikeyboard

import android.view.inputmethod.InputConnection
import java.lang.reflect.Proxy
import np.com.nepalikeyboard.ime.CompositionController
import np.com.nepalikeyboard.ime.EditorDescriptor
import np.com.nepalikeyboard.ime.EditorKind
import np.com.nepalikeyboard.ime.EmojiSearchRouter
import np.com.nepalikeyboard.ime.ImeHost
import np.com.nepalikeyboard.ime.ImeKeySink
import np.com.nepalikeyboard.ime.ImePanel
import np.com.nepalikeyboard.ime.KeyboardController
import np.com.nepalikeyboard.ime.KeyboardMode
import np.com.nepalikeyboard.keyboard.KeyDef
import np.com.nepalikeyboard.keyboard.KeyKind
import np.com.nepalikeyboard.keyboard.LayoutCatalog
import np.com.nepalikeyboard.keyboard.LayoutId
import np.com.nepalikeyboard.keyboard.computeLongPressPopupLayout
import np.com.nepalikeyboard.keyboard.resolveLongPressOptionIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardBugsAndPopupsTest {

    private class EditableFakeEditor {
        var composingText: String = ""
        val committedText = StringBuilder()

        val inputConnection: InputConnection = Proxy.newProxyInstance(
            InputConnection::class.java.classLoader,
            arrayOf(InputConnection::class.java),
        ) { _, method, args ->
            when (method.name) {
                "setComposingText" -> {
                    composingText = (args?.get(0) as? CharSequence)?.toString().orEmpty()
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
                    true
                }
                "deleteSurroundingText" -> {
                    val before = (args?.get(0) as? Int) ?: 0
                    if (before > 0) {
                        if (composingText.isNotEmpty()) {
                            committedText.append(composingText)
                            composingText = ""
                        }
                        val deleteCount = before.coerceAtMost(committedText.length)
                        committedText.delete(committedText.length - deleteCount, committedText.length)
                    }
                    true
                }
                "getTextBeforeCursor" -> {
                    val requested = (args?.get(0) as? Int) ?: 64
                    val full = committedText.toString() + composingText
                    if (full.length <= requested) full else full.substring(full.length - requested)
                }
                "getTextAfterCursor" -> ""
                "beginBatchEdit", "endBatchEdit" -> true
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    else -> null
                }
            }
        } as InputConnection

        val host: ImeHost = object : ImeHost {
            override val inputConnection: InputConnection get() = this@EditableFakeEditor.inputConnection
            override val editorDescriptor: EditorDescriptor = EditorDescriptor.Text
            override fun performEditorAction() = Unit
            override fun hideInputView() = Unit
            override fun openSettings() = Unit
            override fun applyKeyboardHeightScale(scale: Float) = Unit
            override fun switchToNextInputMethod() = Unit
        }
    }

    // -----------------------------------------------------------------------
    // 1. Punctuation commit transliteration
    // -----------------------------------------------------------------------

    @Test
    fun punctuationTriggersTransliterationForFullStopCommaAndSentencePunctuation() {
        for (punct in listOf(".", ",", "!", "?", ";", ":", ")", "]", "}", "\"", "।", "॥", "…")) {
            assertTrue(
                "Expected '$punct' to trigger transliteration",
                KeyboardController.isTransliterationPunctuation(punct),
            )
        }
        // URL/domain suffixes, digits, letters, and identifiers must NOT trigger transliteration.
        for (nonPunct in listOf("", "a", "1", ".com", ".np", ".org", "@", "_", "-", "/")) {
            assertFalse(
                "Expected '$nonPunct' not to trigger transliteration",
                KeyboardController.isTransliterationPunctuation(nonPunct),
            )
        }
    }

    // -----------------------------------------------------------------------
    // 2. Backspace / delete then retyping keeps whole word together
    // -----------------------------------------------------------------------

    @Test
    fun trailingAsciiWordExtractsStandaloneWordAndSkipsAttachedTokens() {
        assertEquals("guy", CompositionController.trailingAsciiWord("guy"))
        assertEquals("guy", CompositionController.trailingAsciiWord("hello guy"))
        assertEquals("guy", CompositionController.trailingAsciiWord("नमस्ते guy"))
        assertEquals("don't", CompositionController.trailingAsciiWord("don't"))
        assertEquals("Guys", CompositionController.trailingAsciiWord("(Guys"))

        assertNull(CompositionController.trailingAsciiWord(""))
        assertNull(CompositionController.trailingAsciiWord("guys "))
        assertNull(CompositionController.trailingAsciiWord("namaste।"))
        assertNull(CompositionController.trailingAsciiWord("user@example"))
        assertNull(CompositionController.trailingAsciiWord("foo.bar"))
        assertNull(CompositionController.trailingAsciiWord("foo_bar"))
        assertNull(CompositionController.trailingAsciiWord("item123abc"))
        assertNull(CompositionController.trailingAsciiWord("नमस्तेabc"))
        assertNull(CompositionController.trailingAsciiWord("'''"))
    }

    @Test
    fun deletingLastLetterOfCommittedWordAndRetypingRebuildsWholeWord() {
        val editor = EditableFakeEditor()
        val composer = CompositionController(editor.host, uptimeMillis = { 1_000L })

        // User wrote "guys" (committed in editor, no active composing span).
        editor.committedText.append("guys")
        assertFalse(composer.hasRomanInput)

        // User presses Backspace to delete 's'.
        val deleted = composer.deleteClusterAndReturn(editor.inputConnection)
        assertEquals("s", deleted)
        assertEquals("guy", editor.committedText.toString())

        // Reopen the remaining trailing ASCII word "guy" into the composing buffer.
        val trailing = composer.trailingAsciiWordAtCaret(editor.inputConnection)
        assertEquals("guy", trailing)
        assertTrue(composer.reopenComposition(editor.inputConnection, trailing!!, trailing))
        assertEquals("", editor.committedText.toString())
        assertEquals("guy", editor.composingText)
        assertEquals("guy", composer.romanText())

        // User types 's' again -> composing word is "guys" as a whole, not just "s".
        composer.typeRoman(editor.inputConnection, "s")
        assertEquals("guys", editor.composingText)
        assertEquals("guys", composer.romanText())
    }

    // -----------------------------------------------------------------------
    // 3. Long-press popup wraps content instead of spanning full width
    // -----------------------------------------------------------------------

    @Test
    fun longPressPopupWrapsContentWidthAndClampsInsideSurface() {
        val surfaceW = 1080
        val surfaceH = 600
        val minCell = 132 // ~44dp @ 3x density
        val pad = 12
        val margin = 18
        val popupH = 126
        val gap = 12

        // Single option (e.g. number key '1' -> '!'): compact popup, nowhere near full width.
        val singlePopup = computeLongPressPopupLayout(
            keyLeftPx = 0,
            keyTopPx = 0,
            keyWidthPx = 108,
            options = listOf("!"),
            surfaceWidthPx = surfaceW,
            surfaceHeightPx = surfaceH,
            minCellWidthPx = minCell,
            contentPaddingPx = pad,
            sideMarginPx = margin,
            popupHeightPx = popupH,
            verticalGapPx = gap,
        )
        assertEquals(minCell + 2 * pad, singlePopup.widthPx)
        assertTrue("Single-option popup must be much narrower than full width", singlePopup.widthPx < surfaceW / 4)
        assertEquals(margin, singlePopup.leftPx)
        assertEquals(margin, singlePopup.topPx)

        // Multi-option popup in the middle of the keyboard stays centered over the held key.
        val multiPopup = computeLongPressPopupLayout(
            keyLeftPx = 486,
            keyTopPx = 240,
            keyWidthPx = 108,
            options = listOf("@", "á", "à", "â"),
            surfaceWidthPx = surfaceW,
            surfaceHeightPx = surfaceH,
            minCellWidthPx = minCell,
            contentPaddingPx = pad,
            sideMarginPx = margin,
            popupHeightPx = popupH,
            verticalGapPx = gap,
        )
        assertEquals(4 * minCell + 2 * pad, multiPopup.widthPx)
        assertTrue("4-option popup should not stretch full width", multiPopup.widthPx < surfaceW * 0.7f)
        val expectedCenter = 486 + 108 / 2
        assertEquals(expectedCenter, multiPopup.leftPx + multiPopup.widthPx / 2)
        assertEquals(240 - popupH - gap, multiPopup.topPx)

        // Right-edge key clamps cleanly inside surface right margin.
        val rightEdgePopup = computeLongPressPopupLayout(
            keyLeftPx = 972,
            keyTopPx = 240,
            keyWidthPx = 108,
            options = listOf("0", ")", "p"),
            surfaceWidthPx = surfaceW,
            surfaceHeightPx = surfaceH,
            minCellWidthPx = minCell,
            contentPaddingPx = pad,
            sideMarginPx = margin,
            popupHeightPx = popupH,
            verticalGapPx = gap,
        )
        assertEquals(surfaceW - margin, rightEdgePopup.leftPx + rightEdgePopup.widthPx)

        // Pointer x maps onto the popup's own bounds rather than the full keyboard width.
        val firstOptionX = (multiPopup.leftPx + multiPopup.contentPaddingPx + 5).toFloat()
        val lastOptionX = (multiPopup.leftPx + multiPopup.widthPx - multiPopup.contentPaddingPx - 5).toFloat()
        assertEquals(0, resolveLongPressOptionIndex(firstOptionX, multiPopup, 4))
        assertEquals(3, resolveLongPressOptionIndex(lastOptionX, multiPopup, 4))
        // Pointer past left/right edges clamps to 0 / last index.
        assertEquals(0, resolveLongPressOptionIndex(0f, multiPopup, 4))
        assertEquals(3, resolveLongPressOptionIndex(surfaceW.toFloat(), multiPopup, 4))
    }

    // -----------------------------------------------------------------------
    // 4. Long-press variations on Latin letters (a-z)
    // -----------------------------------------------------------------------

    @Test
    fun allLatinLettersHaveLongPressVariationsInRomanAndEnglishLayouts() {
        for (layoutId in listOf(LayoutId.ROMAN, LayoutId.ENGLISH)) {
            for (numberRow in listOf(false, true)) {
                for (shifted in listOf(false, true)) {
                    val layout = LayoutCatalog.resolve(layoutId, shifted = shifted, numberRow = numberRow)
                    val letterKeys = layout.keys.filter {
                        it.kind == KeyKind.CHARACTER && it.label.length == 1 && it.label[0].isLetter()
                    }
                    assertEquals(
                        "Expected 26 letter keys for $layoutId (numberRow=$numberRow, shifted=$shifted)",
                        26,
                        letterKeys.size,
                    )
                    for (key in letterKeys) {
                        assertTrue(
                            "Expected long-press variations on '${key.label}' in $layoutId (numberRow=$numberRow, shifted=$shifted)",
                            key.longPress.isNotEmpty(),
                        )
                    }
                }
            }
        }

        // Spot-check natural variations on a, b, c, d.
        val roman = LayoutCatalog.resolve(LayoutId.ROMAN, shifted = false, numberRow = true)
        val byLabel = roman.keys.associateBy { it.label }
        assertTrue(byLabel.getValue("a").longPress.containsAll(listOf("@", "á", "à", "â", "ä", "ã", "å", "æ", "ā")))
        assertTrue(byLabel.getValue("b").longPress.contains(";"))
        assertTrue(byLabel.getValue("c").longPress.containsAll(listOf("'", "ç", "ć", "č")))
        assertTrue(byLabel.getValue("d").longPress.containsAll(listOf("$", "ď", "đ")))
    }

    // -----------------------------------------------------------------------
    // 5. Auto-return from symbols on Space and symbols slide callbacks
    // -----------------------------------------------------------------------

    @Test
    fun clearingSymbolsOnSpaceReturnsFromBothSymbolsPagesToActiveLetterLayout() {
        val textEditor = EditorDescriptor.Text

        val cases = listOf(
            Triple(KeyboardMode.ROMAN, false, LayoutId.ROMAN),
            Triple(KeyboardMode.NATIVE, false, LayoutId.DEVANAGARI),
            Triple(KeyboardMode.NATIVE, true, LayoutId.DEVANAGARI_ALT),
            Triple(KeyboardMode.ENGLISH, false, LayoutId.ENGLISH),
        )

        for ((mode, devanagariAlt, expectedLetterLayout) in cases) {
            // Page 1 (?123) and Page 2 (=\<) both resolve to symbols while showingSymbols is true.
            assertEquals(
                LayoutId.SYMBOLS,
                KeyboardController.resolveLayoutId(
                    editor = textEditor,
                    mode = mode,
                    showingSymbols = true,
                    symbolsAlt = false,
                    devanagariAlt = devanagariAlt,
                ),
            )
            assertEquals(
                LayoutId.SYMBOLS_ALT,
                KeyboardController.resolveLayoutId(
                    editor = textEditor,
                    mode = mode,
                    showingSymbols = true,
                    symbolsAlt = true,
                    devanagariAlt = devanagariAlt,
                ),
            )

            // Clearing showingSymbols and symbolsAlt on Space returns directly to the active letter layout.
            assertEquals(
                expectedLetterLayout,
                KeyboardController.resolveLayoutId(
                    editor = textEditor,
                    mode = mode,
                    showingSymbols = false,
                    symbolsAlt = false,
                    devanagariAlt = devanagariAlt,
                ),
            )
        }
    }

    @Test
    fun clearingSymbolsOnSpaceDoesNotAlterNumericOrPhoneEditors() {
        val numericKinds = listOf(EditorKind.NUMBER, EditorKind.DECIMAL, EditorKind.DATE, EditorKind.TIME)
        for (kind in numericKinds) {
            val editor = EditorDescriptor.Text.copy(kind = kind)
            for (showingSymbols in listOf(false, true)) {
                for (symbolsAlt in listOf(false, true)) {
                    assertEquals(
                        LayoutId.NUMERIC,
                        KeyboardController.resolveLayoutId(
                            editor = editor,
                            mode = KeyboardMode.ROMAN,
                            showingSymbols = showingSymbols,
                            symbolsAlt = symbolsAlt,
                            devanagariAlt = false,
                        ),
                    )
                }
            }
        }

        val phoneEditor = EditorDescriptor.Text.copy(kind = EditorKind.PHONE)
        for (showingSymbols in listOf(false, true)) {
            for (symbolsAlt in listOf(false, true)) {
                assertEquals(
                    LayoutId.PHONE,
                    KeyboardController.resolveLayoutId(
                        editor = phoneEditor,
                        mode = KeyboardMode.ROMAN,
                        showingSymbols = showingSymbols,
                        symbolsAlt = symbolsAlt,
                        devanagariAlt = false,
                    ),
                )
            }
        }
    }

    @Test
    fun emojiSearchContinuesInterceptingSpaceBeforeHandleSpace() {
        val spaceKey = KeyDef(
            id = KeyDef.keyId(KeyKind.SPACE, " "),
            label = "",
            output = " ",
            kind = KeyKind.SPACE,
        )
        val step = EmojiSearchRouter.onKeyReleased(
            panel = ImePanel.EMOJI,
            emojiSearchActive = true,
            query = "heart",
            key = spaceKey,
        )
        assertEquals(EmojiSearchRouter.Outcome.CONSUMED, step.outcome)
        assertEquals("heart ", step.query)
    }

    @Test
    fun imeKeySinkProvidesDefaultNoOpSymbolsSlideCallbacks() {
        val sink = object : ImeKeySink {
            override fun onKeyPressed(key: KeyDef) = Unit
            override fun onKeyReleased(key: KeyDef) = Unit
            override fun onKeyLongPressed(key: KeyDef, option: String?) = Unit
            override fun onKeySlid(key: KeyDef) = Unit
            override fun onCursorDrag(characters: Int) = Unit
            override fun onSwipeDelete(words: Int) = Unit
            override fun onGestureFinished() = Unit
        }
        // Must invoke cleanly without requiring override.
        sink.onSymbolsSlideStarted()
        sink.onSymbolsSlideEnded()
    }
}
