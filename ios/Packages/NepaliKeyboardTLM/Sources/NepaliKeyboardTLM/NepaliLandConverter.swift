import Foundation

/// Offline Nepali land area converter supporting Hilly (Ropani/Aana/Paisa/Daam)
/// and Terai (Bigha/Kattha/Dhur) measurement systems.
public enum NepaliLandConverter {
    /// Exact international foot squared: 0.3048^2 = 0.09290304 sq m per sq ft.
    public static let sqMPerSqFt: Double = 0.09290304

    public static let maxInputValue: Double = 1_000_000.0

    private static let posixLocale = Locale(identifier: "en_US_POSIX")

    public enum LandUnit: Equatable, Hashable, CaseIterable, Sendable {
        case ropani
        case aana
        case paisa
        case daam
        case bigha
        case kattha
        case dhur

        public var sqFt: Double {
            switch self {
            case .ropani: return 5476.0
            case .aana: return 342.25
            case .paisa: return 85.5625
            case .daam: return 21.390625
            case .bigha: return 72900.0
            case .kattha: return 3645.0
            case .dhur: return 182.25
            }
        }
    }

    public struct Conversion: Equatable, Sendable {
        public let sqFt: Double
        public let sqM: Double

        public init(sqFt: Double, sqM: Double) {
            self.sqFt = sqFt
            self.sqM = sqM
        }

        public func formatSqFt(devanagariDigits: Bool) -> String {
            let formatted = "\(NepaliLandConverter.formatNumber(sqFt)) sq ft"
            return devanagariDigits ? UtilityEngine.digitsToDevanagari(formatted) : formatted
        }

        public func formatSqM(devanagariDigits: Bool) -> String {
            let formatted = "\(NepaliLandConverter.formatNumber(sqM)) sq m"
            return devanagariDigits ? UtilityEngine.digitsToDevanagari(formatted) : formatted
        }
    }

    /// Resolves a Romanized or Devanagari unit token to a `LandUnit`, or `nil` if unknown.
    public static func parseUnit(_ token: String) -> LandUnit? {
        switch token.lowercased(with: posixLocale) {
        case "ropani", "रोपनी": return .ropani
        case "aana", "ana", "आना": return .aana
        case "paisa", "पैसा": return .paisa
        case "daam", "dam", "दाम": return .daam
        case "bigha", "बिघा", "बिगाहा": return .bigha
        case "kattha", "katha", "कठ्ठा": return .kattha
        case "dhur", "धुर": return .dhur
        default: return nil
        }
    }

    /// Converts `amount` of `unit` into square feet and square meters, or `nil` if out of bounds.
    public static func convert(amount: Double, unit: LandUnit) -> Conversion? {
        guard amount.isFinite, amount > 0.0, amount <= maxInputValue else { return nil }
        let sqFt = amount * unit.sqFt
        let sqM = sqFt * sqMPerSqFt
        return Conversion(sqFt: sqFt, sqM: sqM)
    }

    /// Formats a positive measurement with commas and up to 2 decimal places, dropping trailing zeros.
    internal static func formatNumber(_ value: Double) -> String {
        let scaled = Int64((value * 100.0).rounded(.toNearestOrAwayFromZero))
        let whole = scaled / 100
        let frac = Int(abs(scaled) % 100)
        let wholeStr = formatWithCommas(whole)
        if frac == 0 {
            return wholeStr
        } else if frac % 10 == 0 {
            return "\(wholeStr).\(frac / 10)"
        } else if frac < 10 {
            return "\(wholeStr).0\(frac)"
        } else {
            return "\(wholeStr).\(frac)"
        }
    }

    private static func formatWithCommas(_ value: Int64) -> String {
        let digits = Array(String(value))
        if digits.count <= 3 { return String(digits) }
        var out = ""
        out.reserveCapacity(digits.count + digits.count / 3)
        let firstGroup = digits.count % 3
        var i = 0
        if firstGroup > 0 {
            out.append(contentsOf: digits[0..<firstGroup])
            i = firstGroup
        }
        while i < digits.count {
            if !out.isEmpty { out.append(",") }
            out.append(contentsOf: digits[i..<(i + 3)])
            i += 3
        }
        return out
    }
}
