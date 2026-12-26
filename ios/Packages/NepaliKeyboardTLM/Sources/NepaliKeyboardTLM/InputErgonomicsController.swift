import Foundation

/// Pure-Swift shift recommendation returned by `InputErgonomicsController`.
public enum AutoCapitalizationShift: Equatable, Sendable {
    case lower
    case shifted
    case capsLock
}

/// Pure-Swift controller managing language-mode resolution/restore, English auto-capitalization,
/// and English double-space period ergonomics.
///
/// Designed around `TextDocumentSink` so all transitions and edge cases are 100% unit-testable off-device.
public final class InputErgonomicsController {
    /// Maximum interval (in seconds) between two consecutive Space taps to trigger `". "`.
    public static let doubleSpaceThreshold: TimeInterval = 0.5

    /// The user's preferred language mode outside forced-ASCII fields.
    public private(set) var preferredLanguageMode: InputLanguageMode

    /// The active host input field profile.
    public private(set) var fieldProfile: InputFieldProfile = .default

    /// The currently active keyboard page for the focused field.
    public private(set) var activePage: KeyboardPage

    /// Optional per-field manual language override while focused on a non-secure forced-ASCII field.
    private var manualOverrideInForcedField: InputLanguageMode? = nil

    /// Monotonic timestamp of the immediately preceding qualifying single Space tap in English mode.
    private var lastSingleSpaceTimestamp: TimeInterval? = nil

    public init(preferredLanguageMode: InputLanguageMode = .romanizedNepali) {
        self.preferredLanguageMode = preferredLanguageMode
        self.activePage = preferredLanguageMode.lettersPage
    }

    public convenience init(preferredRomanizedNepali: Bool) {
        self.init(preferredLanguageMode: preferredRomanizedNepali ? .romanizedNepali : .english)
    }

    /// Effective language mode for the active field.
    ///
    /// Secure fields always stay in ASCII English. Non-secure forced-ASCII fields default
    /// to English until manually overridden for the current field. General fields use `preferredLanguageMode`.
    public var languageMode: InputLanguageMode {
        if fieldProfile.isSecureTextEntry {
            return .english
        }
        if fieldProfile.forcesTemporaryEnglish {
            return manualOverrideInForcedField ?? .english
        }
        return preferredLanguageMode
    }

    /// True when the active language mode is Romanized Nepali transliteration.
    public var isRomanizedNepali: Bool {
        languageMode == .romanizedNepali
    }

    /// True when the active language mode is Traditional Devanagari direct input.
    public var isTraditionalDevanagari: Bool {
        languageMode == .traditionalDevanagari
    }

    /// True when the keyboard is currently in automatic temporary ASCII English mode.
    public var isTemporaryEnglish: Bool {
        fieldProfile.forcesTemporaryEnglish && languageMode == .english
    }

    /// Contextual Return key descriptor for the active field.
    public var returnKeyDescriptor: ReturnKeyDescriptor {
        fieldProfile.returnKeyDescriptor
    }

    /// Default keyboard page for the active field and active language mode.
    public var initialPage: KeyboardPage {
        let base = fieldProfile.initialPage
        return base.isLettersPage ? languageMode.lettersPage : base
    }

    /// Applies an updated `InputFieldProfile`.
    ///
    /// - Parameters:
    ///   - profile: Snapshot read from `UITextInputTraits`.
    ///   - isFocusTransition: `true` on `viewWillAppear` / explicit focus change; `false` on `textDidChange`.
    /// - Returns: `true` if the profile changed or `isFocusTransition` was `true`.
    @discardableResult
    public func applyProfile(_ profile: InputFieldProfile, isFocusTransition: Bool) -> Bool {
        let profileChanged = profile != fieldProfile
        if isFocusTransition || profileChanged {
            fieldProfile = profile
            manualOverrideInForcedField = nil
            lastSingleSpaceTimestamp = nil
            activePage = initialPage
            return true
        }
        return false
    }

    /// Updates the user's preferred language mode (for example from the gear panel default selector).
    ///
    /// Preserves forced-ASCII temporary English in secure or technical fields, and updates the active
    /// letter page when currently on a letter page in a general field.
    public func setPreferredLanguageMode(_ mode: InputLanguageMode) {
        lastSingleSpaceTimestamp = nil
        preferredLanguageMode = mode
        if !fieldProfile.forcesTemporaryEnglish && activePage.isLettersPage {
            activePage = languageMode.lettersPage
        }
    }

    /// Updates the active page in response to a manual page-switch key tap.
    public func switchPage(_ page: KeyboardPage) {
        lastSingleSpaceTimestamp = nil
        activePage = page
    }

    /// Cycles the active language mode (`romanizedNepali` -> `traditionalDevanagari` -> `english`)
    /// in response to the user tapping the language key.
    ///
    /// - In secure fields, English ASCII mode remains enforced.
    /// - In non-secure forced-ASCII fields, cycles only for the current field without mutating `preferredLanguageMode`.
    /// - In general fields, updates `preferredLanguageMode`.
    /// - Preserves `.numbers`, `.symbols`, and `.emoji` pages; switches `.qwerty` <-> `.devanagari` when on a letters page.
    public func toggleLanguage() {
        lastSingleSpaceTimestamp = nil
        if fieldProfile.isSecureTextEntry {
            return
        }
        let nextMode = languageMode.next
        if fieldProfile.forcesTemporaryEnglish {
            manualOverrideInForcedField = nextMode
        } else {
            preferredLanguageMode = nextMode
        }
        if activePage.isLettersPage {
            activePage = languageMode.lettersPage
        }
    }

    /// Clears pending double-space tracking (call on any non-Space key or external edit).
    public func resetSpaceTracking() {
        lastSingleSpaceTimestamp = nil
    }

    /// Computes the recommended shift state given `documentContextBeforeInput` and the current shift state.
    ///
    /// Never auto-capitalizes while Romanized Nepali or Traditional Devanagari mode is active,
    /// or in URL, email, or password fields.
    public func recommendedShift(
        contextBeforeInput: String?,
        currentShift: AutoCapitalizationShift = .lower,
        preserveCapsLock: Bool = true
    ) -> AutoCapitalizationShift {
        if preserveCapsLock && currentShift == .capsLock {
            return .capsLock
        }
        guard languageMode == .english, fieldProfile.allowsEnglishAutoCapitalization else {
            return .lower
        }
        return Self.shouldCapitalize(
            type: fieldProfile.autocapitalizationType,
            contextBeforeInput: contextBeforeInput ?? ""
        ) ? .shifted : .lower
    }

    /// Handles a Space tap in English mode, converting two consecutive Space taps within 500 ms
    /// after an alphanumeric character into `". "` when permitted by the active field traits.
    ///
    /// - Parameters:
    ///   - sink: Document sink to read context from and write edits to.
    ///   - now: Monotonic timestamp in seconds (defaults to `ProcessInfo.processInfo.systemUptime`).
    /// - Returns: `true` if the trailing space was replaced with `". "`, `false` if a plain `" "` was inserted.
    @discardableResult
    public func handleEnglishSpace(
        in sink: TextDocumentSink,
        now: TimeInterval = ProcessInfo.processInfo.systemUptime
    ) -> Bool {
        guard languageMode == .english, fieldProfile.allowsDoubleSpacePeriod else {
            lastSingleSpaceTimestamp = nil
            sink.insertText(" ")
            return false
        }

        let before = sink.documentContextBeforeInput ?? ""

        if let lastTime = lastSingleSpaceTimestamp,
           now >= lastTime,
           (now - lastTime) <= Self.doubleSpaceThreshold,
           Self.canReplaceTrailingSpaceWithPeriod(contextBeforeInput: before) {
            sink.deleteBackward()
            sink.insertText(". ")
            lastSingleSpaceTimestamp = nil
            return true
        }

        sink.insertText(" ")
        if let lastChar = before.last, Self.isAlphanumeric(lastChar) {
            lastSingleSpaceTimestamp = now
        } else {
            lastSingleSpaceTimestamp = nil
        }
        return false
    }

    private static func shouldCapitalize(
        type: InputAutocapitalizationType,
        contextBeforeInput context: String
    ) -> Bool {
        switch type {
        case .none:
            return false
        case .allCharacters:
            return true
        case .words:
            guard let last = context.last else { return true }
            return last.isWhitespace || last.isNewline
        case .sentences:
            return isSentenceBoundary(context)
        }
    }

    private static func isSentenceBoundary(_ context: String) -> Bool {
        if context.isEmpty { return true }
        if let last = context.last, last.isNewline { return true }

        var idx = context.endIndex
        var sawHorizontalSpace = false
        while idx > context.startIndex {
            let prev = context.index(before: idx)
            let ch = context[prev]
            if ch == " " || ch == "\t" || ch == "\u{00A0}" {
                sawHorizontalSpace = true
                idx = prev
            } else {
                break
            }
        }

        if idx == context.startIndex { return true }

        let prevChar = context[context.index(before: idx)]
        if prevChar.isNewline { return true }
        if sawHorizontalSpace && (prevChar == "." || prevChar == "!" || prevChar == "?") {
            return true
        }
        return false
    }

    private static func canReplaceTrailingSpaceWithPeriod(contextBeforeInput context: String) -> Bool {
        guard context.hasSuffix(" "), context.count >= 2 else { return false }
        let idxBeforeSpace = context.index(context.endIndex, offsetBy: -2)
        return isAlphanumeric(context[idxBeforeSpace])
    }

    private static func isAlphanumeric(_ ch: Character) -> Bool {
        ch.isLetter || ch.isNumber
    }
}
