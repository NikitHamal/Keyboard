package np.com.nepalikeyboard.engine.utility

import java.time.LocalDate
import np.com.nepalikeyboard.engine.Candidate
import np.com.nepalikeyboard.engine.CandidateKind
import np.com.nepalikeyboard.engine.unicode.Devanagari

/**
 * Matches everyday Nepali utility triggers from the active buffer and left context
 * and produces [CandidateKind.UTILITY] chips with exact replacement spans.
 *
 * All matching is offline, allocation-light, and completes well under 1 ms.
 */
object UtilityEngine {

    private const val UTILITY_SCORE_BASE = 5_000
    private const val MAX_LOOKBACK = 48

    /**
     * Evaluates the current input ([leftContext] immediately followed by composing [buffer])
     * and returns zero or more [CandidateKind.UTILITY] chips.
     */
    fun match(
        buffer: String,
        leftContext: String,
        devanagariDigits: Boolean,
        todayProvider: () -> LocalDate = { LocalDate.now() },
    ): List<Candidate> {
        val tailLeft = if (leftContext.length > MAX_LOOKBACK) {
            leftContext.substring(leftContext.length - MAX_LOOKBACK)
        } else {
            leftContext
        }
        val combined = if (buffer.isEmpty()) tailLeft else tailLeft + buffer
        if (combined.isEmpty()) return emptyList()
        // Do not fire after trailing whitespace — the user already finished the token.
        if (combined[combined.length - 1].isWhitespace()) return emptyList()

        // 1. Bikram Sambat date triggers (single word at the tail).
        matchDateTrigger(combined, tailLeft.length, devanagariDigits, todayProvider)?.let { return it }

        // 2. Nepali rupee cheque-word triggers (e.g. "rs 5000", "npr 125000", "रु ५०००").
        matchCurrencyTrigger(combined, tailLeft.length)?.let { return it }

        // 3. Nepali land unit conversion triggers (e.g. "4 aana", "1 ropani", "२ कठ्ठा").
        matchLandTrigger(combined, tailLeft.length, devanagariDigits)?.let { return it }

        return emptyList()
    }

    private fun matchDateTrigger(
        combined: String,
        leftLen: Int,
        devanagariDigits: Boolean,
        todayProvider: () -> LocalDate,
    ): List<Candidate>? {
        val tokenStart = wordStartBefore(combined, combined.length)
        if (tokenStart >= combined.length) return null
        val token = combined.substring(tokenStart)
        val dayOffset = when (token.lowercase()) {
            "aaja", "aja", "miti", "आज", "मिति" -> 0L
            "bholi", "भोलि" -> 1L
            "hijo", "हिजो" -> -1L
            else -> return null
        }
        val targetDate = todayProvider().plusDays(dayOffset)
        val bs = BikramSambatCalendar.fromGregorian(targetDate) ?: return null
        val replaceLeft = (leftLen - tokenStart).coerceAtLeast(0)
        val formatted = bs.formatNe(devanagariDigits)
        return listOf(
            Candidate(
                text = formatted,
                display = formatted,
                kind = CandidateKind.UTILITY,
                score = UTILITY_SCORE_BASE,
                replaceLeftChars = replaceLeft,
            ),
        )
    }

    private fun matchCurrencyTrigger(
        combined: String,
        leftLen: Int,
    ): List<Candidate>? {
        // Walk backwards over the numeric amount (ASCII or Devanagari digits, commas, optional decimal).
        var numStart = combined.length
        var hasDigit = false
        var dotCount = 0
        while (numStart > 0) {
            val c = combined[numStart - 1]
            when {
                isAsciiOrDevanagariDigit(c) -> {
                    hasDigit = true
                    numStart--
                }
                c == ',' -> numStart--
                c == '.' -> {
                    dotCount++
                    if (dotCount > 1) return null
                    numStart--
                }
                else -> break
            }
        }
        if (!hasDigit || numStart == combined.length) return null
        val rawNumber = combined.substring(numStart)
        if (rawNumber.startsWith('.') || rawNumber.endsWith('.')) return null

        // Skip optional whitespace between currency prefix and number.
        var prefixEnd = numStart
        while (prefixEnd > 0 && combined[prefixEnd - 1] == ' ') prefixEnd--
        if (prefixEnd == 0) return null

        // Optional trailing period on prefix (e.g. "rs.", "रु.").
        var prefixTokenEnd = prefixEnd
        if (combined[prefixTokenEnd - 1] == '.') prefixTokenEnd--
        if (prefixTokenEnd == 0) return null

        val prefixStart = wordStartBefore(combined, prefixTokenEnd)
        if (prefixStart >= prefixTokenEnd) return null
        val prefix = combined.substring(prefixStart, prefixTokenEnd)
        val isDevanagariPrefix = when (prefix.lowercase()) {
            "rs", "npr" -> false
            "रु" -> true
            else -> return null
        }

        val parsed = parseRupeesAndPaisa(rawNumber) ?: return null
        val (rupees, paisa) = parsed
        val enCheque = NepaliNumberWords.formatEnglishCheque(rupees, paisa) ?: return null
        val neCheque = NepaliNumberWords.formatNepaliCheque(rupees, paisa) ?: return null
        val replaceLeft = (leftLen - prefixStart).coerceAtLeast(0)

        val primary = if (isDevanagariPrefix) neCheque else enCheque
        val secondary = if (isDevanagariPrefix) enCheque else neCheque
        return listOf(
            Candidate(
                text = primary,
                display = primary,
                kind = CandidateKind.UTILITY,
                score = UTILITY_SCORE_BASE,
                replaceLeftChars = replaceLeft,
            ),
            Candidate(
                text = secondary,
                display = secondary,
                kind = CandidateKind.UTILITY,
                score = UTILITY_SCORE_BASE - 1,
                replaceLeftChars = replaceLeft,
            ),
        )
    }

    private fun matchLandTrigger(
        combined: String,
        leftLen: Int,
        devanagariDigits: Boolean,
    ): List<Candidate>? {
        // Walk backwards over the unit letters (Latin or Devanagari letters/marks, excluding digits).
        var unitStart = combined.length
        while (unitStart > 0 && isUnitLetter(combined[unitStart - 1])) unitStart--
        if (unitStart == combined.length) return null
        val unitToken = combined.substring(unitStart)
        val unit = NepaliLandConverter.parseUnit(unitToken) ?: return null

        // Skip optional spaces between number and unit.
        var numEnd = unitStart
        while (numEnd > 0 && combined[numEnd - 1] == ' ') numEnd--
        if (numEnd == 0) return null

        // Walk backwards over the numeric value (ASCII or Devanagari digits, optional single decimal point).
        var numStart = numEnd
        var hasDigit = false
        var dotCount = 0
        while (numStart > 0) {
            val c = combined[numStart - 1]
            when {
                isAsciiOrDevanagariDigit(c) -> {
                    hasDigit = true
                    numStart--
                }
                c == '.' -> {
                    dotCount++
                    if (dotCount > 1) return null
                    numStart--
                }
                else -> break
            }
        }
        if (!hasDigit) return null
        // Require a word boundary before the number (so "x4 aana" does not trigger).
        if (numStart > 0 && Devanagari.isWordChar(combined[numStart - 1])) return null

        val rawNum = Devanagari.digitsToAscii(combined.substring(numStart, numEnd))
        if (rawNum.startsWith('.') || rawNum.endsWith('.')) return null
        val amount = rawNum.toDoubleOrNull() ?: return null
        val conversion = NepaliLandConverter.convert(amount, unit) ?: return null
        val replaceLeft = (leftLen - numStart).coerceAtLeast(0)

        val sqFtText = conversion.formatSqFt(devanagariDigits)
        val sqMText = conversion.formatSqM(devanagariDigits)
        return listOf(
            Candidate(
                text = sqFtText,
                display = sqFtText,
                kind = CandidateKind.UTILITY,
                score = UTILITY_SCORE_BASE,
                replaceLeftChars = replaceLeft,
            ),
            Candidate(
                text = sqMText,
                display = sqMText,
                kind = CandidateKind.UTILITY,
                score = UTILITY_SCORE_BASE - 1,
                replaceLeftChars = replaceLeft,
            ),
        )
    }

    private fun parseRupeesAndPaisa(raw: String): Pair<Long, Int>? {
        val ascii = Devanagari.digitsToAscii(raw).replace(",", "")
        val dotIndex = ascii.indexOf('.')
        return if (dotIndex < 0) {
            val rupees = ascii.toLongOrNull() ?: return null
            if (rupees > NepaliNumberWords.MAX_RUPEES) return null
            rupees to 0
        } else {
            val intPart = ascii.substring(0, dotIndex)
            val fracPart = ascii.substring(dotIndex + 1)
            if (intPart.isEmpty() || fracPart.isEmpty() || fracPart.length > 2) return null
            val rupees = intPart.toLongOrNull() ?: return null
            if (rupees > NepaliNumberWords.MAX_RUPEES) return null
            val paisa = if (fracPart.length == 1) {
                (fracPart.toIntOrNull() ?: return null) * 10
            } else {
                fracPart.toIntOrNull() ?: return null
            }
            rupees to paisa
        }
    }

    private fun wordStartBefore(text: String, end: Int): Int {
        var i = end
        while (i > 0 && Devanagari.isWordChar(text[i - 1])) i--
        return i
    }

    private fun isAsciiOrDevanagariDigit(c: Char): Boolean =
        c in '0'..'9' || Devanagari.isDigit(c)

    private fun isUnitLetter(c: Char): Boolean =
        (c in 'a'..'z') || (c in 'A'..'Z') ||
            (Devanagari.isDevanagariBlock(c) && !Devanagari.isDigit(c) && !Devanagari.isDanda(c))
}
