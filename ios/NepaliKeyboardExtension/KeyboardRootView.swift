import SwiftUI
import UIKit
import NepaliKeyboardTLM

struct KeyboardRootView: View {
    @ObservedObject var viewModel: KeyboardExtensionViewModel
    @Environment(\.colorScheme) private var colorScheme

    var body: some View {
        let palette = viewModel.theme.palette(for: colorScheme)
        VStack(spacing: 0) {
            candidateStrip(palette: palette)
            keyGrid(palette: palette)
        }
        .background(palette.background)
        .onDisappear {
            viewModel.cancelTransientInteractions()
        }
    }

    private func candidateStrip(palette: KeyboardTheme.Palette) -> some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 6) {
                if viewModel.chips.isEmpty {
                    Text(viewModel.isRomanizedNepali
                         ? (viewModel.engineReady ? "नेपाली · Offline" : "Loading Nepali engine…")
                         : "English")
                        .font(.footnote)
                        .foregroundStyle(palette.subtleText)
                        .padding(.horizontal, 10)
                } else {
                    ForEach(viewModel.chips) { chip in
                        Button {
                            viewModel.selectChip(chip)
                        } label: {
                            HStack(spacing: 4) {
                                Text(chip.text)
                                    .font(.system(size: 16, weight: chip.isPrimaryPick ? .semibold : .regular))
                                if chip.joinPrev && !chip.isLiteral {
                                    Circle()
                                        .fill(chip.isPrimaryPick ? palette.primaryChipText.opacity(0.8) : palette.primaryChipBackground)
                                        .frame(width: 5, height: 5)
                                }
                            }
                            .padding(.horizontal, 12)
                            .padding(.vertical, 6)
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
            .padding(.horizontal, 8)
            .frame(height: 44)
        }
        .background(palette.stripBackground)
    }

    private func keyGrid(palette: KeyboardTheme.Palette) -> some View {
        let rows = KeyboardLayoutCatalog.rows(
            page: viewModel.page,
            shift: viewModel.shift,
            isRomanizedNepali: viewModel.isRomanizedNepali,
            showGlobeKey: viewModel.showGlobeKey
        )
        return VStack(spacing: 8) {
            ForEach(Array(rows.enumerated()), id: \.offset) { _, row in
                HStack(spacing: 5) {
                    ForEach(row) { key in
                        keyButton(key, palette: palette)
                    }
                }
            }
        }
        .padding(.horizontal, 4)
        .padding(.top, 8)
        .padding(.bottom, 6)
    }

    @ViewBuilder
    private func keyButton(_ key: KeyboardKeyDef, palette: KeyboardTheme.Palette) -> some View {
        switch key.action {
        case .nextKeyboard:
            GlobeKeyButton(
                label: key.label,
                palette: palette,
                onPressDown: {
                    viewModel.triggerKeyPressHaptic()
                },
                onHandleInputModeList: { view, event in
                    viewModel.handleInputModeList(from: view, with: event)
                }
            )
            .frame(maxWidth: .infinity)
            .frame(height: 44)
            .layoutPriority(Double(key.weight))

        case .backspace:
            BackspaceKeyView(
                key: key,
                palette: palette,
                onPressDown: {
                    viewModel.beginBackspacePress()
                },
                onPressEnd: {
                    viewModel.endBackspacePress()
                }
            )
            .frame(maxWidth: .infinity)
            .frame(height: 44)
            .layoutPriority(Double(key.weight))

        case .space:
            SpacebarKeyView(
                key: key,
                palette: palette,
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
            .frame(maxWidth: .infinity)
            .frame(height: 44)
            .layoutPriority(Double(key.weight))

        default:
            PressKeyView(
                key: key,
                palette: palette,
                onPressDown: {
                    viewModel.triggerKeyPressHaptic()
                },
                onTrigger: {
                    viewModel.handleKey(key.action)
                }
            )
            .frame(maxWidth: .infinity)
            .frame(height: 44)
            .layoutPriority(Double(key.weight))
        }
    }
}

private func isTouchInside(_ location: CGPoint, size: CGSize, tolerance: CGFloat = 12) -> Bool {
    location.x >= -tolerance &&
    location.x <= size.width + tolerance &&
    location.y >= -tolerance &&
    location.y <= size.height + tolerance
}

private struct PressKeyView: View {
    let key: KeyboardKeyDef
    let palette: KeyboardTheme.Palette
    let onPressDown: () -> Void
    let onTrigger: () -> Void

    @State private var isPressed = false
    @State private var isTracking = false

    var body: some View {
        let normalFace = key.isFunction ? palette.actionKeyFace : palette.keyFace
        let pressedFace = key.isFunction ? palette.actionKeyFacePressed : palette.keyFacePressed

        GeometryReader { proxy in
            Text(key.label)
                .font(.system(size: key.isFunction ? 15 : 21, weight: .regular))
                .foregroundStyle(palette.keyText)
                .frame(width: proxy.size.width, height: proxy.size.height)
                .background(
                    RoundedRectangle(cornerRadius: 8, style: .continuous)
                        .fill(isPressed ? pressedFace : normalFace)
                )
                .contentShape(Rectangle())
                .gesture(
                    DragGesture(minimumDistance: 0, coordinateSpace: .local)
                        .onChanged { value in
                            if !isTracking {
                                isTracking = true
                                isPressed = true
                                onPressDown()
                            } else {
                                isPressed = isTouchInside(value.location, size: proxy.size)
                            }
                        }
                        .onEnded { value in
                            let shouldFire = isPressed && isTouchInside(value.location, size: proxy.size)
                            isPressed = false
                            isTracking = false
                            if shouldFire {
                                onTrigger()
                            }
                        }
                )
        }
        .onDisappear {
            isPressed = false
            isTracking = false
        }
    }
}

private struct BackspaceKeyView: View {
    let key: KeyboardKeyDef
    let palette: KeyboardTheme.Palette
    let onPressDown: () -> Void
    let onPressEnd: () -> Void

    @State private var isPressed = false
    @State private var isTracking = false

    var body: some View {
        let normalFace = key.isFunction ? palette.actionKeyFace : palette.keyFace
        let pressedFace = key.isFunction ? palette.actionKeyFacePressed : palette.keyFacePressed

        GeometryReader { proxy in
            Text(key.label)
                .font(.system(size: 15, weight: .regular))
                .foregroundStyle(palette.keyText)
                .frame(width: proxy.size.width, height: proxy.size.height)
                .background(
                    RoundedRectangle(cornerRadius: 8, style: .continuous)
                        .fill(isPressed ? pressedFace : normalFace)
                )
                .contentShape(Rectangle())
                .gesture(
                    DragGesture(minimumDistance: 0, coordinateSpace: .local)
                        .onChanged { value in
                            if !isTracking {
                                isTracking = true
                                isPressed = true
                                onPressDown()
                            } else if isPressed && !isTouchInside(value.location, size: proxy.size) {
                                isPressed = false
                                onPressEnd()
                            }
                        }
                        .onEnded { _ in
                            let wasPressed = isPressed
                            isPressed = false
                            isTracking = false
                            if wasPressed {
                                onPressEnd()
                            }
                        }
                )
        }
        .onDisappear {
            if isPressed || isTracking {
                isPressed = false
                isTracking = false
                onPressEnd()
            }
        }
    }
}

private struct SpacebarKeyView: View {
    let key: KeyboardKeyDef
    let palette: KeyboardTheme.Palette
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
        GeometryReader { proxy in
            Text(isTrackpadActive || isTrackpadMode ? "◀  ●  ▶" : key.label)
                .font(.system(size: isTrackpadActive || isTrackpadMode ? 13 : 15, weight: .regular))
                .foregroundStyle(isTrackpadActive || isTrackpadMode ? palette.subtleText : palette.keyText)
                .frame(width: proxy.size.width, height: proxy.size.height)
                .background(
                    RoundedRectangle(cornerRadius: 8, style: .continuous)
                        .fill(isPressed || isTrackpadActive ? palette.keyFacePressed : palette.keyFace)
                )
                .contentShape(Rectangle())
                .gesture(
                    DragGesture(minimumDistance: 0, coordinateSpace: .local)
                        .onChanged { value in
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
                                let inside = isTouchInside(value.location, size: proxy.size)
                                if !inside {
                                    isPressed = false
                                    cancelHoldTimer()
                                }
                            }
                        }
                        .onEnded { value in
                            cancelHoldTimer()
                            if isTrackpadActive {
                                isTrackpadActive = false
                                isPressed = false
                                isTracking = false
                                onTrackpadEnd()
                            } else {
                                let shouldFire = isPressed && isTouchInside(value.location, size: proxy.size)
                                isPressed = false
                                isTracking = false
                                if shouldFire {
                                    onTap()
                                }
                            }
                        }
                )
        }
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

private struct GlobeKeyButton: UIViewRepresentable {
    let label: String
    let palette: KeyboardTheme.Palette
    let onPressDown: () -> Void
    let onHandleInputModeList: (UIView, UIEvent) -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(
            normalColor: UIColor(palette.actionKeyFace),
            pressedColor: UIColor(palette.actionKeyFacePressed),
            onPressDown: onPressDown,
            onHandleInputModeList: onHandleInputModeList
        )
    }

    func makeUIView(context: Context) -> UIButton {
        let button = UIButton(type: .custom)
        button.setTitle(label, for: .normal)
        button.titleLabel?.font = UIFont.systemFont(ofSize: 15, weight: .regular)
        button.setTitleColor(UIColor(palette.keyText), for: .normal)
        button.backgroundColor = UIColor(palette.actionKeyFace)
        button.layer.cornerRadius = 8
        button.layer.cornerCurve = .continuous
        button.clipsToBounds = true
        button.accessibilityLabel = "Next Keyboard"
        button.setContentHuggingPriority(.defaultLow, for: .horizontal)
        button.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)

        let coordinator = context.coordinator
        button.addTarget(coordinator, action: #selector(Coordinator.handleTouchDown(_:)), for: .touchDown)
        button.addTarget(coordinator, action: #selector(Coordinator.handleTouchDragEnter(_:)), for: .touchDragEnter)
        button.addTarget(
            coordinator,
            action: #selector(Coordinator.handleTouchRelease(_:)),
            for: [.touchUpInside, .touchUpOutside, .touchCancel, .touchDragExit]
        )
        button.addTarget(
            coordinator,
            action: #selector(Coordinator.handleAllTouchEvents(_:forEvent:)),
            for: .allTouchEvents
        )
        return button
    }

    func updateUIView(_ uiView: UIButton, context: Context) {
        let normalColor = UIColor(palette.actionKeyFace)
        let pressedColor = UIColor(palette.actionKeyFacePressed)
        context.coordinator.normalColor = normalColor
        context.coordinator.pressedColor = pressedColor
        context.coordinator.onPressDown = onPressDown
        context.coordinator.onHandleInputModeList = onHandleInputModeList

        uiView.setTitle(label, for: .normal)
        uiView.setTitleColor(UIColor(palette.keyText), for: .normal)
        uiView.backgroundColor = uiView.isHighlighted ? pressedColor : normalColor
    }

    final class Coordinator: NSObject {
        var normalColor: UIColor
        var pressedColor: UIColor
        var onPressDown: () -> Void
        var onHandleInputModeList: (UIView, UIEvent) -> Void

        init(
            normalColor: UIColor,
            pressedColor: UIColor,
            onPressDown: @escaping () -> Void,
            onHandleInputModeList: @escaping (UIView, UIEvent) -> Void
        ) {
            self.normalColor = normalColor
            self.pressedColor = pressedColor
            self.onPressDown = onPressDown
            self.onHandleInputModeList = onHandleInputModeList
        }

        @objc func handleTouchDown(_ sender: UIButton) {
            sender.backgroundColor = pressedColor
            onPressDown()
        }

        @objc func handleTouchDragEnter(_ sender: UIButton) {
            sender.backgroundColor = pressedColor
        }

        @objc func handleTouchRelease(_ sender: UIButton) {
            sender.backgroundColor = normalColor
        }

        @objc func handleAllTouchEvents(_ sender: UIButton, forEvent event: UIEvent) {
            onHandleInputModeList(sender, event)
        }
    }
}
