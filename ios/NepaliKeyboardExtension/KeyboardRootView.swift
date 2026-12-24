import SwiftUI
import UIKit
import NepaliKeyboardTLM

struct KeyboardRootView: View {
    @ObservedObject var viewModel: KeyboardExtensionViewModel
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.verticalSizeClass) private var verticalSizeClass

    @State private var pressedKeyID: String?
    @State private var pressedRowID: String?

    private var isCompactHeight: Bool {
        verticalSizeClass == .compact
    }

    private var stripHeight: CGFloat {
        isCompactHeight ? 34 : 44
    }

    private var keyHeight: CGFloat {
        isCompactHeight ? 33 : 42
    }

    private var rowSpacing: CGFloat {
        isCompactHeight ? 6 : 9
    }

    private var keySpacing: CGFloat {
        5
    }

    private var gridHorizontalPadding: CGFloat {
        4
    }

    private var gridTopPadding: CGFloat {
        isCompactHeight ? 6 : 8
    }

    private var gridBottomPadding: CGFloat {
        isCompactHeight ? 4 : 6
    }

    private static let keyGridHeight: CGFloat = 214

    var body: some View {
        let palette = viewModel.theme.palette(for: colorScheme)
        VStack(spacing: 0) {
            if viewModel.isSettingsOpen {
                settingsHeaderStrip(palette: palette)
                settingsPanel(palette: palette)
            } else {
                if let pending = viewModel.pendingDictationTranscript {
                    pendingDictationBanner(pending: pending, palette: palette)
                        .zIndex(3)
                } else if viewModel.showDictationSetupHint {
                    dictationSetupHintBanner(palette: palette)
                        .zIndex(3)
                }
                candidateStrip(palette: palette)
                    .zIndex(1)
                keyGrid(palette: palette)
                    .zIndex(2)
            }
        }
        .background(palette.background)
        .onDisappear {
            viewModel.cancelTransientInteractions()
        }
    }

    private func candidateStrip(palette: KeyboardTheme.Palette) -> some View {
        HStack(spacing: 0) {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 6) {
                    if viewModel.isSecureTextEntry || viewModel.chips.isEmpty {
                        if !viewModel.isRomanizedNepali {
                            Text(viewModel.isTemporaryEnglish ? "English · Auto" : "English")
                                .font(.footnote)
                                .foregroundStyle(palette.subtleText)
                                .padding(.horizontal, 10)
                        } else {
                            switch viewModel.engineState {
                            case .loading:
                                Text("Loading Nepali engine…")
                                    .font(.footnote)
                                    .foregroundStyle(palette.subtleText)
                                    .padding(.horizontal, 10)
                            case .ready:
                                Text("नेपाली · Offline")
                                    .font(.footnote)
                                    .foregroundStyle(palette.subtleText)
                                    .padding(.horizontal, 10)
                            case .failed(let message):
                                HStack(spacing: 8) {
                                    Text(message)
                                        .font(.footnote)
                                        .foregroundStyle(palette.subtleText)
                                        .lineLimit(1)
                                    Button("Retry") {
                                        viewModel.retryLoadEngine()
                                    }
                                    .font(.footnote.weight(.semibold))
                                    .padding(.horizontal, 10)
                                    .padding(.vertical, 4)
                                    .foregroundStyle(palette.primaryChipText)
                                    .background(
                                        RoundedRectangle(cornerRadius: 8, style: .continuous)
                                            .fill(palette.primaryChipBackground)
                                    )
                                    .buttonStyle(.plain)
                                }
                                .padding(.horizontal, 10)
                            }
                        }
                    } else {
                        ForEach(viewModel.chips) { chip in
                            Button {
                                viewModel.selectChip(chip)
                            } label: {
                                HStack(spacing: 4) {
                                    Text(chip.text)
                                        .font(.system(
                                            size: isCompactHeight ? 14 : 16,
                                            weight: chip.isPrimaryPick ? .semibold : .regular
                                        ))
                                    if chip.joinPrev && !chip.isLiteral {
                                        Circle()
                                            .fill(chip.isPrimaryPick ? palette.primaryChipText.opacity(0.8) : palette.primaryChipBackground)
                                            .frame(width: 5, height: 5)
                                    }
                                }
                                .padding(.horizontal, 12)
                                .padding(.vertical, isCompactHeight ? 4 : 6)
                                .foregroundStyle(chip.isPrimaryPick ? palette.primaryChipText : palette.keyText)
                                .background(
                                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                                        .fill(chip.isPrimaryPick ? palette.primaryChipBackground : palette.chipBackground)
                                )
                            }
                            .buttonStyle(.plain)
                        }
                    }
                }
                .padding(.leading, 8)
                .padding(.trailing, 4)
                .frame(height: stripHeight)
            }

            if !viewModel.isSecureTextEntry {
                Button {
                    viewModel.handleMicrophoneTap()
                } label: {
                    Image(systemName: "mic.fill")
                        .font(.system(size: 16, weight: .medium))
                        .foregroundStyle(viewModel.pendingDictationTranscript != nil ? palette.primaryChipBackground : palette.subtleText)
                        .frame(width: 36, height: stripHeight)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Nepali Voice Dictation")
            }

            Button {
                viewModel.toggleSettings()
            } label: {
                Image(systemName: "gearshape")
                    .font(.system(size: 17, weight: .medium))
                    .foregroundStyle(palette.subtleText)
                    .frame(width: 40, height: stripHeight)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Keyboard Settings")
        }
        .frame(height: stripHeight)
        .background(palette.stripBackground)
    }

    private func pendingDictationBanner(
        pending: DictationPendingTranscript,
        palette: KeyboardTheme.Palette
    ) -> some View {
        HStack(spacing: 8) {
            Image(systemName: "waveform.circle.fill")
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(palette.primaryChipBackground)

            Text(pending.text)
                .font(.footnote)
                .foregroundStyle(palette.keyText)
                .lineLimit(1)
                .truncationMode(.tail)
                .frame(maxWidth: .infinity, alignment: .leading)

            Button {
                viewModel.insertPendingDictation()
            } label: {
                Text("Insert")
                    .font(.caption.weight(.semibold))
                    .padding(.horizontal, 10)
                    .padding(.vertical, 5)
                    .foregroundStyle(palette.primaryChipText)
                    .background(
                        RoundedRectangle(cornerRadius: 8, style: .continuous)
                            .fill(palette.primaryChipBackground)
                    )
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Insert Dictated Text")

            Button {
                viewModel.dismissPendingDictation()
            } label: {
                Image(systemName: "xmark")
                    .font(.system(size: 12, weight: .semibold))
                    .foregroundStyle(palette.subtleText)
                    .frame(width: 24, height: 24)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Dismiss Dictated Text")
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 6)
        .background(palette.keyFace)
        .overlay(alignment: .bottom) {
            Rectangle()
                .fill(palette.calloutBorder)
                .frame(height: 0.5)
        }
    }

    private func dictationSetupHintBanner(palette: KeyboardTheme.Palette) -> some View {
        HStack(spacing: 8) {
            Image(systemName: "mic.slash.fill")
                .font(.system(size: 14, weight: .semibold))
                .foregroundStyle(palette.primaryChipBackground)

            Text("Enable Full Access in Settings → Keyboards → Nepali Keyboard for voice dictation, or open the Nepali Keyboard app.")
                .font(.caption2)
                .foregroundStyle(palette.keyText)
                .lineLimit(2)
                .frame(maxWidth: .infinity, alignment: .leading)

            Button {
                viewModel.dismissDictationSetupHint()
            } label: {
                Image(systemName: "xmark")
                    .font(.system(size: 12, weight: .semibold))
                    .foregroundStyle(palette.subtleText)
                    .frame(width: 24, height: 24)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Dismiss Voice Setup Hint")
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 6)
        .background(palette.keyFace)
        .overlay(alignment: .bottom) {
            Rectangle()
                .fill(palette.calloutBorder)
                .frame(height: 0.5)
        }
    }

    private func settingsHeaderStrip(palette: KeyboardTheme.Palette) -> some View {
        HStack(spacing: 8) {
            HStack(spacing: 6) {
                Image(systemName: "gearshape")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(palette.primaryChipBackground)
                Text("Keyboard Settings")
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(palette.keyText)
            }
            Spacer()
            Button {
                viewModel.closeSettings()
            } label: {
                Text("Done")
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(palette.primaryChipBackground)
                    .padding(.horizontal, 10)
                    .padding(.vertical, 6)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
        }
        .padding(.horizontal, 12)
        .frame(height: 44)
        .background(palette.stripBackground)
    }

    private func settingsPanel(palette: KeyboardTheme.Palette) -> some View {
        ScrollView(.vertical, showsIndicators: false) {
            VStack(alignment: .leading, spacing: 12) {
                VStack(alignment: .leading, spacing: 6) {
                    Text("Theme")
                        .font(.caption.weight(.medium))
                        .foregroundStyle(palette.subtleText)
                        .padding(.horizontal, 2)

                    HStack(spacing: 4) {
                        ForEach(KeyboardTheme.allCases) { option in
                            let isSelected = viewModel.theme == option
                            Button {
                                viewModel.setTheme(option)
                            } label: {
                                Text(option.displayName)
                                    .font(.footnote.weight(isSelected ? .semibold : .medium))
                                    .lineLimit(1)
                                    .minimumScaleFactor(0.8)
                                    .frame(maxWidth: .infinity)
                                    .padding(.vertical, 8)
                                    .padding(.horizontal, 4)
                                    .foregroundStyle(isSelected ? palette.primaryChipText : palette.keyText)
                                    .background(
                                        RoundedRectangle(cornerRadius: 8, style: .continuous)
                                            .fill(isSelected ? palette.primaryChipBackground : Color.clear)
                                    )
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(4)
                    .background(
                        RoundedRectangle(cornerRadius: 12, style: .continuous)
                            .fill(palette.stripBackground)
                    )
                }

                Toggle(
                    isOn: Binding(
                        get: { viewModel.joinPadayog },
                        set: { viewModel.setJoinPadayog($0) }
                    )
                ) {
                    (Text("Join Padayog postpositions ")
                        .foregroundColor(palette.keyText)
                     + Text("(ghar ko → घरको)")
                        .foregroundColor(palette.subtleText))
                        .font(.footnote)
                        .fixedSize(horizontal: false, vertical: true)
                }
                .tint(palette.primaryChipBackground)
                .padding(.horizontal, 12)
                .padding(.vertical, 10)
                .background(
                    RoundedRectangle(cornerRadius: 12, style: .continuous)
                        .fill(palette.keyFace)
                )

                Toggle(
                    isOn: Binding(
                        get: { viewModel.chatKeepEnabled },
                        set: { viewModel.setChatKeepEnabled($0) }
                    )
                ) {
                    (Text("Keep English chat slang ")
                        .foregroundColor(palette.keyText)
                     + Text("(bro, lol, esewa, lowk)")
                        .foregroundColor(palette.subtleText))
                        .font(.footnote)
                        .fixedSize(horizontal: false, vertical: true)
                }
                .tint(palette.primaryChipBackground)
                .padding(.horizontal, 12)
                .padding(.vertical, 10)
                .background(
                    RoundedRectangle(cornerRadius: 12, style: .continuous)
                        .fill(palette.keyFace)
                )

                Toggle(
                    isOn: Binding(
                        get: { viewModel.hapticsEnabled },
                        set: { viewModel.setHapticsEnabled($0) }
                    )
                ) {
                    (Text("Haptic feedback ")
                        .foregroundColor(palette.keyText)
                     + Text("(Key press vibration)")
                        .foregroundColor(palette.subtleText))
                        .font(.footnote)
                        .fixedSize(horizontal: false, vertical: true)
                }
                .tint(palette.primaryChipBackground)
                .padding(.horizontal, 12)
                .padding(.vertical, 10)
                .background(
                    RoundedRectangle(cornerRadius: 12, style: .continuous)
                        .fill(palette.keyFace)
                )

                HStack(spacing: 4) {
                    Image(systemName: "checkmark.circle")
                        .font(.caption2)
                    Text("Saved locally on-device · Full Access OFF")
                        .font(.caption2)
                }
                .foregroundStyle(palette.subtleText)
                .frame(maxWidth: .infinity, alignment: .center)
                .padding(.top, 2)
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 10)
        }
        .frame(height: Self.keyGridHeight)
    }

    private func keyGrid(palette: KeyboardTheme.Palette) -> some View {
        let rows = KeyboardLayoutCatalog.rows(
            page: viewModel.page,
            shift: viewModel.shift,
            isRomanizedNepali: viewModel.isRomanizedNepali,
            showGlobeKey: viewModel.showGlobeKey,
            returnKey: viewModel.returnKeyDescriptor
        )
        let totalGridHeight = CGFloat(rows.count) * keyHeight
            + CGFloat(max(0, rows.count - 1)) * rowSpacing

        return GeometryReader { geo in
            let totalWidth = geo.size.width
            let unitKeyWidth = max(0, (totalWidth - 9 * keySpacing) / 10)
            let halfKeyInset = (unitKeyWidth + keySpacing) / 2

            VStack(spacing: rowSpacing) {
                ForEach(rows) { row in
                    let horizontalInset: CGFloat = row.hasHalfKeyInset ? halfKeyInset : 0
                    let rowWidth = max(0, totalWidth - horizontalInset * 2)
                    let totalWeight = row.keys.reduce(CGFloat(0)) { $0 + $1.weight }
                    let totalSpacing = keySpacing * CGFloat(max(0, row.keys.count - 1))
                    let usableWidth = max(0, rowWidth - totalSpacing)

                    HStack(spacing: keySpacing) {
                        ForEach(Array(row.keys.enumerated()), id: \.element.id) { keyIndex, key in
                            let keyWidth = totalWeight > 0 ? usableWidth * (key.weight / totalWeight) : 0
                            if key.action == .nextKeyboard {
                                GlobeKeyView(
                                    palette: palette,
                                    iconSize: isCompactHeight ? 15 : 18,
                                    onPressDown: {
                                        viewModel.triggerKeyPressHaptic()
                                    },
                                    attachTarget: { button in
                                        viewModel.attachGlobeKeyTarget(to: button)
                                    }
                                )
                                .frame(width: keyWidth, height: keyHeight)
                            } else if key.action == .space {
                                SpacebarKeyView(
                                    key: key,
                                    palette: palette,
                                    width: keyWidth,
                                    height: keyHeight,
                                    isCompactHeight: isCompactHeight,
                                    isTrackpadMode: viewModel.isTrackpadMode,
                                    onPressDown: {
                                        viewModel.triggerKeyPressHaptic()
                                    },
                                    onTap: {
                                        viewModel.handleKey(.space)
                                    },
                                    onTrackpadBegin: {
                                        viewModel.beginTrackpadMode()
                                    },
                                    onTrackpadDrag: { deltaX in
                                        viewModel.updateTrackpadDrag(deltaX: deltaX)
                                    },
                                    onTrackpadEnd: {
                                        viewModel.endTrackpadMode()
                                    }
                                )
                            } else {
                                let calloutAlignment = Self.calloutAlignment(
                                    forIndex: keyIndex,
                                    count: row.keys.count,
                                    hasInset: row.hasHalfKeyInset
                                )
                                KeyCapView(
                                    key: key,
                                    palette: palette,
                                    width: keyWidth,
                                    height: keyHeight,
                                    isCompactHeight: isCompactHeight,
                                    calloutAlignment: calloutAlignment,
                                    onPressChange: { pressed in
                                        if pressed {
                                            pressedKeyID = key.id
                                            pressedRowID = row.id
                                        } else if pressedKeyID == key.id {
                                            pressedKeyID = nil
                                            pressedRowID = nil
                                        }
                                    },
                                    onPressDown: {
                                        if key.action == .backspace {
                                            viewModel.beginBackspacePress()
                                        } else {
                                            viewModel.triggerKeyPressHaptic()
                                        }
                                    },
                                    onPressEnd: {
                                        if key.action == .backspace {
                                            viewModel.endBackspacePress()
                                        }
                                    },
                                    onTrigger: {
                                        viewModel.handleKey(key.action)
                                    }
                                )
                                .zIndex(pressedKeyID == key.id ? 100 : 0)
                            }
                        }
                    }
                    .padding(.horizontal, horizontalInset)
                    .frame(width: totalWidth, height: keyHeight)
                    .zIndex(pressedRowID == row.id ? 100 : 0)
                }
            }
        }
        .frame(height: totalGridHeight)
        .padding(.horizontal, gridHorizontalPadding)
        .padding(.top, gridTopPadding)
        .padding(.bottom, gridBottomPadding)
    }

    private static func calloutAlignment(forIndex index: Int, count: Int, hasInset: Bool) -> Alignment {
        guard !hasInset else { return .top }
        if index == 0 {
            return .topLeading
        }
        if index == count - 1 {
            return .topTrailing
        }
        return .top
    }
}

private struct KeyCapView: View {
    let key: KeyboardKeyDef
    let palette: KeyboardTheme.Palette
    let width: CGFloat
    let height: CGFloat
    let isCompactHeight: Bool
    let calloutAlignment: Alignment
    let onPressChange: (Bool) -> Void
    let onPressDown: () -> Void
    let onPressEnd: () -> Void
    let onTrigger: () -> Void

    @State private var isPressed = false
    @State private var didExitBounds = false

    private var backgroundColor: Color {
        if key.isProminentAction {
            return isPressed ? palette.returnAccentBackground.opacity(0.82) : palette.returnAccentBackground
        }
        if key.isActive {
            return isPressed ? palette.pressedKeyFace : palette.activeModifierKeyFace
        }
        if key.isFunction {
            return isPressed ? palette.pressedActionKeyFace : palette.actionKeyFace
        }
        return isPressed ? palette.pressedKeyFace : palette.keyFace
    }

    private var foregroundColor: Color {
        if key.isProminentAction {
            return palette.returnAccentText
        }
        if key.isActive {
            return palette.activeModifierKeyText
        }
        return palette.keyText
    }

    private var fontSize: CGFloat {
        if key.action == .space || key.isFunction {
            return isCompactHeight ? 13 : 15
        }
        return isCompactHeight ? 18 : 22
    }

    private var fontWeight: Font.Weight {
        if key.isProminentAction {
            return .semibold
        }
        if key.isFunction || key.action == .space {
            return .medium
        }
        return .regular
    }

    var body: some View {
        let calloutHeight: CGFloat = isCompactHeight ? 36 : 48
        let calloutWidth: CGFloat = max(width + (isCompactHeight ? 10 : 14), isCompactHeight ? 38 : 44)

        ZStack {
            RoundedRectangle(cornerRadius: 7, style: .continuous)
                .fill(backgroundColor)
                .shadow(color: isPressed ? .clear : palette.keyShadow, radius: 0, x: 0, y: 1)

            if let symbol = key.systemImage {
                Image(systemName: symbol)
                    .font(.system(size: isCompactHeight ? 15 : 18, weight: key.isActive ? .semibold : .medium))
                    .foregroundStyle(foregroundColor)
            } else {
                Text(key.label)
                    .font(.system(size: fontSize, weight: fontWeight))
                    .foregroundStyle(foregroundColor)
                    .lineLimit(1)
                    .minimumScaleFactor(0.72)
                    .padding(.horizontal, key.isFunction ? 4 : 2)
            }
        }
        .frame(width: width, height: height)
        .contentShape(Rectangle())
        .overlay(alignment: calloutAlignment) {
            if isPressed && key.showsCallout {
                Text(key.label)
                    .font(.system(size: isCompactHeight ? 24 : 30, weight: .regular))
                    .foregroundStyle(palette.keyText)
                    .frame(width: calloutWidth, height: calloutHeight)
                    .background(
                        RoundedRectangle(cornerRadius: 8, style: .continuous)
                            .fill(palette.calloutBackground)
                            .overlay(
                                RoundedRectangle(cornerRadius: 8, style: .continuous)
                                    .stroke(palette.calloutBorder, lineWidth: 1)
                            )
                            .shadow(color: palette.keyShadow, radius: 4, x: 0, y: 2)
                    )
                    .offset(y: -(calloutHeight + 2))
                    .allowsHitTesting(false)
            }
        }
        .gesture(
            DragGesture(minimumDistance: 0)
                .onChanged { value in
                    let slop: CGFloat = 12
                    let isInside = value.location.x >= -slop
                        && value.location.x <= width + slop
                        && value.location.y >= -slop
                        && value.location.y <= height + slop

                    if !isPressed && !didExitBounds && isInside {
                        isPressed = true
                        onPressChange(true)
                        onPressDown()
                    } else if isPressed && !isInside {
                        isPressed = false
                        didExitBounds = true
                        onPressChange(false)
                        onPressEnd()
                    }
                }
                .onEnded { _ in
                    let wasPressed = isPressed
                    let shouldTrigger = isPressed && !didExitBounds && key.action != .backspace
                    isPressed = false
                    didExitBounds = false
                    onPressChange(false)
                    if wasPressed {
                        onPressEnd()
                    }
                    if shouldTrigger {
                        onTrigger()
                    }
                }
        )
        .onDisappear {
            if isPressed {
                isPressed = false
                onPressChange(false)
                onPressEnd()
            }
            didExitBounds = false
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(key.accessibilityLabel)
        .accessibilityValueIfPresent(key.accessibilityValue)
        .accessibilityAddTraits(.isKeyboardKey)
        .accessibilityAction {
            onTrigger()
        }
    }
}

private struct SpacebarKeyView: View {
    let key: KeyboardKeyDef
    let palette: KeyboardTheme.Palette
    let width: CGFloat
    let height: CGFloat
    let isCompactHeight: Bool
    let isTrackpadMode: Bool
    let onPressDown: () -> Void
    let onTap: () -> Void
    let onTrackpadBegin: () -> Void
    let onTrackpadDrag: (CGFloat) -> Void
    let onTrackpadEnd: () -> Void

    @State private var isPressed = false
    @State private var isTracking = false
    @State private var isTrackpadActive = false
    @State private var lastLocationX: CGFloat = 0
    @State private var holdTask: Task<Void, Never>?

    var body: some View {
        let trackpadVisual = isTrackpadActive || isTrackpadMode
        ZStack {
            RoundedRectangle(cornerRadius: 7, style: .continuous)
                .fill(isPressed || isTrackpadActive ? palette.keyFacePressed : palette.keyFace)
                .shadow(color: (isPressed || isTrackpadActive) ? .clear : palette.keyShadow, radius: 0, x: 0, y: 1)

            Text(trackpadVisual ? "◀  ●  ▶" : key.label)
                .font(.system(size: isCompactHeight ? 13 : (trackpadVisual ? 13 : 15), weight: .medium))
                .foregroundStyle(trackpadVisual ? palette.subtleText : palette.keyText)
                .lineLimit(1)
                .minimumScaleFactor(0.72)
                .padding(.horizontal, 4)
        }
        .frame(width: width, height: height)
        .contentShape(Rectangle())
        .gesture(
            DragGesture(minimumDistance: 0, coordinateSpace: .local)
                .onChanged { value in
                    let slop: CGFloat = 12
                    let isInside = value.location.x >= -slop
                        && value.location.x <= width + slop
                        && value.location.y >= -slop
                        && value.location.y <= height + slop

                    if !isTracking {
                        isTracking = true
                        isPressed = true
                        isTrackpadActive = false
                        lastLocationX = value.location.x
                        onPressDown()
                        startHoldTimer()
                    } else if isTrackpadActive {
                        let deltaX = value.location.x - lastLocationX
                        lastLocationX = value.location.x
                        onTrackpadDrag(deltaX)
                    } else {
                        lastLocationX = value.location.x
                        if !isInside {
                            isPressed = false
                            cancelHoldTimer()
                        }
                    }
                }
                .onEnded { value in
                    cancelHoldTimer()
                    let slop: CGFloat = 12
                    let isInside = value.location.x >= -slop
                        && value.location.x <= width + slop
                        && value.location.y >= -slop
                        && value.location.y <= height + slop

                    if isTrackpadActive {
                        isTrackpadActive = false
                        isPressed = false
                        isTracking = false
                        onTrackpadEnd()
                    } else {
                        let shouldFire = isPressed && isInside
                        isPressed = false
                        isTracking = false
                        if shouldFire {
                            onTap()
                        }
                    }
                }
        )
        .onChange(of: isTrackpadMode) { active in
            if !active && isTrackpadActive {
                cancelHoldTimer()
                isTrackpadActive = false
                isPressed = false
                isTracking = false
            }
        }
        .onDisappear {
            cancelHoldTimer()
            if isTrackpadActive {
                isTrackpadActive = false
                onTrackpadEnd()
            }
            isPressed = false
            isTracking = false
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(key.accessibilityLabel)
        .accessibilityValueIfPresent(key.accessibilityValue)
        .accessibilityAddTraits(.isKeyboardKey)
        .accessibilityAction {
            onTap()
        }
    }

    private func startHoldTimer() {
        cancelHoldTimer()
        holdTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 300_000_000)
            guard !Task.isCancelled, isTracking, isPressed, !isTrackpadActive else { return }
            isTrackpadActive = true
            onTrackpadBegin()
        }
    }

    private func cancelHoldTimer() {
        holdTask?.cancel()
        holdTask = nil
    }
}

private extension View {
    @ViewBuilder
    func accessibilityValueIfPresent(_ value: String?) -> some View {
        if let value {
            self.accessibilityValue(value)
        } else {
            self
        }
    }
}

private final class GlobeKeyButton: UIButton {
    var normalBackgroundColor: UIColor = .clear {
        didSet { updateAppearance() }
    }
    var pressedBackgroundColor: UIColor = .clear {
        didSet { updateAppearance() }
    }
    var shadowUIColor: UIColor = .clear {
        didSet { updateAppearance() }
    }
    var onPressDown: (() -> Void)?

    override var isHighlighted: Bool {
        didSet { updateAppearance() }
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        layer.cornerRadius = 7
        layer.cornerCurve = .continuous
        layer.shadowOffset = CGSize(width: 0, height: 1)
        layer.shadowRadius = 0
        layer.masksToBounds = false
        accessibilityLabel = "Next keyboard"
        accessibilityTraits = .keyboardKey
        setContentHuggingPriority(.defaultLow, for: .horizontal)
        setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        addTarget(self, action: #selector(handleTouchDown), for: .touchDown)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    @objc private func handleTouchDown() {
        onPressDown?()
    }

    func updateAppearance() {
        backgroundColor = isHighlighted ? pressedBackgroundColor : normalBackgroundColor
        layer.shadowColor = isHighlighted ? UIColor.clear.cgColor : shadowUIColor.cgColor
        layer.shadowOpacity = isHighlighted ? 0 : 1
    }
}

private struct GlobeKeyView: UIViewRepresentable {
    let palette: KeyboardTheme.Palette
    let iconSize: CGFloat
    let onPressDown: () -> Void
    let attachTarget: (UIButton) -> Void

    func makeUIView(context: Context) -> GlobeKeyButton {
        let button = GlobeKeyButton(type: .custom)
        configure(button)
        attachTarget(button)
        return button
    }

    func updateUIView(_ uiView: GlobeKeyButton, context: Context) {
        configure(uiView)
        attachTarget(uiView)
    }

    private func configure(_ button: GlobeKeyButton) {
        let symbolConfig = UIImage.SymbolConfiguration(pointSize: iconSize, weight: .medium)
        let image = UIImage(systemName: "globe", withConfiguration: symbolConfig)?
            .withRenderingMode(.alwaysTemplate)
        button.setImage(image, for: .normal)
        button.tintColor = UIColor(palette.keyText)
        button.normalBackgroundColor = UIColor(palette.actionKeyFace)
        button.pressedBackgroundColor = UIColor(palette.pressedActionKeyFace)
        button.shadowUIColor = UIColor(palette.keyShadow)
        button.onPressDown = onPressDown
    }
}
