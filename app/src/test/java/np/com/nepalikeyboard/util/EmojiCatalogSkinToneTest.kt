package np.com.nepalikeyboard.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EmojiCatalogSkinToneTest {

    @Test
    fun simpleHandEmojiGeneratesBasePlusFiveFitzpatrickVariants() {
        val variants = EmojiCatalog.skinToneVariants("\uD83D\uDC4D") // 👍
        assertEquals(
            listOf(
                "\uD83D\uDC4D",
                "\uD83D\uDC4D\uD83C\uDFFB",
                "\uD83D\uDC4D\uD83C\uDFFC",
                "\uD83D\uDC4D\uD83C\uDFFD",
                "\uD83D\uDC4D\uD83C\uDFFE",
                "\uD83D\uDC4D\uD83C\uDFFF",
            ),
            variants,
        )
    }

    @Test
    fun variationSelectorEmojiStripsFe0fBeforeSkinToneModifier() {
        val victory = EmojiCatalog.skinToneVariants("\u270C\uFE0F") // ✌️
        assertEquals(6, victory.size)
        assertEquals("\u270C\uFE0F", victory[0])
        assertEquals("\u270C\uD83C\uDFFB", victory[1])
        assertEquals("\u270C\uD83C\uDFFF", victory[5])
        for (tinted in victory.drop(1)) {
            assertFalse("Tinted variant must not retain U+FE0F before modifier", tinted.contains('\uFE0F'))
        }

        val splayedHand = EmojiCatalog.skinToneVariants("\uD83D\uDD90\uFE0F") // 🖐️
        assertEquals(6, splayedHand.size)
        assertEquals("\uD83D\uDD90\uFE0F", splayedHand[0])
        assertEquals("\uD83D\uDD90\uD83C\uDFFD", splayedHand[3])
    }

    @Test
    fun zwjPersonEmojiInsertsSkinToneModifierBeforeZwj() {
        val doctor = EmojiCatalog.skinToneVariants("\uD83D\uDC69\u200D\u2695\uFE0F") // 👩‍⚕️
        assertEquals(6, doctor.size)
        assertEquals("\uD83D\uDC69\u200D\u2695\uFE0F", doctor[0])
        assertEquals("\uD83D\uDC69\uD83C\uDFFB\u200D\u2695\uFE0F", doctor[1])
        assertEquals("\uD83D\uDC69\uD83C\uDFFF\u200D\u2695\uFE0F", doctor[5])

        val worker = EmojiCatalog.skinToneVariants("\uD83D\uDC77\u200D\u2642\uFE0F") // 👷‍♂️
        assertEquals(6, worker.size)
        assertEquals("\uD83D\uDC77\uD83C\uDFFD\u200D\u2642\uFE0F", worker[3])

        val farmer = EmojiCatalog.skinToneVariants("\uD83E\uDDD1\u200D\uD83C\uDF3E") // 🧑‍🌾
        assertEquals(6, farmer.size)
        assertEquals("\uD83E\uDDD1\uD83C\uDFFE\u200D\uD83C\uDF3E", farmer[4])
    }

    @Test
    fun zwjWithLeadingFe0fStripsLeadingFe0fAndPlacesModifierBeforeZwj() {
        val maleDetective = EmojiCatalog.skinToneVariants("\uD83D\uDD75\uFE0F\u200D\u2642\uFE0F") // 🕵️‍♂️
        assertEquals(6, maleDetective.size)
        assertEquals("\uD83D\uDD75\uFE0F\u200D\u2642\uFE0F", maleDetective[0])
        assertEquals("\uD83D\uDD75\uD83C\uDFFC\u200D\u2642\uFE0F", maleDetective[2])
    }

    @Test
    fun alreadyTintedEmojiFromRecentsNormalizesToDefaultAndAllFiveTones() {
        val tintedThumb = EmojiCatalog.skinToneVariants("\uD83D\uDC4D\uD83C\uDFFD") // 👍🏽
        assertEquals(6, tintedThumb.size)
        assertEquals("\uD83D\uDC4D", tintedThumb[0])
        assertEquals("\uD83D\uDC4D\uD83C\uDFFB", tintedThumb[1])
        assertEquals("\uD83D\uDC4D\uD83C\uDFFF", tintedThumb[5])

        val tintedVictory = EmojiCatalog.skinToneVariants("\u270C\uD83C\uDFFE") // ✌🏾
        assertEquals(6, tintedVictory.size)
        assertEquals("\u270C\uFE0F", tintedVictory[0])
        assertEquals("\u270C\uD83C\uDFFE", tintedVictory[4])
    }

    @Test
    fun nonEligibleEmojisReturnEmptyList() {
        val ineligible = listOf(
            "",
            "\uD83D\uDE00", // 😀 smiley
            "\u2764\uFE0F", // ❤️ heart
            "\uD83D\uDC7B", // 👻 ghost
            "\uD83D\uDC80", // 💀 skull
            "\uD83D\uDC64", // 👤 silhouette
            "\uD83D\uDC6A", // 👪 family
            "\uD83C\uDDF3\uD83C\uDDF5", // 🇳🇵 Nepal flag
            "\uD83C\uDFF3\uFE0F\u200D\uD83C\uDF08", // 🏳️‍🌈 rainbow flag ZWJ
            "\u26BD", // ⚽ football
        )
        for (emoji in ineligible) {
            assertTrue(
                "Expected '$emoji' to have no skin-tone variants",
                EmojiCatalog.skinToneVariants(emoji).isEmpty(),
            )
        }
    }

    @Test
    fun entryForResolvesCatalogKeywordsForDirectAndTintedRecentEmojis() {
        val direct = EmojiCatalog.entryFor("\uD83D\uDC4D") // 👍
        assertEquals("\uD83D\uDC4D", direct.emoji)
        val expectedLabel = EmojiCatalog.labelFor(direct)
        assertFalse("Catalog entry label should not fall back to raw glyph", expectedLabel == direct.emoji)

        val tintedThumb = EmojiCatalog.entryFor("\uD83D\uDC4D\uD83C\uDFFD") // 👍🏽
        assertEquals("\uD83D\uDC4D\uD83C\uDFFD", tintedThumb.emoji)
        assertEquals(expectedLabel, EmojiCatalog.labelFor(tintedThumb))

        val tintedVictory = EmojiCatalog.entryFor("\u270C\uD83C\uDFFE") // ✌🏾
        val baseVictory = EmojiCatalog.entryFor("\u270C\uFE0F") // ✌️
        assertEquals("\u270C\uD83C\uDFFE", tintedVictory.emoji)
        assertEquals(EmojiCatalog.labelFor(baseVictory), EmojiCatalog.labelFor(tintedVictory))

        val unknown = EmojiCatalog.entryFor("\u2753unknown")
        assertEquals("\u2753unknown", unknown.emoji)
        assertEquals("\u2753unknown", EmojiCatalog.labelFor(unknown))
    }
}
