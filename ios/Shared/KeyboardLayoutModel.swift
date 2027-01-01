import CoreGraphics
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
    case toggleEmoji
    case toggleTextEditing
    case insertEmoji(String)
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
    public let hintLabel: String?
    public let alternates: [String]

    public var accessibilityHint: String? {
        alternates.isEmpty ? nil : "Double-tap to insert, press and hold for alternate characters"
    }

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
        accessibilityValue: String? = nil,
        hintLabel: String? = nil,
        alternates: [String] = []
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
        self.hintLabel = hintLabel ?? alternates.first
        self.alternates = alternates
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

public struct AlternateTrayGeometry: Equatable, Sendable {
    public let cellCount: Int
    public let cellWidth: CGFloat
    public let horizontalPadding: CGFloat
    public let trayWidth: CGFloat
    public let trayMinX: CGFloat
    public let localOffsetX: CGFloat

    public init(
        keyMinX: CGFloat,
        keyWidth: CGFloat,
        containerWidth: CGFloat,
        cellCount: Int,
        idealCellWidth: CGFloat,
        horizontalPadding: CGFloat = 4
    ) {
        let safeCount = max(1, cellCount)
        let safeContainerWidth = max(keyWidth, containerWidth)
        let maxCellsWidth = max(1, safeContainerWidth - horizontalPadding * 2)
        let resolvedCellWidth = min(idealCellWidth, maxCellsWidth / CGFloat(safeCount))
        let resolvedTrayWidth = resolvedCellWidth * CGFloat(safeCount) + horizontalPadding * 2
        let keyCenterX = keyMinX + keyWidth / 2
        let idealMinX = keyCenterX - resolvedTrayWidth / 2
        let maxMinX = max(0, safeContainerWidth - resolvedTrayWidth)
        let clampedMinX = min(max(0, idealMinX), maxMinX)

        self.cellCount = safeCount
        self.cellWidth = resolvedCellWidth
        self.horizontalPadding = horizontalPadding
        self.trayWidth = resolvedTrayWidth
        self.trayMinX = clampedMinX
        self.localOffsetX = clampedMinX - keyMinX
    }

    public func selectedIndex(forLocalX localX: CGFloat) -> Int {
        guard cellCount > 1, cellWidth > 0 else { return 0 }
        let relativeX = localX - (localOffsetX + horizontalPadding)
        let rawIndex = Int(floor(relativeX / cellWidth))
        return min(max(0, rawIndex), cellCount - 1)
    }
}

public enum KeyboardLayoutCatalog {
    private static let asciiDigits = ["1", "2", "3", "4", "5", "6", "7", "8", "9", "0"]
    private static let devanagariDigits = ["१", "२", "३", "४", "५", "६", "७", "८", "९", "०"]

    public static func rows(
        page: KeyboardPage,
        shift: ShiftState,
        languageMode: InputLanguageMode,
        isTemporaryEnglish: Bool = false,
        showGlobeKey: Bool,
        returnKey: ReturnKeyDescriptor = .default,
        keyboardType: InputKeyboardType = .default,
        devanagariNumerals: Bool = false
    ) -> [KeyboardRowDef] {
        let useNepaliNumerals = languageMode.isNepali && devanagariNumerals && !isTemporaryEnglish && !keyboardType.requiresTemporaryASCII
        switch page {
        case .qwerty:
            return qwertyRows(
                shift: shift,
                languageMode: languageMode,
                showGlobeKey: showGlobeKey,
                returnKey: returnKey,
                keyboardType: keyboardType,
                devanagariNumerals: devanagariNumerals
            )
        case .devanagari:
            return devanagariRows(
                shift: shift,
                languageMode: languageMode,
                showGlobeKey: showGlobeKey,
                returnKey: returnKey,
                keyboardType: keyboardType
            )
        case .numbers:
            return numbersRows(
                languageMode: languageMode,
                useNepaliNumerals: useNepaliNumerals,
                showGlobeKey: showGlobeKey,
                returnKey: returnKey
            )
        case .symbols:
            return symbolsRows(
                languageMode: languageMode,
                showGlobeKey: showGlobeKey,
                returnKey: returnKey
            )
        case .emoji, .textEditing:
            return []
        }
    }

    public static func rows(
        page: KeyboardPage,
        shift: ShiftState,
        isRomanizedNepali: Bool,
        isTemporaryEnglish: Bool = false,
        showGlobeKey: Bool,
        returnKey: ReturnKeyDescriptor = .default,
        keyboardType: InputKeyboardType = .default,
        devanagariNumerals: Bool = false
    ) -> [KeyboardRowDef] {
        rows(
            page: page,
            shift: shift,
            languageMode: isRomanizedNepali ? .romanizedNepali : .english,
            isTemporaryEnglish: isTemporaryEnglish,
            showGlobeKey: showGlobeKey,
            returnKey: returnKey,
            keyboardType: keyboardType,
            devanagariNumerals: devanagariNumerals
        )
    }

    public static func spokenLabel(for char: String) -> String {
        switch char {
        case ",": return "Comma"
        case ".": return "Period"
        case "।": return "Devanagari danda"
        case "॥": return "Devanagari double danda"
        case "…": return "Ellipsis"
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
        case "रू": return "Nepali rupee sign"
        case "₹": return "Indian rupee sign"
        case "&": return "Ampersand"
        case "+": return "Plus"
        case "(": return "Left parenthesis"
        case ")": return "Right parenthesis"
        case "<": return "Less-than sign"
        case ">": return "Greater-than sign"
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
        case "्": return "Devanagari halanta"
        case "ँ": return "Devanagari chandrabindu"
        case "ं": return "Devanagari anusvara"
        case "ः": return "Devanagari visarga"
        case "ऽ": return "Devanagari avagraha"
        case "ॐ": return "Devanagari om"
        case "ा": return "Devanagari vowel sign aa"
        case "ि": return "Devanagari vowel sign i"
        case "ी": return "Devanagari vowel sign ii"
        case "ु": return "Devanagari vowel sign u"
        case "ू": return "Devanagari vowel sign uu"
        case "ृ": return "Devanagari vowel sign vocalic r"
        case "े": return "Devanagari vowel sign e"
        case "ै": return "Devanagari vowel sign ai"
        case "ो": return "Devanagari vowel sign o"
        case "ौ": return "Devanagari vowel sign au"
        default: return char
        }
    }

    private static func charKeys(
        _ chars: [String],
        alternatesByChar: [String: [String]] = [:]
    ) -> [KeyboardKeyDef] {
        chars.map { ch in
            KeyboardKeyDef(
                id: "c-\(ch)",
                label: ch,
                action: .character(ch),
                accessibilityLabel: spokenLabel(for: ch),
                alternates: alternatesByChar[ch] ?? []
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

    private static func shiftKey(for shift: ShiftState) -> KeyboardKeyDef {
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

        return KeyboardKeyDef(
            id: "shift",
            label: "Shift",
            systemImage: shiftSymbol,
            action: .shift,
            weight: 1.45,
            isFunction: true,
            isActive: shift != .lower,
            accessibilityLabel: "Shift",
            accessibilityValue: shiftAccessibilityValue
        )
    }

    private static func commaChar(for keyboardType: InputKeyboardType) -> String {
        switch keyboardType {
        case .emailAddress:
            return "@"
        case .URL:
            return "/"
        default:
            return ","
        }
    }

    private static func qwertyRows(
        shift: ShiftState,
        languageMode: InputLanguageMode,
        showGlobeKey: Bool,
        returnKey: ReturnKeyDescriptor,
        keyboardType: InputKeyboardType,
        devanagariNumerals: Bool
    ) -> [KeyboardRowDef] {
        let up = shift.isUpper
        let isNepali = languageMode.isNepali
        let r1 = ["q", "w", "e", "r", "t", "y", "u", "i", "o", "p"].map { up ? $0.uppercased() : $0 }
        let r2 = ["a", "s", "d", "f", "g", "h", "j", "k", "l"].map { up ? $0.uppercased() : $0 }
        let r3 = ["z", "x", "c", "v", "b", "n", "m"].map { up ? $0.uppercased() : $0 }

        let row1Keys: [KeyboardKeyDef] = r1.enumerated().map { index, ch in
            let asciiDigit = asciiDigits[index]
            let devDigit = devanagariDigits[index]
            let alternates: [String]
            if isNepali {
                alternates = devanagariNumerals ? [devDigit, asciiDigit] : [asciiDigit, devDigit]
            } else {
                alternates = [asciiDigit]
            }
            return KeyboardKeyDef(
                id: "c-\(ch)",
                label: ch,
                action: .character(ch),
                accessibilityLabel: spokenLabel(for: ch),
                alternates: alternates
            )
        }

        let row3: [KeyboardKeyDef] =
            [shiftKey(for: shift)]
            + charKeys(r3)
            + [backspaceKey()]

        let row4 = bottomRow(
            modeKey: KeyboardKeyDef(
                id: "to-num",
                label: "?123",
                action: .switchPage(.numbers),
                weight: 1.25,
                isFunction: true,
                accessibilityLabel: "Numbers and symbols"
            ),
            languageMode: languageMode,
            showGlobeKey: showGlobeKey,
            commaChar: commaChar(for: keyboardType),
            periodChar: isNepali ? "।" : ".",
            returnKey: returnKey
        )
        return [
            KeyboardRowDef(id: "qwerty-r1", keys: row1Keys),
            KeyboardRowDef(id: "qwerty-r2", keys: charKeys(r2), hasHalfKeyInset: true),
            KeyboardRowDef(id: "qwerty-r3", keys: row3),
            KeyboardRowDef(id: "qwerty-r4", keys: row4),
        ]
    }

    private struct DevanagariKeySpec {
        let base: String
        let shifted: String
        let extraAlternates: [String]
    }

    /// Nepali Unicode Traditional keymap matching Android `Layouts.kt` with a full Shift layer
    /// (including halanta `्`, independent vowels, and conjuncts) plus long-press alternates.
    private static let devanagariRow1Specs: [DevanagariKeySpec] = [
        DevanagariKeySpec(base: "त्र", shifted: "त्त", extraAlternates: ["ज्ञ"]),
        DevanagariKeySpec(base: "ध", shifted: "ड्ढ", extraAlternates: ["घ", "ढ"]),
        DevanagariKeySpec(base: "भ", shifted: "ऐ", extraAlternates: ["ै", "े"]),
        DevanagariKeySpec(base: "च", shifted: "द्व", extraAlternates: ["छ", "ञ"]),
        DevanagariKeySpec(base: "त", shifted: "ट्ट", extraAlternates: ["ट", "्"]),
        DevanagariKeySpec(base: "थ", shifted: "ठ्ठ", extraAlternates: ["ठ"]),
        DevanagariKeySpec(base: "ग", shifted: "ऊ", extraAlternates: ["घ", "ङ"]),
        DevanagariKeySpec(base: "ष", shifted: "क्ष", extraAlternates: ["स", "श"]),
        DevanagariKeySpec(base: "य", shifted: "इ", extraAlternates: ["ई", "े"]),
        DevanagariKeySpec(base: "उ", shifted: "ए", extraAlternates: ["ु", "ू", "ऊ"]),
    ]

    private static let devanagariRow2Specs: [DevanagariKeySpec] = [
        DevanagariKeySpec(base: "ब", shifted: "आ", extraAlternates: ["ओ", "औ"]),
        DevanagariKeySpec(base: "क", shifted: "ङ्क", extraAlternates: ["क़", "क्ष"]),
        DevanagariKeySpec(base: "म", shifted: "ङ्ग", extraAlternates: ["ं", "ँ"]),
        DevanagariKeySpec(base: "ा", shifted: "ँ", extraAlternates: ["ं", "े", "ै", "ो", "ौ"]),
        DevanagariKeySpec(base: "न", shifted: "द्द", extraAlternates: ["ण", "ञ", "ङ"]),
        DevanagariKeySpec(base: "ज", shifted: "झ", extraAlternates: ["ज्ञ", "ज़"]),
        DevanagariKeySpec(base: "व", shifted: "ो", extraAlternates: ["ौ", "ओ", "औ"]),
        DevanagariKeySpec(base: "प", shifted: "फ", extraAlternates: ["फ़"]),
        DevanagariKeySpec(base: "ि", shifted: "ी", extraAlternates: ["ु", "ू", "ृ"]),
    ]

    private static let devanagariRow3Specs: [DevanagariKeySpec] = [
        DevanagariKeySpec(base: "श", shifted: "क्क", extraAlternates: ["स", "श्र"]),
        DevanagariKeySpec(base: "ह", shifted: "ह्य", extraAlternates: ["र", "रु"]),
        DevanagariKeySpec(base: "अ", shifted: "ऋ", extraAlternates: ["आ", "ओ", "औ"]),
        DevanagariKeySpec(base: "ख", shifted: "ॐ", extraAlternates: ["ख़"]),
        DevanagariKeySpec(base: "द", shifted: "ौ", extraAlternates: ["ड", "ढ", "द्ध"]),
        DevanagariKeySpec(base: "ल", shifted: "द्य", extraAlternates: ["र", "रु"]),
        DevanagariKeySpec(base: "ः", shifted: "्", extraAlternates: ["ड्ड", "ऽ", "ं", "ँ"]),
    ]

    private static func devanagariCharKeys(
        _ specs: [DevanagariKeySpec],
        isShifted: Bool
    ) -> [KeyboardKeyDef] {
        specs.map { spec in
            let primary = isShifted ? spec.shifted : spec.base
            let counterpart = isShifted ? spec.base : spec.shifted
            var alternates: [String] = [counterpart]
            for extra in spec.extraAlternates where extra != primary && !alternates.contains(extra) {
                alternates.append(extra)
            }
            return KeyboardKeyDef(
                id: "dev-\(primary)",
                label: primary,
                action: .character(primary),
                accessibilityLabel: spokenLabel(for: primary),
                alternates: alternates
            )
        }
    }

    private static func devanagariRows(
        shift: ShiftState,
        languageMode: InputLanguageMode,
        showGlobeKey: Bool,
        returnKey: ReturnKeyDescriptor,
        keyboardType: InputKeyboardType
    ) -> [KeyboardRowDef] {
        let up = shift.isUpper
        let row1Keys = devanagariCharKeys(devanagariRow1Specs, isShifted: up)
        let row2Keys = devanagariCharKeys(devanagariRow2Specs, isShifted: up)
        let row3Keys: [KeyboardKeyDef] =
            [shiftKey(for: shift)]
            + devanagariCharKeys(devanagariRow3Specs, isShifted: up)
            + [backspaceKey()]

        let row4 = bottomRow(
            modeKey: KeyboardKeyDef(
                id: "to-num",
                label: "?123",
                action: .switchPage(.numbers),
                weight: 1.25,
                isFunction: true,
                accessibilityLabel: "Numbers and symbols"
            ),
            languageMode: languageMode,
            showGlobeKey: showGlobeKey,
            commaChar: commaChar(for: keyboardType),
            periodChar: "।",
            returnKey: returnKey
        )

        return [
            KeyboardRowDef(id: "dev-r1", keys: row1Keys),
            KeyboardRowDef(id: "dev-r2", keys: row2Keys, hasHalfKeyInset: true),
            KeyboardRowDef(id: "dev-r3", keys: row3Keys),
            KeyboardRowDef(id: "dev-r4", keys: row4),
        ]
    }

    private static func numbersRows(
        languageMode: InputLanguageMode,
        useNepaliNumerals: Bool,
        showGlobeKey: Bool,
        returnKey: ReturnKeyDescriptor
    ) -> [KeyboardRowDef] {
        let row1Keys: [KeyboardKeyDef] = (0..<asciiDigits.count).map { index in
            let primary = useNepaliNumerals ? devanagariDigits[index] : asciiDigits[index]
            let alternate = useNepaliNumerals ? asciiDigits[index] : devanagariDigits[index]
            return KeyboardKeyDef(
                id: "c-\(primary)",
                label: primary,
                action: .character(primary),
                accessibilityLabel: spokenLabel(for: primary),
                alternates: [alternate]
            )
        }
        let r2 = ["@", "#", "$", "_", "&", "-", "+", "(", ")", "/"]
        let r2Alternates: [String: [String]] = [
            "$": ["रू", "₹", "€", "£", "¥", "¢"],
        ]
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

        let lettersLabel = languageMode.lettersButtonLabel
        let row4 = bottomRow(
            modeKey: KeyboardKeyDef(
                id: "to-abc",
                label: lettersLabel,
                action: .switchPage(languageMode.lettersPage),
                weight: 1.25,
                isFunction: true,
                accessibilityLabel: "Letters"
            ),
            languageMode: languageMode,
            showGlobeKey: showGlobeKey,
            periodChar: ".",
            returnKey: returnKey
        )
        return [
            KeyboardRowDef(id: "num-r1", keys: row1Keys),
            KeyboardRowDef(id: "num-r2", keys: charKeys(r2, alternatesByChar: r2Alternates)),
            KeyboardRowDef(id: "num-r3", keys: row3),
            KeyboardRowDef(id: "num-r4", keys: row4),
        ]
    }

    private static func symbolsRows(
        languageMode: InputLanguageMode,
        showGlobeKey: Bool,
        returnKey: ReturnKeyDescriptor
    ) -> [KeyboardRowDef] {
        let r1 = ["~", "`", "|", "•", "√", "π", "÷", "×", "<", ">"]
        let r2 = ["रू", "₹", "€", "¥", "^", "°", "=", "{", "}", "\\"]
        let r2Alternates: [String: [String]] = [
            "रू": ["₹", "$", "€", "£", "¥", "¢"],
            "€": ["£", "¢"],
        ]
        let r3 = ["%", "©", "®", "™", "॥", "[", "]"]
        let r3Alternates: [String: [String]] = [
            "॥": ["।", "…"],
        ]

        let row3: [KeyboardKeyDef] =
            [KeyboardKeyDef(
                id: "to-num2",
                label: "?123",
                action: .switchPage(.numbers),
                weight: 1.45,
                isFunction: true,
                accessibilityLabel: "Numbers and symbols"
            )]
            + charKeys(r3, alternatesByChar: r3Alternates)
            + [backspaceKey()]

        let lettersLabel = languageMode.lettersButtonLabel
        let row4 = bottomRow(
            modeKey: KeyboardKeyDef(
                id: "to-abc2",
                label: lettersLabel,
                action: .switchPage(languageMode.lettersPage),
                weight: 1.25,
                isFunction: true,
                accessibilityLabel: "Letters"
            ),
            languageMode: languageMode,
            showGlobeKey: showGlobeKey,
            periodChar: ".",
            returnKey: returnKey
        )
        return [
            KeyboardRowDef(id: "sym-r1", keys: charKeys(r1)),
            KeyboardRowDef(id: "sym-r2", keys: charKeys(r2, alternatesByChar: r2Alternates)),
            KeyboardRowDef(id: "sym-r3", keys: row3),
            KeyboardRowDef(id: "sym-r4", keys: row4),
        ]
    }

    private static func bottomRow(
        modeKey: KeyboardKeyDef,
        languageMode: InputLanguageMode,
        showGlobeKey: Bool,
        commaChar: String = ",",
        periodChar: String,
        returnKey: ReturnKeyDescriptor
    ) -> [KeyboardKeyDef] {
        let isNepali = languageMode.isNepali
        let punctuationWeight: CGFloat = showGlobeKey ? 0.85 : 0.9
        let spaceWeight: CGFloat = showGlobeKey ? 3.35 : 4.25
        let commaAlternates = commaChar == ","
            ? (isNepali ? [";", ":", "।", "…"] : [";", ":", "…"])
            : [",", ";", ":"]
        let periodAlternates: [String]
        if periodChar == "।" {
            periodAlternates = [".", "॥", "?", "!", "…"]
        } else if isNepali {
            periodAlternates = ["।", "॥", "?", "!", "…"]
        } else {
            periodAlternates = ["?", "!", "…", "।"]
        }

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
            label: languageMode.keyLabel,
            action: .toggleLanguage,
            weight: 1.0,
            isFunction: true,
            isActive: languageMode == .traditionalDevanagari,
            accessibilityLabel: "Input language",
            accessibilityValue: languageMode.accessibilityName
        ))
        row.append(KeyboardKeyDef(
            id: "comma",
            label: commaChar,
            action: .character(commaChar),
            weight: punctuationWeight,
            isFunction: false,
            accessibilityLabel: spokenLabel(for: commaChar),
            alternates: commaAlternates
        ))
        row.append(KeyboardKeyDef(
            id: "space",
            label: languageMode.spacebarLabel,
            action: .space,
            weight: spaceWeight,
            isFunction: false,
            accessibilityLabel: "Space",
            accessibilityValue: languageMode.accessibilityName
        ))
        row.append(KeyboardKeyDef(
            id: "period",
            label: periodChar,
            action: .character(periodChar),
            weight: punctuationWeight,
            isFunction: false,
            accessibilityLabel: spokenLabel(for: periodChar),
            alternates: periodAlternates
        ))
        row.append(KeyboardKeyDef(
            id: "return",
            label: returnKey.label,
            action: .returnKey,
            weight: 1.7,
            isFunction: true,
            isProminentAction: returnKey.isAccent,
            accessibilityLabel: returnKey.accessibilityLabel
        ))
        return row
    }
}
