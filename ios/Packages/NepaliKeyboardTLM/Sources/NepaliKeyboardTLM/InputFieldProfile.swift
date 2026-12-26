import Foundation

/// Active keyboard layout page shared between `NepaliKeyboardTLM` and the iOS keyboard extension UI.
public enum KeyboardPage: String, Equatable, Hashable, Sendable, CaseIterable {
    case qwerty
    case numbers
    case symbols
    case emoji
    case textEditing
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

    public static let `default` = ReturnKeyDescriptor(label: "↵", isAccent: false)

    public init(label: String, isAccent: Bool) {
        self.label = label
        self.isAccent = isAccent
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

    /// Contextual Return key descriptor derived from `returnKeyType`.
    public var returnKeyDescriptor: ReturnKeyDescriptor {
        returnKeyType.descriptor
    }

    /// Default keyboard page derived from `keyboardType`.
    public var initialPage: KeyboardPage {
        keyboardType.initialPage
    }
}
