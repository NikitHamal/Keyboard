import Foundation

/// A calendar-agnostic proleptic Gregorian date `(year, month, day)`.
public struct GregorianDate: Equatable, Hashable, Sendable {
    public let year: Int
    public let month: Int // 1...12
    public let day: Int   // 1...31

    public init(year: Int, month: Int, day: Int) {
        self.year = year
        self.month = month
        self.day = day
    }

    /// Returns today's Gregorian date in the given time zone (defaults to `.current`).
    public static func today(timeZone: TimeZone = .current) -> GregorianDate {
        from(Date(), timeZone: timeZone)
    }

    /// Extracts the Gregorian `(year, month, day)` from a `Date` in the given time zone.
    public static func from(_ date: Date, timeZone: TimeZone = .current) -> GregorianDate {
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = timeZone
        let comps = cal.dateComponents([.year, .month, .day], from: date)
        return GregorianDate(
            year: comps.year ?? 1970,
            month: comps.month ?? 1,
            day: comps.day ?? 1
        )
    }

    /// Returns a new `GregorianDate` offset by `days` (positive or negative) using exact civil-day math.
    public func addingDays(_ days: Int) -> GregorianDate {
        GregorianDate.fromDaysSinceEpoch(daysSinceEpoch() + Int64(days))
    }

    /// Days since 1970-01-01 (Howard Hinnant's proleptic Gregorian algorithm).
    internal func daysSinceEpoch() -> Int64 {
        let y = Int64(year) - (month <= 2 ? 1 : 0)
        let era = (y >= 0 ? y : y - 399) / 400
        let yoe = y - era * 400 // [0, 399]
        let m = Int64(month)
        let d = Int64(day)
        let doy = (153 * (m + (m > 2 ? -3 : 9)) + 2) / 5 + d - 1 // [0, 365]
        let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy // [0, 146096]
        return era * 146097 + doe - 719468
    }

    /// Converts days since 1970-01-01 back to `(year, month, day)`.
    internal static func fromDaysSinceEpoch(_ z: Int64) -> GregorianDate {
        let shifted = z + 719468
        let era = (shifted >= 0 ? shifted : shifted - 146096) / 146097
        let doe = shifted - era * 146097 // [0, 146096]
        let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365 // [0, 399]
        let y = yoe + era * 400
        let doy = doe - (365 * yoe + yoe / 4 - yoe / 100) // [0, 365]
        let mp = (5 * doy + 2) / 153 // [0, 11]
        let d = doy - (153 * mp + 2) / 5 + 1 // [1, 31]
        let m = mp + (mp < 10 ? 3 : -9) // [1, 12]
        let finalYear = y + (m <= 2 ? 1 : 0)
        return GregorianDate(year: Int(finalYear), month: Int(m), day: Int(d))
    }
}

/// Offline Bikram Sambat (BS) calendar converter using an embedded month-length
/// table covering BS 2000–2090 (Gregorian 1943-04-14 to 2034-04-13).
///
/// Pure Swift, zero network or system-calendar permissions, O(years) lookup
/// taking only a few microseconds.
public enum BikramSambatCalendar {
    public struct BsDate: Equatable, Hashable, Sendable {
        public let year: Int
        public let month: Int // 1...12 (1 = Baisakh, 12 = Chaitra)
        public let day: Int   // 1...32

        public init(year: Int, month: Int, day: Int) {
            self.year = year
            self.month = month
            self.day = day
        }

        public var monthNameNe: String {
            BikramSambatCalendar.monthNamesNe[month - 1]
        }

        public var monthNameEn: String {
            BikramSambatCalendar.monthNamesEn[month - 1]
        }

        /// Formats as e.g. `2083 पुस 6` or `२०८३ पुस ६` depending on `devanagariDigits`.
        public func formatNe(devanagariDigits: Bool) -> String {
            let raw = "\(year) \(monthNameNe) \(day)"
            return devanagariDigits ? UtilityEngine.digitsToDevanagari(raw) : raw
        }

        /// Formats as ISO-style `YYYY-MM-DD`, localized when `devanagariDigits` is true.
        public func formatNumeric(devanagariDigits: Bool) -> String {
            let mm = month < 10 ? "0\(month)" : "\(month)"
            let dd = day < 10 ? "0\(day)" : "\(day)"
            let raw = "\(year)-\(mm)-\(dd)"
            return devanagariDigits ? UtilityEngine.digitsToDevanagari(raw) : raw
        }
    }

    public static let minBsYear: Int = 2000
    public static let maxBsYear: Int = 2090

    /// Anchor: BS 2000-01-01 (Baisakh 1, 2000) == AD 1943-04-14.
    private static let epochAdDays: Int64 = GregorianDate(year: 1943, month: 4, day: 14).daysSinceEpoch()

    public static let monthNamesNe: [String] = [
        "वैशाख", "जेठ", "असार", "साउन", "भदौ", "असोज",
        "कात्तिक", "मंसिर", "पुस", "माघ", "फागुन", "चैत",
    ]

    public static let monthNamesEn: [String] = [
        "Baisakh", "Jestha", "Ashadh", "Shrawan", "Bhadra", "Ashwin",
        "Kartik", "Mangsir", "Poush", "Magh", "Falgun", "Chaitra",
    ]

    /// Month lengths (Baisakh..Chaitra) for BS 2000...2090.
    /// Index `year - minBsYear` gives the 12 month lengths for that BS year.
    private static let monthDays: [[Int]] = [
        [30, 32, 31, 32, 31, 30, 30, 30, 29, 30, 29, 31], // 2000
        [31, 31, 32, 31, 31, 31, 30, 29, 30, 29, 30, 30], // 2001
        [31, 31, 32, 32, 31, 30, 30, 29, 30, 29, 30, 30], // 2002
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 29, 30, 31], // 2003
        [30, 32, 31, 32, 31, 30, 30, 30, 29, 30, 29, 31], // 2004
        [31, 31, 32, 31, 31, 31, 30, 29, 30, 29, 30, 30], // 2005
        [31, 31, 32, 32, 31, 30, 30, 29, 30, 29, 30, 30], // 2006
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 29, 30, 31], // 2007
        [31, 31, 31, 32, 31, 31, 29, 30, 30, 29, 29, 31], // 2008
        [31, 31, 32, 31, 31, 31, 30, 29, 30, 29, 30, 30], // 2009
        [31, 31, 32, 32, 31, 30, 30, 29, 30, 29, 30, 30], // 2010
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 29, 30, 31], // 2011
        [31, 31, 31, 32, 31, 31, 29, 30, 30, 29, 30, 30], // 2012
        [31, 31, 32, 31, 31, 31, 30, 29, 30, 29, 30, 30], // 2013
        [31, 31, 32, 32, 31, 30, 30, 29, 30, 29, 30, 30], // 2014
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 29, 30, 31], // 2015
        [31, 31, 31, 32, 31, 31, 29, 30, 30, 29, 30, 30], // 2016
        [31, 31, 32, 31, 31, 31, 30, 29, 30, 29, 30, 30], // 2017
        [31, 32, 31, 32, 31, 30, 30, 29, 30, 29, 30, 30], // 2018
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 30, 29, 31], // 2019
        [31, 31, 31, 32, 31, 31, 30, 29, 30, 29, 30, 30], // 2020
        [31, 31, 32, 31, 31, 31, 30, 29, 30, 29, 30, 30], // 2021
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 29, 30, 30], // 2022
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 30, 29, 31], // 2023
        [31, 31, 31, 32, 31, 31, 30, 29, 30, 29, 30, 30], // 2024
        [31, 31, 32, 31, 31, 31, 30, 29, 30, 29, 30, 30], // 2025
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 29, 30, 31], // 2026
        [30, 32, 31, 32, 31, 30, 30, 30, 29, 30, 29, 31], // 2027
        [31, 31, 32, 31, 31, 31, 30, 29, 30, 29, 30, 30], // 2028
        [31, 31, 32, 31, 32, 30, 30, 29, 30, 29, 30, 30], // 2029
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 29, 30, 31], // 2030
        [30, 32, 31, 32, 31, 30, 30, 30, 29, 30, 29, 31], // 2031
        [31, 31, 32, 31, 31, 31, 30, 29, 30, 29, 30, 30], // 2032
        [31, 31, 32, 32, 31, 30, 30, 29, 30, 29, 30, 30], // 2033
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 29, 30, 31], // 2034
        [30, 32, 31, 32, 31, 31, 29, 30, 30, 29, 29, 31], // 2035
        [31, 31, 32, 31, 31, 31, 30, 29, 30, 29, 30, 30], // 2036
        [31, 31, 32, 32, 31, 30, 30, 29, 30, 29, 30, 30], // 2037
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 29, 30, 31], // 2038
        [31, 31, 31, 32, 31, 31, 29, 30, 30, 29, 30, 30], // 2039
        [31, 31, 32, 31, 31, 31, 30, 29, 30, 29, 30, 30], // 2040
        [31, 31, 32, 32, 31, 30, 30, 29, 30, 29, 30, 30], // 2041
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 29, 30, 31], // 2042
        [31, 31, 31, 32, 31, 31, 29, 30, 30, 29, 30, 30], // 2043
        [31, 31, 32, 31, 31, 31, 30, 29, 30, 29, 30, 30], // 2044
        [31, 32, 31, 32, 31, 30, 30, 29, 30, 29, 30, 30], // 2045
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 29, 30, 31], // 2046
        [31, 31, 31, 32, 31, 31, 30, 29, 30, 29, 30, 30], // 2047
        [31, 31, 32, 31, 31, 31, 30, 29, 30, 29, 30, 30], // 2048
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 29, 30, 30], // 2049
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 30, 29, 31], // 2050
        [31, 31, 31, 32, 31, 31, 30, 29, 30, 29, 30, 30], // 2051
        [31, 31, 32, 31, 31, 31, 30, 29, 30, 29, 30, 30], // 2052
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 29, 30, 30], // 2053
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 30, 29, 31], // 2054
        [31, 31, 32, 31, 31, 31, 30, 29, 30, 29, 30, 30], // 2055
        [31, 31, 32, 31, 32, 30, 30, 29, 30, 29, 30, 30], // 2056
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 29, 30, 31], // 2057
        [30, 32, 31, 32, 31, 30, 30, 30, 29, 30, 29, 31], // 2058
        [31, 31, 32, 31, 31, 31, 30, 29, 30, 29, 30, 30], // 2059
        [31, 31, 32, 32, 31, 30, 30, 29, 30, 29, 30, 30], // 2060
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 29, 30, 31], // 2061
        [30, 32, 31, 32, 31, 31, 29, 30, 29, 30, 29, 31], // 2062
        [31, 31, 32, 31, 31, 31, 30, 29, 30, 29, 30, 30], // 2063
        [31, 31, 32, 32, 31, 30, 30, 29, 30, 29, 30, 30], // 2064
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 29, 30, 31], // 2065
        [31, 31, 31, 32, 31, 31, 29, 30, 30, 29, 29, 31], // 2066
        [31, 31, 32, 31, 31, 31, 30, 29, 30, 29, 30, 30], // 2067
        [31, 31, 32, 32, 31, 30, 30, 29, 30, 29, 30, 30], // 2068
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 29, 30, 31], // 2069
        [31, 31, 31, 32, 31, 31, 29, 30, 30, 29, 30, 30], // 2070
        [31, 31, 32, 31, 31, 31, 30, 29, 30, 29, 30, 30], // 2071
        [31, 32, 31, 32, 31, 30, 30, 29, 30, 29, 30, 30], // 2072
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 29, 30, 31], // 2073
        [31, 31, 31, 32, 31, 31, 30, 29, 30, 29, 30, 30], // 2074
        [31, 31, 32, 31, 31, 31, 30, 29, 30, 29, 30, 30], // 2075
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 29, 30, 30], // 2076
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 30, 29, 31], // 2077
        [31, 31, 31, 32, 31, 31, 30, 29, 30, 29, 30, 30], // 2078
        [31, 31, 32, 31, 31, 31, 30, 29, 30, 29, 30, 30], // 2079
        [31, 32, 31, 32, 31, 30, 30, 30, 29, 29, 30, 30], // 2080
        [31, 31, 32, 32, 31, 30, 30, 30, 29, 30, 30, 30], // 2081
        [30, 32, 31, 32, 31, 30, 30, 30, 29, 30, 30, 30], // 2082
        [31, 31, 32, 31, 31, 30, 30, 30, 29, 30, 30, 30], // 2083
        [31, 31, 32, 31, 31, 30, 30, 30, 29, 30, 30, 30], // 2084
        [31, 32, 31, 32, 30, 31, 30, 30, 29, 30, 30, 30], // 2085
        [30, 32, 31, 32, 31, 30, 30, 30, 29, 30, 30, 30], // 2086
        [31, 31, 32, 31, 31, 31, 30, 30, 29, 30, 30, 30], // 2087
        [30, 31, 32, 32, 30, 31, 30, 30, 29, 30, 30, 30], // 2088
        [30, 32, 31, 32, 31, 30, 30, 30, 29, 30, 30, 30], // 2089
        [30, 32, 31, 32, 31, 30, 30, 30, 29, 30, 30, 30], // 2090
    ]

    private static let yearTotals: [Int] = monthDays.map { months in
        months.reduce(0, +)
    }

    /// Returns the number of days in `month` (1...12) of `year`, or `0` if out of supported range.
    public static func daysInMonth(year: Int, month: Int) -> Int {
        guard year >= minBsYear, year <= maxBsYear, month >= 1, month <= 12 else { return 0 }
        return monthDays[year - minBsYear][month - 1]
    }

    /// Converts a Gregorian date to Bikram Sambat, or `nil` if outside BS 2000–2090.
    public static func fromGregorian(_ date: GregorianDate) -> BsDate? {
        var remaining = date.daysSinceEpoch() - epochAdDays
        guard remaining >= 0 else { return nil }
        for yearIndex in 0..<monthDays.count {
            let yearDays = Int64(yearTotals[yearIndex])
            if remaining < yearDays {
                let months = monthDays[yearIndex]
                for monthIndex in 0..<12 {
                    let mDays = Int64(months[monthIndex])
                    if remaining < mDays {
                        return BsDate(
                            year: minBsYear + yearIndex,
                            month: monthIndex + 1,
                            day: Int(remaining) + 1
                        )
                    }
                    remaining -= mDays
                }
            }
            remaining -= yearDays
        }
        return nil
    }

    /// Convenience overload taking `(year, month, day)`.
    public static func fromGregorian(year: Int, month: Int, day: Int) -> BsDate? {
        fromGregorian(GregorianDate(year: year, month: month, day: day))
    }

    /// Convenience overload taking a Foundation `Date`.
    public static func fromGregorian(_ date: Date, timeZone: TimeZone = .current) -> BsDate? {
        fromGregorian(GregorianDate.from(date, timeZone: timeZone))
    }
}
