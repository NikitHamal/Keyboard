package np.com.nepalikeyboard.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LayoutCatalogNumeralsTest {

    private val devanagariDigits = listOf("१", "२", "३", "४", "५", "६", "७", "८", "९", "०")
    private val asciiDigits = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")
    private val shiftSymbols = listOf("!", "@", "#", "$", "%", "^", "&", "*", "(", ")")

    @Test
    fun romanNumberRowShowsDevanagariDigitsWithAsciiAndSymbolLongPressWhenEnabled() {
        val layout = LayoutCatalog.resolve(
            id = LayoutId.ROMAN,
            shifted = false,
            numberRow = true,
            devanagariNumerals = true,
        )
        val numberRow = layout.rows.first().keys
        assertEquals(devanagariDigits, numberRow.map { it.label })
        assertEquals(devanagariDigits, numberRow.map { it.output })
        assertTrue(numberRow.all { it.labelStyle == KeyLabelStyle.DEVANAGARI })
        numberRow.forEachIndexed { index, key ->
            assertEquals(listOf(asciiDigits[index], shiftSymbols[index]), key.longPress)
        }
    }

    @Test
    fun romanNumberRowShowsAsciiDigitsWithDevanagariAndSymbolLongPressWhenDisabled() {
        val layout = LayoutCatalog.resolve(
            id = LayoutId.ROMAN,
            shifted = false,
            numberRow = true,
            devanagariNumerals = false,
        )
        val numberRow = layout.rows.first().keys
        assertEquals(asciiDigits, numberRow.map { it.label })
        assertEquals(asciiDigits, numberRow.map { it.output })
        assertTrue(numberRow.all { it.labelStyle == KeyLabelStyle.LATIN })
        numberRow.forEachIndexed { index, key ->
            assertEquals(listOf(devanagariDigits[index], shiftSymbols[index]), key.longPress)
        }
    }

    @Test
    fun romanTopRowLongPressUsesDevanagariDigitsWhenNumberRowOffAndEnabled() {
        val enabled = LayoutCatalog.resolve(
            id = LayoutId.ROMAN,
            shifted = false,
            numberRow = false,
            devanagariNumerals = true,
        )
        val topRowEnabled = enabled.rows.first().keys
        assertEquals(devanagariDigits, topRowEnabled.map { it.longPress.first() })

        val disabled = LayoutCatalog.resolve(
            id = LayoutId.ROMAN,
            shifted = false,
            numberRow = false,
            devanagariNumerals = false,
        )
        val topRowDisabled = disabled.rows.first().keys
        assertEquals(asciiDigits, topRowDisabled.map { it.longPress.first() })
    }

    @Test
    fun symbolsDigitRowHonoursDevanagariNumeralsWithOppositeScriptLongPress() {
        val enabled = LayoutCatalog.resolve(
            id = LayoutId.SYMBOLS,
            devanagariNumerals = true,
        )
        val enabledDigits = enabled.rows.first().keys
        assertEquals(devanagariDigits, enabledDigits.map { it.label })
        assertEquals(devanagariDigits, enabledDigits.map { it.output })
        assertTrue(enabledDigits.all { it.labelStyle == KeyLabelStyle.DEVANAGARI })
        enabledDigits.forEachIndexed { index, key ->
            assertEquals(listOf(asciiDigits[index], shiftSymbols[index]), key.longPress)
        }

        val disabled = LayoutCatalog.resolve(
            id = LayoutId.SYMBOLS,
            devanagariNumerals = false,
        )
        val disabledDigits = disabled.rows.first().keys
        assertEquals(asciiDigits, disabledDigits.map { it.label })
        assertEquals(asciiDigits, disabledDigits.map { it.output })
        assertTrue(disabledDigits.all { it.labelStyle == KeyLabelStyle.LATIN })
        disabledDigits.forEachIndexed { index, key ->
            assertEquals(listOf(devanagariDigits[index], shiftSymbols[index]), key.longPress)
        }
    }

    @Test
    fun symbolsAndSymbolsAltExposeNepaliRupee() {
        val nepaliRupee = "\u0930\u0942"
        val indianRupee = "\u20B9"

        val symbols = LayoutCatalog.resolve(id = LayoutId.SYMBOLS, devanagariNumerals = true)
        val dollarKey = symbols.rows[1].keys.first { it.output == "$" }
        assertTrue("Expected $ long-press to include रू", nepaliRupee in dollarKey.longPress)
        assertEquals(nepaliRupee, dollarKey.longPress.first())

        val symbolsAlt = LayoutCatalog.resolve(id = LayoutId.SYMBOLS_ALT, devanagariNumerals = true)
        val row2 = symbolsAlt.rows[1].keys
        assertEquals("SYMBOLS_ALT_ROW_2 must remain balanced at 10 keys", 10, row2.size)
        val ruKey = row2.first { it.output == nepaliRupee }
        assertEquals(nepaliRupee, ruKey.label)
        assertEquals(KeyLabelStyle.DEVANAGARI, ruKey.labelStyle)
        assertTrue("Expected Indian Rupee ₹ to remain on SYMBOLS_ALT_ROW_2", row2.any { it.output == indianRupee })
    }

    @Test
    fun devanagariDirectNumberRowRemainsIntact() {
        val enabled = LayoutCatalog.resolve(
            id = LayoutId.DEVANAGARI,
            numberRow = true,
            devanagariNumerals = true,
        )
        assertEquals(devanagariDigits, enabled.rows.first().keys.map { it.output })

        val disabled = LayoutCatalog.resolve(
            id = LayoutId.DEVANAGARI,
            numberRow = true,
            devanagariNumerals = false,
        )
        assertEquals(asciiDigits, disabled.rows.first().keys.map { it.output })
    }

    @Test
    fun englishEmailUriNumericAndPhoneAlwaysRenderAsciiDigits() {
        val english = LayoutCatalog.resolve(LayoutId.ENGLISH, numberRow = true, devanagariNumerals = true)
        assertEquals(asciiDigits, english.rows.first().keys.map { it.output })

        val englishNoNumRow = LayoutCatalog.resolve(LayoutId.ENGLISH, numberRow = false, devanagariNumerals = true)
        assertEquals(asciiDigits, englishNoNumRow.rows.first().keys.map { it.longPress.first() })

        val email = LayoutCatalog.resolve(LayoutId.EMAIL, numberRow = true, devanagariNumerals = true)
        assertEquals(asciiDigits, email.rows[1].keys.map { it.output })

        val uri = LayoutCatalog.resolve(LayoutId.URI, numberRow = true, devanagariNumerals = true)
        assertEquals(asciiDigits, uri.rows[1].keys.map { it.output })

        val numeric = LayoutCatalog.resolve(LayoutId.NUMERIC, devanagariNumerals = true)
        val numericDigits = numeric.keys.map { it.output }.filter { it.length == 1 && it[0] in '0'..'9' }
        assertEquals(asciiDigits, numericDigits)

        val phone = LayoutCatalog.resolve(LayoutId.PHONE, devanagariNumerals = true)
        val phoneDigits = phone.keys.map { it.output }.filter { it.length == 1 && it[0] in '0'..'9' }
        assertEquals(asciiDigits, phoneDigits)
    }

    @Test
    fun layoutCatalogCachesDistinctDevanagariNumeralVariants() {
        val romanDev1 = LayoutCatalog.resolve(LayoutId.ROMAN, numberRow = true, devanagariNumerals = true)
        val romanDev2 = LayoutCatalog.resolve(LayoutId.ROMAN, numberRow = true, devanagariNumerals = true)
        val romanAscii = LayoutCatalog.resolve(LayoutId.ROMAN, numberRow = true, devanagariNumerals = false)
        assertSame(romanDev1, romanDev2)
        assertNotSame(romanDev1, romanAscii)

        val symDev1 = LayoutCatalog.resolve(LayoutId.SYMBOLS, devanagariNumerals = true)
        val symDev2 = LayoutCatalog.resolve(LayoutId.SYMBOLS, devanagariNumerals = true)
        val symAscii = LayoutCatalog.resolve(LayoutId.SYMBOLS, devanagariNumerals = false)
        assertSame(symDev1, symDev2)
        assertNotSame(symDev1, symAscii)
    }
}
