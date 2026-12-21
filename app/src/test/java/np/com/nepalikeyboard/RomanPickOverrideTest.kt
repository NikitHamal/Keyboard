package np.com.nepalikeyboard

import kotlinx.coroutines.runBlocking
import np.com.nepalikeyboard.data.LearningRepository
import np.com.nepalikeyboard.data.PersonalWord
import np.com.nepalikeyboard.engine.Candidate
import np.com.nepalikeyboard.engine.CandidateEngine
import np.com.nepalikeyboard.engine.CandidateKind
import np.com.nepalikeyboard.ime.KeyboardController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RomanPickOverrideTest {

    @Test
    fun learningRepositoryPersistsRomanOverridesThroughFlushAndRestore() = runBlocking {
        var storedJson: String? = null
        var now = 1_000L

        val writer = LearningRepository(
            context = null,
            clock = { now },
            writePayloadJson = { storedJson = it },
        )

        assertEquals(1, writer.recordRomanPick("sathi", "साथी"))
        now += 100L
        assertEquals(1, writer.recordRomanPick("Nikita", "निकिता"))
        assertEquals("साथी", writer.preferredRomanOverride("sathi"))
        assertEquals("निकिता", writer.preferredRomanOverride("nikita"))

        writer.flush()
        assertTrue(!storedJson.isNullOrBlank())

        val restored = LearningRepository(
            context = null,
            readPayloadJson = { storedJson },
        )
        restored.restore()

        assertEquals("साथी", restored.preferredRomanOverride("sathi"))
        assertEquals("साथी", restored.preferredRomanOverride("SATHI"))
        assertEquals("निकिता", restored.preferredRomanOverride("nikita"))
    }

    @Test
    fun learningRepositorySwitchesOverrideWithinTwoTaps() {
        var now = 1_000L
        val repo = LearningRepository(context = null, clock = { now })

        // Establish a strong prior preference (10 taps) for candidate A.
        repeat(10) {
            now += 10L
            repo.recordRomanPick("sharma", "शर्मा")
        }
        assertEquals("शर्मा", repo.preferredRomanOverride("sharma"))

        // 1st tap on candidate B: established preference resists a single accidental tap.
        now += 10L
        repo.recordRomanPick("sharma", "सर्मा")
        assertEquals("शर्मा", repo.preferredRomanOverride("sharma"))

        // 2nd tap on candidate B: overtakes the older override via recency + capped competitor count.
        now += 10L
        repo.recordRomanPick("sharma", "सर्मा")
        assertEquals("सर्मा", repo.preferredRomanOverride("sharma"))
    }

    @Test
    fun learningRepositoryEnforcesSizeCapAndClearsOverrides() {
        var now = 1_000L
        val repo = LearningRepository(
            context = null,
            clock = { now },
            maxRomanOverrideKeys = 4,
        )

        // Populate 5 distinct keys to trigger pruning above cap (4).
        val keys = listOf("alpha", "bravo", "charlie", "delta", "echo")
        val words = listOf("अल्फा", "ब्राभो", "चार्ली", "डेल्टा", "इको")
        for (i in keys.indices) {
            now += 10L
            // Give later keys more hits so pruning retains the strongest & newest keys.
            repeat(i + 1) {
                now += 1L
                repo.recordRomanPick(keys[i], words[i])
            }
        }

        assertTrue(repo.romanOverrideKeyCount() <= 4)
        assertEquals("इको", repo.preferredRomanOverride("echo"))

        repo.clearLearning()
        assertEquals(0, repo.romanOverrideKeyCount())
        assertNull(repo.preferredRomanOverride("echo"))
        assertNull(repo.preferredRomanOverride("delta"))
    }

    @Test
    fun learningRepositoryRejectsSingleCharPureDigitsAndLiteralInputs() {
        val repo = LearningRepository(context = null)

        assertEquals(0, repo.recordRomanPick("a", "अ"))
        assertNull(repo.preferredRomanOverride("a"))

        assertEquals(0, repo.recordRomanPick("123", "१२३"))
        assertNull(repo.preferredRomanOverride("123"))

        assertEquals(0, repo.recordRomanPick("sathi", "123"))
        assertNull(repo.preferredRomanOverride("sathi"))

        assertEquals(0, repo.recordRomanPick("docker", "docker"))
        assertNull(repo.preferredRomanOverride("docker"))

        // Two-character roman key with single-character Devanagari word (e.g. "ma" -> "म") is valid.
        assertEquals(1, repo.recordRomanPick("ma", "म"))
        assertEquals("म", repo.preferredRomanOverride("ma"))
    }

    @Test
    fun legacyLearningPayloadWithoutRomanOverridesDeserializesCleanly() = runBlocking {
        val legacyJson = """
            {
              "version": 1,
              "words": [
                {"word": "नेपाल", "roman": "nepal", "hits": 5, "createdAt": 12345, "personal": true},
                {"word": "नमस्ते", "hits": 7, "personal": false}
              ],
              "bigrams": [
                {"first": "मेरो", "second": "नेपाल", "count": 4}
              ],
              "latinWords": ["docker"]
            }
        """.trimIndent()

        val repo = LearningRepository(
            context = null,
            readPayloadJson = { legacyJson },
        )
        repo.restore()

        assertTrue(repo.isPersonal("नेपाल"))
        assertEquals(5, repo.hitCount("नेपाल"))
        assertEquals(7, repo.hitCount("नमस्ते"))
        assertEquals(4, repo.bigramScore("मेरो", "नेपाल"))
        assertTrue(repo.keepsLatin("docker"))
        assertNull(repo.preferredRomanOverride("nepal"))
    }

    @Test
    fun buildTlmCandidatesPromotesCandidate3ToSlot1WithJoinPrevAndDemotesSlot0() {
        val repo = LearningRepository(context = null)
        repo.recordRomanPick("ko", "को")

        val candidates = CandidateEngine.buildTlmCandidates(
            buffer = "ko",
            words = listOf("क", "खो", "को", "ग"),
            joins = booleanArrayOf(false, false, true, false),
            keepLatin = false,
            personalWords = emptyList(),
            preferredOverride = repo.preferredRomanOverride("ko"),
        )

        // Index 0 remains literal chip.
        assertEquals("ko", candidates[0].text)
        assertEquals(CandidateKind.LITERAL, candidates[0].kind)

        // Index 1 is promoted candidate 3 with TRANSLITERATION, roman hint, and preserved joinPrev.
        assertEquals("को", candidates[1].text)
        assertEquals(CandidateKind.TRANSLITERATION, candidates[1].kind)
        assertEquals("ko", candidates[1].hint)
        assertTrue(candidates[1].joinPrev)

        // Displaced TinyLM slot-0 candidate is demoted to LEXICAL at index 2.
        assertEquals("क", candidates[2].text)
        assertEquals(CandidateKind.LEXICAL, candidates[2].kind)
        assertNull(candidates[2].hint)

        // No duplicate of the promoted candidate.
        assertEquals(1, candidates.count { it.text == "को" })
    }

    @Test
    fun buildTlmCandidatesPromotesPersonalWordAbsentFromTinyLmOutput() {
        val repo = LearningRepository(context = null)
        repo.addPersonalWord("निकित", "nikit")
        repo.recordRomanPick("nikit", "निकित")

        val candidates = CandidateEngine.buildTlmCandidates(
            buffer = "nikit",
            words = listOf("निकट", "निश्चित"),
            joins = booleanArrayOf(false, false),
            keepLatin = false,
            personalWords = repo.personalState.value,
            preferredOverride = repo.preferredRomanOverride("nikit"),
        )

        assertEquals("nikit", candidates[0].text)
        assertEquals(CandidateKind.LITERAL, candidates[0].kind)

        assertEquals("निकित", candidates[1].text)
        assertEquals(CandidateKind.TRANSLITERATION, candidates[1].kind)
        assertEquals("nikit", candidates[1].hint)
        assertFalse(candidates[1].joinPrev)

        assertEquals("निकट", candidates[2].text)
        assertEquals(CandidateKind.LEXICAL, candidates[2].kind)
        assertEquals(1, candidates.count { it.text == "निकित" })
    }

    @Test
    fun buildTlmCandidatesKeepsLatinUnchangedEvenWhenOverrideExists() {
        val repo = LearningRepository(context = null)
        repo.recordRomanPick("docker", "डकर")

        val candidates = CandidateEngine.buildTlmCandidates(
            buffer = "docker",
            words = listOf("डकर", "डोकर"),
            joins = booleanArrayOf(false, false),
            keepLatin = true,
            personalWords = emptyList(),
            preferredOverride = repo.preferredRomanOverride("docker"),
        )

        assertEquals("docker", candidates[0].text)
        assertEquals(CandidateKind.LITERAL, candidates[0].kind)
        assertTrue(candidates.none { it.kind == CandidateKind.TRANSLITERATION })
        assertEquals("डकर", candidates[1].text)
        assertEquals(CandidateKind.LEXICAL, candidates[1].kind)
    }

    @Test
    fun controllerSpacebarCommitsPromotedCandidateAndSensitiveFieldsNeverRecord() {
        val repo = LearningRepository(context = null)
        val candidate3 = Candidate(
            text = "सर्मा",
            kind = CandidateKind.LEXICAL,
            score = 9_998,
            joinPrev = true,
        )

        // Sensitive field must never record an override.
        assertFalse(
            KeyboardController.recordExplicitRomanSelection(
                learning = repo,
                roman = "sharma",
                candidate = candidate3,
                sensitive = true,
            ),
        )
        assertNull(repo.preferredRomanOverride("sharma"))

        // Non-sensitive explicit selection records the override.
        assertTrue(
            KeyboardController.recordExplicitRomanSelection(
                learning = repo,
                roman = "sharma",
                candidate = candidate3,
                sensitive = false,
            ),
        )
        assertEquals("सर्मा", repo.preferredRomanOverride("sharma"))

        // Next typing of the buffer promotes candidate 3 to index 1.
        val published = CandidateEngine.buildTlmCandidates(
            buffer = "sharma",
            words = listOf("शर्मा", "शर्म", "सर्मा"),
            joins = booleanArrayOf(false, false, true),
            keepLatin = false,
            personalWords = emptyList(),
            preferredOverride = repo.preferredRomanOverride("sharma"),
        )

        // Spacebar commit via tlmBest selects the promoted slot-1 candidate with joinPrev preserved.
        val spaceCommit = KeyboardController.selectTlmBestCandidate(
            roman = "sharma",
            sensitive = false,
            keepLatin = false,
            publishedCandidates = published,
        )
        assertEquals("सर्मा", spaceCommit?.text)
        assertEquals(CandidateKind.TRANSLITERATION, spaceCommit?.kind)
        assertEquals(true, spaceCommit?.joinPrev)

        // Sensitive field never uses tlmBest.
        assertNull(
            KeyboardController.selectTlmBestCandidate(
                roman = "sharma",
                sensitive = true,
                keepLatin = false,
                publishedCandidates = published,
            ),
        )
    }
}
