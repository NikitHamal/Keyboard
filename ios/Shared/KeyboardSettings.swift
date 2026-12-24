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
        public let activeModifierKeyFace: Color
        public let activeModifierKeyText: Color
        public let pressedKeyFace: Color
        public let pressedActionKeyFace: Color
        public let actionKeyFacePressed: Color
        public let keyText: Color
        public let keyShadow: Color
        public let calloutBackground: Color
        public let calloutBorder: Color
        public let returnAccentBackground: Color
        public let returnAccentText: Color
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
                activeModifierKeyFace: .white,
                activeModifierKeyText: Color(red: 0.10, green: 0.11, blue: 0.13),
                pressedKeyFace: Color(red: 0.85, green: 0.87, blue: 0.90),
                pressedActionKeyFace: Color(red: 0.92, green: 0.93, blue: 0.96),
                actionKeyFacePressed: Color(red: 0.56, green: 0.60, blue: 0.66),
                keyText: Color(red: 0.10, green: 0.11, blue: 0.13),
                keyShadow: Color.black.opacity(0.28),
                calloutBackground: .white,
                calloutBorder: Color.black.opacity(0.14),
                returnAccentBackground: Color(red: 0.06, green: 0.46, blue: 0.43),
                returnAccentText: .white,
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
                activeModifierKeyFace: Color(red: 0.90, green: 0.91, blue: 0.94),
                activeModifierKeyText: Color(red: 0.10, green: 0.11, blue: 0.13),
                pressedKeyFace: Color(red: 0.36, green: 0.38, blue: 0.42),
                pressedActionKeyFace: Color(red: 0.30, green: 0.31, blue: 0.35),
                actionKeyFacePressed: Color(red: 0.30, green: 0.32, blue: 0.36),
                keyText: .white,
                keyShadow: Color.black.opacity(0.55),
                calloutBackground: Color(red: 0.32, green: 0.33, blue: 0.37),
                calloutBorder: Color.white.opacity(0.16),
                returnAccentBackground: Color(red: 0.13, green: 0.58, blue: 0.55),
                returnAccentText: .white,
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
                activeModifierKeyFace: Color(red: 0.99, green: 0.98, blue: 0.95),
                activeModifierKeyText: Color(red: 0.17, green: 0.14, blue: 0.11),
                pressedKeyFace: Color(red: 0.89, green: 0.85, blue: 0.78),
                pressedActionKeyFace: Color(red: 0.93, green: 0.90, blue: 0.84),
                actionKeyFacePressed: Color(red: 0.71, green: 0.65, blue: 0.57),
                keyText: Color(red: 0.17, green: 0.14, blue: 0.11),
                keyShadow: Color(red: 0.25, green: 0.20, blue: 0.14).opacity(0.28),
                calloutBackground: Color(red: 1.0, green: 0.99, blue: 0.97),
                calloutBorder: Color(red: 0.44, green: 0.39, blue: 0.34).opacity(0.24),
                returnAccentBackground: Color(red: 0.72, green: 0.24, blue: 0.20),
                returnAccentText: .white,
                chipBackground: Color(red: 0.97, green: 0.95, blue: 0.90),
                primaryChipBackground: Color(red: 0.72, green: 0.24, blue: 0.20),
                primaryChipText: .white,
                subtleText: Color(red: 0.44, green: 0.39, blue: 0.34)
            )
        }
    }
}

public final class KeyboardPreferences: ObservableObject {
    public static let appGroupIdentifier = "group.np.com.nepalikeyboard.ios"
    public static let themeKey = "nepali_keyboard_theme"
    public static let padayogKey = "nepali_keyboard_join_padayog"
    public static let chatKeepKey = "nepali_keyboard_chat_keep"
    public static let recentEmojisKey = "nepali_keyboard_recent_emojis"
    public static let maxRecentEmojis = 32

    public static func sharedDefaults() -> UserDefaults {
        UserDefaults(suiteName: appGroupIdentifier) ?? .standard
    }

    private let defaults: UserDefaults
    private var isReloading = false

    @Published public var theme: KeyboardTheme {
        didSet {
            guard !isReloading else { return }
            defaults.set(theme.rawValue, forKey: Self.themeKey)
        }
    }

    @Published public var joinPadayog: Bool {
        didSet {
            guard !isReloading else { return }
            defaults.set(joinPadayog, forKey: Self.padayogKey)
        }
    }

    @Published public var chatKeepEnabled: Bool {
        didSet {
            guard !isReloading else { return }
            defaults.set(chatKeepEnabled, forKey: Self.chatKeepKey)
        }
    }

    @Published public var recentEmojis: [String] {
        didSet {
            guard !isReloading else { return }
            defaults.set(recentEmojis, forKey: Self.recentEmojisKey)
        }
    }

    public init(defaults: UserDefaults = KeyboardPreferences.sharedDefaults()) {
        self.defaults = defaults
        self.theme = Self.readTheme(from: defaults)
        self.joinPadayog = Self.readJoinPadayog(from: defaults)
        self.chatKeepEnabled = Self.readChatKeepEnabled(from: defaults)
        self.recentEmojis = Self.readRecentEmojis(from: defaults)
    }

    public func recordRecentEmoji(_ emoji: String) {
        guard !emoji.isEmpty else { return }
        var updated = recentEmojis.filter { $0 != emoji && !$0.isEmpty }
        updated.insert(emoji, at: 0)
        if updated.count > Self.maxRecentEmojis {
            updated.removeLast(updated.count - Self.maxRecentEmojis)
        }
        if recentEmojis != updated {
            recentEmojis = updated
        }
    }

    public func reload() {
        let nextTheme = Self.readTheme(from: defaults)
        let nextJoinPadayog = Self.readJoinPadayog(from: defaults)
        let nextChatKeepEnabled = Self.readChatKeepEnabled(from: defaults)
        let nextRecentEmojis = Self.readRecentEmojis(from: defaults)
        isReloading = true
        defer { isReloading = false }
        if theme != nextTheme {
            theme = nextTheme
        }
        if joinPadayog != nextJoinPadayog {
            joinPadayog = nextJoinPadayog
        }
        if chatKeepEnabled != nextChatKeepEnabled {
            chatKeepEnabled = nextChatKeepEnabled
        }
        if recentEmojis != nextRecentEmojis {
            recentEmojis = nextRecentEmojis
        }
    }

    private static func readTheme(from defaults: UserDefaults) -> KeyboardTheme {
        defaults.string(forKey: themeKey).flatMap(KeyboardTheme.init(rawValue:)) ?? .system
    }

    private static func readJoinPadayog(from defaults: UserDefaults) -> Bool {
        if defaults.object(forKey: padayogKey) != nil {
            return defaults.bool(forKey: padayogKey)
        }
        return true
    }

    private static func readChatKeepEnabled(from defaults: UserDefaults) -> Bool {
        if defaults.object(forKey: chatKeepKey) != nil {
            return defaults.bool(forKey: chatKeepKey)
        }
        return true
    }

    private static func readRecentEmojis(from defaults: UserDefaults) -> [String] {
        guard let stored = defaults.stringArray(forKey: recentEmojisKey) else {
            return []
        }
        var seen: Set<String> = []
        var result: [String] = []
        for emoji in stored where !emoji.isEmpty && seen.insert(emoji).inserted {
            result.append(emoji)
            if result.count >= maxRecentEmojis {
                break
            }
        }
        return result
    }
}
