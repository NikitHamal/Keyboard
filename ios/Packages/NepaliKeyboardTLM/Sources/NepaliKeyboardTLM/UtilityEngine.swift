import Foundation

/// Matches everyday Nepali utility triggers from the active buffer and left context
/// and produces utility `CandidateChip` items with exact scalar replacement spans.
///
/// All matching is offline, allocation-light, and completes well under 1 ms.
public enum UtilityEngine {
    private static let maxLookback = 48
    private static let posixLocale = Locale(identifier: "en_US_POSIX")
    public static let defaultMaxMergedChips = 7

    /// Evaluates the current input (`leftContext` immediately followed by composing `buffer`)
    /// and returns zero or more utility `CandidateChip`s.
    public static func match(
        buffer: String,
        leftContext: String,
        devanagariDigits: Bool,
        todayProvider: () -> GregorianDate = { GregorianDate.today() }
    ) -> [CandidateChip] {
        let leftScalarsAll = Array(leftContext.unicodeScalars)
        let tailLeftScalars: [UnicodeScalar]
        if leftScalarsAll.count > maxLookback {
            tailLeftScalars = Array(leftScalarsAll.suffix(maxLookback))
        } else {
            tailLeftScalars = leftScalarsAll
        }
        let leftLen = tailLeftScalars.count
        let combined: [UnicodeScalar]
        if buffer.isEmpty {
            combined = tailLeftScalars
        } else {
            var tmp = tailLeftScalars
            tmp.append(contentsOf: buffer.unicodeScalars)
            combined = tmp
        }
        guard let lastScalar = combined.last else { return [] }
        // Do not fire after trailing whitespace — the user already finished the token.
        if lastScalar.properties.isWhitespace { return [] }

        // 1. Bikram Sambat date triggers (single word at the tail).
        if let chips = matchDateTrigger(
            combined: combined,
            leftLen: leftLen,
            devanagariDigits: devanagariDigits,
            todayProvider: todayProvider
        ) {
            return chips
        }

        // 2. Nepali rupee cheque-word triggers (e.g. "rs 5000", "npr 125000", "रु ५०००").
        if let chips = matchCurrencyTrigger(combined: combined, leftLen: leftLen) {
            return chips
        }

        // 3. Nepali land unit conversion triggers (e.g. "4 aana", "1 ropani", "२ कठ्ठा").
        if let chips = matchLandTrigger(
            combined: combined,
            leftLen: leftLen,
            devanagariDigits: devanagariDigits
        ) {
            return chips
        }

        return []
    }

    /// Inserts `utilities` right after the primary transliteration/literal picks without
    /// duplicating existing candidates or exceeding `maxChips`.
    public static func mergeUtilityChips(
        base: [CandidateChip],
        utilities: [CandidateChip],
        maxChips: Int = defaultMaxMergedChips
    ) -> [CandidateChip] {
        guard !utilities.isEmpty else { return base }
        guard maxChips > 0 else { return [] }

        let insertAt: Int
        if base.count >= 2 && base[0].isLiteral && base[1].isPrimaryPick {
            insertAt = 2
        } else if !base.isEmpty && (base[0].isLiteral || base[0].isPrimaryPick) {
            insertAt = 1
        } else {
            insertAt = 0
        }

        var merged: [CandidateChip] = []
        merged.reserveCapacity(min(base.count + utilities.count, maxChips))
        var seen: Set<String> = []
        seen.reserveCapacity(maxChips * 2)

        for i in 0..<insertAt {
            guard merged.count < maxChips else { break }
            let chip = base[i]
            if seen.insert(chip.text).inserted {
                merged.append(chip)
            }
        }
        for utility in utilities {
            guard merged.count < maxChips else { break }
            if seen.insert(utility.text).inserted {
                merged.append(utility)
            }
        }
        for i in insertAt..<base.count {
            guard merged.count < maxChips else { break }
            let chip = base[i]
            if seen.insert(chip.text).inserted {
                merged.append(chip)
            }
        }
        return merged
    }

    // MARK: - Trigger Matchers

    private static func matchDateTrigger(
        combined: [UnicodeScalar],
        leftLen: Int,
        devanagariDigits: Bool,
        todayProvider: () -> GregorianDate
    ) -> [CandidateChip]? {
        let tokenStart = wordStartBefore(combined, end: combined.count)
        guard tokenStart < combined.count else { return nil }
        let token = stringFrom(combined, start: tokenStart, end: combined.count)
        let dayOffset: Int
        switch token.lowercased(with: posixLocale) {
        case "aaja", "aja", "miti", "आज", "मिति":
            dayOffset = 0
        case "bholi", "भोलि":
            dayOffset = 1
        case "hijo", "हिजो":
            dayOffset = -1
        default:
            return nil
        }
        let targetDate = todayProvider().addingDays(dayOffset)
        guard let bs = BikramSambatCalendar.fromGregorian(targetDate) else { return nil }
        let replaceLeft = max(0, leftLen - tokenStart)
        let formatted = bs.formatNe(devanagariDigits: devanagariDigits)
        return [
            CandidateChip(
                text: formatted,
                isLiteral: false,
                isPrimaryPick: false,
                joinPrev: false,
                isUtility: true,
                replaceLeftScalars: replaceLeft
            ),
        ]
    }

    private static func matchCurrencyTrigger(
        combined: [UnicodeScalar],
        leftLen: Int
    ) -> [CandidateChip]? {
        // Walk backwards over the numeric amount (ASCII or Devanagari digits, commas, optional decimal).
        var numStart = combined.count
        var hasDigit = false
        var dotCount = 0
        while numStart > 0 {
            let s = combined[numStart - 1]
            if isAsciiOrDevanagariDigit(s) {
                hasDigit = true
                numStart -= 1
            } else if s.value == 0x2C { // ','
                numStart -= 1
            } else if s.value == 0x2E { // '.'
                dotCount += 1
                if dotCount > 1 { return nil }
                numStart -= 1
            } else {
                break
            }
        }
        guard hasDigit, numStart < combined.count else { return nil }
        let rawNumber = stringFrom(combined, start: numStart, end: combined.count)
        if rawNumber.hasPrefix(".") || rawNumber.hasSuffix(".") { return nil }

        // Skip optional spaces between currency prefix and number.
        var prefixEnd = numStart
        while prefixEnd > 0 && combined[prefixEnd - 1].value == 0x20 {
            prefixEnd -= 1
        }
        guard prefixEnd > 0 else { return nil }

        // Optional trailing period on prefix (e.g. "rs.", "रु.").
        var prefixTokenEnd = prefixEnd
        if combined[prefixTokenEnd - 1].value == 0x2E {
            prefixTokenEnd -= 1
        }
        guard prefixTokenEnd > 0 else { return nil }

        let prefixStart = wordStartBefore(combined, end: prefixTokenEnd)
        guard prefixStart < prefixTokenEnd else { return nil }
        let prefix = stringFrom(combined, start: prefixStart, end: prefixTokenEnd)
        let isDevanagariPrefix: Bool
        switch prefix.lowercased(with: posixLocale) {
        case "rs", "npr":
            isDevanagariPrefix = false
        case "रु":
            isDevanagariPrefix = true
        default:
            return nil
        }

        guard let (rupees, paisa) = parseRupeesAndPaisa(rawNumber) else { return nil }
        guard let enCheque = NepaliNumberWords.formatEnglishCheque(rupees: rupees, paisa: paisa),
              let neCheque = NepaliNumberWords.formatNepaliCheque(rupees: rupees, paisa: paisa) else {
            return nil
        }
        let replaceLeft = max(0, leftLen - prefixStart)
        let primary = isDevanagariPrefix ? neCheque : enCheque
        let secondary = isDevanagariPrefix ? enCheque : neCheque

        return [
            CandidateChip(
                text: primary,
                isLiteral: false,
                isPrimaryPick: false,
                joinPrev: false,
                isUtility: true,
                replaceLeftScalars: replaceLeft
            ),
            CandidateChip(
                text: secondary,
                isLiteral: false,
                isPrimaryPick: false,
                joinPrev: false,
                isUtility: true,
                replaceLeftScalars: replaceLeft
            ),
        ]
    }

    private static func matchLandTrigger(
        combined: [UnicodeScalar],
        leftLen: Int,
        devanagariDigits: Bool
    ) -> [CandidateChip]? {
        // Walk backwards over the unit letters (Latin or Devanagari letters/marks, excluding digits).
        var unitStart = combined.count
        while unitStart > 0 && isUnitLetter(combined[unitStart - 1]) {
            unitStart -= 1
        }
        guard unitStart < combined.count else { return nil }
        let unitToken = stringFrom(combined, start: unitStart, end: combined.count)
        guard let unit = NepaliLandConverter.parseUnit(unitToken) else { return nil }

        // Skip optional spaces between number and unit.
        var numEnd = unitStart
        while numEnd > 0 && combined[numEnd - 1].value == 0x20 {
            numEnd -= 1
        }
        guard numEnd > 0 else { return nil }

        // Walk backwards over the numeric value (ASCII or Devanagari digits, optional single decimal point).
        var numStart = numEnd
        var hasDigit = false
        var dotCount = 0
        while numStart > 0 {
            let s = combined[numStart - 1]
            if isAsciiOrDevanagariDigit(s) {
                hasDigit = true
                numStart -= 1
            } else if s.value == 0x2E { // '.'
                dotCount += 1
                if dotCount > 1 { return nil }
                numStart -= 1
            } else {
                break
            }
        }
        guard hasDigit else { return nil }
        // Require a word boundary before the number (so "x4 aana" does not trigger).
        if numStart > 0 && isWordScalar(combined[numStart - 1]) { return nil }

        let rawNum = digitsToAscii(stringFrom(combined, start: numStart, end: numEnd))
        if rawNum.hasPrefix(".") || rawNum.hasSuffix(".") { return nil }
        guard let amount = Double(rawNum),
              let conversion = NepaliLandConverter.convert(amount: amount, unit: unit) else {
            return nil
        }
        let replaceLeft = max(0, leftLen - numStart)
        let sqFtText = conversion.formatSqFt(devanagariDigits: devanagariDigits)
        let sqMText = conversion.formatSqM(devanagariDigits: devanagariDigits)

        return [
            CandidateChip(
                text: sqFtText,
                isLiteral: false,
                isPrimaryPick: false,
                joinPrev: false,
                isUtility: true,
                replaceLeftScalars: replaceLeft
            ),
            CandidateChip(
                text: sqMText,
                isLiteral: false,
                isPrimaryPick: false,
                joinPrev: false,
                isUtility: true,
                replaceLeftScalars: replaceLeft
            ),
        ]
    }

    // MARK: - Parsing & Devanagari Helpers

    private static func parseRupeesAndPaisa(_ raw: String) -> (Int64, Int)? {
        let ascii = digitsToAscii(raw).replacingOccurrences(of: ",", with: "")
        guard let dotIndex = ascii.firstIndex(of: ".") else {
            guard let rupees = Int64(ascii), rupees >= 0, rupees <= NepaliNumberWords.maxRupees else {
                return nil
            }
            return (rupees, 0)
        }
        let intPart = String(ascii[..<dotIndex])
        let fracPart = String(ascii[ascii.index(after: dotIndex)...])
        guard !intPart.isEmpty, !fracPart.isEmpty, fracPart.count <= 2 else { return nil }
        guard let rupees = Int64(intPart), rupees >= 0, rupees <= NepaliNumberWords.maxRupees else {
            return nil
        }
        guard let rawFrac = Int(fracPart), rawFrac >= 0 else { return nil }
        let paisa = fracPart.count == 1 ? rawFrac * 10 : rawFrac
        guard paisa >= 0, paisa <= 99 else { return nil }
        return (rupees, paisa)
    }

    private static func wordStartBefore(_ scalars: [UnicodeScalar], end: Int) -> Int {
        var i = end
        while i > 0 && isWordScalar(scalars[i - 1]) {
            i -= 1
        }
        return i
    }

    private static func stringFrom(_ scalars: [UnicodeScalar], start: Int, end: Int) -> String {
        var view = String.UnicodeScalarView()
        view.reserveCapacity(end - start)
        for idx in start..<end {
            view.append(scalars[idx])
        }
        return String(view)
    }

    /// Rewrites ASCII digits `0`–`9` in `text` as Devanagari `०`–`९`.
    public static func digitsToDevanagari(_ text: String) -> String {
        var needsWork = false
        for s in text.unicodeScalars {
            if s.value >= 0x30 && s.value <= 0x39 {
                needsWork = true
                break
            }
        }
        guard needsWork else { return text }
        var out = String.UnicodeScalarView()
        out.reserveCapacity(text.unicodeScalars.count)
        for s in text.unicodeScalars {
            if s.value >= 0x30 && s.value <= 0x39,
               let mapped = UnicodeScalar(0x0966 + (s.value - 0x30)) {
                out.append(mapped)
            } else {
                out.append(s)
            }
        }
        return String(out)
    }

    /// Rewrites Devanagari digits `०`–`९` in `text` as ASCII `0`–`9`.
    public static func digitsToAscii(_ text: String) -> String {
        var needsWork = false
        for s in text.unicodeScalars {
            if isDevanagariDigit(s) {
                needsWork = true
                break
            }
        }
        guard needsWork else { return text }
        var out = String.UnicodeScalarView()
        out.reserveCapacity(text.unicodeScalars.count)
        for s in text.unicodeScalars {
            if isDevanagariDigit(s),
               let mapped = UnicodeScalar(0x30 + (s.value - 0x0966)) {
                out.append(mapped)
            } else {
                out.append(s)
            }
        }
        return String(out)
    }

    private static func isDevanagariBlock(_ s: UnicodeScalar) -> Bool {
        s.value >= 0x0900 && s.value <= 0x097F
    }

    private static func isDevanagariExtended(_ s: UnicodeScalar) -> Bool {
        (s.value >= 0xA8E0 && s.value <= 0xA8FF) || (s.value >= 0x1CD0 && s.value <= 0x1CFF)
    }

    private static func isDevanagariDigit(_ s: UnicodeScalar) -> Bool {
        s.value >= 0x0966 && s.value <= 0x096F
    }

    private static func isDevanagariDanda(_ s: UnicodeScalar) -> Bool {
        s.value == 0x0964 || s.value == 0x0965
    }

    private static func isAsciiDigit(_ s: UnicodeScalar) -> Bool {
        s.value >= 0x30 && s.value <= 0x39
    }

    private static func isAsciiOrDevanagariDigit(_ s: UnicodeScalar) -> Bool {
        isAsciiDigit(s) || isDevanagariDigit(s)
    }

    private static func isAsciiLetter(_ s: UnicodeScalar) -> Bool {
        (s.value >= 0x61 && s.value <= 0x7A) || (s.value >= 0x41 && s.value <= 0x5A)
    }

    private static func isWordScalar(_ s: UnicodeScalar) -> Bool {
        isDevanagariBlock(s) || isDevanagariExtended(s)
            || isAsciiLetter(s) || isAsciiDigit(s)
            || s.value == 0x5F || s.value == 0x27 || s.value == 0x2019
    }

    private static func isUnitLetter(_ s: UnicodeScalar) -> Bool {
        isAsciiLetter(s) || (isDevanagariBlock(s) && !isDevanagariDigit(s) && !isDevanagariDanda(s))
    }
}
