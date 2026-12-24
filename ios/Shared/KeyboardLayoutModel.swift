import Foundation
import NepaliKeyboardTLM

public enum ShiftState: Equatable, Sendable {
    case lower
    case shifted
    case capsLock

    public var isUpper: Bool {
        self != .lower
    }
}

public enum KeyAction: Equatable, Sendable {
    case character(String)
    case shift
    case backspace
    case switchPage(KeyboardPage)
    case toggleLanguage
    case nextKeyboard
    case space
    case returnKey
}

public struct KeyboardKeyDef: Identifiable, Equatable, Sendable {
    public let id: String
    public let label: String
    public let systemImage: String?
    public let action: KeyAction
    public let weight: CGFloat
    public let isFunction: Bool
    public let isActive: Bool
    public let isProminentAction: Bool
    public let accessibilityLabel: String
    public let accessibilityValue: String?

    public var showsCallout: Bool {
        if case .character = action {
            return true
        }
        return false
    }

    public init(
        id: String? = nil,
        label: String,
        systemImage: String? = nil,
        action: KeyAction,
        weight: CGFloat = 1.0,
        isFunction: Bool = false,
        isActive: Bool = false,
        isProminentAction: Bool = false,
        accessibilityLabel: String? = nil,
        accessibilityValue: String? = nil
    ) {
        self.id = id ?? "\(label)-\(isFunction)"
        self.label = label
        self.systemImage = systemImage
        self.action = action
        self.weight = weight
        self.isFunction = isFunction
        self.isActive = isActive
        self.isProminentAction = isProminentAction
        self.accessibilityLabel = accessibilityLabel ?? label
        self.accessibilityValue = accessibilityValue
    }
}

public struct KeyboardRowDef: Identifiable, Equatable, Sendable {
    public let id: String
    public let keys: [KeyboardKeyDef]
    public let hasHalfKeyInset: Bool

    public init(id: String, keys: [KeyboardKeyDef], hasHalfKeyInset: Bool = false) {
        self.id = id
        self.keys = keys
        self.hasHalfKeyInset = hasHalfKeyInset
    }
}

public enum KeyboardLayoutCatalog {
    public static func rows(
        page: KeyboardPage,
        shift: ShiftState,
        isRomanizedNepali: Bool,
        isTemporaryEnglish: Bool = false,
        showGlobeKey: Bool,
        returnKey: ReturnKeyDescriptor = .default,
        keyboardType: InputKeyboardType = .default
    ) -> [KeyboardRowDef] {
        let useNepaliNumerals = isRomanizedNepali && !isTemporaryEnglish && !keyboardType.requiresTemporaryASCII
        switch page {
        case .qwerty:
            return qwertyRows(
                shift: shift,
                isRomanizedNepali: isRomanizedNepali,
                showGlobeKey: showGlobeKey,
                returnKey: returnKey,
                keyboardType: keyboardType
            )
        case .numbers:
            return numbersRows(
                isRomanizedNepali: isRomanizedNepali,
                useNepaliNumerals: useNepaliNumerals,
                showGlobeKey: showGlobeKey,
                returnKey: returnKey
            )
        case .symbols:
            return symbolsRows(
                isRomanizedNepali: isRomanizedNepali,
                useNepaliNumerals: useNepaliNumerals,
                showGlobeKey: showGlobeKey,
                returnKey: returnKey
            )
        }
    }

    private static func spokenLabel(for char: String) -> String {
        switch char {
        case ",": return "Comma"
        case ".": return "Period"
        case "।": return "Devanagari danda"
        case "०": return "Devanagari zero"
        case "१": return "Devanagari one"
        case "२": return "Devanagari two"
        case "३": return "Devanagari three"
        case "४": return "Devanagari four"
        case "५": return "Devanagari five"
        case "६": return "Devanagari six"
        case "७": return "Devanagari seven"
        case "८": return "Devanagari eight"
        case "९": return "Devanagari nine"
        case "रु": return "Nepali rupee"
        case "-": return "Hyphen"
        case "_": return "Underscore"
        case "/": return "Slash"
        case "\\": return "Backslash"
        case "\"": return "Quotation mark"
        case "'": return "Apostrophe"
        case ":": return "Colon"
        case ";": return "Semicolon"
        case "!": return "Exclamation mark"
        case "?": return "Question mark"
        case "*": return "Asterisk"
        case "@": return "At sign"
        case "#": return "Number sign"
        case "$": return "Dollar sign"
        case "&": return "Ampersand"
        case "+": return "Plus"
        case "(": return "Left parenthesis"
        case ")": return "Right parenthesis"
        case "~": return "Tilde"
        case "`": return "Grave accent"
        case "|": return "Vertical bar"
        case "•": return "Bullet"
        case "√": return "Square root"
        case "π": return "Pi"
        case "÷": return "Division sign"
        case "×": return "Multiplication sign"
        case "¶": return "Paragraph sign"
        case "£": return "Pound sign"
        case "¢": return "Cent sign"
        case "€": return "Euro sign"
        case "¥": return "Yen sign"
        case "^": return "Caret"
        case "°": return "Degree"
        case "=": return "Equals"
        case "{": return "Left brace"
        case "}": return "Right brace"
        case "%": return "Percent"
        case "©": return "Copyright"
        case "®": return "Registered"
        case "™": return "Trademark"
        case "✓": return "Checkmark"
        case "[": return "Left bracket"
        case "]": return "Right bracket"
        default: return char
        }
    }

    private static func charKeys(_ chars: [String]) -> [KeyboardKeyDef] {
        chars.map { ch in
            KeyboardKeyDef(
                id: "c-\(ch)",
                label: ch,
                action: .character(ch),
                accessibilityLabel: spokenLabel(for: ch)
            )
        }
    }

    private static func backspaceKey() -> KeyboardKeyDef {
        KeyboardKeyDef(
            id: "bksp",
            label: "Delete",
            systemImage: "delete.left",
            action: .backspace,
            weight: 1.45,
            isFunction: true,
            accessibilityLabel: "Delete"
        )
    }

    private static func qwertyRows(
        shift: ShiftState,
        isRomanizedNepali: Bool,
        showGlobeKey: Bool,
        returnKey: ReturnKeyDescriptor,
        keyboardType: InputKeyboardType
    ) -> [KeyboardRowDef] {
        let up = shift.isUpper
        let r1 = ["q", "w", "e", "r", "t", "y", "u", "i", "o", "p"].map { up ? $0.uppercased() : $0 }
        let r2 = ["a", "s", "d", "f", "g", "h", "j", "k", "l"].map { up ? $0.uppercased() : $0 }
        let r3 = ["z", "x", "c", "v", "b", "n", "m"].map { up ? $0.uppercased() : $0 }

        let shiftSymbol: String
        let shiftAccessibilityValue: String
        switch shift {
        case .lower:
            shiftSymbol = "shift"
            shiftAccessibilityValue = "Off"
        case .shifted:
            shiftSymbol = "shift.fill"
            shiftAccessibilityValue = "On"
        case .capsLock:
            shiftSymbol = "capslock.fill"
            shiftAccessibilityValue = "Caps Lock"
        }

        let row3: [KeyboardKeyDef] =
            [KeyboardKeyDef(
                id: "shift",
                label: "Shift",
                systemImage: shiftSymbol,
                action: .shift,
                weight: 1.45,
                isFunction: true,
                isActive: shift != .lower,
                accessibilityLabel: "Shift",
                accessibilityValue: shiftAccessibilityValue
            )]
            + charKeys(r3)
            + [backspaceKey()]

        let commaChar: String
        switch keyboardType {
        case .emailAddress:
            commaChar = "@"
        case .URL:
            commaChar = "/"
        default:
            commaChar = ","
        }

        let row4 = bottomRow(
            modeKey: KeyboardKeyDef(
                id: "to-num",
                label: "?123",
                action: .switchPage(.numbers),
                weight: 1.25,
                isFunction: true,
                accessibilityLabel: "Numbers and symbols"
            ),
            isRomanizedNepali: isRomanizedNepali,
            showGlobeKey: showGlobeKey,
            commaChar: commaChar,
            periodChar: isRomanizedNepali ? "।" : ".",
            returnKey: returnKey
        )
        return [
            KeyboardRowDef(id: "qwerty-r1", keys: charKeys(r1)),
            KeyboardRowDef(id: "qwerty-r2", keys: charKeys(r2), hasHalfKeyInset: true),
            KeyboardRowDef(id: "qwerty-r3", keys: row3),
            KeyboardRowDef(id: "qwerty-r4", keys: row4),
        ]
    }

    private static func numbersRows(
        isRomanizedNepali: Bool,
        useNepaliNumerals: Bool,
        showGlobeKey: Bool,
        returnKey: ReturnKeyDescriptor
    ) -> [KeyboardRowDef] {
        let r1 = useNepaliNumerals
            ? ["१", "२", "३", "४", "५", "६", "७", "८", "९", "०"]
            : ["1", "2", "3", "4", "5", "6", "7", "8", "9", "0"]
        let currencyKey = useNepaliNumerals ? "रु" : "$"
        let r2 = ["@", "#", currencyKey, "_", "&", "-", "+", "(", ")", "/"]
        let r3 = ["*", "\"", "'", ":", ";", "!", "?"]

        let row3: [KeyboardKeyDef] =
            [KeyboardKeyDef(
                id: "to-sym",
                label: "=\\<",
                action: .switchPage(.symbols),
                weight: 1.45,
                isFunction: true,
                accessibilityLabel: "More symbols"
            )]
            + charKeys(r3)
            + [backspaceKey()]

        let row4 = bottomRow(
            modeKey: KeyboardKeyDef(
                id: "to-abc",
                label: "ABC",
                action: .switchPage(.qwerty),
                weight: 1.25,
                isFunction: true,
                accessibilityLabel: "Letters"
            ),
            isRomanizedNepali: isRomanizedNepali,
            showGlobeKey: showGlobeKey,
            periodChar: ".",
            returnKey: returnKey
        )
        return [
            KeyboardRowDef(id: "num-r1", keys: charKeys(r1)),
            KeyboardRowDef(id: "num-r2", keys: charKeys(r2)),
            KeyboardRowDef(id: "num-r3", keys: row3),
            KeyboardRowDef(id: "num-r4", keys: row4),
        ]
    }

    private static func symbolsRows(
        isRomanizedNepali: Bool,
        useNepaliNumerals: Bool,
        showGlobeKey: Bool,
        returnKey: ReturnKeyDescriptor
    ) -> [KeyboardRowDef] {
        let alternateCurrency = useNepaliNumerals ? "$" : "रु"
        let r1 = ["~", "`", "|", "•", "√", "π", "÷", "×", "¶", "।"]
        let r2 = [alternateCurrency, "£", "€", "¥", "^", "°", "=", "{", "}", "\\"]
        let r3 = ["%", "©", "®", "™", "✓", "[", "]"]

        let row3: [KeyboardKeyDef] =
            [KeyboardKeyDef(
                id: "to-num2",
                label: "?123",
                action: .switchPage(.numbers),
                weight: 1.45,
                isFunction: true,
                accessibilityLabel: "Numbers and symbols"
            )]
            + charKeys(r3)
            + [backspaceKey()]

        let row4 = bottomRow(
            modeKey: KeyboardKeyDef(
                id: "to-abc2",
                label: "ABC",
                action: .switchPage(.qwerty),
                weight: 1.25,
                isFunction: true,
                accessibilityLabel: "Letters"
            ),
            isRomanizedNepali: isRomanizedNepali,
            showGlobeKey: showGlobeKey,
            periodChar: ".",
            returnKey: returnKey
        )
        return [
            KeyboardRowDef(id: "sym-r1", keys: charKeys(r1)),
            KeyboardRowDef(id: "sym-r2", keys: charKeys(r2)),
            KeyboardRowDef(id: "sym-r3", keys: row3),
            KeyboardRowDef(id: "sym-r4", keys: row4),
        ]
    }

    private static func bottomRow(
        modeKey: KeyboardKeyDef,
        isRomanizedNepali: Bool,
        showGlobeKey: Bool,
        commaChar: String = ",",
        periodChar: String,
        returnKey: ReturnKeyDescriptor
    ) -> [KeyboardKeyDef] {
        let punctuationWeight: CGFloat = showGlobeKey ? 0.85 : 0.9
        let spaceWeight: CGFloat = showGlobeKey ? 3.35 : 4.25

        var row: [KeyboardKeyDef] = [modeKey]
        if showGlobeKey {
            row.append(KeyboardKeyDef(
                id: "globe",
                label: "Next keyboard",
                systemImage: "globe",
                action: .nextKeyboard,
                weight: 1.0,
                isFunction: true,
                accessibilityLabel: "Next keyboard"
            ))
        }
        row.append(KeyboardKeyDef(
            id: "lang",
            label: isRomanizedNepali ? "ने" : "EN",
            action: .toggleLanguage,
            weight: 1.0,
            isFunction: true,
            accessibilityLabel: "Input language",
            accessibilityValue: isRomanizedNepali ? "Nepali" : "English"
        ))
        row.append(KeyboardKeyDef(
            id: "comma",
            label: commaChar,
            action: .character(commaChar),
            weight: punctuationWeight,
            isFunction: false,
            accessibilityLabel: spokenLabel(for: commaChar)
        ))
        row.append(KeyboardKeyDef(
            id: "space",
            label: isRomanizedNepali ? "नेपाली" : "English",
            action: .space,
            weight: spaceWeight,
            isFunction: false,
            accessibilityLabel: "Space",
            accessibilityValue: isRomanizedNepali ? "Nepali" : "English"
        ))
        row.append(KeyboardKeyDef(
            id: "period",
            label: periodChar,
            action: .character(periodChar),
            weight: punctuationWeight,
            isFunction: false,
            accessibilityLabel: spokenLabel(for: periodChar)
        ))
        row.append(KeyboardKeyDef(
            id: "return",
            label: returnKey.label,
            action: .returnKey,
            weight: 1.7,
            isFunction: true,
            isProminentAction: returnKey.isAccent,
            accessibilityLabel: returnKey.label
        ))
        return row
    }
}
