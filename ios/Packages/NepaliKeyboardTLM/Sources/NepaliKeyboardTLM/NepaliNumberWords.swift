import Foundation

/// Offline Nepali rupee cheque-word formatter supporting South Asian
/// (thousand / lakh / crore / arab) grouping in both English and Devanagari.
public enum NepaliNumberWords {
    /// Upper limit: 99 arab 99 crore 99 lakh 99 thousand 999.
    public static let maxRupees: Int64 = 99_99_99_99_999

    private static let enOnes: [String] = [
        "Zero", "One", "Two", "Three", "Four", "Five", "Six", "Seven", "Eight", "Nine",
        "Ten", "Eleven", "Twelve", "Thirteen", "Fourteen", "Fifteen", "Sixteen", "Seventeen", "Eighteen", "Nineteen",
    ]

    private static let enTens: [String] = [
        "", "", "Twenty", "Thirty", "Forty", "Fifty", "Sixty", "Seventy", "Eighty", "Ninety",
    ]

    private static let neNumbers: [String] = [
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
    ]

    /// Formats a whole number (`0...maxRupees`) in English with Lakh/Crore/Arab grouping.
    public static func toEnglishWords(_ value: Int64) -> String? {
        guard value >= 0, value <= maxRupees else { return nil }
        if value == 0 { return enOnes[0] }

        var out = ""
        out.reserveCapacity(64)
        let arab = Int((value / 1_000_000_000) % 100)
        let crore = Int((value / 10_000_000) % 100)
        let lakh = Int((value / 100_000) % 100)
        let thousand = Int((value / 1_000) % 100)
        let hundred = Int((value / 100) % 10)
        let remainder = Int(value % 100)

        if arab > 0 { appendEnglishPart(&out, arab, "Arab") }
        if crore > 0 { appendEnglishPart(&out, crore, "Crore") }
        if lakh > 0 { appendEnglishPart(&out, lakh, "Lakh") }
        if thousand > 0 { appendEnglishPart(&out, thousand, "Thousand") }
        if hundred > 0 {
            if !out.isEmpty { out.append(" ") }
            out.append(enOnes[hundred])
            out.append(" Hundred")
        }
        if remainder > 0 {
            if !out.isEmpty { out.append(" ") }
            appendEnglishBelow100(&out, remainder)
        }
        return out
    }

    /// Formats a whole number (`0...maxRupees`) in Nepali Devanagari with लाख/करोड/अर्ब grouping.
    public static func toNepaliWords(_ value: Int64) -> String? {
        guard value >= 0, value <= maxRupees else { return nil }
        if value == 0 { return neNumbers[0] }

        var out = ""
        out.reserveCapacity(64)
        let arab = Int((value / 1_000_000_000) % 100)
        let crore = Int((value / 10_000_000) % 100)
        let lakh = Int((value / 100_000) % 100)
        let thousand = Int((value / 1_000) % 100)
        let hundred = Int((value / 100) % 10)
        let remainder = Int(value % 100)

        if arab > 0 { appendNepaliPart(&out, arab, "अर्ब") }
        if crore > 0 { appendNepaliPart(&out, crore, "करोड") }
        if lakh > 0 { appendNepaliPart(&out, lakh, "लाख") }
        if thousand > 0 { appendNepaliPart(&out, thousand, "हजार") }
        if hundred > 0 { appendNepaliPart(&out, hundred, "सय") }
        if remainder > 0 {
            if !out.isEmpty { out.append(" ") }
            out.append(neNumbers[remainder])
        }
        return out
    }

    /// Formats a cheque phrase in English, e.g. `Five Thousand Rupees Only`.
    public static func formatEnglishCheque(rupees: Int64, paisa: Int = 0) -> String? {
        guard rupees >= 0, rupees <= maxRupees, paisa >= 0, paisa <= 99 else { return nil }
        if rupees == 0 && paisa == 0 { return "Zero Rupees Only" }
        var out = ""
        out.reserveCapacity(80)
        if rupees > 0 {
            guard let words = toEnglishWords(rupees) else { return nil }
            out.append(words)
            out.append(rupees == 1 ? " Rupee" : " Rupees")
        }
        if paisa > 0 {
            if !out.isEmpty { out.append(" and ") }
            appendEnglishBelow100(&out, paisa)
            out.append(" Paisa")
        }
        out.append(" Only")
        return out
    }

    /// Formats a cheque phrase in Nepali Devanagari, e.g. `पाँच हजार रुपैयाँ मात्र`.
    public static func formatNepaliCheque(rupees: Int64, paisa: Int = 0) -> String? {
        guard rupees >= 0, rupees <= maxRupees, paisa >= 0, paisa <= 99 else { return nil }
        if rupees == 0 && paisa == 0 { return "शून्य रुपैयाँ मात्र" }
        var out = ""
        out.reserveCapacity(80)
        if rupees > 0 {
            guard let words = toNepaliWords(rupees) else { return nil }
            out.append(words)
            out.append(" रुपैयाँ")
        }
        if paisa > 0 {
            if !out.isEmpty { out.append(" ") }
            out.append(neNumbers[paisa])
            out.append(" पैसा")
        }
        out.append(" मात्र")
        return out
    }

    private static func appendEnglishPart(_ out: inout String, _ n: Int, _ unit: String) {
        if !out.isEmpty { out.append(" ") }
        appendEnglishBelow100(&out, n)
        out.append(" ")
        out.append(unit)
    }

    private static func appendEnglishBelow100(_ out: inout String, _ n: Int) {
        if n < 20 {
            out.append(enOnes[n])
        } else {
            out.append(enTens[n / 10])
            let rem = n % 10
            if rem > 0 {
                out.append(" ")
                out.append(enOnes[rem])
            }
        }
    }

    private static func appendNepaliPart(_ out: inout String, _ n: Int, _ unit: String) {
        if !out.isEmpty { out.append(" ") }
        out.append(neNumbers[n])
        out.append(" ")
        out.append(unit)
    }
}
