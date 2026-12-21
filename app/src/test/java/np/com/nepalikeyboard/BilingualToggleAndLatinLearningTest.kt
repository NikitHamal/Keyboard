package np.com.nepalikeyboard

import kotlinx.coroutines.runBlocking
import np.com.nepalikeyboard.data.LearningRepository
import np.com.nepalikeyboard.data.PersonalWord
import np.com.nepalikeyboard.engine.CandidateEngine
import np.com.nepalikeyboard.engine.CandidateKind
import np.com.nepalikeyboard.ime.KeyboardController
import np.com.nepalikeyboard.ime.KeyboardMode
import np.com.nepalikeyboard.keyboard.KeyKind
import np.com.nepalikeyboard.keyboard.hasCoreLongPressAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BilingualToggleAndLatinLearningTest {

    @Test
    fun oneTapGlobeTogglesBetweenEnglishAndActiveNepaliMode() {
        // Default ROMAN -> ENGLISH -> ROMAN
        val romanActive = KeyboardController.resolveNepaliMode(KeyboardMode.ROMAN)
        assertEquals(KeyboardMode.ROMAN, romanActive)
        val afterFirstTap = KeyboardController.nextToggledMode(KeyboardMode.ROMAN, romanActive)
        assertEquals(KeyboardMode.ENGLISH, afterFirstTap)
        val afterSecondTap = KeyboardController.nextToggledMode(afterFirstTap, romanActive)
        assertEquals(KeyboardMode.ROMAN, afterSecondTap)

        // Default ENGLISH falls back to ROMAN as Nepali partner
        val englishDefaultPartner = KeyboardController.resolveNepaliMode(KeyboardMode.ENGLISH)
        assertEquals(KeyboardMode.ROMAN, englishDefaultPartner)
        assertEquals(KeyboardMode.ROMAN, KeyboardController.nextToggledMode(KeyboardMode.ENGLISH, englishDefaultPartner))

        // After selecting NATIVE from LayoutPanel, toggles between NATIVE and ENGLISH
        val nativeActive = KeyboardController.resolveNepaliMode(KeyboardMode.NATIVE)
        assertEquals(KeyboardMode.NATIVE, nativeActive)
        assertEquals(KeyboardMode.ENGLISH, KeyboardController.nextToggledMode(KeyboardMode.NATIVE, nativeActive))
        assertEquals(KeyboardMode.NATIVE, KeyboardController.nextToggledMode(KeyboardMode.ENGLISH, nativeActive))
    }

    @Test
    fun layoutSwitchLongPressAlwaysEnabledRegardlessOfLongPressSymbols() {
        assertTrue(hasCoreLongPressAction(KeyKind.LAYOUT_SWITCH, longPressEnabled = true))
        assertTrue(hasCoreLongPressAction(KeyKind.LAYOUT_SWITCH, longPressEnabled = false))

        assertTrue(hasCoreLongPressAction(KeyKind.SHIFT, longPressEnabled = true))
        assertFalse(hasCoreLongPressAction(KeyKind.SHIFT, longPressEnabled = false))

        // Space bar must not have conflicting long-press action
        assertFalse(hasCoreLongPressAction(KeyKind.SPACE, longPressEnabled = true))
        assertFalse(hasCoreLongPressAction(KeyKind.SPACE, longPressEnabled = false))
    }

    @Test
    fun learningRepositoryPromotesLatinAfterTwoSelectionsAndDemotesOnDevanagari() = runBlocking {
        val repo = LearningRepository(context = null)

        assertFalse(repo.keepsLatin("docker"))
        // 1st selection: not yet promoted
        repo.recordLatinSelection("docker")
        repo.flush()
        assertFalse(repo.keepsLatin("docker"))

        // 2nd selection: promoted
        repo.recordLatinSelection("docker")
        repo.flush()
        assertTrue(repo.keepsLatin("docker"))
        assertTrue(repo.keepsLatin("Docker"))

        // Demoting restores Devanagari Space commits
        repo.addPersonalWord("docker", "docker")
        repo.demoteLatinSelection("docker")
        repo.flush()
        assertFalse(repo.keepsLatin("docker"))
        assertFalse(repo.isPersonal("docker"))

        // Requires 2 fresh selections to re-promote
        repo.recordLatinSelection("docker")
        repo.flush()
        assertFalse(repo.keepsLatin("docker"))
        repo.recordLatinSelection("docker")
        repo.flush()
        assertTrue(repo.keepsLatin("docker"))
    }

    @Test
    fun learningRepositoryClearsAndRemovesLatinOverrides() = runBlocking {
        val repo = LearningRepository(context = null)

        repo.recordLatinSelection("kubernetes")
        repo.recordLatinSelection("kubernetes")
        repo.flush()
        assertTrue(repo.keepsLatin("kubernetes"))

        repo.removePersonalWord("kubernetes")
        repo.flush()
        assertFalse(repo.keepsLatin("kubernetes"))

        repo.recordLatinSelection("graphql")
        repo.recordLatinSelection("graphql")
        repo.flush()
        assertTrue(repo.keepsLatin("graphql"))

        repo.clearLearning()
        repo.flush()
        assertFalse(repo.keepsLatin("graphql"))
    }

    @Test
    fun learningRepositoryRejectsSingleCharAndNonAsciiKeys() = runBlocking {
        val repo = LearningRepository(context = null)

        repo.recordLatinSelection("a")
        repo.recordLatinSelection("a")
        repo.flush()
        assertFalse(repo.keepsLatin("a"))

        repo.recordLatinSelection("123")
        repo.recordLatinSelection("123")
        repo.flush()
        assertFalse(repo.keepsLatin("123"))

        repo.recordLatinSelection("नेपाल")
        repo.recordLatinSelection("नेपाल")
        repo.flush()
        assertFalse(repo.keepsLatin("नेपाल"))

        assertTrue(KeyboardController.isAsciiLatinMatch("docker", "docker"))
        assertTrue(KeyboardController.isAsciiLatinMatch("Docker", "docker"))
        assertFalse(KeyboardController.isAsciiLatinMatch("डकर", "docker"))
        assertFalse(KeyboardController.isAsciiLatinMatch("a", "a"))
    }

    @Test
    fun buildTlmCandidatesDoesNotDuplicatePromotedLatinAndKeepsLiteralAsTarget() {
        val personal = listOf(PersonalWord(word = "docker", roman = "docker", hits = 2))
        val candidates = CandidateEngine.buildTlmCandidates(
            buffer = "docker",
            words = listOf("डकर", "डोकर"),
            joins = booleanArrayOf(false, false),
            keepLatin = true,
            personalWords = personal,
        )

        // Leading chip is LITERAL
        assertEquals("docker", candidates[0].text)
        assertEquals(CandidateKind.LITERAL, candidates[0].kind)

        // No duplicate PERSONAL chip for "docker"
        assertEquals(1, candidates.count { it.text.equals("docker", ignoreCase = true) })
        assertTrue(candidates.none { it.kind == CandidateKind.PERSONAL })

        // Devanagari alternatives are LEXICAL (not TRANSLITERATION) so LITERAL stays Space-commit target
        assertTrue(candidates.none { it.kind == CandidateKind.TRANSLITERATION })
        assertEquals("डकर", candidates[1].text)
        assertEquals(CandidateKind.LEXICAL, candidates[1].kind)
    }

    @Test
    fun buildTlmCandidatesMarksTopDevanagariAsTransliterationWhenNotKeptLatin() {
        val candidates = CandidateEngine.buildTlmCandidates(
            buffer = "namaste",
            words = listOf("नमस्ते", "नमस्कार"),
            joins = booleanArrayOf(false, false),
            keepLatin = false,
            personalWords = emptyList(),
        )

        assertEquals(CandidateKind.LITERAL, candidates[0].kind)
        assertEquals("नमस्ते", candidates[1].text)
        assertEquals(CandidateKind.TRANSLITERATION, candidates[1].kind)
        assertEquals("नमस्कार", candidates[2].text)
        assertEquals(CandidateKind.LEXICAL, candidates[2].kind)
    }
}
