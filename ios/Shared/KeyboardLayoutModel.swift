import Foundation
import NepaliKeyboardTLM

public enum KeyboardPage: Equatable, Sendable {
    case qwerty
    case numbers
    case symbols
}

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
    public let action: KeyAction
    public let weight: CGFloat
    public let isFunction: Bool
    public let isAccent: Bool

    public init(
        id: String? = nil,
        label: String,
        action: KeyAction,
        weight: CGFloat = 1.0,
        isFunction: Bool = false,
        isAccent: Bool = false
    ) {
        self.id = id ?? "\(label)-\(isFunction)"
        self.label = label
        self.action = action
        self.weight = weight
        self.isFunction = isFunction
        self.isAccent = isAccent
    }
}

public enum KeyboardLayoutCatalog {
    public static func rows(
        page: KeyboardPage,
        shift: ShiftState,
        isRomanizedNepali: Bool,
        showGlobeKey: Bool,
        returnKey: ReturnKeyDescriptor = .default
    ) -> [[KeyboardKeyDef]] {
        switch page {
        case .qwerty:
            return qwertyRows(
                shift: shift,
                isRomanizedNepali: isRomanizedNepali,
                showGlobeKey: showGlobeKey,
                returnKey: returnKey
            )
        case .numbers:
            return numbersRows(
                isRomanizedNepali: isRomanizedNepali,
                showGlobeKey: showGlobeKey,
                returnKey: returnKey
            )
        case .symbols:
            return symbolsRows(
                isRomanizedNepali: isRomanizedNepali,
                showGlobeKey: showGlobeKey,
                returnKey: returnKey
            )
        }
    }

    private static func charKeys(_ chars: [String]) -> [KeyboardKeyDef] {
        chars.map { KeyboardKeyDef(id: "c-\($0)", label: $0, action: .character($0)) }
    }

    private static func qwertyRows(
        shift: ShiftState,
        isRomanizedNepali: Bool,
        showGlobeKey: Bool,
        returnKey: ReturnKeyDescriptor
    ) -> [[KeyboardKeyDef]] {
        let up = shift.isUpper
        let r1 = ["q", "w", "e", "r", "t", "y", "u", "i", "o", "p"].map { up ? $0.uppercased() : $0 }
        let r2 = ["a", "s", "d", "f", "g", "h", "j", "k", "l"].map { up ? $0.uppercased() : $0 }
        let r3 = ["z", "x", "c", "v", "b", "n", "m"].map { up ? $0.uppercased() : $0 }

        let shiftLabel = shift == .capsLock ? "⇪" : (shift == .shifted ? "⇧" : "⇧")
        let row3: [KeyboardKeyDef] =
            [KeyboardKeyDef(id: "shift", label: shiftLabel, action: .shift, weight: 1.45, isFunction: true)]
            + charKeys(r3)
            + [KeyboardKeyDef(id: "bksp", label: "⌫", action: .backspace, weight: 1.45, isFunction: true)]

        let row4 = bottomRow(
            modeKey: KeyboardKeyDef(id: "to-num", label: "?123", action: .switchPage(.numbers), weight: 1.4, isFunction: true),
            isRomanizedNepali: isRomanizedNepali,
            showGlobeKey: showGlobeKey,
            periodChar: isRomanizedNepali ? "।" : ".",
            returnKey: returnKey
        )
        return [charKeys(r1), charKeys(r2), row3, row4]
    }

    private static func numbersRows(
        isRomanizedNepali: Bool,
        showGlobeKey: Bool,
        returnKey: ReturnKeyDescriptor
    ) -> [[KeyboardKeyDef]] {
        let r1 = ["1", "2", "3", "4", "5", "6", "7", "8", "9", "0"]
        let r2 = ["@", "#", "$", "_", "&", "-", "+", "(", ")", "/"]
        let r3 = ["*", "\"", "'", ":", ";", "!", "?"]

        let row3: [KeyboardKeyDef] =
            [KeyboardKeyDef(id: "to-sym", label: "=\\<", action: .switchPage(.symbols), weight: 1.45, isFunction: true)]
            + charKeys(r3)
            + [KeyboardKeyDef(id: "bksp", label: "⌫", action: .backspace, weight: 1.45, isFunction: true)]

        let row4 = bottomRow(
            modeKey: KeyboardKeyDef(id: "to-abc", label: "ABC", action: .switchPage(.qwerty), weight: 1.4, isFunction: true),
            isRomanizedNepali: isRomanizedNepali,
            showGlobeKey: showGlobeKey,
            periodChar: ".",
            returnKey: returnKey
        )
        return [charKeys(r1), charKeys(r2), row3, row4]
    }

    private static func symbolsRows(
        isRomanizedNepali: Bool,
        showGlobeKey: Bool,
        returnKey: ReturnKeyDescriptor
    ) -> [[KeyboardKeyDef]] {
        let r1 = ["~", "`", "|", "•", "√", "π", "÷", "×", "¶", "।"]
        let r2 = ["£", "¢", "€", "¥", "^", "°", "=", "{", "}", "\\"]
        let r3 = ["%", "©", "®", "™", "✓", "[", "]"]

        let row3: [KeyboardKeyDef] =
            [KeyboardKeyDef(id: "to-num2", label: "?123", action: .switchPage(.numbers), weight: 1.45, isFunction: true)]
            + charKeys(r3)
            + [KeyboardKeyDef(id: "bksp", label: "⌫", action: .backspace, weight: 1.45, isFunction: true)]

        let row4 = bottomRow(
            modeKey: KeyboardKeyDef(id: "to-abc2", label: "ABC", action: .switchPage(.qwerty), weight: 1.4, isFunction: true),
            isRomanizedNepali: isRomanizedNepali,
            showGlobeKey: showGlobeKey,
            periodChar: ".",
            returnKey: returnKey
        )
        return [charKeys(r1), charKeys(r2), row3, row4]
    }

    private static func bottomRow(
        modeKey: KeyboardKeyDef,
        isRomanizedNepali: Bool,
        showGlobeKey: Bool,
        periodChar: String,
        returnKey: ReturnKeyDescriptor
    ) -> [KeyboardKeyDef] {
        var row: [KeyboardKeyDef] = [modeKey]
        if showGlobeKey {
            row.append(KeyboardKeyDef(id: "globe", label: "🌐", action: .nextKeyboard, weight: 1.0, isFunction: true))
        }
        row.append(KeyboardKeyDef(id: "lang", label: isRomanizedNepali ? "ने" : "EN", action: .toggleLanguage, weight: 1.0, isFunction: true))
        row.append(KeyboardKeyDef(id: "space", label: isRomanizedNepali ? "नेपाली" : "English", action: .space, weight: showGlobeKey ? 3.7 : 4.7, isFunction: false))
        row.append(KeyboardKeyDef(id: "period", label: periodChar, action: .character(periodChar), weight: 1.0, isFunction: false))
        row.append(KeyboardKeyDef(
            id: "return",
            label: returnKey.label,
            action: .returnKey,
            weight: 1.5,
            isFunction: true,
            isAccent: returnKey.isAccent
        ))
        return row
    }
}
