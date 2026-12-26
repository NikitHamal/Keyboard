package np.com.nepalikeyboard.keyboard

import np.com.nepalikeyboard.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardSurfaceLogicTest {

    @Test
    fun devanagariLayout_showsFirstLongPressHintForEveryKeyWithAlternatives() {
        for (numberRow in listOf(false, true)) {
            for (devanagariNumerals in listOf(false, true)) {
                val layout = LayoutCatalog.resolve(
                    id = LayoutId.DEVANAGARI,
                    numberRow = numberRow,
                    devanagariNumerals = devanagariNumerals,
                )
                val keysWithLongPress = layout.keys.filter { it.longPress.isNotEmpty() }
                assertTrue("Expected Devanagari keys with longPress", keysWithLongPress.isNotEmpty())
                for (key in keysWithLongPress) {
                    assertEquals(
                        "Expected first longPress hint for ${key.label}",
                        key.longPress.first(),
                        keyHint(key),
                    )
                    assertTrue(
                        "Expected Devanagari hint typography for ${key.label} -> ${key.longPress.first()}",
                        isDevanagariHint(key, key.longPress.first()),
                    )
                }
            }
        }
    }

    @Test
    fun devanagariLayout_preservesMultiCodepointConjunctAndMatraHints() {
        val layout = LayoutCatalog.resolve(LayoutId.DEVANAGARI, numberRow = true, devanagariNumerals = true)
        val byLabel = layout.keys.associateBy { it.label }

        assertEquals("त्त", keyHint(byLabel.getValue("त्र")))
        assertEquals("क्ष", keyHint(byLabel.getValue("ष")))
        assertEquals("आ", keyHint(byLabel.getValue("ब")))
        assertEquals("ँ", keyHint(byLabel.getValue("ा")))
        assertEquals("ी", keyHint(byLabel.getValue("ि")))
        assertEquals("ङ", keyHint(byLabel.getValue("ऽ")))
        assertEquals("श्र", keyHint(byLabel.getValue("।")))
        assertEquals("ज्ञ", keyHint(byLabel.getValue("१")))
        assertEquals("द्ध", keyHint(byLabel.getValue("४")))
    }

    @Test
    fun latinLayouts_suppressAccentLetterHintsAndKeepDigitAndPunctuationHints() {
        val englishNoNumberRow = LayoutCatalog.resolve(LayoutId.ENGLISH, numberRow = false)
        val englishKeys = englishNoNumberRow.keys.associateBy { it.label }

        // Top row keeps numeric hints when numberRow is off
        assertEquals("1", keyHint(englishKeys.getValue("q")))
        assertFalse(isDevanagariHint(englishKeys.getValue("q"), "1"))
        assertEquals("0", keyHint(englishKeys.getValue("p")))

        // Home/bottom row letters with secondary symbols surface their non-letter hint
        assertEquals("@", keyHint(englishKeys.getValue("a")))
        assertEquals("'", keyHint(englishKeys.getValue("c")))
        assertEquals("!", keyHint(englishKeys.getValue("n")))

        // Comma and period retain punctuation hints
        assertEquals(";", keyHint(englishKeys.getValue(",")))
        assertEquals("।", keyHint(englishKeys.getValue(".")))
        assertTrue(isDevanagariHint(englishKeys.getValue("."), "।"))

        // When numberRow is enabled, top-row Latin letters suppress accent hints
        val englishWithNumberRow = LayoutCatalog.resolve(LayoutId.ENGLISH, numberRow = true)
        val withNumKeys = englishWithNumberRow.keys.associateBy { it.label }
        assertNull(keyHint(withNumKeys.getValue("e")))
        assertNull(keyHint(withNumKeys.getValue("u")))
        assertEquals("!", keyHint(withNumKeys.getValue("1")))
    }

    @Test
    fun longPressOverlay_selectsDevanagariStyleForDevanagariHeaderAndOptions() {
        val devanagariLayout = LayoutCatalog.resolve(LayoutId.DEVANAGARI)
        val devKey = devanagariLayout.keys.first { it.label == "ष" }
        assertTrue(isDevanagariPopupHeader(devKey))
        assertTrue(isDevanagariPopupOption("क्ष"))

        val devComma = devanagariLayout.keys.first { it.kind == KeyKind.COMMA }
        assertTrue(isDevanagariPopupHeader(devComma))
        assertTrue(isDevanagariPopupOption("ङ"))
        assertFalse(isDevanagariPopupOption(","))

        val englishLayout = LayoutCatalog.resolve(LayoutId.ENGLISH)
        val englishPeriod = englishLayout.keys.first { it.kind == KeyKind.PERIOD }
        assertFalse(isDevanagariPopupHeader(englishPeriod))
        assertTrue(isDevanagariPopupOption("।"))
        assertFalse(isDevanagariPopupOption(".com"))
    }

    @Test
    fun accessibilityLabel_resolvesLocalizedResourceStringsForFunctionalKeys() {
        val resourceMap = mapOf(
            R.string.key_backspace to "Delete",
            R.string.key_shift to "Shift",
            R.string.key_symbols to "?123",
            R.string.key_letters to "ABC",
            R.string.key_layout to "Layout",
            R.string.key_emoji to "Emoji",
            R.string.key_space to "space",
        )

        val devLayout = LayoutCatalog.resolve(LayoutId.DEVANAGARI)
        val backspace = devLayout.keys.first { it.kind == KeyKind.BACKSPACE }
        val shift = devLayout.keys.first { it.kind == KeyKind.SHIFT }
        val symbols = devLayout.keys.first { it.kind == KeyKind.SYMBOLS }
        val layoutSwitch = devLayout.keys.first { it.kind == KeyKind.LAYOUT_SWITCH }

        assertEquals("Delete", keyAccessibilityLabel(backspace, "Enter", "नेपाली", resourceMap.getValue(backspace.labelRes)))
        assertEquals("Shift", keyAccessibilityLabel(shift, "Enter", "नेपाली", resourceMap.getValue(shift.labelRes)))
        assertEquals("?123", keyAccessibilityLabel(symbols, "Enter", "नेपाली", resourceMap.getValue(symbols.labelRes)))
        assertEquals("Layout", keyAccessibilityLabel(layoutSwitch, "Enter", "नेपाली", resourceMap.getValue(layoutSwitch.labelRes)))

        val symbolsLayout = LayoutCatalog.resolve(LayoutId.SYMBOLS)
        val emoji = symbolsLayout.keys.first { it.kind == KeyKind.EMOJI }
        val letters = symbolsLayout.keys.first { it.kind == KeyKind.SYMBOLS && it.output == "letters" }
        assertEquals("Emoji", keyAccessibilityLabel(emoji, "Enter", "English", resourceMap.getValue(emoji.labelRes)))
        assertEquals("ABC", keyAccessibilityLabel(letters, "Enter", "English", resourceMap.getValue(letters.labelRes)))

        // Explicit key label is preserved when labelRes is 0 (e.g. DEVANAGARI_ALT shift)
        val devAlt = LayoutCatalog.resolve(LayoutId.DEVANAGARI_ALT)
        val altShift = devAlt.keys.first { it.kind == KeyKind.SHIFT }
        assertEquals("अ", keyAccessibilityLabel(altShift, "Enter", "नेपाली", ""))

        // Fallback to lowercase enum name only when both labelRes and label are empty
        val unlabeled = KeyDef(id = 1, label = "", output = "", kind = KeyKind.HIDE)
        assertEquals("hide", keyAccessibilityLabel(unlabeled, "Enter", "English", ""))
    }

    @Test
    fun accessibilityLabel_announcesVisibleDevanagariPunctuation() {
        val devLayout = LayoutCatalog.resolve(LayoutId.DEVANAGARI)
        val devComma = devLayout.keys.first { it.kind == KeyKind.COMMA }
        val devPeriod = devLayout.keys.first { it.kind == KeyKind.PERIOD }
        assertEquals("ऽ", keyAccessibilityLabel(devComma, "Enter", "नेपाली"))
        assertEquals("।", keyAccessibilityLabel(devPeriod, "Enter", "नेपाली"))

        val englishLayout = LayoutCatalog.resolve(LayoutId.ENGLISH)
        val enComma = englishLayout.keys.first { it.kind == KeyKind.COMMA }
        val enPeriod = englishLayout.keys.first { it.kind == KeyKind.PERIOD }
        assertEquals(",", keyAccessibilityLabel(enComma, "Enter", "English"))
        assertEquals(".", keyAccessibilityLabel(enPeriod, "Enter", "English"))
    }

    @Test
    fun moreMenuActions_matchesOneHandedState() {
        assertEquals(
            listOf(
                MoreMenuAction.TEXT_EDITING,
                MoreMenuAction.ENABLE_ONE_HANDED,
                MoreMenuAction.OPEN_SETTINGS,
                MoreMenuAction.HIDE_KEYBOARD,
            ),
            moreMenuActions(np.com.nepalikeyboard.data.OneHandedSide.OFF),
        )
        assertEquals(
            listOf(
                MoreMenuAction.TEXT_EDITING,
                MoreMenuAction.EXPAND_KEYBOARD,
                MoreMenuAction.SWITCH_ONE_HANDED_SIDE,
                MoreMenuAction.OPEN_SETTINGS,
                MoreMenuAction.HIDE_KEYBOARD,
            ),
            moreMenuActions(np.com.nepalikeyboard.data.OneHandedSide.LEFT),
        )
        assertEquals(
            listOf(
                MoreMenuAction.TEXT_EDITING,
                MoreMenuAction.EXPAND_KEYBOARD,
                MoreMenuAction.SWITCH_ONE_HANDED_SIDE,
                MoreMenuAction.OPEN_SETTINGS,
                MoreMenuAction.HIDE_KEYBOARD,
            ),
            moreMenuActions(np.com.nepalikeyboard.data.OneHandedSide.RIGHT),
        )
    }

    @Test
    fun toolbarPlan_prioritizesActionsAndFits48dpSlotsOn360dpViewport() {
        // Full-width 360dp viewport with 3dp side padding each side -> 354dp inner width -> 7 slots (6 inline + More)
        val fullWidth = planToolbarActions(
            availableWidthDp = 354f,
            slotWidthDp = 48f,
            isSecure = false,
            voiceInputAvailable = true,
        )
        assertEquals(
            listOf(
                ToolbarAction.LANGUAGE,
                ToolbarAction.EMOJI,
                ToolbarAction.VOICE,
                ToolbarAction.CLIPBOARD,
                ToolbarAction.WRITE,
                ToolbarAction.HANDWRITING,
            ),
            fullWidth.inlineActions,
        )
        assertEquals(listOf(ToolbarAction.LAYOUT), fullWidth.overflowActions)
        assertTrue((fullWidth.inlineActions.size + 1) * 48f <= 354f)

        // With 48dp strip toggle visible -> 306dp remaining -> 6 slots (5 inline + More)
        val withStripToggle = planToolbarActions(
            availableWidthDp = 306f,
            slotWidthDp = 48f,
            isSecure = false,
            voiceInputAvailable = true,
        )
        assertEquals(
            listOf(
                ToolbarAction.LANGUAGE,
                ToolbarAction.EMOJI,
                ToolbarAction.VOICE,
                ToolbarAction.CLIPBOARD,
                ToolbarAction.WRITE,
            ),
            withStripToggle.inlineActions,
        )
        assertEquals(
            listOf(ToolbarAction.HANDWRITING, ToolbarAction.LAYOUT),
            withStripToggle.overflowActions,
        )
        assertTrue((withStripToggle.inlineActions.size + 1) * 48f <= 306f)

        // One-handed mode on 360dp phone (0.8f width -> 288dp, minus 6dp side padding -> 282dp) -> 5 slots (4 inline + More)
        val oneHandedFraction = oneHandedSafeFraction(widthFraction = 0.8f, maxWidthDp = 360f)
        val oneHandedInnerWidth = 360f * oneHandedFraction - 6f
        val oneHanded = planToolbarActions(
            availableWidthDp = oneHandedInnerWidth,
            slotWidthDp = 48f,
            isSecure = false,
            voiceInputAvailable = true,
        )
        assertEquals(4, oneHanded.inlineActions.size)
        assertEquals(
            listOf(
                ToolbarAction.LANGUAGE,
                ToolbarAction.EMOJI,
                ToolbarAction.VOICE,
                ToolbarAction.CLIPBOARD,
            ),
            oneHanded.inlineActions,
        )
        assertEquals(
            listOf(ToolbarAction.WRITE, ToolbarAction.HANDWRITING, ToolbarAction.LAYOUT),
            oneHanded.overflowActions,
        )
        assertTrue((oneHanded.inlineActions.size + 1) * 48f <= oneHandedInnerWidth)

        // One-handed mode with strip toggle (282 - 48 = 234dp) -> 4 slots (3 inline + More)
        val oneHandedWithToggle = planToolbarActions(
            availableWidthDp = oneHandedInnerWidth - 48f,
            slotWidthDp = 48f,
            isSecure = false,
            voiceInputAvailable = true,
        )
        assertEquals(3, oneHandedWithToggle.inlineActions.size)
        assertTrue((oneHandedWithToggle.inlineActions.size + 1) * 48f <= oneHandedInnerWidth - 48f)
    }

    @Test
    fun toolbarPlan_respectsSecureFieldAndMinimumTwoSlots() {
        val secure = planToolbarActions(
            availableWidthDp = 354f,
            slotWidthDp = 48f,
            isSecure = true,
            voiceInputAvailable = true,
        )
        assertEquals(
            listOf(
                ToolbarAction.LANGUAGE,
                ToolbarAction.EMOJI,
                ToolbarAction.CLIPBOARD,
                ToolbarAction.LAYOUT,
            ),
            secure.inlineActions,
        )
        assertTrue(secure.overflowActions.isEmpty())

        val ultraNarrow = planToolbarActions(
            availableWidthDp = 60f,
            slotWidthDp = 48f,
            isSecure = false,
            voiceInputAvailable = false,
        )
        assertEquals(listOf(ToolbarAction.LANGUAGE), ultraNarrow.inlineActions)
        assertEquals(
            listOf(
                ToolbarAction.EMOJI,
                ToolbarAction.CLIPBOARD,
                ToolbarAction.WRITE,
                ToolbarAction.HANDWRITING,
                ToolbarAction.LAYOUT,
            ),
            ultraNarrow.overflowActions,
        )
    }

    @Test
    fun symbolsSlideKey_matchesOnlyPrimarySymbolsToggleWithEmptyOutput() {
        for (letterLayoutId in listOf(LayoutId.ROMAN, LayoutId.ENGLISH, LayoutId.DEVANAGARI)) {
            val layout = LayoutCatalog.resolve(letterLayoutId)
            val symbolsToggle = layout.keys.first { it.kind == KeyKind.SYMBOLS }
            assertTrue(
                "Expected ?123 on $letterLayoutId to activate symbols slide",
                isSymbolsSlideKey(symbolsToggle),
            )
            val spaceKey = layout.keys.first { it.kind == KeyKind.SPACE }
            assertFalse(isSymbolsSlideKey(spaceKey))
        }

        val symbolsLayout = LayoutCatalog.resolve(LayoutId.SYMBOLS)
        val pageToggle = symbolsLayout.keys.first { it.kind == KeyKind.SYMBOLS && it.output == "page" }
        val lettersToggle = symbolsLayout.keys.first { it.kind == KeyKind.SYMBOLS && it.output == "letters" }
        assertFalse("Expected =\\< page key not to activate symbols slide", isSymbolsSlideKey(pageToggle))
        assertFalse("Expected ABC letters key not to activate symbols slide", isSymbolsSlideKey(lettersToggle))
    }

    @Test
    fun exceedsTouchSlop_handlesHorizontalVerticalAndDiagonalMovement() {
        val slop = 24f
        assertFalse(exceedsTouchSlop(0f, 0f, slop))
        assertFalse(exceedsTouchSlop(slop, 0f, slop))
        assertFalse(exceedsTouchSlop(0f, -slop, slop))
        assertFalse(exceedsTouchSlop(16f, -16f, slop)) // 512 <= 576

        assertTrue(exceedsTouchSlop(25f, 0f, slop))
        assertTrue(exceedsTouchSlop(0f, -25f, slop))
        assertTrue(exceedsTouchSlop(18f, -18f, slop)) // 648 > 576
    }

    @Test
    fun shouldCommitSymbolsSlideRelease_commitsSymbolsAndSkipsSymbolsToggleKeys() {
        val symbolsLayout = LayoutCatalog.resolve(LayoutId.SYMBOLS)
        val atKey = symbolsLayout.keys.first { it.output == "@" }
        val digitOne = symbolsLayout.keys.first { it.output == "1" }
        val commaKey = symbolsLayout.keys.first { it.kind == KeyKind.COMMA }
        val lettersKey = symbolsLayout.keys.first { it.kind == KeyKind.SYMBOLS && it.output == "letters" }
        val pageKey = symbolsLayout.keys.first { it.kind == KeyKind.SYMBOLS && it.output == "page" }
        val romanSymbolsKey = LayoutCatalog.resolve(LayoutId.ROMAN).keys.first { it.kind == KeyKind.SYMBOLS }

        assertTrue(shouldCommitSymbolsSlideRelease(atKey))
        assertTrue(shouldCommitSymbolsSlideRelease(digitOne))
        assertTrue(shouldCommitSymbolsSlideRelease(commaKey))

        // Releasing back on ABC, =/<, ?123, or null must not commit/toggle symbols back on.
        assertFalse(shouldCommitSymbolsSlideRelease(lettersKey))
        assertFalse(shouldCommitSymbolsSlideRelease(pageKey))
        assertFalse(shouldCommitSymbolsSlideRelease(romanSymbolsKey))
        assertFalse(shouldCommitSymbolsSlideRelease(null))
    }

    @Test
    fun keyboardGeometry_resolvesSymbolsLayerKeyAfterLayoutSwitchDuringSlide() {
        val geometry = KeyboardGeometry()
        val roman = LayoutCatalog.resolve(LayoutId.ROMAN)
        val symbols = LayoutCatalog.resolve(LayoutId.SYMBOLS)

        geometry.update(roman, width = 1000, height = 400)
        val romanSymbolsIdx = roman.keys.indexOfFirst { isSymbolsSlideKey(it) }
        assertTrue(romanSymbolsIdx >= 0)

        // Simulate switching to the symbols layer while sliding.
        geometry.update(symbols, width = 1000, height = 400)

        // Row 2, key 0 in LayoutId.SYMBOLS is '@' (row height = 100, row 2 is y in [100, 200)).
        val targetIndex = geometry.nearestKeyIndex(x = 50f, y = 150f, fallback = romanSymbolsIdx)
        val targetKey = symbols.keyAt(targetIndex)
        assertEquals("@", targetKey?.output)
        assertTrue(shouldCommitSymbolsSlideRelease(targetKey))

        // Bottom-left key on symbols layer is ABC (y in [300, 400), x = 50).
        val bottomLeftIndex = geometry.nearestKeyIndex(x = 50f, y = 350f, fallback = romanSymbolsIdx)
        val bottomLeftKey = symbols.keyAt(bottomLeftIndex)
        assertEquals("letters", bottomLeftKey?.output)
        assertFalse(shouldCommitSymbolsSlideRelease(bottomLeftKey))
    }
}
