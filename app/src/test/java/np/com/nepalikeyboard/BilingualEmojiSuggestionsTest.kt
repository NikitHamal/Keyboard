package np.com.nepalikeyboard

import np.com.nepalikeyboard.data.LearningRepository
import np.com.nepalikeyboard.data.SettingsSnapshot
import np.com.nepalikeyboard.engine.Candidate
import np.com.nepalikeyboard.engine.CandidateEngine
import np.com.nepalikeyboard.engine.CandidateKind
import np.com.nepalikeyboard.ime.KeyboardController
import np.com.nepalikeyboard.util.EmojiCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BilingualEmojiSuggestionsTest {

    @Test
    fun invertedIndexMatchesEnglishDevanagariAndRomanizedNepaliKeywords() {
        val happy = EmojiCatalog.lookupExact("happy")
        assertTrue("Expected emojis for 'happy'", happy.isNotEmpty())

        val love = EmojiCatalog.lookupExact("love")
        assertTrue("Expected ❤️ for 'love'", love.any { it.emoji == "\u2764\uFE0F" })

        val mayaDev = EmojiCatalog.lookupExact("माया")
        assertTrue("Expected ❤️ for 'माया'", mayaDev.any { it.emoji == "\u2764\uFE0F" })
        assertTrue("Expected 🥰 for 'माया'", mayaDev.any { it.emoji == "\uD83E\uDD70" })

        val mayaRoman = EmojiCatalog.lookupExact("maya")
        assertTrue("Expected ❤️ for Romanized 'maya'", mayaRoman.any { it.emoji == "\u2764\uFE0F" })

        val khusiDev = EmojiCatalog.lookupExact("खुसी")
        assertTrue("Expected happy smileys for 'खुसी'", khusiDev.isNotEmpty())

        val khusiRoman = EmojiCatalog.lookupExact("khusi")
        assertTrue("Expected emojis for Romanized 'khusi'", khusiRoman.isNotEmpty())

        val khushiAlias = EmojiCatalog.lookupExact("khushi")
        assertEquals(khusiDev.map { it.emoji }, khushiAlias.map { it.emoji })

        // Case-insensitive English lookup
        assertEquals(love.map { it.emoji }, EmojiCatalog.lookupExact("LOVE").map { it.emoji })
    }

    @Test
    fun exactTokenLookupPreventsShortFragmentFalsePositives() {
        assertTrue("1-letter 'a' must not match", EmojiCatalog.lookupExact("a").isEmpty())
        assertTrue("2-letter fragment 'ma' must not match", EmojiCatalog.lookupExact("ma").isEmpty())
        assertTrue("Stopword 'of' must not match", EmojiCatalog.lookupExact("of").isEmpty())
        assertTrue("Blank token must not match", EmojiCatalog.lookupExact("   ").isEmpty())
        // Known 2-char Devanagari keyword still matches directly
        assertTrue("Known Devanagari 'डर' should match", EmojiCatalog.lookupExact("डर").isNotEmpty())
    }

    @Test
    fun suggestBoostsRecentEmojisAndCapsAtTwoDeduplicatedMatches() {
        val withoutRecents = EmojiCatalog.suggest(
            tokens = listOf("माया", "maya"),
            recentEmojis = emptyList(),
            limit = 2,
        )
        assertEquals(2, withoutRecents.size)
        assertEquals(2, withoutRecents.map { it.emoji }.toSet().size)

        // Boost ❤️ and 🥰 to the front via recency history
        val boosted = EmojiCatalog.suggest(
            tokens = listOf("माया", "maya"),
            recentEmojis = listOf("\u2764\uFE0F", "\uD83E\uDD70"),
            limit = 2,
        )
        assertEquals(listOf("\u2764\uFE0F", "\uD83E\uDD70"), boosted.map { it.emoji })

        // Single recent emoji ranks #1 ahead of unused matches
        val singleBoosted = EmojiCatalog.suggest(
            tokens = listOf("खुसी"),
            recentEmojis = listOf("\uD83D\uDE04"),
            limit = 2,
        )
        assertEquals("\uD83D\uDE04", singleBoosted[0].emoji)
        assertEquals(2, singleBoosted.size)
    }

    @Test
    fun mergeEmojiCandidatesPlacesChipsAfterPrimaryAndRespectsMaxCandidates() {
        val base = listOf(
            Candidate(text = "maya", kind = CandidateKind.LITERAL, score = Int.MAX_VALUE),
            Candidate(text = "माया", hint = "maya", kind = CandidateKind.TRANSLITERATION, score = 10_000),
            Candidate(text = "मायालु", kind = CandidateKind.LEXICAL, score = 9_000),
            Candidate(text = "मायाको", kind = CandidateKind.LEXICAL, score = 8_000),
            Candidate(text = "मायाले", kind = CandidateKind.LEXICAL, score = 7_000),
            Candidate(text = "मायामा", kind = CandidateKind.LEXICAL, score = 6_000),
            Candidate(text = "मायावी", kind = CandidateKind.LEXICAL, score = 5_000),
            Candidate(text = "मायाजाल", kind = CandidateKind.LEXICAL, score = 4_000),
        )
        val emojis = CandidateEngine.buildEmojiCandidates(
            tokens = listOf("माया", "maya"),
            recentEmojis = listOf("\u2764\uFE0F", "\uD83E\uDD70"),
        )
        val merged = CandidateEngine.mergeEmojiCandidates(base, emojis)

        assertEquals(CandidateEngine.MAX_CANDIDATES, merged.size)
        assertEquals(CandidateKind.LITERAL, merged[0].kind)
        assertEquals("maya", merged[0].text)
        assertEquals(CandidateKind.TRANSLITERATION, merged[1].kind)
        assertEquals("माया", merged[1].text)
        assertEquals(CandidateKind.EMOJI, merged[2].kind)
        assertEquals("\u2764\uFE0F", merged[2].text)
        assertEquals(CandidateKind.EMOJI, merged[3].kind)
        assertEquals("\uD83E\uDD70", merged[3].text)
        assertEquals(CandidateKind.LEXICAL, merged[4].kind)
        assertEquals("मायालु", merged[4].text)
    }

    @Test
    fun mergeEmojiCandidatesPreservesLiteralSlotInEnglishModeAndPrependsInPredictionMode() {
        val englishBase = listOf(
            Candidate(text = "happy", kind = CandidateKind.LITERAL, score = Int.MAX_VALUE),
            Candidate(text = "happiness", kind = CandidateKind.LEXICAL, score = 8_000),
        )
        val englishEmojis = CandidateEngine.buildEmojiCandidates(listOf("happy"))
        val mergedEnglish = CandidateEngine.mergeEmojiCandidates(englishBase, englishEmojis)
        assertEquals(CandidateKind.LITERAL, mergedEnglish[0].kind)
        assertEquals("happy", mergedEnglish[0].text)
        assertEquals(CandidateKind.EMOJI, mergedEnglish[1].kind)
        assertEquals(CandidateKind.EMOJI, mergedEnglish[2].kind)
        assertEquals("happiness", mergedEnglish[3].text)

        val predictionBase = listOf(
            Candidate(text = "गर्छु", kind = CandidateKind.PREDICTION, score = 5_000),
        )
        val predictionEmojis = CandidateEngine.buildEmojiCandidates(
            tokens = listOf("माया"),
            recentEmojis = listOf("\u2764\uFE0F"),
        )
        val mergedPrediction = CandidateEngine.mergeEmojiCandidates(predictionBase, predictionEmojis)
        assertEquals(CandidateKind.EMOJI, mergedPrediction[0].kind)
        assertEquals("\u2764\uFE0F", mergedPrediction[0].text)
        assertEquals(CandidateKind.EMOJI, mergedPrediction[1].kind)
        assertEquals(CandidateKind.PREDICTION, mergedPrediction[2].kind)
    }

    @Test
    fun spaceAutoCommitAndLearningNeverSelectOrLearnEmojiCandidates() {
        val published = listOf(
            Candidate(text = "maya", kind = CandidateKind.LITERAL, score = Int.MAX_VALUE),
            Candidate(text = "माया", hint = "maya", kind = CandidateKind.TRANSLITERATION, score = 10_000),
            Candidate(text = "\u2764\uFE0F", hint = "red heart", kind = CandidateKind.EMOJI, score = 5_000),
        )
        val best = KeyboardController.selectTlmBestCandidate(
            roman = "maya",
            sensitive = false,
            keepLatin = false,
            publishedCandidates = published,
        )
        assertEquals("माया", best?.text)
        assertEquals(CandidateKind.TRANSLITERATION, best?.kind)

        val learning = LearningRepository(storage = null)
        val emojiCandidate = Candidate(text = "\u2764\uFE0F", hint = "red heart", kind = CandidateKind.EMOJI)
        assertFalse(
            KeyboardController.recordExplicitRomanSelection(
                learning = learning,
                roman = "maya",
                candidate = emojiCandidate,
                sensitive = false,
            ),
        )
        assertEquals(null, learning.preferredRomanOverride("maya"))
    }

    @Test
    fun settingsSnapshotEnablesEmojiSuggestionsByDefault() {
        assertTrue(SettingsSnapshot.Default.emojiSuggestionsEnabled)
        assertFalse(SettingsSnapshot.Default.copy(emojiSuggestionsEnabled = false).emojiSuggestionsEnabled)
    }
}
