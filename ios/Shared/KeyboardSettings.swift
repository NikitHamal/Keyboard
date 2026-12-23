import SwiftUI

public enum KeyboardTheme: String, CaseIterable, Identifiable, Sendable {
    case system
    case light
    case dark
    case parchment

    public var id: String { rawValue }

    public var displayName: String {
        switch self {
        case .system: return "System"
        case .light: return "Light"
        case .dark: return "Dark"
        case .parchment: return "Parchment"
        }
    }

    public struct Palette {
        public let background: Color
        public let stripBackground: Color
        public let keyFace: Color
        public let keyFacePressed: Color
        public let actionKeyFace: Color
        public let actionKeyFacePressed: Color
        public let keyText: Color
        public let chipBackground: Color
        public let primaryChipBackground: Color
        public let primaryChipText: Color
        public let subtleText: Color
    }

    public func palette(for colorScheme: ColorScheme) -> Palette {
        let effective: KeyboardTheme = (self == .system) ? (colorScheme == .dark ? .dark : .light) : self
        switch effective {
        case .light, .system:
            return Palette(
                background: Color(red: 0.82, green: 0.84, blue: 0.87),
                stripBackground: Color(red: 0.87, green: 0.89, blue: 0.91),
                keyFace: .white,
                keyFacePressed: Color(red: 0.78, green: 0.80, blue: 0.84),
                actionKeyFace: Color(red: 0.68, green: 0.71, blue: 0.76),
                actionKeyFacePressed: Color(red: 0.56, green: 0.60, blue: 0.66),
                keyText: Color(red: 0.10, green: 0.11, blue: 0.13),
                chipBackground: Color(red: 0.95, green: 0.96, blue: 0.98),
                primaryChipBackground: Color(red: 0.08, green: 0.45, blue: 0.43),
                primaryChipText: .white,
                subtleText: Color(red: 0.35, green: 0.38, blue: 0.43)
            )
        case .dark:
            return Palette(
                background: Color(red: 0.11, green: 0.12, blue: 0.14),
                stripBackground: Color(red: 0.14, green: 0.15, blue: 0.18),
                keyFace: Color(red: 0.24, green: 0.25, blue: 0.28),
                keyFacePressed: Color(red: 0.38, green: 0.40, blue: 0.45),
                actionKeyFace: Color(red: 0.18, green: 0.19, blue: 0.22),
                actionKeyFacePressed: Color(red: 0.30, green: 0.32, blue: 0.36),
                keyText: .white,
                chipBackground: Color(red: 0.21, green: 0.22, blue: 0.25),
                primaryChipBackground: Color(red: 0.13, green: 0.58, blue: 0.55),
                primaryChipText: .white,
                subtleText: Color(red: 0.68, green: 0.70, blue: 0.74)
            )
        case .parchment:
            return Palette(
                background: Color(red: 0.91, green: 0.88, blue: 0.82),
                stripBackground: Color(red: 0.94, green: 0.91, blue: 0.86),
                keyFace: Color(red: 0.99, green: 0.98, blue: 0.95),
                keyFacePressed: Color(red: 0.85, green: 0.81, blue: 0.74),
                actionKeyFace: Color(red: 0.82, green: 0.77, blue: 0.70),
                actionKeyFacePressed: Color(red: 0.71, green: 0.65, blue: 0.57),
                keyText: Color(red: 0.17, green: 0.14, blue: 0.11),
                chipBackground: Color(red: 0.97, green: 0.95, blue: 0.90),
                primaryChipBackground: Color(red: 0.72, green: 0.24, blue: 0.20),
                primaryChipText: .white,
                subtleText: Color(red: 0.44, green: 0.39, blue: 0.34)
            )
        }
    }
}

public final class KeyboardPreferences: ObservableObject {
    public static let themeKey = "nepali_keyboard_theme"
    public static let padayogKey = "nepali_keyboard_join_padayog"

    private let defaults: UserDefaults

    @Published public var theme: KeyboardTheme {
        didSet { defaults.set(theme.rawValue, forKey: Self.themeKey) }
    }

    @Published public var joinPadayog: Bool {
        didSet { defaults.set(joinPadayog, forKey: Self.padayogKey) }
    }

    public init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        let storedTheme = defaults.string(forKey: Self.themeKey).flatMap(KeyboardTheme.init(rawValue:)) ?? .system
        self.theme = storedTheme
        if defaults.object(forKey: Self.padayogKey) != nil {
            self.joinPadayog = defaults.bool(forKey: Self.padayogKey)
        } else {
            self.joinPadayog = true
        }
    }
}
