package np.com.nepalikeyboard.engine.utility

/**
 * Offline Nepali rupee cheque-word formatter supporting South Asian
 * (thousand / lakh / crore / arab) grouping in both English and Devanagari.
 */
object NepaliNumberWords {

    /** Upper limit: 99 arab 99 crore 99 lakh 99 thousand 999. */
    const val MAX_RUPEES: Long = 99_99_99_99_999L

    private val EN_ONES = arrayOf(
        "Zero", "One", "Two", "Three", "Four", "Five", "Six", "Seven", "Eight", "Nine",
        "Ten", "Eleven", "Twelve", "Thirteen", "Fourteen", "Fifteen", "Sixteen", "Seventeen", "Eighteen", "Nineteen",
    )

    private val EN_TENS = arrayOf(
        "", "", "Twenty", "Thirty", "Forty", "Fifty", "Sixty", "Seventy", "Eighty", "Ninety",
    )

    private val NE_NUMBERS = arrayOf(
        "शून्य", "एक", "दुई", "तीन", "चार", "पाँच", "छ", "सात", "आठ", "नौ",
        "दश", "एघार", "बाह्र", "तेह्र", "चौध", "पन्ध्र", "सोह्र", "सत्र", "अठार", "उन्नाइस",
        "बीस", "एक्काइस", "बाइस", "तेइस", "चौबिस", "पच्चीस", "छब्बीस", "सत्ताइस", "अठ्ठाइस", "उन्तीस",
        "तीस", "एकतीस", "बत्तीस", "तेत्तीस", "चौंतीस", "पैंतीस", "छत्तीस", "सैंतीस", "अठतीस", "उन्चालीस",
        "चालीस", "एकचालीस", "बयालीस", "त्रिचालीस", "चवालीस", "पैंतालीस", "छयालीस", "सतचालीस", "अठचालीस", "उन्पचास",
        "पचास", "एकाउन्न", "बाउन्न", "त्रिपन्न", "चौवन्न", "पचपन्न", "छपन्न", "सन्ताउन्न", "अन्ठाउन्न", "उन्साठी",
        "साठी", "एकसट्ठी", "बैसट्ठी", "त्रिसट्ठी", "चौंसट्ठी", "पैंसट्ठी", "छैसट्ठी", "सतसट्ठी", "अठसट्ठी", "उन्सत्तरी",
        "सत्तरी", "एकहत्तर", "बहत्तर", "त्रिहत्तर", "चौहत्तर", "पचहत्तर", "छयहत्तर", "सतहत्तर", "अठहत्तर", "उनासी",
        "असी", "एकासी", "बयासी", "त्रियासी", "चौरासी", "पचासी", "छयासी", "सतासी", "अठासी", "उनान्नब्बे",
        "नब्बे", "एकान्नब्बे", "बयान्नब्बे", "त्रियान्नब्बे", "चौरान्नब्बे", "पन्चान्नब्बे", "छयान्नब्बे", "सन्तान्नब्बे", "अन्ठान्नब्बे", "उनान्सय",
    )

    /** Formats a whole number (0..[MAX_RUPEES]) in English with Lakh/Crore/Arab grouping. */
    fun toEnglishWords(value: Long): String? {
        if (value < 0L || value > MAX_RUPEES) return null
        if (value == 0L) return EN_ONES[0]

        val out = StringBuilder(64)
        val arab = ((value / 1_000_000_000L) % 100L).toInt()
        val crore = ((value / 10_000_000L) % 100L).toInt()
        val lakh = ((value / 100_000L) % 100L).toInt()
        val thousand = ((value / 1_000L) % 100L).toInt()
        val hundred = ((value / 100L) % 10L).toInt()
        val remainder = (value % 100L).toInt()

        if (arab > 0) appendEnglishPart(out, arab, "Arab")
        if (crore > 0) appendEnglishPart(out, crore, "Crore")
        if (lakh > 0) appendEnglishPart(out, lakh, "Lakh")
        if (thousand > 0) appendEnglishPart(out, thousand, "Thousand")
        if (hundred > 0) {
            if (out.isNotEmpty()) out.append(' ')
            out.append(EN_ONES[hundred]).append(" Hundred")
        }
        if (remainder > 0) {
            if (out.isNotEmpty()) out.append(' ')
            appendEnglishBelow100(out, remainder)
        }
        return out.toString()
    }

    /** Formats a whole number (0..[MAX_RUPEES]) in Nepali Devanagari with लाख/करोड/अर्ब grouping. */
    fun toNepaliWords(value: Long): String? {
        if (value < 0L || value > MAX_RUPEES) return null
        if (value == 0L) return NE_NUMBERS[0]

        val out = StringBuilder(64)
        val arab = ((value / 1_000_000_000L) % 100L).toInt()
        val crore = ((value / 10_000_000L) % 100L).toInt()
        val lakh = ((value / 100_000L) % 100L).toInt()
        val thousand = ((value / 1_000L) % 100L).toInt()
        val hundred = ((value / 100L) % 10L).toInt()
        val remainder = (value % 100L).toInt()

        if (arab > 0) appendNepaliPart(out, arab, "अर्ब")
        if (crore > 0) appendNepaliPart(out, crore, "करोड")
        if (lakh > 0) appendNepaliPart(out, lakh, "लाख")
        if (thousand > 0) appendNepaliPart(out, thousand, "हजार")
        if (hundred > 0) appendNepaliPart(out, hundred, "सय")
        if (remainder > 0) {
            if (out.isNotEmpty()) out.append(' ')
            out.append(NE_NUMBERS[remainder])
        }
        return out.toString()
    }

    /** Formats a cheque phrase in English, e.g. `Five Thousand Rupees Only`. */
    fun formatEnglishCheque(rupees: Long, paisa: Int = 0): String? {
        if (rupees < 0L || rupees > MAX_RUPEES || paisa !in 0..99) return null
        if (rupees == 0L && paisa == 0) return "Zero Rupees Only"
        val out = StringBuilder(80)
        if (rupees > 0L) {
            val words = toEnglishWords(rupees) ?: return null
            out.append(words).append(if (rupees == 1L) " Rupee" else " Rupees")
        }
        if (paisa > 0) {
            if (out.isNotEmpty()) out.append(" and ")
            appendEnglishBelow100(out, paisa)
            out.append(" Paisa")
        }
        out.append(" Only")
        return out.toString()
    }

    /** Formats a cheque phrase in Nepali Devanagari, e.g. `पाँच हजार रुपैयाँ मात्र`. */
    fun formatNepaliCheque(rupees: Long, paisa: Int = 0): String? {
        if (rupees < 0L || rupees > MAX_RUPEES || paisa !in 0..99) return null
        if (rupees == 0L && paisa == 0) return "शून्य रुपैयाँ मात्र"
        val out = StringBuilder(80)
        if (rupees > 0L) {
            val words = toNepaliWords(rupees) ?: return null
            out.append(words).append(" रुपैयाँ")
        }
        if (paisa > 0) {
            if (out.isNotEmpty()) out.append(' ')
            out.append(NE_NUMBERS[paisa]).append(" पैसा")
        }
        out.append(" मात्र")
        return out.toString()
    }

    private fun appendEnglishPart(out: StringBuilder, n: Int, unit: String) {
        if (out.isNotEmpty()) out.append(' ')
        appendEnglishBelow100(out, n)
        out.append(' ').append(unit)
    }

    private fun appendEnglishBelow100(out: StringBuilder, n: Int) {
        if (n < 20) {
            out.append(EN_ONES[n])
        } else {
            out.append(EN_TENS[n / 10])
            val rem = n % 10
            if (rem > 0) out.append(' ').append(EN_ONES[rem])
        }
    }

    private fun appendNepaliPart(out: StringBuilder, n: Int, unit: String) {
        if (out.isNotEmpty()) out.append(' ')
        out.append(NE_NUMBERS[n]).append(' ').append(unit)
    }
}
