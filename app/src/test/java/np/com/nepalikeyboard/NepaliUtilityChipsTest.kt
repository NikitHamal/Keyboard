package np.com.nepalikeyboard

import java.time.LocalDate
import np.com.nepalikeyboard.engine.Candidate
import np.com.nepalikeyboard.engine.CandidateEngine
import np.com.nepalikeyboard.engine.CandidateKind
import np.com.nepalikeyboard.engine.utility.BikramSambatCalendar
import np.com.nepalikeyboard.engine.utility.NepaliLandConverter
import np.com.nepalikeyboard.engine.utility.NepaliLandConverter.LandUnit
import np.com.nepalikeyboard.engine.utility.NepaliNumberWords
import np.com.nepalikeyboard.engine.utility.UtilityEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NepaliUtilityChipsTest {

    // -----------------------------------------------------------------------
    // 1. Bikram Sambat calendar conversion
    // -----------------------------------------------------------------------

    @Test
    fun bikramSambatConvertsKnownAnchorsAndLeapYears() {
        // Epoch anchor: BS 2000-01-01 == AD 1943-04-14
        assertEquals(
            BikramSambatCalendar.BsDate(2000, 1, 1),
            BikramSambatCalendar.fromGregorian(LocalDate.of(1943, 4, 14)),
        )
        // Leap year 2020 (BS 2077-01-01 == AD 2020-04-13)
        assertEquals(
            BikramSambatCalendar.BsDate(2077, 1, 1),
            BikramSambatCalendar.fromGregorian(LocalDate.of(2020, 4, 13)),
        )
        // Day before BS 2077-01-01 is Chaitra 30, 2076
        assertEquals(
            BikramSambatCalendar.BsDate(2076, 12, 30),
            BikramSambatCalendar.fromGregorian(LocalDate.of(2020, 4, 12)),
        )
        // Leap year 2024 (BS 2081-01-01 == AD 2024-04-13)
        assertEquals(
            BikramSambatCalendar.BsDate(2081, 1, 1),
            BikramSambatCalendar.fromGregorian(LocalDate.of(2024, 4, 13)),
        )
        // Leap day AD 2024-02-29 -> Falgun 17, 2080 BS
        assertEquals(
            BikramSambatCalendar.BsDate(2080, 11, 17),
            BikramSambatCalendar.fromGregorian(LocalDate.of(2024, 2, 29)),
        )
        // BS 2082-01-01 == AD 2025-04-14
        assertEquals(
            BikramSambatCalendar.BsDate(2082, 1, 1),
            BikramSambatCalendar.fromGregorian(LocalDate.of(2025, 4, 14)),
        )
        // BS 2083-01-01 == AD 2026-04-14
        assertEquals(
            BikramSambatCalendar.BsDate(2083, 1, 1),
            BikramSambatCalendar.fromGregorian(LocalDate.of(2026, 4, 14)),
        )
        // Leap year 2028 (BS 2085-01-01 == AD 2028-04-13)
        assertEquals(
            BikramSambatCalendar.BsDate(2085, 1, 1),
            BikramSambatCalendar.fromGregorian(LocalDate.of(2028, 4, 13)),
        )
    }

    @Test
    fun bikramSambatHandlesMonthBoundariesIncluding32DayMonths() {
        // BS 2083 Ashadh (month 3) has 32 days:
        // Baisakh = 31 (Apr 14..May 14), Jestha = 31 (May 15..Jun 14), Ashadh 1 = Jun 15, Ashadh 32 = Jul 16
        assertEquals(32, BikramSambatCalendar.daysInMonth(2083, 3))
        assertEquals(
            BikramSambatCalendar.BsDate(2083, 3, 1),
            BikramSambatCalendar.fromGregorian(LocalDate.of(2026, 6, 15)),
        )
        assertEquals(
            BikramSambatCalendar.BsDate(2083, 3, 32),
            BikramSambatCalendar.fromGregorian(LocalDate.of(2026, 7, 16)),
        )
        assertEquals(
            BikramSambatCalendar.BsDate(2083, 4, 1),
            BikramSambatCalendar.fromGregorian(LocalDate.of(2026, 7, 17)),
        )
        // Out of range returns null
        assertNull(BikramSambatCalendar.fromGregorian(LocalDate.of(1943, 4, 13)))
        assertNull(BikramSambatCalendar.fromGregorian(LocalDate.of(2040, 1, 1)))
    }

    @Test
    fun dateTriggersWorkForRomanizedAndDevanagariAndRespectDigitSetting() {
        val fixedToday = { LocalDate.of(2026, 4, 14) } // BS 2083-01-01 (2083 वैशाख 1)

        val aajaAscii = UtilityEngine.match("aaja", leftContext = "", devanagariDigits = false, todayProvider = fixedToday)
        assertEquals(1, aajaAscii.size)
        assertEquals(CandidateKind.UTILITY, aajaAscii[0].kind)
        assertEquals("2083 वैशाख 1", aajaAscii[0].text)
        assertEquals(0, aajaAscii[0].replaceLeftChars)

        val mitiDevanagari = UtilityEngine.match("miti", leftContext = "aaja ko ", devanagariDigits = true, todayProvider = fixedToday)
        assertEquals(1, mitiDevanagari.size)
        assertEquals("२०८३ वैशाख १", mitiDevanagari[0].text)
        assertEquals(0, mitiDevanagari[0].replaceLeftChars)

        val bholi = UtilityEngine.match("bholi", leftContext = "", devanagariDigits = false, todayProvider = fixedToday)
        assertEquals("2083 वैशाख 2", bholi[0].text)

        val hijo = UtilityEngine.match("hijo", leftContext = "", devanagariDigits = false, todayProvider = fixedToday)
        assertEquals("2082 चैत 30", hijo[0].text)

        // Native Devanagari mode (non-composing: text sits in leftContext)
        val devTrigger = UtilityEngine.match("", leftContext = "नमस्ते आज", devanagariDigits = true, todayProvider = fixedToday)
        assertEquals(1, devTrigger.size)
        assertEquals("२०८३ वैशाख १", devTrigger[0].text)
        assertEquals("आज".length, devTrigger[0].replaceLeftChars)
    }

    // -----------------------------------------------------------------------
    // 2. Nepali rupee cheque words (lakh / crore / arab grouping)
    // -----------------------------------------------------------------------

    @Test
    fun nepaliNumberWordsFormatsLakhAndCroreGrouping() {
        assertEquals("Five Thousand Rupees Only", NepaliNumberWords.formatEnglishCheque(5_000))
        assertEquals("पाँच हजार रुपैयाँ मात्र", NepaliNumberWords.formatNepaliCheque(5_000))

        assertEquals(
            "One Lakh Twenty Five Thousand Rupees Only",
            NepaliNumberWords.formatEnglishCheque(125_000),
        )
        assertEquals(
            "एक लाख पच्चीस हजार रुपैयाँ मात्र",
            NepaliNumberWords.formatNepaliCheque(125_000),
        )

        assertEquals(
            "One Crore Two Lakh Three Thousand Four Hundred Five Rupees Only",
            NepaliNumberWords.formatEnglishCheque(1_02_03_405),
        )
        assertEquals(
            "एक करोड दुई लाख तीन हजार चार सय पाँच रुपैयाँ मात्र",
            NepaliNumberWords.formatNepaliCheque(1_02_03_405),
        )

        assertEquals("One Rupee Only", NepaliNumberWords.formatEnglishCheque(1))
        assertEquals("Zero Rupees Only", NepaliNumberWords.formatEnglishCheque(0))
        assertEquals(
            "Five Thousand Rupees and Fifty Paisa Only",
            NepaliNumberWords.formatEnglishCheque(5_000, 50),
        )
        assertEquals(
            "पाँच हजार रुपैयाँ पचास पैसा मात्र",
            NepaliNumberWords.formatNepaliCheque(5_000, 50),
        )
    }

    @Test
    fun currencyTriggersMatchRsNprAndDevanagariRuWithExactSpans() {
        // Non-composing digit input after "rs "
        val rs5000 = UtilityEngine.match("", leftContext = "pay rs 5000", devanagariDigits = false)
        assertEquals(2, rs5000.size)
        assertEquals(CandidateKind.UTILITY, rs5000[0].kind)
        assertEquals("Five Thousand Rupees Only", rs5000[0].text)
        assertEquals("पाँच हजार रुपैयाँ मात्र", rs5000[1].text)
        assertEquals("rs 5000".length, rs5000[0].replaceLeftChars)

        // NPR with lakh amount and commas
        val npr = UtilityEngine.match("", leftContext = "npr 1,25,000", devanagariDigits = false)
        assertEquals("One Lakh Twenty Five Thousand Rupees Only", npr[0].text)
        assertEquals("npr 1,25,000".length, npr[0].replaceLeftChars)

        // Devanagari currency prefix + Devanagari digits -> Nepali cheque words first
        val ru = UtilityEngine.match("", leftContext = "जम्मा रु. ५०००", devanagariDigits = true)
        assertEquals(2, ru.size)
        assertEquals("पाँच हजार रुपैयाँ मात्र", ru[0].text)
        assertEquals("Five Thousand Rupees Only", ru[1].text)
        assertEquals("रु. ५०००".length, ru[0].replaceLeftChars)

        // Word-boundary guard: "cars 5000" must NOT trigger
        val falsePositive = UtilityEngine.match("", leftContext = "cars 5000", devanagariDigits = false)
        assertTrue(falsePositive.isEmpty())

        // Trailing space after trigger suppresses chip
        val afterSpace = UtilityEngine.match("", leftContext = "rs 5000 ", devanagariDigits = false)
        assertTrue(afterSpace.isEmpty())
    }

    // -----------------------------------------------------------------------
    // 3. Nepali land unit conversions
    // -----------------------------------------------------------------------

    @Test
    fun landUnitMathMatchesOfficialSurveyConstants() {
        val ropani = NepaliLandConverter.convert(1.0, LandUnit.ROPANI)
        assertNotNull(ropani)
        assertEquals("5,476 sq ft", ropani!!.formatSqFt(devanagariDigits = false))
        assertEquals("508.74 sq m", ropani.formatSqM(devanagariDigits = false))

        val fourAana = NepaliLandConverter.convert(4.0, LandUnit.AANA)
        assertNotNull(fourAana)
        assertEquals("1,369 sq ft", fourAana!!.formatSqFt(devanagariDigits = false))
        assertEquals("१,३६९ sq ft", fourAana.formatSqFt(devanagariDigits = true))
        assertEquals("127.18 sq m", fourAana.formatSqM(devanagariDigits = false))

        val onePaisa = NepaliLandConverter.convert(1.0, LandUnit.PAISA)
        assertEquals("85.56 sq ft", onePaisa!!.formatSqFt(devanagariDigits = false))

        val oneDaam = NepaliLandConverter.convert(1.0, LandUnit.DAAM)
        assertEquals("21.39 sq ft", oneDaam!!.formatSqFt(devanagariDigits = false))

        val oneBigha = NepaliLandConverter.convert(1.0, LandUnit.BIGHA)
        assertEquals("72,900 sq ft", oneBigha!!.formatSqFt(devanagariDigits = false))
        assertEquals("6,772.63 sq m", oneBigha.formatSqM(devanagariDigits = false))

        val oneKattha = NepaliLandConverter.convert(1.0, LandUnit.KATTHA)
        assertEquals("3,645 sq ft", oneKattha!!.formatSqFt(devanagariDigits = false))

        val oneDhur = NepaliLandConverter.convert(1.0, LandUnit.DHUR)
        assertEquals("182.25 sq ft", oneDhur!!.formatSqFt(devanagariDigits = false))

        // Invalid inputs
        assertNull(NepaliLandConverter.convert(0.0, LandUnit.AANA))
        assertNull(NepaliLandConverter.convert(-2.0, LandUnit.ROPANI))
    }

    @Test
    fun landTriggersComputeCorrectReplaceLeftCharsInComposingAndNonComposingModes() {
        // Romanized mode: "4 " in leftContext, "aana" in composing buffer
        val composing = UtilityEngine.match(buffer = "aana", leftContext = "malai 4 ", devanagariDigits = false)
        assertEquals(2, composing.size)
        assertEquals("1,369 sq ft", composing[0].text)
        assertEquals("127.18 sq m", composing[1].text)
        assertEquals("4 ".length, composing[0].replaceLeftChars)

        // Native Devanagari mode: "४ आना" in leftContext, empty buffer
        val devanagari = UtilityEngine.match(buffer = "", leftContext = "जग्गा ४ आना", devanagariDigits = true)
        assertEquals(2, devanagari.size)
        assertEquals("१,३६९ sq ft", devanagari[0].text)
        assertEquals("४ आना".length, devanagari[0].replaceLeftChars)

        // Non-boundary guard: "x4 aana" must not match
        val invalid = UtilityEngine.match(buffer = "aana", leftContext = "x4 ", devanagariDigits = false)
        assertTrue(invalid.isEmpty())
    }

    // -----------------------------------------------------------------------
    // 4. CandidateEngine ordering & latency
    // -----------------------------------------------------------------------

    @Test
    fun mergeUtilityCandidatesKeepsLiteralAndTransliterationFirst() {
        val base = listOf(
            Candidate(text = "aaja", kind = CandidateKind.LITERAL, score = Int.MAX_VALUE),
            Candidate(text = "आज", hint = "aaja", kind = CandidateKind.TRANSLITERATION, score = 10_000),
            Candidate(text = "आजा", kind = CandidateKind.LEXICAL, score = 9_000),
        )
        val utilities = UtilityEngine.match(
            buffer = "aaja",
            leftContext = "",
            devanagariDigits = false,
            todayProvider = { LocalDate.of(2026, 4, 14) },
        )
        val merged = CandidateEngine.mergeUtilityCandidates(base, utilities)

        assertEquals(CandidateKind.LITERAL, merged[0].kind)
        assertEquals("aaja", merged[0].text)
        assertEquals(CandidateKind.TRANSLITERATION, merged[1].kind)
        assertEquals("आज", merged[1].text)
        assertEquals(CandidateKind.UTILITY, merged[2].kind)
        assertEquals("2083 वैशाख 1", merged[2].text)
        assertEquals(CandidateKind.LEXICAL, merged[3].kind)
        assertEquals("आजा", merged[3].text)
    }

    @Test
    fun utilityMatchingLatencyStaysWellUnderOneMillisecondPerKeystroke() {
        val fixedToday = { LocalDate.of(2026, 12, 21) }
        val samples = listOf(
            "" to "namaste ",
            "aaja" to "mero ",
            "" to "pay rs 125000",
            "aana" to "4 ",
            "nepal" to "hamro ",
            "" to "जग्गा २ कठ्ठा",
        )
        // Warmup
        repeat(200) { i ->
            val (buf, ctx) = samples[i % samples.size]
            UtilityEngine.match(buf, ctx, devanagariDigits = (i % 2 == 0), todayProvider = fixedToday)
        }
        val iterations = 5_000
        val startNs = System.nanoTime()
        repeat(iterations) { i ->
            val (buf, ctx) = samples[i % samples.size]
            UtilityEngine.match(buf, ctx, devanagariDigits = (i % 2 == 0), todayProvider = fixedToday)
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        val avgMs = elapsedMs / iterations
        assertTrue("Expected < 1.0 ms avg latency, got $avgMs ms", avgMs < 1.0)
    }
}
