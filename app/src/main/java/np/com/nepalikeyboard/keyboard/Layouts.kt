package np.com.nepalikeyboard.keyboard

import java.util.concurrent.ConcurrentHashMap
import np.com.nepalikeyboard.R

/**
 * Every keyboard layer in the app, built once and cached.
 *
 * Layout construction happens the first time a layer is requested (and again
 * when the shift / number-row / numeral configuration changes). The cached
 * [KeyboardLayout] instances are immutable, so the renderer can hand the same
 * object to the measure pass on every frame without any per-frame work.
 */
object LayoutCatalog {

    private val cache = ConcurrentHashMap<Int, KeyboardLayout>(32)

    /** Resolves a layer with the requested modifiers, memoised. */
    fun resolve(
        id: LayoutId,
        shifted: Boolean = false,
        numberRow: Boolean = false,
        devanagariNumerals: Boolean = false,
    ): KeyboardLayout {
        val key = packKey(id, shifted, numberRow, devanagariNumerals)
        cache[key]?.let { return it }
        val built = build(id, shifted, numberRow, devanagariNumerals)
        return cache.putIfAbsent(key, built) ?: built
    }

    private fun packKey(id: LayoutId, shifted: Boolean, numberRow: Boolean, devanagariNumerals: Boolean): Int {
        var key = id.ordinal
        if (shifted) key = key or 0x100
        if (numberRow) key = key or 0x200
        if (devanagariNumerals) key = key or 0x400
        return key
    }

    private fun build(
        id: LayoutId,
        shifted: Boolean,
        numberRow: Boolean,
        devanagariNumerals: Boolean,
    ): KeyboardLayout {
        val base = when (id) {
            LayoutId.ENGLISH -> qwerty(LayoutId.ENGLISH, shifted, numberRow, devanagariNumerals)
            LayoutId.ROMAN -> qwerty(LayoutId.ROMAN, shifted, numberRow, devanagariNumerals)
            LayoutId.EMAIL -> qwerty(LayoutId.EMAIL, shifted, numberRow, devanagariNumerals, urlRow = EMAIL_ROW)
            LayoutId.URI -> qwerty(LayoutId.URI, shifted, numberRow, devanagariNumerals, urlRow = URI_ROW)
            LayoutId.DEVANAGARI -> devanagari(numberRow, devanagariNumerals)
            LayoutId.DEVANAGARI_ALT -> devanagariAlt()
            LayoutId.SYMBOLS -> symbols(numberRow, devanagariNumerals)
            LayoutId.SYMBOLS_ALT -> symbolsAlt(numberRow)
            LayoutId.NUMERIC -> numeric()
            LayoutId.PHONE -> phone()
        }
        return base
    }

    // -----------------------------------------------------------------------
    // Builders
    // -----------------------------------------------------------------------

    private fun charKey(
        output: String,
        label: String = output,
        style: KeyLabelStyle = KeyLabelStyle.LATIN,
        weight: Float = 1f,
        longPress: List<String> = emptyList(),
    ): KeyDef = KeyDef(
        id = KeyDef.keyId(KeyKind.CHARACTER, output),
        label = label,
        output = output,
        kind = KeyKind.CHARACTER,
        weight = weight,
        labelStyle = style,
        longPress = longPress,
    )

    private fun devanagariKey(
        output: String,
        label: String = output,
        weight: Float = 1f,
        longPress: List<String> = emptyList(),
    ): KeyDef = charKey(output, label, KeyLabelStyle.DEVANAGARI, weight, longPress)

    private fun punctKey(
        kind: KeyKind,
        output: String,
        label: String = output,
        style: KeyLabelStyle = KeyLabelStyle.LATIN,
        weight: Float = 1f,
        longPress: List<String> = emptyList(),
    ): KeyDef = KeyDef(
        id = KeyDef.keyId(kind, output),
        label = label,
        output = output,
        kind = kind,
        weight = weight,
        labelStyle = style,
        longPress = longPress,
    )

    private fun functionKey(
        kind: KeyKind,
        label: String = "",
        weight: Float = 1f,
        labelRes: Int = 0,
        output: String = "",
        longPress: List<String> = emptyList(),
    ): KeyDef = KeyDef(
        id = KeyDef.keyId(kind, output),
        label = label,
        output = output,
        kind = kind,
        weight = weight,
        labelStyle = if (label.isEmpty()) KeyLabelStyle.ICON else KeyLabelStyle.ACTION,
        labelRes = labelRes,
        longPress = longPress,
    )

    private fun spaceKey(weight: Float = 4f): KeyDef =
        functionKey(kind = KeyKind.SPACE, weight = weight, labelRes = R.string.key_space)

    private fun enterKey(weight: Float = 2.5f, label: String = ""): KeyDef =
        functionKey(kind = KeyKind.ENTER, weight = weight, label = label)

    private fun backspaceKey(weight: Float = 1.5f): KeyDef =
        functionKey(kind = KeyKind.BACKSPACE, weight = weight, labelRes = R.string.key_backspace)

    private fun shiftKey(weight: Float = 1.5f): KeyDef =
        functionKey(kind = KeyKind.SHIFT, weight = weight, labelRes = R.string.key_shift)

    private fun symbolsKey(weight: Float = 1.5f): KeyDef =
        functionKey(kind = KeyKind.SYMBOLS, weight = weight, labelRes = R.string.key_symbols)

    private fun layoutKey(weight: Float = 1.5f): KeyDef =
        functionKey(kind = KeyKind.LAYOUT_SWITCH, weight = weight, labelRes = R.string.key_layout)

    private fun emojiKey(weight: Float = 1f): KeyDef =
        functionKey(kind = KeyKind.EMOJI, weight = weight, labelRes = R.string.key_emoji)

    private fun numberRowKeys(devanagariNumerals: Boolean, nepaliFlavoured: Boolean): KeyRow {
        val symbols = listOf("!", "@", "#", "$", "%", "^", "&", "*", "(", ")")
        val keys = ArrayList<KeyDef>(10)
        for (digit in '1'..'9') {
            val index = digit - '1'
            keys += digitKey(digit, devanagariNumerals, nepaliFlavoured, symbols[index])
        }
        keys += digitKey('0', devanagariNumerals, nepaliFlavoured, symbols[9])
        return KeyRow(keys)
    }

    private fun digitKey(
        asciiDigit: Char,
        devanagariNumerals: Boolean,
        nepaliFlavoured: Boolean,
        longPressSymbol: String,
    ): KeyDef {
        val devanagari = np.com.nepalikeyboard.engine.unicode.Devanagari.toDevanagariDigit(asciiDigit).toString()
        val useDevanagari = nepaliFlavoured && devanagariNumerals
        val output = if (useDevanagari) devanagari else asciiDigit.toString()
        val alternate = if (useDevanagari) asciiDigit.toString() else devanagari
        val longPress = if (nepaliFlavoured) listOf(alternate, longPressSymbol) else listOf(longPressSymbol)
        return charKey(
            output = output,
            label = output,
            style = if (useDevanagari) KeyLabelStyle.DEVANAGARI else KeyLabelStyle.LATIN,
            longPress = longPress,
        )
    }

    // -----------------------------------------------------------------------
    // Latin layouts
    // -----------------------------------------------------------------------

    private val EMAIL_ROW: List<String> = listOf("@", ".", "_", "-", ".com", "/", ":")
    private val URI_ROW: List<String> = listOf("/", ":", ".", "-", "_", "~", ".com", ".np", "?", "&")

    private fun qwerty(
        id: LayoutId,
        shifted: Boolean,
        numberRow: Boolean,
        devanagariNumerals: Boolean,
        urlRow: List<String> = emptyList(),
    ): KeyboardLayout {
        val rows = ArrayList<KeyRow>(6)

        if (urlRow.isNotEmpty()) {
            rows += KeyRow(
                keys = urlRow.map { value -> charKey(value, weight = if (value.length > 1) 1.6f else 1f) },
                indentLeft = 0f,
                indentRight = 0f,
            )
        }

        val nepaliFlavoured = id == LayoutId.ROMAN
        if (numberRow) rows += numberRowKeys(devanagariNumerals, nepaliFlavoured = nepaliFlavoured)

        val useDevanagariTopDigits = nepaliFlavoured && devanagariNumerals
        rows += KeyRow(
            keys = "qwertyuiop".mapIndexed { index, letter ->
                val digit = if (numberRow) {
                    null
                } else {
                    val asciiDigit = '0' + ((index + 1) % 10)
                    if (useDevanagariTopDigits) {
                        np.com.nepalikeyboard.engine.unicode.Devanagari.toDevanagariDigit(asciiDigit).toString()
                    } else {
                        asciiDigit.toString()
                    }
                }
                latinLetter(letter, shifted, digit = digit)
            },
        )
        rows += KeyRow(
            keys = "asdfghjkl".map { letter -> latinLetter(letter, shifted) },
            indentLeft = 0.5f,
            indentRight = 0.5f,
        )
        rows += KeyRow(
            keys = listOf(
                shiftKey(),
                latinLetter('z', shifted),
                latinLetter('x', shifted),
                latinLetter('c', shifted),
                latinLetter('v', shifted),
                latinLetter('b', shifted),
                latinLetter('n', shifted),
                latinLetter('m', shifted),
                backspaceKey(),
            ),
        )
        // Bottom row: symbols, comma, space, period, the always-available script
        // switch and the editor action. Weights total 10 so the row lines up with
        // the letter rows above it.
        val periodKey = when (id) {
            LayoutId.ROMAN -> punctKey(
                KeyKind.PERIOD,
                output = ".",
                label = "\u0964",
                longPress = listOf(".", "\u0965", "\u2026", ".com", ".np"),
            )
            LayoutId.ENGLISH -> punctKey(
                KeyKind.PERIOD,
                output = ".",
                label = ".",
                longPress = listOf("\u0964", ".com", ".np", "\u2026", ".org"),
            )
            else -> punctKey(
                KeyKind.PERIOD,
                output = ".",
                label = ".",
                longPress = listOf(".com", ".np", "\u2026", ".org"),
            )
        }
        rows += KeyRow(
            keys = listOf(
                symbolsKey(1.4f),
                punctKey(KeyKind.COMMA, output = ",", longPress = listOf(";", ":", "\u0964")),
                functionKey(KeyKind.LAYOUT_SWITCH, weight = 1.1f, labelRes = R.string.key_layout),
                spaceKey(4f),
                periodKey,
                enterKey(1.6f),
            ),
        )
        return KeyboardLayout(id, rows)
    }

    private fun latinLetter(letter: Char, shifted: Boolean, digit: String? = null): KeyDef {
        val lower = letter.toString()
        val output = if (shifted) lower.uppercase() else lower
        val symbol = LATIN_SYMBOLS[lower]
        val accents = LATIN_ACCENTS[lower].orEmpty().let { list ->
            if (shifted) list.map { uppercaseAccent(it) } else list
        }
        val longPress = buildList {
            if (digit != null) add(digit)
            if (symbol != null) add(symbol)
            addAll(accents)
        }
        return charKey(output = output, label = output, longPress = longPress)
    }

    private fun uppercaseAccent(accent: String): String =
        if (accent == "\u00DF") "\u1E9E" else accent.uppercase()

    /** Standard secondary symbols reachable by holding a letter key. */
    private val LATIN_SYMBOLS: Map<String, String> = mapOf(
        "q" to "%",
        "w" to "~",
        "r" to "\u20B9",
        "p" to "/",
        "a" to "@",
        "s" to "#",
        "d" to "$",
        "f" to "_",
        "g" to "&",
        "h" to "-",
        "j" to "+",
        "k" to "(",
        "l" to ")",
        "z" to "*",
        "x" to "\"",
        "c" to "'",
        "v" to ":",
        "b" to ";",
        "n" to "!",
        "m" to "?",
    )

    /** Latin diacritics reachable by holding a letter. */
    private val LATIN_ACCENTS: Map<String, List<String>> = mapOf(
        "a" to listOf("\u00E1", "\u00E0", "\u00E2", "\u00E4", "\u00E3", "\u00E5", "\u00E6", "\u0101"),
        "c" to listOf("\u00E7", "\u0107", "\u010D"),
        "d" to listOf("\u0111", "\u010F", "\u00F0"),
        "e" to listOf("\u00E9", "\u00E8", "\u00EA", "\u00EB", "\u0113", "\u0119"),
        "g" to listOf("\u011F", "\u0123"),
        "h" to listOf("\u0127"),
        "i" to listOf("\u00ED", "\u00EC", "\u00EE", "\u00EF", "\u012B"),
        "j" to listOf("\u0135"),
        "k" to listOf("\u0137"),
        "l" to listOf("\u0142", "\u013A", "\u013E"),
        "n" to listOf("\u00F1", "\u0144", "\u0148"),
        "o" to listOf("\u00F3", "\u00F2", "\u00F4", "\u00F6", "\u00F5", "\u00F8", "\u0153", "\u014D"),
        "r" to listOf("\u0159", "\u0155"),
        "s" to listOf("\u00DF", "\u015B", "\u0161", "\u015F"),
        "t" to listOf("\u0165", "\u021B", "\u00FE"),
        "u" to listOf("\u00FA", "\u00F9", "\u00FB", "\u00FC", "\u016B"),
        "w" to listOf("\u0175"),
        "y" to listOf("\u00FD", "\u00FF"),
        "z" to listOf("\u017E", "\u017A", "\u017C"),
    )

    // -----------------------------------------------------------------------
    // Devanagari layouts
    // -----------------------------------------------------------------------

    /** Independent vowel reached by holding a dependent vowel sign (matra). */
    private val MATRA_TO_VOWEL: Map<String, String> = mapOf(
        "\u093E" to "\u0906", // ा -> आ
        "\u093F" to "\u0907", // ि -> इ
        "\u0940" to "\u0908", // ी -> ई
        "\u0941" to "\u0909", // ु -> उ
        "\u0942" to "\u090A", // ू -> ऊ
        "\u0947" to "\u090F", // े -> ए
        "\u0948" to "\u0910", // ै -> ऐ
        "\u094B" to "\u0913", // ो -> ओ
        "\u094C" to "\u0914", // ौ -> औ
        "\u0943" to "\u090B", // ृ -> ऋ
    )

    /** Nukta form reached by holding a consonant (क -> क़, ड -> ड़ ...). */
    private val NUKTA_FORMS: Map<String, String> = mapOf(
        "\u0915" to "\u0915\u093C", // क -> क़
        "\u0916" to "\u0916\u093C", // ख -> ख़
        "\u0917" to "\u0917\u093C", // ग -> ग़
        "\u091C" to "\u091C\u093C", // ज -> ज़
        "\u0921" to "\u0921\u093C", // ड -> ड़
        "\u0922" to "\u0922\u093C", // ढ -> ढ़
        "\u092B" to "\u092B\u093C", // फ -> फ़
        "\u092F" to "\u092F\u093C", // य -> य़
    )

    private fun devanagariKeyWithLongPress(output: String): KeyDef {
        val longPress = buildList {
            MATRA_TO_VOWEL[output]?.let { add(it) }
            NUKTA_FORMS[output]?.let { add(it) }
            when (output) {
                "\u0902" -> add("\u0901")            // ं -> ँ
                "\u0903" -> add("\u093D")            // ः -> ऽ
                "\u094D" -> add("\u093C")            // ् -> ़
                "\u0905" -> add("\u0906")            // अ -> आ
                "\u0907" -> addAll(listOf("\u0908", "\u0908\u0902"))
                "\u0909" -> add("\u090A")            // उ -> ऊ
                "\u090F" -> addAll(listOf("\u0910", "\u0913", "\u0914"))
                "\u0913" -> add("\u0914")            // ओ -> औ
                "\u090B" -> add("\u0960")            // ऋ -> ॠ
            }
        }
        return devanagariKey(output = output, longPress = longPress)
    }

    private fun devanagari(numberRow: Boolean, devanagariNumerals: Boolean): KeyboardLayout {
        // Nepali Unicode Traditional layout: QWERTY positions follow the familiar
        // Nepali Unicode standard. Shifted forms remain available by long press.
        fun key(base: String, shifted: String): KeyDef = devanagariKey(
            output = base,
            longPress = listOf(shifted),
        )
        val rows = ArrayList<KeyRow>(5)
        if (numberRow) {
            rows += KeyRow((0..9).map { index ->
                val asciiDigit = "1234567890"[index]
                val digit = if (devanagariNumerals) {
                    np.com.nepalikeyboard.engine.unicode.Devanagari.toDevanagariDigit(asciiDigit).toString()
                } else asciiDigit.toString()
                val upper = listOf("ज्ञ", "ई", "घ", "द्ध", "छ", "ट", "ठ", "ड", "ढ", "ण")[index]
                devanagariKey(digit, longPress = listOf(upper))
            })
        }
        rows += KeyRow(listOf(
            key("त्र", "त्त"), key("ध", "ड्ढ"), key("भ", "ऐ"), key("च", "द्व"), key("त", "ट्ट"),
            key("थ", "ठ्ठ"), key("ग", "ऊ"), key("ष", "क्ष"), key("य", "इ"), key("उ", "ए"),
        ))
        rows += KeyRow(
            keys = listOf(
                key("ब", "आ"), key("क", "ङ्क"), key("म", "ङ्ग"), key("ा", "ँ"), key("न", "द्द"),
                key("ज", "झ"), key("व", "ो"), key("प", "फ"), key("ि", "ी"),
            ),
            indentLeft = 0.5f,
            indentRight = 0.5f,
        )
        rows += KeyRow(listOf(
            functionKey(KeyKind.SHIFT, weight = 1.5f, labelRes = R.string.key_shift),
            key("श", "क्क"), key("ह", "ह्य"), key("अ", "ऋ"), key("ख", "ॐ"),
            key("द", "ौ"), key("ल", "द्य"), key("ः", "ड्ड"), backspaceKey(1.5f),
        ))
        rows += KeyRow(listOf(
            symbolsKey(1.4f),
            punctKey(KeyKind.COMMA, output = "ऽ", label = "ऽ", style = KeyLabelStyle.DEVANAGARI, longPress = listOf("ङ", ",")),
            punctKey(KeyKind.PERIOD, output = "।", label = "।", style = KeyLabelStyle.DEVANAGARI, longPress = listOf("श्र", ".")),
            key("र", "रु"),
            spaceKey(4f),
            functionKey(KeyKind.LAYOUT_SWITCH, weight = 1f, labelRes = R.string.key_layout),
            enterKey(1.6f),
        ))
        return KeyboardLayout(LayoutId.DEVANAGARI, rows)
    }
    private fun devanagariAlt(): KeyboardLayout {
        val rows = ArrayList<KeyRow>(5)
        rows += KeyRow(
            keys = listOf(
                "\u0919", "\u091E", "\u0923", "\u091D", "\u0937",
                "\u0939", "\u0936", "\u0915\u094D\u0937", "\u0924\u094D\u0930", "\u091C\u094D\u091E",
            ).map { devanagariKeyWithLongPress(it) },
        )
        rows += KeyRow(
            keys = listOf(
                "\u093D", "\u093C", "\u0903", "\u0943", "\u0960",
                "\u0950", "\u0964", "\u0965", "\u096E", "\u096F",
            ).map { devanagariKeyWithLongPress(it) },
        )
        rows += KeyRow(
            keys = buildList {
                add(functionKey(KeyKind.SHIFT, weight = 1f, label = "\u0905"))
                for (digit in listOf("\u0966", "\u0967", "\u0968", "\u0969", "\u096A", "\u096B", "\u096C", "\u096D")) {
                    add(devanagariKey(digit))
                }
                add(backspaceKey(1f))
            },
        )
        rows += KeyRow(
            keys = listOf(
                symbolsKey(),
                punctKey(KeyKind.COMMA, output = ",", longPress = listOf(";", ":")),
                spaceKey(4.5f),
                punctKey(KeyKind.PERIOD, output = ".", label = "\u0964", longPress = listOf(".", "\u0965", "\u2026")),
                enterKey(2f),
            ),
        )
        return KeyboardLayout(LayoutId.DEVANAGARI_ALT, rows)
    }

    // -----------------------------------------------------------------------
    // Symbols
    // -----------------------------------------------------------------------

    // Gboard "?123" page 1: digits on top, everyday punctuation below.
    private val SYMBOLS_ROW_2 = listOf("@", "#", "$", "_", "&", "-", "+", "(", ")", "/")
    private val SYMBOLS_ROW_3 = listOf("*", "\"", "'", ":", ";", "!", "?")

    // Page 2 ("=\\<"): currencies, maths and brackets.
    private val SYMBOLS_ALT_ROW_1 = listOf("~", "`", "|", "\u2022", "\u221A", "\u03C0", "\u00F7", "\u00D7", "<", ">")
    private val SYMBOLS_ALT_ROW_2 = listOf("\u0930\u0942", "\u20B9", "\u20AC", "\u00A5", "^", "\u00B0", "=", "{", "}", "\\")
    private val SYMBOLS_ALT_ROW_3 = listOf("%", "\u00A9", "\u00AE", "\u2122", "\u2713", "[", "]")

    private val SYMBOL_LONG_PRESS: Map<String, List<String>> = mapOf(
        "$" to listOf("\u0930\u0942", "\u20B9", "\u00A2", "\u20AC", "\u00A5"),
    )

    private fun symbolRow(keys: List<String>) = KeyRow(
        keys.map { symbol ->
            val style = if (symbol == "\u0930\u0942") KeyLabelStyle.DEVANAGARI else KeyLabelStyle.LATIN
            charKey(symbol, style = style, longPress = SYMBOL_LONG_PRESS[symbol].orEmpty())
        },
    )

    /** Left key of the third row: flips between the two symbol pages. */
    private fun pageKey(label: String): KeyDef =
        functionKey(KeyKind.SYMBOLS, weight = 1.5f, label = label, output = "page")

    /** Bottom-left key of the symbol pages: back to the letters. */
    private fun lettersKey(): KeyDef = functionKey(KeyKind.SYMBOLS, weight = 1.4f, labelRes = R.string.key_letters, output = "letters")

    private fun symbolsBottomRow(): KeyRow = KeyRow(
        keys = listOf(
            lettersKey(),
            punctKey(KeyKind.COMMA, output = ",", longPress = listOf(";", ":", "\u0964")),
            emojiKey(1.1f),
            spaceKey(4f),
            punctKey(KeyKind.PERIOD, output = ".", label = ".", longPress = listOf("\u0964", ".com", ".np", "\u2026", ".org")),
            enterKey(1.6f),
        ),
    )

    private fun symbols(numberRow: Boolean, devanagariNumerals: Boolean): KeyboardLayout {
        val rows = ArrayList<KeyRow>(4)
        rows += numberRowKeys(devanagariNumerals = devanagariNumerals, nepaliFlavoured = true)
        rows += symbolRow(SYMBOLS_ROW_2)
        rows += KeyRow(
            keys = buildList {
                add(pageKey("=\\<"))
                for (symbol in SYMBOLS_ROW_3) add(charKey(symbol))
                add(backspaceKey())
            },
        )
        rows += symbolsBottomRow()
        return KeyboardLayout(LayoutId.SYMBOLS, rows)
    }

    private fun symbolsAlt(numberRow: Boolean): KeyboardLayout {
        val rows = ArrayList<KeyRow>(4)
        rows += symbolRow(SYMBOLS_ALT_ROW_1)
        rows += symbolRow(SYMBOLS_ALT_ROW_2)
        rows += KeyRow(
            keys = buildList {
                add(pageKey("?123"))
                for (symbol in SYMBOLS_ALT_ROW_3) add(charKey(symbol))
                add(backspaceKey())
            },
        )
        rows += symbolsBottomRow()
        return KeyboardLayout(LayoutId.SYMBOLS_ALT, rows)
    }

    private fun numeric(): KeyboardLayout {
        val rows = listOf(
            KeyRow(listOf(charKey("1"), charKey("2"), charKey("3"), backspaceKey(1f))),
            KeyRow(listOf(charKey("4"), charKey("5"), charKey("6"), charKey("-"))),
            KeyRow(listOf(charKey("7"), charKey("8"), charKey("9"), charKey("/"))),
            KeyRow(listOf(charKey(".", longPress = listOf(",")), charKey("0"), charKey(","), enterKey(1f))),
        )
        return KeyboardLayout(LayoutId.NUMERIC, rows)
    }

    private fun phone(): KeyboardLayout {
        val rows = listOf(
            KeyRow(listOf(charKey("1"), charKey("2"), charKey("3"), backspaceKey(1f))),
            KeyRow(listOf(charKey("4"), charKey("5"), charKey("6"), charKey("-"))),
            KeyRow(listOf(charKey("7"), charKey("8"), charKey("9"), charKey("+"))),
            KeyRow(listOf(charKey("*"), charKey("0"), charKey("#"), enterKey(1f))),
        )
        return KeyboardLayout(LayoutId.PHONE, rows)
    }
}
