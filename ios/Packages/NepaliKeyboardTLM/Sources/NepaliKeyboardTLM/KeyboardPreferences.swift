import Combine
import Foundation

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
}

public final class KeyboardPreferences: ObservableObject {
    public static let appGroupIdentifier = "group.np.com.nepalikeyboard.ios"
    public static let themeKey = "nepali_keyboard_theme"
    public static let padayogKey = "nepali_keyboard_join_padayog"
    public static let chatKeepKey = "nepali_keyboard_chat_keep"
    public static let hapticsKey = "nepali_keyboard_haptics"
    public static let devanagariNumeralsKey = "nepali_keyboard_devanagari_numerals"
    public static let autoCorrectionKey = "nepali_keyboard_auto_correction"
    public static let defaultLanguageModeKey = "nepali_keyboard_default_language_mode"
    public static let recentEmojisKey = "nepali_keyboard_recent_emojis"
    public static let maxRecentEmojis = 32

    /// Resolves the `UserDefaults` backing store for the current Full Access state.
    /// When `hasFullAccess` is `false`, always returns `UserDefaults.standard` (the extension's
    /// local sandbox) because iOS denies App Group writes without Full Access.
    public static func resolvedDefaults(hasFullAccess: Bool) -> UserDefaults {
        guard hasFullAccess else {
            return .standard
        }
        return UserDefaults(suiteName: appGroupIdentifier) ?? .standard
    }

    public static func sharedDefaults(hasFullAccess: Bool = false) -> UserDefaults {
        resolvedDefaults(hasFullAccess: hasFullAccess)
    }

    private var defaults: UserDefaults
    private let usesExplicitDefaults: Bool
    private let defaultsResolver: (Bool) -> UserDefaults
    private var resolvedFullAccess: Bool?
    private var isReloading = false

    internal var activeDefaults: UserDefaults {
        defaults
    }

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

    @Published public var hapticsEnabled: Bool {
        didSet {
            guard !isReloading else { return }
            defaults.set(hapticsEnabled, forKey: Self.hapticsKey)
        }
    }

    @Published public var devanagariNumerals: Bool {
        didSet {
            guard !isReloading else { return }
            defaults.set(devanagariNumerals, forKey: Self.devanagariNumeralsKey)
        }
    }

    @Published public var autoCorrectionEnabled: Bool {
        didSet {
            guard !isReloading else { return }
            defaults.set(autoCorrectionEnabled, forKey: Self.autoCorrectionKey)
        }
    }

    @Published public var defaultLanguageMode: InputLanguageMode {
        didSet {
            guard !isReloading else { return }
            defaults.set(defaultLanguageMode.rawValue, forKey: Self.defaultLanguageModeKey)
        }
    }

    @Published public var recentEmojis: [String] {
        didSet {
            guard !isReloading else { return }
            defaults.set(recentEmojis, forKey: Self.recentEmojisKey)
        }
    }

    private init(
        defaults: UserDefaults,
        usesExplicitDefaults: Bool,
        resolvedFullAccess: Bool?,
        defaultsResolver: @escaping (Bool) -> UserDefaults
    ) {
        self.defaults = defaults
        self.usesExplicitDefaults = usesExplicitDefaults
        self.resolvedFullAccess = resolvedFullAccess
        self.defaultsResolver = defaultsResolver
        self.theme = Self.readTheme(from: defaults)
        self.joinPadayog = Self.readJoinPadayog(from: defaults)
        self.chatKeepEnabled = Self.readChatKeepEnabled(from: defaults)
        self.hapticsEnabled = Self.readHapticsEnabled(from: defaults)
        self.devanagariNumerals = Self.readDevanagariNumerals(from: defaults)
        self.autoCorrectionEnabled = Self.readAutoCorrectionEnabled(from: defaults)
        self.defaultLanguageMode = Self.readDefaultLanguageMode(from: defaults)
        self.recentEmojis = Self.readRecentEmojis(from: defaults)
    }

    public convenience init(defaults: UserDefaults) {
        self.init(
            defaults: defaults,
            usesExplicitDefaults: true,
            resolvedFullAccess: nil,
            defaultsResolver: Self.resolvedDefaults(hasFullAccess:)
        )
    }

    public convenience init(hasFullAccess: Bool = false) {
        self.init(
            hasFullAccess: hasFullAccess,
            defaultsResolver: Self.resolvedDefaults(hasFullAccess:)
        )
    }

    internal convenience init(
        hasFullAccess: Bool,
        defaultsResolver: @escaping (Bool) -> UserDefaults
    ) {
        self.init(
            defaults: defaultsResolver(hasFullAccess),
            usesExplicitDefaults: false,
            resolvedFullAccess: hasFullAccess,
            defaultsResolver: defaultsResolver
        )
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

    public func reload(hasFullAccess: Bool? = nil) {
        if !usesExplicitDefaults, let hasFullAccess, resolvedFullAccess != hasFullAccess {
            defaults = defaultsResolver(hasFullAccess)
            resolvedFullAccess = hasFullAccess
        }
        let nextTheme = Self.readTheme(from: defaults)
        let nextJoinPadayog = Self.readJoinPadayog(from: defaults)
        let nextChatKeepEnabled = Self.readChatKeepEnabled(from: defaults)
        let nextHapticsEnabled = Self.readHapticsEnabled(from: defaults)
        let nextDevanagariNumerals = Self.readDevanagariNumerals(from: defaults)
        let nextAutoCorrectionEnabled = Self.readAutoCorrectionEnabled(from: defaults)
        let nextDefaultLanguageMode = Self.readDefaultLanguageMode(from: defaults)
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
        if hapticsEnabled != nextHapticsEnabled {
            hapticsEnabled = nextHapticsEnabled
        }
        if devanagariNumerals != nextDevanagariNumerals {
            devanagariNumerals = nextDevanagariNumerals
        }
        if autoCorrectionEnabled != nextAutoCorrectionEnabled {
            autoCorrectionEnabled = nextAutoCorrectionEnabled
        }
        if defaultLanguageMode != nextDefaultLanguageMode {
            defaultLanguageMode = nextDefaultLanguageMode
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

    private static func readHapticsEnabled(from defaults: UserDefaults) -> Bool {
        if defaults.object(forKey: hapticsKey) != nil {
            return defaults.bool(forKey: hapticsKey)
        }
        return true
    }

    private static func readDevanagariNumerals(from defaults: UserDefaults) -> Bool {
        if defaults.object(forKey: devanagariNumeralsKey) != nil {
            return defaults.bool(forKey: devanagariNumeralsKey)
        }
        return false
    }

    private static func readAutoCorrectionEnabled(from defaults: UserDefaults) -> Bool {
        if defaults.object(forKey: autoCorrectionKey) != nil {
            return defaults.bool(forKey: autoCorrectionKey)
        }
        return true
    }

    private static func readDefaultLanguageMode(from defaults: UserDefaults) -> InputLanguageMode {
        defaults.string(forKey: defaultLanguageModeKey).flatMap(InputLanguageMode.init(rawValue:)) ?? .romanizedNepali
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
