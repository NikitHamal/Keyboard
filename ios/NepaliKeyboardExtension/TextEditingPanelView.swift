import SwiftUI
import NepaliKeyboardTLM

/// Cursor-navigation, delete, and clipboard editing panel rendered inside the keyboard's `keyGridHeight`.
struct TextEditingPanelView: View {
    let lettersButtonLabel: String
    let palette: KeyboardTheme.Palette
    let panelHeight: CGFloat
    let isCompactHeight: Bool
    let hasFullAccess: Bool
    let isSecureTextEntry: Bool
    let hasSelectedText: Bool
    let onReturnToLetters: () -> Void
    let onMoveLeftPressDown: () -> Void
    let onMoveLeftPressEnd: () -> Void
    let onMoveLeftTap: () -> Void
    let onMoveRightPressDown: () -> Void
    let onMoveRightPressEnd: () -> Void
    let onMoveRightTap: () -> Void
    let onWordLeft: () -> Void
    let onWordRight: () -> Void
    let onLineStart: () -> Void
    let onLineEnd: () -> Void
    let onBackspacePressDown: () -> Void
    let onBackspacePressEnd: () -> Void
    let onBackspaceTap: () -> Void
    let onForwardDeletePressDown: () -> Void
    let onForwardDeletePressEnd: () -> Void
    let onForwardDeleteTap: () -> Void
    let onCopy: () -> Void
    let onCut: () -> Void
    let onPasteText: (String) -> Void
    let onClipboardRequiresFullAccess: () -> Void

    private var clipboardAvailability: TextEditingClipboardAvailability {
        TextEditingEngine.clipboardAvailability(
            hasFullAccess: hasFullAccess,
            isSecureTextEntry: isSecureTextEntry
        )
    }

    private var rowSpacing: CGFloat {
        isCompactHeight ? 5 : 7
    }

    private var tileSpacing: CGFloat {
        isCompactHeight ? 5 : 6
    }

    private var headerHeight: CGFloat {
        isCompactHeight ? 26 : 32
    }

    var body: some View {
        VStack(spacing: rowSpacing) {
            headerBar

            // Row 1: Line & Word boundary jumps
            HStack(spacing: tileSpacing) {
                EditingActionTile(
                    systemImage: "arrow.left.to.line",
                    label: "Start",
                    accessibilityLabel: "Jump to line start",
                    palette: palette,
                    isCompactHeight: isCompactHeight,
                    isFunctionStyle: true,
                    isEnabled: true,
                    onTap: onLineStart
                )
                EditingActionTile(
                    systemImage: "chevron.left.2",
                    label: "Word",
                    accessibilityLabel: "Jump one word left",
                    palette: palette,
                    isCompactHeight: isCompactHeight,
                    isFunctionStyle: true,
                    isEnabled: true,
                    onTap: onWordLeft
                )
                EditingActionTile(
                    systemImage: "chevron.right.2",
                    label: "Word",
                    accessibilityLabel: "Jump one word right",
                    palette: palette,
                    isCompactHeight: isCompactHeight,
                    isFunctionStyle: true,
                    isEnabled: true,
                    onTap: onWordRight
                )
                EditingActionTile(
                    systemImage: "arrow.right.to.line",
                    label: "End",
                    accessibilityLabel: "Jump to line end",
                    palette: palette,
                    isCompactHeight: isCompactHeight,
                    isFunctionStyle: true,
                    isEnabled: true,
                    onTap: onLineEnd
                )
            }
            .frame(maxHeight: .infinity)

            // Row 2: Repeating Backspace, Character Left/Right, Forward-Delete
            HStack(spacing: tileSpacing) {
                RepeatingEditingTile(
                    systemImage: "delete.left",
                    accessibilityLabel: "Backspace",
                    palette: palette,
                    isCompactHeight: isCompactHeight,
                    isFunctionStyle: true,
                    onPressDown: onBackspacePressDown,
                    onPressEnd: onBackspacePressEnd,
                    onAccessibilityTap: onBackspaceTap
                )
                RepeatingEditingTile(
                    systemImage: "chevron.left",
                    accessibilityLabel: "Move cursor left",
                    palette: palette,
                    isCompactHeight: isCompactHeight,
                    isFunctionStyle: false,
                    onPressDown: onMoveLeftPressDown,
                    onPressEnd: onMoveLeftPressEnd,
                    onAccessibilityTap: onMoveLeftTap
                )
                RepeatingEditingTile(
                    systemImage: "chevron.right",
                    accessibilityLabel: "Move cursor right",
                    palette: palette,
                    isCompactHeight: isCompactHeight,
                    isFunctionStyle: false,
                    onPressDown: onMoveRightPressDown,
                    onPressEnd: onMoveRightPressEnd,
                    onAccessibilityTap: onMoveRightTap
                )
                RepeatingEditingTile(
                    systemImage: "delete.right",
                    accessibilityLabel: "Forward delete",
                    palette: palette,
                    isCompactHeight: isCompactHeight,
                    isFunctionStyle: true,
                    onPressDown: onForwardDeletePressDown,
                    onPressEnd: onForwardDeletePressEnd,
                    onAccessibilityTap: onForwardDeleteTap
                )
            }
            .frame(maxHeight: .infinity)

            // Row 3: Clipboard actions (Cut, Copy, Paste)
            HStack(spacing: tileSpacing) {
                cutTile
                copyTile
                pasteTile
            }
            .frame(maxHeight: .infinity)
        }
        .padding(.horizontal, 6)
        .padding(.vertical, isCompactHeight ? 4 : 6)
        .frame(height: panelHeight)
        .background(palette.background)
        .clipped()
    }

    private var headerBar: some View {
        HStack(spacing: 6) {
            HStack(spacing: 5) {
                Image(systemName: "text.cursor")
                    .font(.system(size: isCompactHeight ? 12 : 14, weight: .semibold))
                    .foregroundStyle(palette.primaryChipBackground)
                Text("Text Editing")
                    .font(.system(size: isCompactHeight ? 12 : 14, weight: .semibold))
                    .foregroundStyle(palette.keyText)
                    .lineLimit(1)
            }
            .padding(.leading, 4)

            Spacer()

            Button {
                onReturnToLetters()
            } label: {
                Text(lettersButtonLabel)
                    .font(.system(size: isCompactHeight ? 12 : 13, weight: .semibold))
                    .foregroundStyle(palette.keyText)
                    .lineLimit(1)
                    .minimumScaleFactor(0.8)
                    .padding(.horizontal, isCompactHeight ? 12 : 14)
                    .frame(height: headerHeight)
                    .background(
                        RoundedRectangle(cornerRadius: 7, style: .continuous)
                            .fill(palette.actionKeyFace)
                            .shadow(color: palette.keyShadow, radius: 0, x: 0, y: 1)
                    )
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Return to letters")
            .accessibilityAddTraits(.isKeyboardKey)
        }
        .frame(height: headerHeight)
    }

    @ViewBuilder
    private var cutTile: some View {
        switch clipboardAvailability {
        case .available:
            EditingActionTile(
                systemImage: "scissors",
                label: "Cut",
                accessibilityLabel: "Cut selected text",
                palette: palette,
                isCompactHeight: isCompactHeight,
                isFunctionStyle: false,
                isEnabled: hasSelectedText,
                onTap: onCut
            )
        case .requiresFullAccess:
            EditingActionTile(
                systemImage: "scissors",
                label: "Cut",
                accessibilityLabel: "Cut (requires Full Access)",
                palette: palette,
                isCompactHeight: isCompactHeight,
                isFunctionStyle: false,
                isEnabled: true,
                isDimmed: true,
                onTap: onClipboardRequiresFullAccess
            )
        case .disabledInSecureField:
            EditingActionTile(
                systemImage: "scissors",
                label: "Cut",
                accessibilityLabel: "Cut disabled in password field",
                palette: palette,
                isCompactHeight: isCompactHeight,
                isFunctionStyle: false,
                isEnabled: false,
                onTap: {}
            )
        }
    }

    @ViewBuilder
    private var copyTile: some View {
        switch clipboardAvailability {
        case .available:
            EditingActionTile(
                systemImage: "doc.on.doc",
                label: "Copy",
                accessibilityLabel: "Copy selected text",
                palette: palette,
                isCompactHeight: isCompactHeight,
                isFunctionStyle: false,
                isEnabled: hasSelectedText,
                onTap: onCopy
            )
        case .requiresFullAccess:
            EditingActionTile(
                systemImage: "doc.on.doc",
                label: "Copy",
                accessibilityLabel: "Copy (requires Full Access)",
                palette: palette,
                isCompactHeight: isCompactHeight,
                isFunctionStyle: false,
                isEnabled: true,
                isDimmed: true,
                onTap: onClipboardRequiresFullAccess
            )
        case .disabledInSecureField:
            EditingActionTile(
                systemImage: "doc.on.doc",
                label: "Copy",
                accessibilityLabel: "Copy disabled in password field",
                palette: palette,
                isCompactHeight: isCompactHeight,
                isFunctionStyle: false,
                isEnabled: false,
                onTap: {}
            )
        }
    }

    @ViewBuilder
    private var pasteTile: some View {
        switch clipboardAvailability {
        case .available:
            PasteControlView(
                style: .tile,
                palette: palette,
                onPasteText: onPasteText
            )
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(
                RoundedRectangle(cornerRadius: 7, style: .continuous)
                    .fill(palette.keyFace)
                    .shadow(color: palette.keyShadow, radius: 0, x: 0, y: 1)
            )
            .clipShape(RoundedRectangle(cornerRadius: 7, style: .continuous))
        case .requiresFullAccess:
            EditingActionTile(
                systemImage: "doc.on.clipboard",
                label: "Paste",
                accessibilityLabel: "Paste (requires Full Access)",
                palette: palette,
                isCompactHeight: isCompactHeight,
                isFunctionStyle: false,
                isEnabled: true,
                isDimmed: true,
                onTap: onClipboardRequiresFullAccess
            )
        case .disabledInSecureField:
            EditingActionTile(
                systemImage: "doc.on.clipboard",
                label: "Paste",
                accessibilityLabel: "Paste disabled in password field",
                palette: palette,
                isCompactHeight: isCompactHeight,
                isFunctionStyle: false,
                isEnabled: false,
                onTap: {}
            )
        }
    }
}

private struct EditingActionTile: View {
    let systemImage: String
    let label: String
    let accessibilityLabel: String
    let palette: KeyboardTheme.Palette
    let isCompactHeight: Bool
    let isFunctionStyle: Bool
    let isEnabled: Bool
    var isDimmed: Bool = false
    let onTap: () -> Void

    private var fillColor: Color {
        isFunctionStyle ? palette.actionKeyFace : palette.keyFace
    }

    var body: some View {
        Button {
            guard isEnabled else { return }
            onTap()
        } label: {
            HStack(spacing: isCompactHeight ? 3 : 5) {
                Image(systemName: systemImage)
                    .font(.system(size: isCompactHeight ? 13 : 15, weight: .medium))
                Text(label)
                    .font(.system(size: isCompactHeight ? 11 : 13, weight: .medium))
                    .lineLimit(1)
                    .minimumScaleFactor(0.75)
            }
            .foregroundStyle(palette.keyText)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(
                RoundedRectangle(cornerRadius: 7, style: .continuous)
                    .fill(fillColor)
                    .shadow(color: isEnabled ? palette.keyShadow : .clear, radius: 0, x: 0, y: 1)
            )
            .opacity(isEnabled ? (isDimmed ? 0.62 : 1.0) : 0.42)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(!isEnabled)
        .accessibilityLabel(accessibilityLabel)
        .accessibilityAddTraits(.isKeyboardKey)
    }
}

private struct RepeatingEditingTile: View {
    let systemImage: String
    let accessibilityLabel: String
    let palette: KeyboardTheme.Palette
    let isCompactHeight: Bool
    let isFunctionStyle: Bool
    let onPressDown: () -> Void
    let onPressEnd: () -> Void
    let onAccessibilityTap: () -> Void

    @State private var isPressed = false
    @State private var didExitBounds = false

    private var backgroundColor: Color {
        if isFunctionStyle {
            return isPressed ? palette.actionKeyFacePressed : palette.actionKeyFace
        }
        return isPressed ? palette.keyFacePressed : palette.keyFace
    }

    var body: some View {
        GeometryReader { geo in
            ZStack {
                RoundedRectangle(cornerRadius: 7, style: .continuous)
                    .fill(backgroundColor)
                    .shadow(color: isPressed ? .clear : palette.keyShadow, radius: 0, x: 0, y: 1)

                Image(systemName: systemImage)
                    .font(.system(size: isCompactHeight ? 15 : 18, weight: .medium))
                    .foregroundStyle(palette.keyText)
            }
            .frame(width: geo.size.width, height: geo.size.height)
            .contentShape(Rectangle())
            .gesture(
                DragGesture(minimumDistance: 0)
                    .onChanged { value in
                        let slop: CGFloat = 12
                        let isInside = value.location.x >= -slop
                            && value.location.x <= geo.size.width + slop
                            && value.location.y >= -slop
                            && value.location.y <= geo.size.height + slop

                        if !isPressed && !didExitBounds && isInside {
                            isPressed = true
                            onPressDown()
                        } else if isPressed && !isInside {
                            isPressed = false
                            didExitBounds = true
                            onPressEnd()
                        }
                    }
                    .onEnded { _ in
                        let wasPressed = isPressed
                        isPressed = false
                        didExitBounds = false
                        if wasPressed {
                            onPressEnd()
                        }
                    }
            )
            .onDisappear {
                if isPressed {
                    isPressed = false
                    onPressEnd()
                }
                didExitBounds = false
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(accessibilityLabel)
        .accessibilityAddTraits(.isKeyboardKey)
        .accessibilityAction {
            onAccessibilityTap()
        }
    }
}
