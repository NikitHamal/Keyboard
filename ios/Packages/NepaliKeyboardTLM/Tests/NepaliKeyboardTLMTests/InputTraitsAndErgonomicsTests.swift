import Foundation
import XCTest
@testable import NepaliKeyboardTLM

private final class ErgonomicsMockSink: TextDocumentSink {
    var text: String = ""

    var documentContextBeforeInput: String? { text }

    func insertText(_ newText: String) {
        text.append(newText)
    }

    func deleteBackward() {
        guard !text.isEmpty else { return }
        text.removeLast()
    }

    func adjustTextPosition(byCharacterOffset offset: Int) {}
}

final class InputTraitsAndErgonomicsTests: XCTestCase {
    func testKeyboardTypeTemporaryASCIIMappings() {
        let forcedASCII: [InputKeyboardType] = [
            .URL,
            .emailAddress,
            .asciiCapable,
            .asciiCapableNumberPad,
            .numberPad,
            .decimalPad,
            .phonePad,
        ]
        for type in forcedASCII {
            XCTAssertTrue(type.requiresTemporaryASCII, "\(type) should require temporary ASCII")
            let profile = InputFieldProfile(keyboardType: type)
            XCTAssertTrue(profile.forcesTemporaryEnglish, "\(type) profile should force temporary English")
        }

        let general: [InputKeyboardType] = [
            .default,
            .numbersAndPunctuation,
            .namePhonePad,
            .twitter,
            .webSearch,
        ]
        for type in general {
            XCTAssertFalse(type.requiresTemporaryASCII, "\(type) should not force temporary ASCII")
            let profile = InputFieldProfile(keyboardType: type)
            XCTAssertFalse(profile.forcesTemporaryEnglish, "\(type) profile should not force temporary English")
        }

        // URL and email suppress English auto-cap and double-space period
        for type in [InputKeyboardType.URL, .emailAddress] {
            let profile = InputFieldProfile(keyboardType: type, autocapitalizationType: .sentences)
            XCTAssertFalse(profile.allowsEnglishAutoCapitalization)
            XCTAssertFalse(profile.allowsDoubleSpacePeriod)
        }

        // Secure fields always force ASCII and disable auto-cap & double-space
        let passwordProfile = InputFieldProfile(
            keyboardType: .default,
            returnKeyType: .done,
            autocapitalizationType: .allCharacters,
            isSecureTextEntry: true
        )
        XCTAssertTrue(passwordProfile.forcesTemporaryEnglish)
        XCTAssertFalse(passwordProfile.allowsEnglishAutoCapitalization)
        XCTAssertFalse(passwordProfile.allowsDoubleSpacePeriod)
    }

    func testReturnKeyDescriptorsForAllReturnKeyTypes() {
        let expected: [(InputReturnKeyType, String, Bool)] = [
            (.default, "↵", false),
            (.go, "Go", true),
            (.google, "Search", true),
            (.join, "Join", true),
            (.next, "Next", true),
            (.route, "Route", true),
            (.search, "Search", true),
            (.send, "Send", true),
            (.yahoo, "Search", true),
            (.done, "Done", true),
            (.emergencyCall, "Call", true),
            (.continue, "Continue", true),
        ]

        XCTAssertEqual(expected.count, InputReturnKeyType.allCases.count)
        for (returnType, label, isAccent) in expected {
            let profile = InputFieldProfile(returnKeyType: returnType)
            XCTAssertEqual(profile.returnKeyDescriptor.label, label, "Unexpected label for \(returnType)")
            XCTAssertEqual(profile.returnKeyDescriptor.isAccent, isAccent, "Unexpected accent for \(returnType)")
        }
    }

    func testLanguageModeTransitionsAndRestore() {
        let controller = InputErgonomicsController(preferredRomanizedNepali: true)
        XCTAssertTrue(controller.isRomanizedNepali)
        XCTAssertFalse(controller.isTemporaryEnglish)

        // Move to URL field -> temporary English
        let urlProfile = InputFieldProfile(keyboardType: .URL, returnKeyType: .go)
        XCTAssertTrue(controller.applyProfile(urlProfile, isFocusTransition: false))
        XCTAssertFalse(controller.isRomanizedNepali)
        XCTAssertTrue(controller.isTemporaryEnglish)
        XCTAssertEqual(controller.returnKeyDescriptor, ReturnKeyDescriptor(label: "Go", isAccent: true))

        // Manual override within URL field switches to Nepali without changing preferred language
        controller.toggleLanguage()
        XCTAssertTrue(controller.isRomanizedNepali)
        XCTAssertFalse(controller.isTemporaryEnglish)
        XCTAssertTrue(controller.preferredRomanizedNepali)

        // Same-field textDidChange preserves manual override
        XCTAssertFalse(controller.applyProfile(urlProfile, isFocusTransition: false))
        XCTAssertTrue(controller.isRomanizedNepali)

        // Explicit focus transition resets manual override back to temporary English
        XCTAssertTrue(controller.applyProfile(urlProfile, isFocusTransition: true))
        XCTAssertFalse(controller.isRomanizedNepali)
        XCTAssertTrue(controller.isTemporaryEnglish)

        // Returning to a general text field restores Romanized Nepali
        XCTAssertTrue(controller.applyProfile(.default, isFocusTransition: false))
        XCTAssertTrue(controller.isRomanizedNepali)
        XCTAssertFalse(controller.isTemporaryEnglish)

        // Secure password field forces English and rejects manual Nepali toggle
        let secureProfile = InputFieldProfile(keyboardType: .default, returnKeyType: .done, isSecureTextEntry: true)
        controller.applyProfile(secureProfile, isFocusTransition: false)
        XCTAssertFalse(controller.isRomanizedNepali)
        XCTAssertTrue(controller.isTemporaryEnglish)
        controller.toggleLanguage()
        XCTAssertFalse(controller.isRomanizedNepali)
        XCTAssertTrue(controller.isTemporaryEnglish)

        // Returning from password field restores Romanized Nepali
        controller.applyProfile(.default, isFocusTransition: false)
        XCTAssertTrue(controller.isRomanizedNepali)
        XCTAssertFalse(controller.isTemporaryEnglish)

        // User's manual English preference is preserved across forced-ASCII transitions
        controller.toggleLanguage()
        XCTAssertFalse(controller.isRomanizedNepali)
        XCTAssertFalse(controller.isTemporaryEnglish)
        XCTAssertFalse(controller.preferredRomanizedNepali)

        controller.applyProfile(InputFieldProfile(keyboardType: .emailAddress, returnKeyType: .next), isFocusTransition: false)
        XCTAssertFalse(controller.isRomanizedNepali)
        XCTAssertTrue(controller.isTemporaryEnglish)

        controller.applyProfile(.default, isFocusTransition: false)
        XCTAssertFalse(controller.isRomanizedNepali)
        XCTAssertFalse(controller.isTemporaryEnglish)
    }

    func testAutoCapitalizationBoundaries() {
        let controller = InputErgonomicsController(preferredRomanizedNepali: true)

        // Romanized Nepali never auto-capitalizes
        controller.applyProfile(InputFieldProfile(autocapitalizationType: .sentences), isFocusTransition: true)
        XCTAssertEqual(controller.recommendedShift(contextBeforeInput: ""), .lower)
        XCTAssertEqual(controller.recommendedShift(contextBeforeInput: "Hello. "), .lower)

        // Switch to manual English
        controller.toggleLanguage()
        XCTAssertFalse(controller.isRomanizedNepali)

        // .sentences boundaries
        XCTAssertEqual(controller.recommendedShift(contextBeforeInput: nil), .shifted)
        XCTAssertEqual(controller.recommendedShift(contextBeforeInput: ""), .shifted)
        XCTAssertEqual(controller.recommendedShift(contextBeforeInput: "   "), .shifted)
        XCTAssertEqual(controller.recommendedShift(contextBeforeInput: "Hello"), .lower)
        XCTAssertEqual(controller.recommendedShift(contextBeforeInput: "Hello "), .lower)
        XCTAssertEqual(controller.recommendedShift(contextBeforeInput: "Hello."), .lower)
        XCTAssertEqual(controller.recommendedShift(contextBeforeInput: "Hello. "), .shifted)
        XCTAssertEqual(controller.recommendedShift(contextBeforeInput: "Hello! "), .shifted)
        XCTAssertEqual(controller.recommendedShift(contextBeforeInput: "Hello? "), .shifted)
        XCTAssertEqual(controller.recommendedShift(contextBeforeInput: "Hello.  "), .shifted)
        XCTAssertEqual(controller.recommendedShift(contextBeforeInput: "Hello\n"), .shifted)
        XCTAssertEqual(controller.recommendedShift(contextBeforeInput: "Hello\n "), .shifted)

        // Caps lock preservation vs focus reset
        XCTAssertEqual(
            controller.recommendedShift(contextBeforeInput: "midword", currentShift: .capsLock, preserveCapsLock: true),
            .capsLock
        )
        XCTAssertEqual(
            controller.recommendedShift(contextBeforeInput: "midword", currentShift: .capsLock, preserveCapsLock: false),
            .lower
        )

        // .words boundaries
        controller.applyProfile(InputFieldProfile(autocapitalizationType: .words), isFocusTransition: false)
        XCTAssertEqual(controller.recommendedShift(contextBeforeInput: ""), .shifted)
        XCTAssertEqual(controller.recommendedShift(contextBeforeInput: "Hello"), .lower)
        XCTAssertEqual(controller.recommendedShift(contextBeforeInput: "Hello "), .shifted)
        XCTAssertEqual(controller.recommendedShift(contextBeforeInput: "Hello\n"), .shifted)

        // .allCharacters
        controller.applyProfile(InputFieldProfile(autocapitalizationType: .allCharacters), isFocusTransition: false)
        XCTAssertEqual(controller.recommendedShift(contextBeforeInput: ""), .shifted)
        XCTAssertEqual(controller.recommendedShift(contextBeforeInput: "ABC"), .shifted)

        // .none
        controller.applyProfile(InputFieldProfile(autocapitalizationType: .none), isFocusTransition: false)
        XCTAssertEqual(controller.recommendedShift(contextBeforeInput: ""), .lower)
        XCTAssertEqual(controller.recommendedShift(contextBeforeInput: "Hello. "), .lower)

        // Never auto-capitalize in URL, email, or password fields
        for suppressed in [
            InputFieldProfile(keyboardType: .URL, autocapitalizationType: .sentences),
            InputFieldProfile(keyboardType: .emailAddress, autocapitalizationType: .sentences),
            InputFieldProfile(keyboardType: .default, autocapitalizationType: .allCharacters, isSecureTextEntry: true),
        ] {
            controller.applyProfile(suppressed, isFocusTransition: true)
            XCTAssertEqual(controller.recommendedShift(contextBeforeInput: ""), .lower)
            XCTAssertEqual(controller.recommendedShift(contextBeforeInput: "Hello. "), .lower)
        }
    }

    func testDoubleSpacePeriodInEnglishMode() {
        let controller = InputErgonomicsController(preferredRomanizedNepali: false)
        let sink = ErgonomicsMockSink()
        controller.applyProfile(InputFieldProfile(autocapitalizationType: .sentences), isFocusTransition: true)

        // Double space within 500 ms after an alphanumeric word produces ". " and shifts next key
        sink.text = "Hello"
        XCTAssertFalse(controller.handleSpace(in: sink, now: 1.00))
        XCTAssertEqual(sink.text, "Hello ")
        XCTAssertEqual(controller.recommendedShift(contextBeforeInput: sink.documentContextBeforeInput), .lower)

        XCTAssertTrue(controller.handleSpace(in: sink, now: 1.35))
        XCTAssertEqual(sink.text, "Hello. ")
        XCTAssertEqual(controller.recommendedShift(contextBeforeInput: sink.documentContextBeforeInput), .shifted)

        // Third consecutive space inserts a plain space rather than another period
        XCTAssertFalse(controller.handleSpace(in: sink, now: 1.50))
        XCTAssertEqual(sink.text, "Hello.  ")

        // Exact 500 ms threshold after a digit still triggers ". "
        sink.text = "Year 2026"
        XCTAssertFalse(controller.handleSpace(in: sink, now: 2.00))
        XCTAssertTrue(controller.handleSpace(in: sink, now: 2.50))
        XCTAssertEqual(sink.text, "Year 2026. ")

        // > 500 ms gap does not trigger ". "
        sink.text = "Slow"
        XCTAssertFalse(controller.handleSpace(in: sink, now: 3.00))
        XCTAssertFalse(controller.handleSpace(in: sink, now: 3.51))
        XCTAssertEqual(sink.text, "Slow  ")

        // Non-alphanumeric before first space (punctuation / empty) does not trigger ". "
        sink.text = "Hello,"
        XCTAssertFalse(controller.handleSpace(in: sink, now: 4.00))
        XCTAssertFalse(controller.handleSpace(in: sink, now: 4.10))
        XCTAssertEqual(sink.text, "Hello,  ")

        sink.text = ""
        XCTAssertFalse(controller.handleSpace(in: sink, now: 5.00))
        XCTAssertFalse(controller.handleSpace(in: sink, now: 5.10))
        XCTAssertEqual(sink.text, "  ")

        // Intervening key resets space tracking
        sink.text = "Word"
        XCTAssertFalse(controller.handleSpace(in: sink, now: 6.00))
        controller.resetSpaceTracking()
        XCTAssertFalse(controller.handleSpace(in: sink, now: 6.10))
        XCTAssertEqual(sink.text, "Word  ")
    }

    func testDoubleSpaceDandaInRomanizedNepaliMode() {
        let controller = InputErgonomicsController(preferredRomanizedNepali: true)
        let sink = ErgonomicsMockSink()
        controller.applyProfile(.default, isFocusTransition: true)

        // Devanagari word ending with a combining vowel sign (matra) inserts "। "
        sink.text = "नमस्ते"
        XCTAssertFalse(controller.handleSpace(in: sink, now: 1.00))
        XCTAssertEqual(sink.text, "नमस्ते ")
        XCTAssertTrue(controller.handleSpace(in: sink, now: 1.30))
        XCTAssertEqual(sink.text, "नमस्ते। ")

        // Third consecutive space inserts a plain space rather than another danda
        XCTAssertFalse(controller.handleSpace(in: sink, now: 1.45))
        XCTAssertEqual(sink.text, "नमस्ते।  ")

        // Devanagari word ending with matra + chandrabindu inserts "। "
        sink.text = "काठमाडौँ"
        XCTAssertFalse(controller.handleSpace(in: sink, now: 2.00))
        XCTAssertTrue(controller.handleSpace(in: sink, now: 2.25))
        XCTAssertEqual(sink.text, "काठमाडौँ। ")

        // Devanagari digits trigger "। " at the exact 500 ms threshold
        sink.text = "२०८३"
        XCTAssertFalse(controller.handleSpace(in: sink, now: 3.00))
        XCTAssertTrue(controller.handleSpace(in: sink, now: 3.50))
        XCTAssertEqual(sink.text, "२०८३। ")

        // > 500 ms gap does not insert danda
        sink.text = "नेपाल"
        XCTAssertFalse(controller.handleSpace(in: sink, now: 4.00))
        XCTAssertFalse(controller.handleSpace(in: sink, now: 4.51))
        XCTAssertEqual(sink.text, "नेपाल  ")

        // Trailing Devanagari danda or punctuation rejects double-space danda
        sink.text = "नमस्ते।"
        XCTAssertFalse(controller.handleSpace(in: sink, now: 5.00))
        XCTAssertFalse(controller.handleSpace(in: sink, now: 5.15))
        XCTAssertEqual(sink.text, "नमस्ते।  ")

        sink.text = "नमस्ते,"
        XCTAssertFalse(controller.handleSpace(in: sink, now: 6.00))
        XCTAssertFalse(controller.handleSpace(in: sink, now: 6.15))
        XCTAssertEqual(sink.text, "नमस्ते,  ")
    }

    func testDoubleSpacePunctuationSuppressedInTechnicalAndSecureFields() {
        let sink = ErgonomicsMockSink()

        // URL, email, and password fields suppress double-space punctuation in English mode
        for profile in [
            InputFieldProfile(keyboardType: .URL),
            InputFieldProfile(keyboardType: .emailAddress),
            InputFieldProfile(keyboardType: .default, isSecureTextEntry: true),
        ] {
            let controller = InputErgonomicsController(preferredRomanizedNepali: false)
            controller.applyProfile(profile, isFocusTransition: true)
            sink.text = "test"
            XCTAssertFalse(controller.handleSpace(in: sink, now: 1.00))
            XCTAssertFalse(controller.handleSpace(in: sink, now: 1.20))
            XCTAssertEqual(sink.text, "test  ", "Double-space should be suppressed for \(profile)")
        }

        // URL and email fields also suppress double-space danda even if manually overridden to Nepali
        for profile in [
            InputFieldProfile(keyboardType: .URL),
            InputFieldProfile(keyboardType: .emailAddress),
        ] {
            let controller = InputErgonomicsController(preferredRomanizedNepali: true)
            controller.applyProfile(profile, isFocusTransition: true)
            controller.toggleLanguage()
            XCTAssertTrue(controller.isRomanizedNepali)
            sink.text = "नमस्ते"
            XCTAssertFalse(controller.handleSpace(in: sink, now: 1.00))
            XCTAssertFalse(controller.handleSpace(in: sink, now: 1.20))
            XCTAssertEqual(sink.text, "नमस्ते  ", "Double-space danda should be suppressed for \(profile)")
        }
    }

    func testTimedShiftDoubleTapCapsLock() {
        let controller = InputErgonomicsController(preferredRomanizedNepali: false)
        controller.applyProfile(InputFieldProfile(autocapitalizationType: .sentences), isFocusTransition: true)

        // Auto-shifted start of sentence: single Shift tap lowers without locking Caps Lock
        var shift = controller.recommendedShift(contextBeforeInput: "")
        XCTAssertEqual(shift, .shifted)
        shift = controller.handleShiftTap(currentShift: shift, now: 1.00)
        XCTAssertEqual(shift, .lower)

        // Rapid double-tap from .lower enters .capsLock
        shift = controller.handleShiftTap(currentShift: .lower, now: 2.00)
        XCTAssertEqual(shift, .shifted)
        shift = controller.handleShiftTap(currentShift: shift, now: 2.25)
        XCTAssertEqual(shift, .capsLock)

        // Single tap from .capsLock releases to .lower
        shift = controller.handleShiftTap(currentShift: shift, now: 2.35)
        XCTAssertEqual(shift, .lower)

        // Exact threshold boundary (0.35 s) still locks .capsLock
        shift = controller.handleShiftTap(currentShift: .lower, now: 3.00)
        XCTAssertEqual(shift, .shifted)
        shift = controller.handleShiftTap(currentShift: shift, now: 3.35)
        XCTAssertEqual(shift, .capsLock)

        // Slow second tap (> 0.35 s) returns to .lower instead of .capsLock
        shift = controller.handleShiftTap(currentShift: .lower, now: 4.00)
        XCTAssertEqual(shift, .shifted)
        shift = controller.handleShiftTap(currentShift: shift, now: 4.36)
        XCTAssertEqual(shift, .lower)

        // Intervening non-Shift key clears pending double-tap window
        shift = controller.handleShiftTap(currentShift: .lower, now: 5.00)
        XCTAssertEqual(shift, .shifted)
        controller.resetShiftTracking()
        shift = controller.handleShiftTap(currentShift: shift, now: 5.10)
        XCTAssertEqual(shift, .lower)

        // Page switch clears pending double-tap window
        shift = controller.handleShiftTap(currentShift: .lower, now: 6.00)
        XCTAssertEqual(shift, .shifted)
        controller.switchPage(.numbers)
        shift = controller.handleShiftTap(currentShift: shift, now: 6.10)
        XCTAssertEqual(shift, .lower)

        // Language toggle clears pending double-tap window
        shift = controller.handleShiftTap(currentShift: .lower, now: 7.00)
        XCTAssertEqual(shift, .shifted)
        controller.toggleLanguage()
        shift = controller.handleShiftTap(currentShift: shift, now: 7.10)
        XCTAssertEqual(shift, .lower)

        // Focus transition clears pending double-tap window
        shift = controller.handleShiftTap(currentShift: .lower, now: 8.00)
        XCTAssertEqual(shift, .shifted)
        controller.applyProfile(.default, isFocusTransition: true)
        shift = controller.handleShiftTap(currentShift: shift, now: 8.10)
        XCTAssertEqual(shift, .lower)

        // Space clears pending double-tap window
        let sink = ErgonomicsMockSink()
        shift = controller.handleShiftTap(currentShift: .lower, now: 9.00)
        XCTAssertEqual(shift, .shifted)
        controller.handleSpace(in: sink, now: 9.05)
        shift = controller.handleShiftTap(currentShift: shift, now: 9.10)
        XCTAssertEqual(shift, .lower)
    }

    func testSpaceAutoReturnsFromNumbersAndSymbolsToQwertyOnlyForQwertyInitialFields() {
        let sink = ErgonomicsMockSink()

        // Letter-first fields return from .numbers and .symbols to .qwerty on Space
        for profile in [
            InputFieldProfile(keyboardType: .default),
            InputFieldProfile(keyboardType: .URL),
            InputFieldProfile(keyboardType: .emailAddress),
            InputFieldProfile(keyboardType: .default, isSecureTextEntry: true),
        ] {
            for preferredNepali in [true, false] {
                let controller = InputErgonomicsController(preferredRomanizedNepali: preferredNepali)
                controller.applyProfile(profile, isFocusTransition: true)
                XCTAssertEqual(controller.activePage, .qwerty)

                controller.switchPage(.numbers)
                XCTAssertEqual(controller.activePage, .numbers)
                sink.text = "123"
                controller.handleSpace(in: sink, now: 1.00)
                XCTAssertEqual(controller.activePage, .qwerty, "Space should return .numbers -> .qwerty for \(profile)")

                controller.switchPage(.symbols)
                XCTAssertEqual(controller.activePage, .symbols)
                sink.text = "#"
                controller.handleSpace(in: sink, now: 2.00)
                XCTAssertEqual(controller.activePage, .qwerty, "Space should return .symbols -> .qwerty for \(profile)")

                // Emoji page is unaffected by Space auto-return
                controller.switchPage(.emoji)
                controller.handleSpace(in: sink, now: 3.00)
                XCTAssertEqual(controller.activePage, .emoji)
            }
        }

        // Numeric-first fields stay on .numbers (and .symbols) when Space is tapped
        for numericType in [
            InputKeyboardType.numberPad,
            .decimalPad,
            .phonePad,
            .asciiCapableNumberPad,
            .numbersAndPunctuation,
        ] {
            let controller = InputErgonomicsController(preferredRomanizedNepali: false)
            controller.applyProfile(InputFieldProfile(keyboardType: numericType), isFocusTransition: true)
            XCTAssertEqual(controller.activePage, .numbers)

            sink.text = "42"
            controller.handleSpace(in: sink, now: 1.00)
            XCTAssertEqual(controller.activePage, .numbers, "Numeric-first field \(numericType) should stay on .numbers")

            controller.switchPage(.symbols)
            controller.handleSpace(in: sink, now: 2.00)
            XCTAssertEqual(controller.activePage, .symbols, "Numeric-first field \(numericType) should not jump to .qwerty")
        }
    }

    func testInitialPageMappingsForAllKeyboardTypes() {
        let expected: [(InputKeyboardType, KeyboardPage)] = [
            (.default, .qwerty),
            (.asciiCapable, .qwerty),
            (.numbersAndPunctuation, .numbers),
            (.URL, .qwerty),
            (.numberPad, .numbers),
            (.phonePad, .numbers),
            (.namePhonePad, .qwerty),
            (.emailAddress, .qwerty),
            (.decimalPad, .numbers),
            (.twitter, .qwerty),
            (.webSearch, .qwerty),
            (.asciiCapableNumberPad, .numbers),
        ]

        XCTAssertEqual(expected.count, InputKeyboardType.allCases.count)
        let controller = InputErgonomicsController(preferredRomanizedNepali: true)
        for (keyboardType, expectedPage) in expected {
            XCTAssertEqual(keyboardType.initialPage, expectedPage, "Unexpected initialPage for \(keyboardType)")
            let profile = InputFieldProfile(keyboardType: keyboardType)
            XCTAssertEqual(profile.initialPage, expectedPage, "Unexpected profile.initialPage for \(keyboardType)")

            XCTAssertTrue(controller.applyProfile(profile, isFocusTransition: true))
            XCTAssertEqual(controller.initialPage, expectedPage, "Unexpected controller.initialPage for \(keyboardType)")
            XCTAssertEqual(controller.activePage, expectedPage, "Unexpected controller.activePage for \(keyboardType)")
        }
    }

    func testFocusAndProfileTransitionsResetPageWhileSameFieldPreservesManualSwitch() {
        let controller = InputErgonomicsController(preferredRomanizedNepali: true)
        let defaultProfile = InputFieldProfile(keyboardType: .default)
        let otpProfile = InputFieldProfile(keyboardType: .numberPad)
        let decimalProfile = InputFieldProfile(keyboardType: .decimalPad)

        // Start in default text field on .qwerty
        XCTAssertTrue(controller.applyProfile(defaultProfile, isFocusTransition: true))
        XCTAssertEqual(controller.activePage, .qwerty)

        // Manual switch to .numbers and .symbols is preserved across same-field textDidChange
        controller.switchPage(.numbers)
        XCTAssertEqual(controller.activePage, .numbers)
        XCTAssertFalse(controller.applyProfile(defaultProfile, isFocusTransition: false))
        XCTAssertEqual(controller.activePage, .numbers)

        controller.switchPage(.symbols)
        XCTAssertEqual(controller.activePage, .symbols)
        XCTAssertFalse(controller.applyProfile(defaultProfile, isFocusTransition: false))
        XCTAssertEqual(controller.activePage, .symbols)

        // Focus transition on default field resets stale .symbols back to .qwerty
        XCTAssertTrue(controller.applyProfile(defaultProfile, isFocusTransition: true))
        XCTAssertEqual(controller.activePage, .qwerty)

        // Switching to a numeric field opens .numbers automatically in temporary English
        XCTAssertTrue(controller.applyProfile(otpProfile, isFocusTransition: false))
        XCTAssertEqual(controller.activePage, .numbers)
        XCTAssertTrue(controller.isTemporaryEnglish)
        XCTAssertFalse(controller.isRomanizedNepali)

        // Manual switch to .qwerty inside numeric field is preserved on same-field textDidChange
        controller.switchPage(.qwerty)
        XCTAssertFalse(controller.applyProfile(otpProfile, isFocusTransition: false))
        XCTAssertEqual(controller.activePage, .qwerty)

        // Moving to another numeric profile resets page back to .numbers
        XCTAssertTrue(controller.applyProfile(decimalProfile, isFocusTransition: false))
        XCTAssertEqual(controller.activePage, .numbers)

        // Moving from .numbers or .symbols back to .default resets to .qwerty and restores Nepali
        controller.switchPage(.symbols)
        XCTAssertTrue(controller.applyProfile(defaultProfile, isFocusTransition: false))
        XCTAssertEqual(controller.activePage, .qwerty)
        XCTAssertTrue(controller.isRomanizedNepali)
        XCTAssertFalse(controller.isTemporaryEnglish)
    }

    func testToggleLanguagePreservesActivePageForAllKeyboardTypes() {
        for keyboardType in InputKeyboardType.allCases {
            let controller = InputErgonomicsController(preferredRomanizedNepali: true)
            let profile = InputFieldProfile(keyboardType: keyboardType)
            controller.applyProfile(profile, isFocusTransition: true)

            // Toggling language while on .numbers stays on .numbers
            controller.switchPage(.numbers)
            let beforeNepali = controller.isRomanizedNepali
            controller.toggleLanguage()
            XCTAssertEqual(controller.activePage, .numbers, "toggleLanguage should keep .numbers for \(keyboardType)")
            XCTAssertEqual(controller.isRomanizedNepali, !beforeNepali, "toggleLanguage should flip language for \(keyboardType)")

            // Toggling back stays on .numbers
            controller.toggleLanguage()
            XCTAssertEqual(controller.activePage, .numbers, "second toggleLanguage should keep .numbers for \(keyboardType)")
            XCTAssertEqual(controller.isRomanizedNepali, beforeNepali)

            // Toggling language while on .symbols stays on .symbols
            controller.switchPage(.symbols)
            controller.toggleLanguage()
            XCTAssertEqual(controller.activePage, .symbols, "toggleLanguage should keep .symbols for \(keyboardType)")
        }

        // Secure field keeps .numbers/.symbols active even though language stays English
        let secureController = InputErgonomicsController(preferredRomanizedNepali: true)
        secureController.applyProfile(InputFieldProfile(keyboardType: .default, isSecureTextEntry: true), isFocusTransition: true)
        secureController.switchPage(.numbers)
        secureController.toggleLanguage()
        XCTAssertEqual(secureController.activePage, .numbers)
        XCTAssertFalse(secureController.isRomanizedNepali)
        XCTAssertTrue(secureController.isTemporaryEnglish)
    }
}
