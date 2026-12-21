package np.com.nepalikeyboard.engine.utility

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong
import np.com.nepalikeyboard.engine.unicode.Devanagari

/**
 * Offline Nepali land area converter supporting Hilly (Ropani/Aana/Paisa/Daam)
 * and Terai (Bigha/Kattha/Dhur) measurement systems.
 */
object NepaliLandConverter {

    /** Exact international foot squared: 0.3048^2 = 0.09290304 sq m per sq ft. */
    const val SQ_M_PER_SQ_FT: Double = 0.09290304

    const val MAX_INPUT_VALUE: Double = 1_000_000.0

    enum class LandUnit(val sqFt: Double) {
        ROPANI(5476.0),
        AANA(342.25),
        PAISA(85.5625),
        DAAM(21.390625),
        BIGHA(72900.0),
        KATTHA(3645.0),
        DHUR(182.25),
    }

    data class Conversion(
        val sqFt: Double,
        val sqM: Double,
    ) {
        fun formatSqFt(devanagariDigits: Boolean): String {
            val formatted = "${formatNumber(sqFt)} sq ft"
            return if (devanagariDigits) Devanagari.digitsToDevanagari(formatted) else formatted
        }

        fun formatSqM(devanagariDigits: Boolean): String {
            val formatted = "${formatNumber(sqM)} sq m"
            return if (devanagariDigits) Devanagari.digitsToDevanagari(formatted) else formatted
        }
    }

    /** Resolves a Romanized or Devanagari unit token to a [LandUnit], or null if unknown. */
    fun parseUnit(token: String): LandUnit? = when (token.lowercase(Locale.US)) {
        "ropani", "रोपनी" -> LandUnit.ROPANI
        "aana", "ana", "आना" -> LandUnit.AANA
        "paisa", "पैसा" -> LandUnit.PAISA
        "daam", "dam", "दाम" -> LandUnit.DAAM
        "bigha", "बिघा", "बिगाहा" -> LandUnit.BIGHA
        "kattha", "katha", "कठ्ठा" -> LandUnit.KATTHA
        "dhur", "धुर" -> LandUnit.DHUR
        else -> null
    }

    /** Converts [amount] of [unit] into square feet and square meters, or null if out of bounds. */
    fun convert(amount: Double, unit: LandUnit): Conversion? {
        if (!amount.isFinite() || amount <= 0.0 || amount > MAX_INPUT_VALUE) return null
        val sqFt = amount * unit.sqFt
        val sqM = sqFt * SQ_M_PER_SQ_FT
        return Conversion(sqFt = sqFt, sqM = sqM)
    }

    /** Formats a positive measurement with commas and up to 2 decimal places, dropping trailing zeros. */
    internal fun formatNumber(value: Double): String {
        val scaled = (value * 100.0).roundToLong()
        val whole = scaled / 100L
        val frac = (abs(scaled) % 100L).toInt()
        val wholeStr = formatWithCommas(whole)
        return when {
            frac == 0 -> wholeStr
            frac % 10 == 0 -> "$wholeStr.${frac / 10}"
            frac < 10 -> "$wholeStr.0$frac"
            else -> "$wholeStr.$frac"
        }
    }

    private fun formatWithCommas(value: Long): String {
        val digits = value.toString()
        if (digits.length <= 3) return digits
        val out = StringBuilder(digits.length + digits.length / 3)
        val firstGroup = digits.length % 3
        var i = 0
        if (firstGroup > 0) {
            out.append(digits, 0, firstGroup)
            i = firstGroup
        }
        while (i < digits.length) {
            if (out.isNotEmpty()) out.append(',')
            out.append(digits, i, i + 3)
            i += 3
        }
        return out.toString()
    }
}
