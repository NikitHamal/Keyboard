import Foundation

/// Active keyboard layout page shared between `NepaliKeyboardTLM` and the iOS keyboard extension UI.
public enum KeyboardPage: String, Equatable, Hashable, Sendable, CaseIterable {
    case qwerty
    case devanagari
    case numbers
    case symbols
    case emoji
    case textEditing

    /// True when this page displays a primary letter layout (Latin QWERTY or Traditional Devanagari).
    public var isLettersPage: Bool {
        self == .qwerty || self == .devanagari
    }
}

/// Three-state input language mode cycled by the bottom-row language key and persisted as the default preference.
public enum InputLanguageMode: String, Equatable, Hashable, Sendable, CaseIterable, Identifiable {
    case romanizedNepali
    case traditionalDevanagari
    case english

    public var id: String { rawValue }

    /// Next mode in the language-key cycle: Romanized -> Traditional -> English -> Romanized.
    public var next: InputLanguageMode {
        switch self {
        case .romanizedNepali: return .traditionalDevanagari
        case .traditionalDevanagari: return .english
        case .english: return .romanizedNepali
        }
    }

    /// Short label rendered on the bottom-row language key.
    public var keyLabel: String {
        switch self {
        case .romanizedNepali: return "ने"
        case .traditionalDevanagari: return "क"
        case .english: return "EN"
        }
    }

    /// Label rendered on the spacebar.
    public var spacebarLabel: String {
        switch self {
        case .romanizedNepali: return "नेपाली"
        case .traditionalDevanagari: return "नेपाली (परम्परागत)"
        case .english: return "English"
        }
    }

    /// Human-readable display name shown in the in-keyboard gear panel selector.
    public var displayName: String {
        switch self {
        case .romanizedNepali: return "Romanized"
        case .traditionalDevanagari: return "Traditional"
        case .english: return "English"
        }
    }

    /// VoiceOver accessibility description for the active language mode.
    public var accessibilityName: String {
        switch self {
        case .romanizedNepali: return "Romanized Nepali"
        case .traditionalDevanagari: return "Traditional Devanagari"
        case .english: return "English"
        }
    }

    /// True for either Nepali input mode (Romanized or Traditional Devanagari).
    public var isNepali: Bool {
        self != .english
    }

    /// Primary letter page associated with this input language mode.
    public var lettersPage: KeyboardPage {
        switch self {
        case .traditionalDevanagari: return .devanagari
        case .romanizedNepali, .english: return .qwerty
        }
    }

    /// Label rendered on the return-to-letters button across numbers, symbols, emoji, and text-editing panels.
    public var lettersButtonLabel: String {
        switch self {
        case .traditionalDevanagari: return "कखग"
        case .romanizedNepali, .english: return "ABC"
        }
    }
}

/// Pure-Swift mirror of `UIKeyboardType` so field-trait logic stays unit-testable off-device without UIKit.
public enum InputKeyboardType: String, Equatable, Hashable, Sendable, CaseIterable {
    case `default`
    case asciiCapable
    case numbersAndPunctuation
    case URL
    case numberPad
    case phonePad
    case namePhonePad
    case emailAddress
    case decimalPad
    case twitter
    case webSearch
    case asciiCapableNumberPad

    /// Whether this keyboard type should automatically activate temporary English ASCII mode.
    public var requiresTemporaryASCII: Bool {
        switch self {
        case .URL, .emailAddress, .asciiCapable, .asciiCapableNumberPad,
             .numberPad, .decimalPad, .phonePad:
            return true
        case .default, .numbersAndPunctuation, .namePhonePad, .twitter, .webSearch:
            return false
        }
    }

    /// Whether English auto-capitalization and double-space period should be disabled for this field type.
    public var suppressesEnglishErgonomics: Bool {
        switch self {
        case .URL, .emailAddress:
            return true
        case .default, .asciiCapable, .numbersAndPunctuation, .numberPad,
             .phonePad, .namePhonePad, .decimalPad, .twitter, .webSearch,
             .asciiCapableNumberPad:
            return false
        }
    }

    /// Whether offline English word predictions should be suppressed for this keyboard type.
    public var suppressesEnglishPredictions: Bool {
        switch self {
        case .URL, .emailAddress, .numberPad, .phonePad, .decimalPad, .asciiCapableNumberPad:
            return true
        case .default, .asciiCapable, .numbersAndPunctuation, .namePhonePad, .twitter, .webSearch:
            return false
        }
    }

    /// Default keyboard page to display when a field with this keyboard type gains focus.
    public var initialPage: KeyboardPage {
        switch self {
        case .numberPad, .phonePad, .decimalPad, .asciiCapableNumberPad, .numbersAndPunctuation:
            return .numbers
        case .default, .asciiCapable, .URL, .namePhonePad, .emailAddress, .twitter, .webSearch:
            return .qwerty
        }
    }
}

/// Pure-Swift mirror of `UIReturnKeyType`.
public enum InputReturnKeyType: String, Equatable, Hashable, Sendable, CaseIterable {
    case `default`
    case go
    case google
    case join
    case next
    case route
    case search
    case send
    case yahoo
    case done
    case emergencyCall
    case `continue`

    /// Contextual Return key label and accent styling descriptor.
    public var descriptor: ReturnKeyDescriptor {
        switch self {
        case .default:
            return .default
        case .go:
            return ReturnKeyDescriptor(label: "Go", isAccent: true)
        case .google, .search, .yahoo:
            return ReturnKeyDescriptor(label: "Search", isAccent: true)
        case .join:
            return ReturnKeyDescriptor(label: "Join", isAccent: true)
        case .next:
            return ReturnKeyDescriptor(label: "Next", isAccent: true)
        case .route:
            return ReturnKeyDescriptor(label: "Route", isAccent: true)
        case .send:
            return ReturnKeyDescriptor(label: "Send", isAccent: true)
        case .done:
            return ReturnKeyDescriptor(label: "Done", isAccent: true)
        case .emergencyCall:
            return ReturnKeyDescriptor(label: "Call", isAccent: true)
        case .continue:
            return ReturnKeyDescriptor(label: "Continue", isAccent: true)
        }
    }
}

/// Pure-Swift mirror of `UITextAutocapitalizationType`.
public enum InputAutocapitalizationType: String, Equatable, Hashable, Sendable, CaseIterable {
    case none
    case words
    case sentences
    case allCharacters
}

/// Pure-Swift mirror of `UITextAutocorrectionType`.
public enum InputAutocorrectionType: String, Equatable, Hashable, Sendable, CaseIterable {
    case `default`
    case no
    case yes
}

/// Describes how the bottom-right Return key should be rendered.
public struct ReturnKeyDescriptor: Equatable, Hashable, Sendable {
    public let label: String
    public let isAccent: Bool
    public let accessibilityLabel: String

    public static let `default` = ReturnKeyDescriptor(label: "↵", isAccent: false, accessibilityLabel: "Return")

    public init(label: String, isAccent: Bool, accessibilityLabel: String? = nil) {
        self.label = label
        self.isAccent = isAccent
        self.accessibilityLabel = accessibilityLabel ?? (label == "↵" ? "Return" : label)
    }
}

/// Pure-Swift snapshot of the active host text field's `UITextInputTraits`.
public struct InputFieldProfile: Equatable, Hashable, Sendable {
    public let keyboardType: InputKeyboardType
    public let returnKeyType: InputReturnKeyType
    public let autocapitalizationType: InputAutocapitalizationType
    public let autocorrectionType: InputAutocorrectionType
    public let isSecureTextEntry: Bool

    public static let `default` = InputFieldProfile(
        keyboardType: .default,
        returnKeyType: .default,
        autocapitalizationType: .sentences,
        autocorrectionType: .default,
        isSecureTextEntry: false
    )

    public init(
        keyboardType: InputKeyboardType = .default,
        returnKeyType: InputReturnKeyType = .default,
        autocapitalizationType: InputAutocapitalizationType = .sentences,
        autocorrectionType: InputAutocorrectionType = .default,
        isSecureTextEntry: Bool = false
    ) {
        self.keyboardType = keyboardType
        self.returnKeyType = returnKeyType
        self.autocapitalizationType = autocapitalizationType
        self.autocorrectionType = autocorrectionType
        self.isSecureTextEntry = isSecureTextEntry
    }

    /// True when the field requires temporary ASCII English mode (secure fields and technical/numeric fields).
    public var forcesTemporaryEnglish: Bool {
        isSecureTextEntry || keyboardType.requiresTemporaryASCII
    }

    /// True when English auto-capitalization is permitted in this field.
    public var allowsEnglishAutoCapitalization: Bool {
        !isSecureTextEntry && !keyboardType.suppressesEnglishErgonomics && autocapitalizationType != .none
    }

    /// True when English double-space period insertion is permitted in this field.
    public var allowsDoubleSpacePeriod: Bool {
        !isSecureTextEntry && !keyboardType.suppressesEnglishErgonomics
    }

    /// True when offline English predictions are permitted in this field.
    public var allowsEnglishPredictions: Bool {
        !isSecureTextEntry && !keyboardType.suppressesEnglishPredictions && autocorrectionType != .no
    }

    /// True when automatic English spelling replacement is permitted for both the active field and user preference.
    public func allowsEnglishAutoCorrection(preferenceEnabled: Bool) -> Bool {
        preferenceEnabled && allowsEnglishPredictions
    }

    /// Contextual Return key descriptor derived from `returnKeyType`.
    public var returnKeyDescriptor: ReturnKeyDescriptor {
        returnKeyType.descriptor
    }

    /// Default keyboard page derived from `keyboardType`.
    public var initialPage: KeyboardPage {
        keyboardType.initialPage
    }
}
