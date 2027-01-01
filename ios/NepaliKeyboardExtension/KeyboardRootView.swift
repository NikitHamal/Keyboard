import SwiftUI
import UIKit
import NepaliKeyboardTLM

struct KeyboardMetrics: Equatable {
    let horizontalSizeClass: UserInterfaceSizeClass?
    let verticalSizeClass: UserInterfaceSizeClass?
    let dynamicTypeSize: DynamicTypeSize

    init(
        horizontalSizeClass: UserInterfaceSizeClass?,
        verticalSizeClass: UserInterfaceSizeClass?,
        dynamicTypeSize: DynamicTypeSize = .large
    ) {
        self.horizontalSizeClass = horizontalSizeClass
        self.verticalSizeClass = verticalSizeClass
        self.dynamicTypeSize = dynamicTypeSize
    }

    var isCompactHeight: Bool {
        verticalSizeClass == .compact
    }

    var isRegularWidth: Bool {
        horizontalSizeClass == .regular
    }

    var isRegularPad: Bool {
        horizontalSizeClass == .regular && verticalSizeClass == .regular
    }

    var stripHeight: CGFloat {
        if isCompactHeight { return 34 }
        return isRegularPad ? 50 : 44
    }

    var keyHeight: CGFloat {
        if isCompactHeight { return 33 }
        return isRegularPad ? 54 : 42
    }

    var rowSpacing: CGFloat {
        if isCompactHeight { return 6 }
        return isRegularPad ? 10 : 9
    }

    var keySpacing: CGFloat {
        isRegularPad ? 8 : 5
    }

    var gridHorizontalPadding: CGFloat {
        isRegularPad ? 10 : 4
    }

    var gridTopPadding: CGFloat {
        if isCompactHeight { return 6 }
        return isRegularPad ? 10 : 8
    }

    var gridBottomPadding: CGFloat {
        if isCompactHeight { return 4 }
        return isRegularPad ? 8 : 6
    }

    var panelHeight: CGFloat {
        let rowsCount: CGFloat = 4
        return rowsCount * keyHeight
            + (rowsCount - 1) * rowSpacing
            + gridTopPadding
            + gridBottomPadding
    }

    var emojiColumnCount: Int {
        if isRegularPad { return 11 }
        if isCompactHeight { return isRegularWidth ? 10 : 9 }
        return 7
    }

    var emojiColumnSpacing: CGFloat {
        isRegularPad ? 4 : 2
    }

    var emojiRowSpacing: CGFloat {
        if isCompactHeight { return 4 }
        return isRegularPad ? 8 : 6
    }

    var emojiCellHeight: CGFloat {
        if isCompactHeight { return 34 }
        return isRegularPad ? 48 : 40
    }

    var emojiCellFontSize: CGFloat {
        let base: CGFloat = isCompactHeight ? 24 : (isRegularPad ? 32 : 28)
        return min(base * dynamicTypeScale, emojiCellHeight * 0.80)
    }

    var emojiBottomBarButtonHeight: CGFloat {
        if isCompactHeight { return 30 }
        return isRegularPad ? 42 : 36
    }

    var emojiLettersButtonWidth: CGFloat {
        if isCompactHeight { return 44 }
        return isRegularPad ? 60 : 50
    }

    var emojiBackspaceButtonWidth: CGFloat {
        if isCompactHeight { return 40 }
        return isRegularPad ? 54 : 44
    }

    var emojiCategoryButtonHeight: CGFloat {
        if isCompactHeight { return 28 }
        return isRegularPad ? 38 : 32
    }

    var skinToneCellSize: CGFloat {
        if isCompactHeight { return 38 }
        return isRegularPad ? 48 : 44
    }

    var skinToneFontSize: CGFloat {
        if isCompactHeight { return 23 }
        return isRegularPad ? 30 : 27
    }

    var keyCornerRadius: CGFloat {
        isRegularPad ? 8 : 7
    }

    var maxDynamicTypeSize: DynamicTypeSize {
        isCompactHeight ? .xLarge : .xxLarge
    }

    var dynamicTypeScale: CGFloat {
        let raw: CGFloat
        switch dynamicTypeSize {
        case .xSmall: raw = 0.90
        case .small: raw = 0.94
        case .medium: raw = 0.97
        case .large: raw = 1.00
        case .xLarge: raw = 1.06
        case .xxLarge: raw = 1.12
        case .xxxLarge: raw = 1.18
        default: raw = 1.20
        }
        let upperBound: CGFloat = isCompactHeight ? 1.10 : 1.18
        return min(max(raw, 0.90), upperBound)
    }

    var characterKeyFontSize: CGFloat {
        let base: CGFloat = isCompactHeight ? 18 : (isRegularPad ? 24 : 22)
        return min(base * dynamicTypeScale, keyHeight * 0.62)
    }

    var keyHintFontSize: CGFloat {
        let base: CGFloat = isCompactHeight ? 8 : (isRegularPad ? 11 : 9)
        return min(base * dynamicTypeScale, keyHeight * 0.26)
    }

    var functionKeyFontSize: CGFloat {
        let base: CGFloat = isCompactHeight ? 13 : (isRegularPad ? 16 : 15)
        return min(base * dynamicTypeScale, keyHeight * 0.45)
    }

    var trackpadLabelFontSize: CGFloat {
        let base: CGFloat = isCompactHeight ? 13 : (isRegularPad ? 15 : 13)
        return min(base * dynamicTypeScale, keyHeight * 0.42)
    }

    var keySymbolFontSize: CGFloat {
        let base: CGFloat = isCompactHeight ? 15 : (isRegularPad ? 20 : 18)
        return min(base * dynamicTypeScale, keyHeight * 0.52)
    }

    var chipFontSize: CGFloat {
        let base: CGFloat = isCompactHeight ? 14 : (isRegularPad ? 17 : 16)
        return min(base * dynamicTypeScale, stripHeight * 0.52)
    }

    var emojiHeaderFontSize: CGFloat {
        let base: CGFloat = isCompactHeight ? 14 : (isRegularPad ? 16 : 15)
        return min(base * dynamicTypeScale, stripHeight * 0.50)
    }

    var stripIconFontSize: CGFloat {
        let base: CGFloat = isCompactHeight ? 16 : (isRegularPad ? 19 : 17)
        return min(base * dynamicTypeScale, stripHeight * 0.56)
    }

    var calloutHeight: CGFloat {
        if isCompactHeight { return 36 }
        return isRegularPad ? 56 : 48
    }

    var calloutExtraWidth: CGFloat {
        if isCompactHeight { return 10 }
        return isRegularPad ? 16 : 14
    }

    var calloutMinWidth: CGFloat {
        if isCompactHeight { return 38 }
        return isRegularPad ? 52 : 44
    }

    var calloutFontSize: CGFloat {
        let base: CGFloat = isCompactHeight ? 24 : (isRegularPad ? 32 : 30)
        return min(base * dynamicTypeScale, calloutHeight * 0.72)
    }

    var trayHeight: CGFloat {
        if isCompactHeight { return 34 }
        return isRegularPad ? 50 : 44
    }

    var trayIdealCellWidth: CGFloat {
        if isCompactHeight { return 36 }
        return isRegularPad ? 48 : 42
    }

    var trayFontSize: CGFloat {
        let base: CGFloat = isCompactHeight ? 16 : (isRegularPad ? 22 : 20)
        return min(base * dynamicTypeScale, (trayHeight - 6) * 0.68)
    }
}

struct KeyboardRootView: View {
    @ObservedObject var viewModel: KeyboardExtensionViewModel
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
    @Environment(\.verticalSizeClass) private var verticalSizeClass
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    @State private var pressedKeyID: String?
    @State private var pressedRowID: String?
    @State private var glideTrailPoints: [CGPoint] = []

    private var metrics: KeyboardMetrics {
        KeyboardMetrics(
            horizontalSizeClass: horizontalSizeClass,
            verticalSizeClass: verticalSizeClass,
            dynamicTypeSize: dynamicTypeSize
        )
    }

    var body: some View {
        let palette = viewModel.theme.palette(for: colorScheme)
        let metrics = self.metrics
        VStack(spacing: 0) {
            if viewModel.isSettingsOpen {
                settingsHeaderStrip(palette: palette, metrics: metrics)
                settingsPanel(palette: palette, metrics: metrics)
            } else {
                if let pending = viewModel.pendingDictationTranscript {
                    pendingDictationBanner(pending: pending, palette: palette, metrics: metrics)
                        .zIndex(3)
                } else if viewModel.showClipboardSetupHint {
                    clipboardSetupHintBanner(palette: palette, metrics: metrics)
                        .zIndex(3)
                } else if viewModel.showDictationSetupHint {
                    dictationSetupHintBanner(palette: palette, metrics: metrics)
                        .zIndex(3)
                }
                candidateStrip(palette: palette, metrics: metrics)
                    .zIndex(1)
                if viewModel.page == .emoji {
                    EmojiKeyboardView(
                        selectedCategory: viewModel.selectedEmojiCategory,
                        recentEmojis: viewModel.recentEmojis,
                        lettersButtonLabel: viewModel.languageMode.lettersButtonLabel,
                        palette: palette,
                        metrics: metrics,
                        onSelectCategory: { category in
                            viewModel.selectEmojiCategory(category)
                        },
                        onSelectEmoji: { emoji in
                            viewModel.handleKey(.insertEmoji(emoji))
                        },
                        onReturnToLetters: {
                            viewModel.triggerKeyPressHaptic()
                            viewModel.handleKey(.switchPage(viewModel.languageMode.lettersPage))
                        },
                        onBackspacePressDown: {
                            viewModel.beginBackspacePress()
                        },
                        onBackspacePressEnd: {
                            viewModel.endBackspacePress()
                        },
                        onBackspaceTap: {
                            viewModel.triggerKeyPressHaptic()
                            viewModel.handleKey(.backspace)
                        },
                        onSkinToneOverlayOpen: {
                            viewModel.triggerKeyPressHaptic()
                        }
                    )
                    .zIndex(2)
                } else if viewModel.page == .textEditing {
                    TextEditingPanelView(
                        lettersButtonLabel: viewModel.languageMode.lettersButtonLabel,
                        palette: palette,
                        panelHeight: metrics.panelHeight,
                        isCompactHeight: metrics.isCompactHeight,
                        hasFullAccess: viewModel.hasFullAccess,
                        isSecureTextEntry: viewModel.isSecureTextEntry,
                        hasSelectedText: viewModel.hasSelectedText,
                        onReturnToLetters: {
                            viewModel.triggerKeyPressHaptic()
                            viewModel.handleKey(.switchPage(viewModel.languageMode.lettersPage))
                        },
                        onMoveLeftPressDown: {
                            viewModel.beginEditingRepeat(.moveLeft)
                        },
                        onMoveLeftPressEnd: {
                            viewModel.endEditingRepeat()
                        },
                        onMoveLeftTap: {
                            viewModel.performEditingTap(.moveLeft)
                        },
                        onMoveRightPressDown: {
                            viewModel.beginEditingRepeat(.moveRight)
                        },
                        onMoveRightPressEnd: {
                            viewModel.endEditingRepeat()
                        },
                        onMoveRightTap: {
                            viewModel.performEditingTap(.moveRight)
                        },
                        onWordLeft: {
                            viewModel.moveWordLeft()
                        },
                        onWordRight: {
                            viewModel.moveWordRight()
                        },
                        onLineStart: {
                            viewModel.moveToLineStart()
                        },
                        onLineEnd: {
                            viewModel.moveToLineEnd()
                        },
                        onBackspacePressDown: {
                            viewModel.beginEditingRepeat(.backspace)
                        },
                        onBackspacePressEnd: {
                            viewModel.endEditingRepeat()
                        },
                        onBackspaceTap: {
                            viewModel.performEditingTap(.backspace)
                        },
                        onForwardDeletePressDown: {
                            viewModel.beginEditingRepeat(.forwardDelete)
                        },
                        onForwardDeletePressEnd: {
                            viewModel.endEditingRepeat()
                        },
                        onForwardDeleteTap: {
                            viewModel.performEditingTap(.forwardDelete)
                        },
                        onCopy: {
                            viewModel.copySelection()
                        },
                        onCut: {
                            viewModel.cutSelection()
                        },
                        onPasteText: { pasted in
                            viewModel.handlePastedText(pasted)
                        },
                        onClipboardRequiresFullAccess: {
                            viewModel.showClipboardFullAccessHint()
                        }
                    )
                    .zIndex(2)
                } else {
                    keyGrid(palette: palette, metrics: metrics)
                        .zIndex(2)
                }
            }
        }
        .background(palette.background)
        .onDisappear {
            viewModel.cancelTransientInteractions()
        }
    }

    private func candidateStrip(palette: KeyboardTheme.Palette, metrics: KeyboardMetrics) -> some View {
        let isEmojiActive = viewModel.page == .emoji
        let isTextEditingActive = viewModel.page == .textEditing
        return HStack(spacing: 0) {
            if isEmojiActive {
                Text(viewModel.selectedEmojiCategory.displayName)
                    .font(.system(size: metrics.emojiHeaderFontSize, weight: .semibold))
                    .foregroundStyle(palette.keyText)
                    .lineLimit(1)
                    .minimumScaleFactor(0.8)
                    .padding(.leading, 12)
                    .padding(.trailing, 4)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .frame(height: metrics.stripHeight)
            } else {
                ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 6) {
                    if !viewModel.isSecureTextEntry, viewModel.undoSnapshot != nil {
                        Button {
                            viewModel.performUndo()
                        } label: {
                            HStack(spacing: 5) {
                                Image(systemName: "arrow.uturn.backward")
                                    .font(.system(size: metrics.isCompactHeight ? 12 : 13, weight: .semibold))
                                Text("Undo")
                                    .font(.system(size: metrics.chipFontSize, weight: .semibold))
                                    .lineLimit(1)
                            }
                            .padding(.horizontal, metrics.isRegularPad ? 14 : 12)
                            .padding(.vertical, metrics.isCompactHeight ? 4 : 6)
                            .foregroundStyle(palette.primaryChipText)
                            .background(
                                RoundedRectangle(cornerRadius: 10, style: .continuous)
                                    .fill(palette.primaryChipBackground)
                            )
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel("Undo")
                        .accessibilityHint("Restore deleted text")
                    } else if let revert = viewModel.pendingAutoCorrectRevert, !viewModel.isSecureTextEntry {
                        Button {
                            viewModel.undoLastAutoCorrection()
                        } label: {
                            HStack(spacing: 5) {
                                Image(systemName: "arrow.uturn.backward")
                                    .font(.system(size: max(12, metrics.chipFontSize - 2), weight: .semibold))
                                Text("\"\(revert.originalWord)\"")
                                    .font(.system(size: metrics.chipFontSize, weight: .medium))
                                    .lineLimit(1)
                                    .minimumScaleFactor(0.8)
                            }
                            .padding(.horizontal, metrics.isRegularPad ? 14 : 12)
                            .padding(.vertical, metrics.isCompactHeight ? 4 : 6)
                            .foregroundStyle(palette.keyText)
                            .background(
                                RoundedRectangle(cornerRadius: 10, style: .continuous)
                                    .fill(palette.chipBackground)
                            )
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel("Undo auto-correction to \(revert.originalWord)")
                    } else if viewModel.showPasteChip {
                        PasteControlView(
                            style: .chip(isCompactHeight: metrics.isCompactHeight),
                            palette: palette,
                            onPasteText: { pasted in
                                viewModel.handlePastedText(pasted)
                            }
                        )
                        .fixedSize()
                    } else if viewModel.isSecureTextEntry || viewModel.chips.isEmpty {
                        switch viewModel.languageMode {
                        case .english:
                            Text(viewModel.isTemporaryEnglish ? "English · Auto" : "English")
                                .font(.footnote)
                                .foregroundStyle(palette.subtleText)
                                .lineLimit(1)
                                .padding(.horizontal, 10)
                        case .traditionalDevanagari:
                            Text("नेपाली (परम्परागत) · Offline")
                                .font(.footnote)
                                .foregroundStyle(palette.subtleText)
                                .padding(.horizontal, 10)
                        case .romanizedNepali:
                            switch viewModel.engineState {
                            case .loading:
                                Text("Loading Nepali engine…")
                                    .font(.footnote)
                                    .foregroundStyle(palette.subtleText)
                                    .lineLimit(1)
                                    .padding(.horizontal, 10)
                            case .ready:
                                Text("नेपाली · Offline")
                                    .font(.footnote)
                                    .foregroundStyle(palette.subtleText)
                                    .lineLimit(1)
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
                                            size: metrics.chipFontSize,
                                            weight: chip.isPrimaryPick ? .semibold : .regular
                                        ))
                                        .lineLimit(1)
                                        .minimumScaleFactor(0.8)
                                    if chip.joinPrev && !chip.isLiteral {
                                        Circle()
                                            .fill(chip.isPrimaryPick ? palette.primaryChipText.opacity(0.8) : palette.primaryChipBackground)
                                            .frame(width: 5, height: 5)
                                    }
                                }
                                .padding(.horizontal, metrics.isRegularPad ? 14 : 12)
                                .padding(.vertical, metrics.isCompactHeight ? 4 : 6)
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
                .frame(height: metrics.stripHeight)
                }
            }

            if !viewModel.isSecureTextEntry {
                Button {
                    viewModel.handleMicrophoneTap()
                } label: {
                    Image(systemName: "mic.fill")
                        .font(.system(size: metrics.stripIconFontSize - 1, weight: .medium))
                        .foregroundStyle(viewModel.pendingDictationTranscript != nil ? palette.primaryChipBackground : palette.subtleText)
                        .frame(width: metrics.isRegularPad ? 42 : 36, height: metrics.stripHeight)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Nepali Voice Dictation")
            }

            Button {
                viewModel.handleKey(.toggleTextEditing)
            } label: {
                Image(systemName: "text.cursor")
                    .font(.system(size: 16, weight: isTextEditingActive ? .semibold : .medium))
                    .foregroundStyle(isTextEditingActive ? palette.primaryChipBackground : palette.subtleText)
                    .frame(width: 30, height: metrics.isCompactHeight ? 26 : 30)
                    .background(
                        RoundedRectangle(cornerRadius: 8, style: .continuous)
                            .fill(isTextEditingActive ? palette.primaryChipBackground.opacity(0.18) : Color.clear)
                    )
                    .frame(width: 36, height: metrics.stripHeight)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Text editing panel")
            .accessibilityValueIfPresent(isTextEditingActive ? "Selected" : nil)
            .accessibilityHint(isTextEditingActive ? "Switch to letters" : "Switch to cursor editing controls")

            Button {
                viewModel.handleKey(.toggleEmoji)
            } label: {
                Image(systemName: "face.smiling")
                    .font(.system(size: metrics.stripIconFontSize, weight: isEmojiActive ? .semibold : .medium))
                    .foregroundStyle(isEmojiActive ? palette.primaryChipBackground : palette.subtleText)
                    .frame(width: metrics.isRegularPad ? 36 : 32, height: metrics.isCompactHeight ? 26 : (metrics.isRegularPad ? 34 : 30))
                    .background(
                        RoundedRectangle(cornerRadius: 8, style: .continuous)
                            .fill(isEmojiActive ? palette.primaryChipBackground.opacity(0.18) : Color.clear)
                    )
                    .frame(width: metrics.isRegularPad ? 44 : 38, height: metrics.stripHeight)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Emoji keyboard")
            .accessibilityValueIfPresent(isEmojiActive ? "Selected" : nil)
            .accessibilityHint(isEmojiActive ? "Switch to letters" : "Switch to emoji")

            Button {
                viewModel.toggleSettings()
            } label: {
                Image(systemName: "gearshape")
                    .font(.system(size: metrics.stripIconFontSize, weight: .medium))
                    .foregroundStyle(palette.subtleText)
                    .frame(width: metrics.isRegularPad ? 44 : 38, height: metrics.stripHeight)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Keyboard Settings")
        }
        .frame(height: metrics.stripHeight)
        .background(palette.stripBackground)
        .dynamicTypeSize(.xSmall ... metrics.maxDynamicTypeSize)
    }

    private func keyboardBanner<TrailingContent: View>(
        palette: KeyboardTheme.Palette,
        metrics: KeyboardMetrics,
        iconName: String,
        iconSize: CGFloat,
        message: String,
        messageFont: Font,
        lineLimit: Int,
        truncationMode: Text.TruncationMode = .tail,
        dismissAccessibilityLabel: String,
        onDismiss: @escaping () -> Void,
        @ViewBuilder trailingContent: () -> TrailingContent
    ) -> some View {
        HStack(spacing: 8) {
            Image(systemName: iconName)
                .font(.system(size: iconSize, weight: .semibold))
                .foregroundStyle(palette.primaryChipBackground)

            Text(message)
                .font(messageFont)
                .foregroundStyle(palette.keyText)
                .lineLimit(lineLimit)
                .truncationMode(truncationMode)
                .frame(maxWidth: .infinity, alignment: .leading)

            trailingContent()

            Button(action: onDismiss) {
                Image(systemName: "xmark")
                    .font(.system(size: 12, weight: .semibold))
                    .foregroundStyle(palette.subtleText)
                    .frame(width: 24, height: 24)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(dismissAccessibilityLabel)
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 6)
        .background(palette.keyFace)
        .overlay(alignment: .bottom) {
            Rectangle()
                .fill(palette.calloutBorder)
                .frame(height: 0.5)
        }
        .dynamicTypeSize(.xSmall ... metrics.maxDynamicTypeSize)
    }

    private func pendingDictationBanner(
        pending: DictationPendingTranscript,
        palette: KeyboardTheme.Palette,
        metrics: KeyboardMetrics
    ) -> some View {
        keyboardBanner(
            palette: palette,
            metrics: metrics,
            iconName: "waveform.circle.fill",
            iconSize: 16,
            message: pending.text,
            messageFont: .footnote,
            lineLimit: 1,
            truncationMode: .tail,
            dismissAccessibilityLabel: "Dismiss Dictated Text",
            onDismiss: {
                viewModel.dismissPendingDictation()
            }
        ) {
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
        }
    }

    private func clipboardSetupHintBanner(
        palette: KeyboardTheme.Palette,
        metrics: KeyboardMetrics
    ) -> some View {
        keyboardBanner(
            palette: palette,
            metrics: metrics,
            iconName: "doc.on.clipboard",
            iconSize: 14,
            message: "Enable Full Access in Settings → Keyboards → Nepali Keyboard to use Cut, Copy, and Paste.",
            messageFont: .caption2,
            lineLimit: 2,
            dismissAccessibilityLabel: "Dismiss Clipboard Setup Hint",
            onDismiss: {
                viewModel.dismissClipboardSetupHint()
            },
            trailingContent: { EmptyView() }
        )
    }

    private func dictationSetupHintBanner(
        palette: KeyboardTheme.Palette,
        metrics: KeyboardMetrics
    ) -> some View {
        keyboardBanner(
            palette: palette,
            metrics: metrics,
            iconName: "mic.slash.fill",
            iconSize: 14,
            message: "Full Access is optional—enable it in Settings → Keyboards → Nepali Keyboard for one-tap voice handoff, or dictate in the Nepali Keyboard app and copy.",
            messageFont: .caption2,
            lineLimit: 3,
            dismissAccessibilityLabel: "Dismiss Voice Setup Hint",
            onDismiss: {
                viewModel.dismissDictationSetupHint()
            },
            trailingContent: { EmptyView() }
        )
    }

    private func settingsHeaderStrip(palette: KeyboardTheme.Palette, metrics: KeyboardMetrics) -> some View {
        HStack(spacing: 8) {
            HStack(spacing: 6) {
                Image(systemName: "gearshape")
                    .font(.system(size: metrics.isCompactHeight ? 15 : 16, weight: .semibold))
                    .foregroundStyle(palette.subtleText)
                Text("Keyboard Settings")
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(palette.keyText)
                    .lineLimit(1)
                    .minimumScaleFactor(0.85)
            }
            Spacer()
            Button {
                viewModel.closeSettings()
            } label: {
                Text("Done")
                    .font(.footnote.weight(.semibold))
                    .foregroundStyle(palette.primaryChipText)
                    .padding(.horizontal, metrics.isCompactHeight ? 12 : 14)
                    .padding(.vertical, metrics.isCompactHeight ? 4 : 5)
                    .background(
                        Capsule(style: .continuous)
                            .fill(palette.primaryChipBackground)
                    )
                    .contentShape(Capsule(style: .continuous))
            }
            .buttonStyle(.plain)
        }
        .padding(.horizontal, metrics.isRegularPad ? 16 : 12)
        .frame(height: metrics.stripHeight)
        .background(palette.stripBackground)
        .overlay(alignment: .bottom) {
            Rectangle()
                .fill(palette.calloutBorder)
                .frame(height: 0.5)
        }
        .dynamicTypeSize(.xSmall ... metrics.maxDynamicTypeSize)
    }

    private func settingsPanel(palette: KeyboardTheme.Palette, metrics: KeyboardMetrics) -> some View {
        let cardVerticalPadding: CGFloat = metrics.isCompactHeight ? 8 : 10
        return ScrollView(.vertical, showsIndicators: false) {
            VStack(alignment: .leading, spacing: metrics.isCompactHeight ? 8 : 10) {
                settingsSegmentedPicker(
                    title: "Default Input Mode",
                    selection: viewModel.defaultLanguageMode,
                    palette: palette,
                    metrics: metrics,
                    label: \.displayName,
                    onSelect: { viewModel.setDefaultLanguageMode($0) }
                )

                settingsSegmentedPicker(
                    title: "Theme",
                    selection: viewModel.theme,
                    palette: palette,
                    metrics: metrics,
                    label: \.displayName,
                    onSelect: { viewModel.setTheme($0) }
                )

                settingsToggleCard(
                    title: "Auto-Correction",
                    subtitle: "(English spelling & contractions)",
                    isOn: Binding(
                        get: { viewModel.autoCorrectionEnabled },
                        set: { viewModel.setAutoCorrectionEnabled($0) }
                    ),
                    palette: palette,
                    verticalPadding: cardVerticalPadding
                )

                settingsToggleCard(
                    title: "Join Padayog postpositions",
                    subtitle: "(ghar ko → घरको)",
                    isOn: Binding(
                        get: { viewModel.joinPadayog },
                        set: { viewModel.setJoinPadayog($0) }
                    ),
                    palette: palette,
                    verticalPadding: cardVerticalPadding
                )

                settingsToggleCard(
                    title: "Keep English chat slang",
                    subtitle: "(bro, lol, esewa, lowk)",
                    isOn: Binding(
                        get: { viewModel.chatKeepEnabled },
                        set: { viewModel.setChatKeepEnabled($0) }
                    ),
                    palette: palette,
                    verticalPadding: cardVerticalPadding
                )

                settingsToggleCard(
                    title: "Haptic feedback",
                    subtitle: "(Key press vibration)",
                    isOn: Binding(
                        get: { viewModel.hapticsEnabled },
                        set: { viewModel.setHapticsEnabled($0) }
                    ),
                    palette: palette,
                    verticalPadding: cardVerticalPadding
                )

                settingsToggleCard(
                    title: "Devanagari numerals",
                    subtitle: "(१, २, ३ instead of 1, 2, 3)",
                    isOn: Binding(
                        get: { viewModel.devanagariNumerals },
                        set: { viewModel.setDevanagariNumerals($0) }
                    ),
                    palette: palette,
                    verticalPadding: cardVerticalPadding
                )

                Toggle(
                    isOn: Binding(
                        get: { viewModel.swipeDeleteEnabled },
                        set: { viewModel.setSwipeDeleteEnabled($0) }
                    )
                ) {
                    (Text("Swipe left on Backspace ")
                        .foregroundColor(palette.keyText)
                     + Text("(Delete whole words)")
                        .foregroundColor(palette.subtleText))
                        .font(.footnote)
                        .fixedSize(horizontal: false, vertical: true)
                }
                .tint(palette.primaryChipBackground)
                .padding(.horizontal, 12)
                .padding(.vertical, cardVerticalPadding)
                .background(
                    RoundedRectangle(cornerRadius: 12, style: .continuous)
                        .fill(palette.keyFace)
                        .shadow(color: palette.keyShadow.opacity(0.35), radius: 0, x: 0, y: 1)
                )

                HStack(spacing: 4) {
                    Image(systemName: "checkmark.circle")
                        .font(.caption2)
                    Text(
                        viewModel.hasFullAccess
                            ? "On-device · Full Access ON (Voice handoff ready)"
                            : "Saved locally on-device · Full Access OFF"
                    )
                    .font(.caption2)
                }
                .foregroundStyle(palette.subtleText)
                .frame(maxWidth: .infinity, alignment: .center)
                .padding(.top, 2)
            }
            .padding(.horizontal, metrics.isRegularPad ? 16 : 12)
            .padding(.vertical, metrics.isCompactHeight ? 8 : 10)
        }
        .frame(height: metrics.panelHeight)
        .dynamicTypeSize(.xSmall ... metrics.maxDynamicTypeSize)
    }

    private func settingsSegmentedPicker<Option: CaseIterable & Identifiable & Equatable>(
        title: String,
        selection: Option,
        palette: KeyboardTheme.Palette,
        metrics: KeyboardMetrics,
        label: @escaping (Option) -> String,
        onSelect: @escaping (Option) -> Void
    ) -> some View where Option.AllCases: RandomAccessCollection {
        VStack(alignment: .leading, spacing: 4) {
            Text(title)
                .font(.caption.weight(.medium))
                .foregroundStyle(palette.subtleText)
                .padding(.horizontal, 2)

            HStack(spacing: 4) {
                ForEach(Option.allCases) { option in
                    let isSelected = selection == option
                    Button {
                        onSelect(option)
                    } label: {
                        Text(label(option))
                            .font(.footnote.weight(isSelected ? .semibold : .medium))
                            .lineLimit(1)
                            .minimumScaleFactor(0.8)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, metrics.isCompactHeight ? 6 : 8)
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
    }

    private func settingsToggleCard(
        title: String,
        subtitle: String,
        isOn: Binding<Bool>,
        palette: KeyboardTheme.Palette,
        verticalPadding: CGFloat
    ) -> some View {
        Toggle(isOn: isOn) {
            (Text("\(title) ")
                .foregroundColor(palette.keyText)
             + Text(subtitle)
                .foregroundColor(palette.subtleText))
                .font(.footnote)
                .fixedSize(horizontal: false, vertical: true)
        }
        .tint(palette.primaryChipBackground)
        .padding(.horizontal, 12)
        .padding(.vertical, verticalPadding)
        .background(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .fill(palette.keyFace)
                .shadow(color: palette.keyShadow.opacity(0.35), radius: 0, x: 0, y: 1)
        )
    }

    private func keyGrid(palette: KeyboardTheme.Palette, metrics: KeyboardMetrics) -> some View {
        let rows = KeyboardLayoutCatalog.rows(
            page: viewModel.page,
            shift: viewModel.shift,
            languageMode: viewModel.languageMode,
            isTemporaryEnglish: viewModel.isTemporaryEnglish,
            showGlobeKey: viewModel.showGlobeKey,
            returnKey: viewModel.returnKeyDescriptor,
            keyboardType: viewModel.keyboardType,
            devanagariNumerals: viewModel.devanagariNumerals
        )
        let totalGridHeight = CGFloat(rows.count) * metrics.keyHeight
            + CGFloat(max(0, rows.count - 1)) * metrics.rowSpacing

        return GeometryReader { geo in
            let totalWidth = geo.size.width
            let unitKeyWidth = max(0, (totalWidth - 9 * metrics.keySpacing) / 10)
            let halfKeyInset = (unitKeyWidth + metrics.keySpacing) / 2
            let letterGridHeight = 3 * metrics.keyHeight + 2 * metrics.rowSpacing
            let isRomanQwerty = viewModel.page == .qwerty
                && viewModel.isRomanizedNepali
                && !viewModel.isSecureTextEntry
                && !viewModel.isTrackpadMode

            ZStack(alignment: .topLeading) {
                VStack(spacing: metrics.rowSpacing) {
                    ForEach(Array(rows.enumerated()), id: \.element.id) { rowIndex, row in
                        let horizontalInset: CGFloat = row.hasHalfKeyInset ? halfKeyInset : 0
                        let rowWidth = max(0, totalWidth - horizontalInset * 2)
                        let totalWeight = row.keys.reduce(CGFloat(0)) { $0 + $1.weight }
                        let totalSpacing = metrics.keySpacing * CGFloat(max(0, row.keys.count - 1))
                        let usableWidth = max(0, rowWidth - totalSpacing)
                        let positionedKeys = Self.layoutRowKeys(
                            row.keys,
                            horizontalInset: horizontalInset,
                            usableWidth: usableWidth,
                            totalWeight: totalWeight,
                            keySpacing: metrics.keySpacing
                        )
                        let rowMinY = CGFloat(rowIndex) * (metrics.keyHeight + metrics.rowSpacing)

                        HStack(spacing: metrics.keySpacing) {
                            ForEach(positionedKeys, id: \.key.id) { item in
                                let key = item.key
                                let keyWidth = item.width
                                if key.action == .nextKeyboard {
                                    GlobeKeyView(
                                        palette: palette,
                                        iconSize: metrics.keySymbolFontSize,
                                        cornerRadius: metrics.keyCornerRadius,
                                        onPressDown: {
                                            viewModel.triggerKeyPressHaptic()
                                        },
                                        attachTarget: { button in
                                            viewModel.attachGlobeKeyTarget(to: button)
                                        }
                                    )
                                    .frame(width: keyWidth, height: metrics.keyHeight)
                                } else if key.action == .space {
                                    SpacebarKeyView(
                                        key: key,
                                        palette: palette,
                                        metrics: metrics,
                                        width: keyWidth,
                                        height: metrics.keyHeight,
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
                                } else if key.action == .backspace {
                                    BackspaceKeyView(
                                        key: key,
                                        palette: palette,
                                        metrics: metrics,
                                        width: keyWidth,
                                        height: metrics.keyHeight,
                                        swipeDeleteEnabled: viewModel.swipeDeleteEnabled,
                                        cancelToken: viewModel.transientCancelToken,
                                        onPressDown: {
                                            viewModel.triggerKeyPressHaptic()
                                        },
                                        onTap: {
                                            viewModel.performBackspaceTap()
                                        },
                                        onRepeatBegin: {
                                            viewModel.beginBackspaceRepeat()
                                        },
                                        onRepeatEnd: {
                                            viewModel.endBackspaceRepeat()
                                        },
                                        onSwipeDeleteBegin: {
                                            viewModel.beginSwipeDelete()
                                        },
                                        onSwipeDeleteDrag: { deltaX in
                                            viewModel.updateSwipeDeleteDrag(deltaX: deltaX)
                                        },
                                        onSwipeDeleteEnd: {
                                            viewModel.endSwipeDelete()
                                        }
                                    )
                                } else {
                                    let calloutAlignment = Self.calloutAlignment(
                                        forIndex: item.index,
                                        count: row.keys.count,
                                        hasInset: row.hasHalfKeyInset
                                    )
                                    let isGlideEligible: Bool = {
                                        guard isRomanQwerty, rowIndex < 3 else { return false }
                                        if case .character(let ch) = key.action,
                                           ch.unicodeScalars.count == 1,
                                           let sc = ch.unicodeScalars.first {
                                            return (sc.value >= 0x41 && sc.value <= 0x5A)
                                                || (sc.value >= 0x61 && sc.value <= 0x7A)
                                        }
                                        return false
                                    }()
                                    KeyCapView(
                                        key: key,
                                        palette: palette,
                                        metrics: metrics,
                                        width: keyWidth,
                                        height: metrics.keyHeight,
                                        keyMinX: item.minX,
                                        keyMinY: rowMinY,
                                        containerWidth: totalWidth,
                                        calloutAlignment: calloutAlignment,
                                        cancelToken: viewModel.transientCancelToken,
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
                                            viewModel.triggerKeyPressHaptic()
                                        },
                                        onPressEnd: {},
                                        onTrigger: { localPoint in
                                            if isGlideEligible, let pt = localPoint, totalWidth > 0, letterGridHeight > 0 {
                                                let gx = item.minX + pt.x
                                                let gy = rowMinY + pt.y
                                                let nx = Double(min(max(gx / totalWidth, 0), 1))
                                                let ny = Double(min(max(gy / letterGridHeight, 0), 1))
                                                viewModel.handleKey(key.action, tapPoint: SpatialPoint(x: nx, y: ny))
                                            } else {
                                                viewModel.handleKey(key.action)
                                            }
                                        },
                                        onAlternateTrayOpen: {
                                            viewModel.triggerAlternateTrayHaptic()
                                        },
                                        onAlternateSelectionChange: {
                                            viewModel.triggerAlternateSelectionHaptic()
                                        },
                                        onSelectAlternate: { alternate in
                                            viewModel.handleKey(.character(alternate))
                                        },
                                        onGlideChanged: isGlideEligible ? { gridPt in
                                            if let last = glideTrailPoints.last {
                                                let dx = gridPt.x - last.x
                                                let dy = gridPt.y - last.y
                                                if dx * dx + dy * dy >= 9 && glideTrailPoints.count < 128 {
                                                    glideTrailPoints.append(gridPt)
                                                }
                                            } else {
                                                glideTrailPoints = [gridPt]
                                            }
                                        } : nil,
                                        onGlideEnded: isGlideEligible ? {
                                            let pts = glideTrailPoints
                                            glideTrailPoints = []
                                            guard pts.count >= 2, totalWidth > 0, letterGridHeight > 0 else { return }
                                            let normalized = pts.map { pt in
                                                SpatialPoint(
                                                    x: Double(min(max(pt.x / totalWidth, 0), 1)),
                                                    y: Double(min(max(pt.y / letterGridHeight, 0), 1))
                                                )
                                            }
                                            viewModel.handleGlidePath(normalized)
                                        } : nil,
                                        onGlideCancelled: isGlideEligible ? {
                                            glideTrailPoints = []
                                        } : nil
                                    )
                                    .zIndex(pressedKeyID == key.id ? 100 : 0)
                                }
                            }
                        }
                        .padding(.horizontal, horizontalInset)
                        .frame(width: totalWidth, height: metrics.keyHeight)
                        .zIndex(pressedRowID == row.id ? 100 : 0)
                    }
                }

                if glideTrailPoints.count >= 2 {
                    Path { path in
                        path.move(to: glideTrailPoints[0])
                        for pt in glideTrailPoints.dropFirst() {
                            path.addLine(to: pt)
                        }
                    }
                    .stroke(
                        palette.primaryChipBackground.opacity(0.65),
                        style: StrokeStyle(lineWidth: 5, lineCap: .round, lineJoin: .round)
                    )
                    .allowsHitTesting(false)
                    .zIndex(200)
                }
            }
        }
        .frame(height: totalGridHeight)
        .padding(.horizontal, metrics.gridHorizontalPadding)
        .padding(.top, metrics.gridTopPadding)
        .padding(.bottom, metrics.gridBottomPadding)
    }

    private struct PositionedKey {
        let key: KeyboardKeyDef
        let index: Int
        let width: CGFloat
        let minX: CGFloat
    }

    private static func layoutRowKeys(
        _ keys: [KeyboardKeyDef],
        horizontalInset: CGFloat,
        usableWidth: CGFloat,
        totalWeight: CGFloat,
        keySpacing: CGFloat
    ) -> [PositionedKey] {
        var result: [PositionedKey] = []
        result.reserveCapacity(keys.count)
        var currentX = horizontalInset
        for (index, key) in keys.enumerated() {
            let keyWidth = totalWeight > 0 ? usableWidth * (key.weight / totalWeight) : 0
            result.append(PositionedKey(key: key, index: index, width: keyWidth, minX: currentX))
            currentX += keyWidth + keySpacing
        }
        return result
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
    let metrics: KeyboardMetrics
    let width: CGFloat
    let height: CGFloat
    let keyMinX: CGFloat
    let keyMinY: CGFloat
    let containerWidth: CGFloat
    let calloutAlignment: Alignment
    let cancelToken: UInt64
    let onPressChange: (Bool) -> Void
    let onPressDown: () -> Void
    let onPressEnd: () -> Void
    let onTrigger: (CGPoint?) -> Void
    let onAlternateTrayOpen: () -> Void
    let onAlternateSelectionChange: () -> Void
    let onSelectAlternate: (String) -> Void
    let onGlideChanged: ((CGPoint) -> Void)?
    let onGlideEnded: (() -> Void)?
    let onGlideCancelled: (() -> Void)?

    @State private var isPressed = false
    @State private var didExitBounds = false
    @State private var isGliding = false
    @State private var isTrayOpen = false
    @State private var selectedAlternateIndex = 0
    @State private var hasSlidInTray = false
    @State private var lastLocationX: CGFloat = 0
    @State private var trayActivationX: CGFloat = 0
    @State private var holdTask: Task<Void, Never>?

    private var isActiveLanguageKey: Bool {
        key.action == .toggleLanguage && key.isActive
    }

    private var backgroundColor: Color {
        if key.isProminentAction {
            return isPressed ? palette.returnAccentBackground.opacity(0.82) : palette.returnAccentBackground
        }
        if isActiveLanguageKey {
            return isPressed ? palette.primaryChipBackground.opacity(0.32) : palette.primaryChipBackground.opacity(0.20)
        }
        if key.isActive {
            return isPressed ? palette.keyFacePressed : palette.activeModifierKeyFace
        }
        if key.isFunction {
            return isPressed ? palette.actionKeyFacePressed : palette.actionKeyFace
        }
        return isPressed ? palette.keyFacePressed : palette.keyFace
    }

    private var foregroundColor: Color {
        if key.isProminentAction {
            return palette.returnAccentText
        }
        if isActiveLanguageKey {
            return palette.keyText
        }
        if key.isActive {
            return palette.activeModifierKeyText
        }
        return palette.keyText
    }

    private var fontSize: CGFloat {
        if key.action == .space || key.isFunction {
            return metrics.functionKeyFontSize
        }
        return metrics.characterKeyFontSize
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
        let calloutHeight: CGFloat = metrics.calloutHeight
        let calloutWidth: CGFloat = max(width + metrics.calloutExtraWidth, metrics.calloutMinWidth)
        let trayHeight: CGFloat = metrics.trayHeight
        let trayGeometry = AlternateTrayGeometry(
            keyMinX: keyMinX,
            keyWidth: width,
            containerWidth: containerWidth,
            cellCount: max(1, key.alternates.count),
            idealCellWidth: metrics.trayIdealCellWidth,
            horizontalPadding: 4
        )

        ZStack {
            RoundedRectangle(cornerRadius: metrics.keyCornerRadius, style: .continuous)
                .fill(backgroundColor)
                .overlay(
                    RoundedRectangle(cornerRadius: 7, style: .continuous)
                        .stroke(isActiveLanguageKey ? palette.primaryChipBackground : Color.clear, lineWidth: 1)
                )
                .shadow(color: isPressed ? .clear : palette.keyShadow, radius: 0, x: 0, y: 1)

            if let symbol = key.systemImage {
                Image(systemName: symbol)
                    .font(.system(size: metrics.keySymbolFontSize, weight: key.isActive ? .semibold : .medium))
                    .foregroundStyle(foregroundColor)
            } else {
                Text(key.label)
                    .font(.system(size: fontSize, weight: fontWeight))
                    .foregroundStyle(foregroundColor)
                    .lineLimit(1)
                    .minimumScaleFactor(0.72)
                    .padding(.horizontal, key.isFunction ? 4 : 2)
                    .padding(.top, !key.alternates.isEmpty ? (metrics.isCompactHeight ? 2 : 3) : 0)
            }
        }
        .overlay(alignment: .topTrailing) {
            if !key.alternates.isEmpty {
                if key.systemImage == nil, let hint = key.hintLabel, !hint.isEmpty {
                    Text(hint)
                        .font(.system(size: metrics.keyHintFontSize, weight: .medium))
                        .foregroundStyle(palette.subtleText.opacity(0.78))
                        .lineLimit(1)
                        .minimumScaleFactor(0.65)
                        .frame(maxWidth: max(10, width * 0.44), alignment: .trailing)
                        .padding(.top, metrics.isCompactHeight ? 1.5 : 2)
                        .padding(.trailing, metrics.isCompactHeight ? 2.5 : 3.5)
                        .allowsHitTesting(false)
                        .accessibilityHidden(true)
                } else {
                    Circle()
                        .fill(palette.subtleText.opacity(0.55))
                        .frame(width: 4, height: 4)
                        .padding(.top, 3)
                        .padding(.trailing, 3)
                        .allowsHitTesting(false)
                        .accessibilityHidden(true)
                }
            }
        }
        .frame(width: width, height: height)
        .contentShape(Rectangle())
        .overlay(alignment: calloutAlignment) {
            if isPressed && !isTrayOpen && key.showsCallout {
                Text(key.label)
                    .font(.system(size: metrics.calloutFontSize, weight: .regular))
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
        .overlay(alignment: .topLeading) {
            if isTrayOpen && !key.alternates.isEmpty {
                HStack(spacing: 0) {
                    ForEach(Array(key.alternates.enumerated()), id: \.offset) { index, alternate in
                        let isSelected = index == selectedAlternateIndex
                        Text(alternate)
                            .font(.system(size: metrics.trayFontSize, weight: isSelected ? .semibold : .regular))
                            .lineLimit(1)
                            .minimumScaleFactor(0.7)
                            .foregroundStyle(isSelected ? palette.primaryChipText : palette.keyText)
                            .frame(width: trayGeometry.cellWidth, height: trayHeight - 6)
                            .background(
                                RoundedRectangle(cornerRadius: 6, style: .continuous)
                                    .fill(isSelected ? palette.primaryChipBackground : Color.clear)
                            )
                    }
                }
                .padding(.horizontal, trayGeometry.horizontalPadding)
                .frame(width: trayGeometry.trayWidth, height: trayHeight)
                .background(
                    RoundedRectangle(cornerRadius: 9, style: .continuous)
                        .fill(palette.calloutBackground)
                        .overlay(
                            RoundedRectangle(cornerRadius: 9, style: .continuous)
                                .stroke(palette.calloutBorder, lineWidth: 1)
                        )
                        .shadow(color: palette.keyShadow, radius: 5, x: 0, y: 2)
                )
                .offset(x: trayGeometry.localOffsetX, y: -(trayHeight + 4))
                .allowsHitTesting(false)
            }
        }
        .gesture(
            DragGesture(minimumDistance: 0, coordinateSpace: .local)
                .onChanged { value in
                    lastLocationX = value.location.x

                    if isTrayOpen {
                        if !hasSlidInTray && abs(value.location.x - trayActivationX) > 6 {
                            hasSlidInTray = true
                        }
                        if hasSlidInTray {
                            let nextIndex = trayGeometry.selectedIndex(forLocalX: value.location.x)
                            if nextIndex != selectedAlternateIndex {
                                selectedAlternateIndex = nextIndex
                                onAlternateSelectionChange()
                            }
                        }
                        return
                    }

                    if isGliding {
                        onGlideChanged?(CGPoint(x: keyMinX + value.location.x, y: keyMinY + value.location.y))
                        return
                    }

                    let slop: CGFloat = 12
                    let isInside = value.location.x >= -slop
                        && value.location.x <= width + slop
                        && value.location.y >= -slop
                        && value.location.y <= height + slop

                    if !isPressed && !didExitBounds && isInside {
                        isPressed = true
                        onPressChange(true)
                        onPressDown()
                        if !key.alternates.isEmpty {
                            startHoldTimer()
                        }
                    } else if isPressed && !isInside {
                        cancelHoldTimer()
                        isPressed = false
                        didExitBounds = true
                        onPressChange(false)
                        onPressEnd()
                        if let onGlideChanged {
                            isGliding = true
                            onGlideChanged(CGPoint(x: keyMinX + value.startLocation.x, y: keyMinY + value.startLocation.y))
                            onGlideChanged(CGPoint(x: keyMinX + value.location.x, y: keyMinY + value.location.y))
                        }
                    }
                }
                .onEnded { value in
                    cancelHoldTimer()
                    if isGliding {
                        isGliding = false
                        isPressed = false
                        didExitBounds = false
                        onGlideEnded?()
                        return
                    }
                    if isTrayOpen {
                        let committed: String? = key.alternates.isEmpty
                            ? nil
                            : key.alternates[min(max(0, selectedAlternateIndex), key.alternates.count - 1)]
                        isTrayOpen = false
                        isPressed = false
                        didExitBounds = false
                        hasSlidInTray = false
                        selectedAlternateIndex = 0
                        onPressChange(false)
                        onPressEnd()
                        if let committed {
                            onSelectAlternate(committed)
                        }
                        return
                    }

                    let wasPressed = isPressed
                    let shouldTrigger = isPressed && !didExitBounds && key.action != .backspace
                    isPressed = false
                    didExitBounds = false
                    onPressChange(false)
                    if wasPressed {
                        onPressEnd()
                    }
                    if shouldTrigger {
                        onTrigger(value.location)
                    }
                }
        )
        .onChange(of: cancelToken) { _ in
            cancelTransientState()
        }
        .onChange(of: key.id) { _ in
            cancelTransientState()
        }
        .onDisappear {
            cancelTransientState()
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(key.accessibilityLabel)
        .accessibilityValueIfPresent(key.accessibilityValue)
        .accessibilityHintIfPresent(key.accessibilityHint)
        .accessibilityAddTraits(.isKeyboardKey)
        .accessibilityAction {
            onTrigger(nil)
        }
        .accessibilityActions {
            ForEach(key.alternates, id: \.self) { alternate in
                Button(KeyboardLayoutCatalog.spokenLabel(for: alternate)) {
                    onSelectAlternate(alternate)
                }
            }
        }
    }

    private func startHoldTimer() {
        cancelHoldTimer()
        holdTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 350_000_000)
            guard !Task.isCancelled, isPressed, !didExitBounds, !isTrayOpen, !key.alternates.isEmpty else { return }
            isTrayOpen = true
            selectedAlternateIndex = 0
            hasSlidInTray = false
            trayActivationX = lastLocationX
            onAlternateTrayOpen()
        }
    }

    private func cancelHoldTimer() {
        holdTask?.cancel()
        holdTask = nil
    }

    private func cancelTransientState() {
        cancelHoldTimer()
        let wasActive = isPressed || isTrayOpen
        let wasGliding = isGliding
        isTrayOpen = false
        isPressed = false
        didExitBounds = false
        isGliding = false
        hasSlidInTray = false
        selectedAlternateIndex = 0
        if wasGliding {
            onGlideCancelled?()
        }
        if wasActive {
            onPressChange(false)
            onPressEnd()
        }
    }
}

private struct SpacebarKeyView: View {
    let key: KeyboardKeyDef
    let palette: KeyboardTheme.Palette
    let metrics: KeyboardMetrics
    let width: CGFloat
    let height: CGFloat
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
            RoundedRectangle(cornerRadius: metrics.keyCornerRadius, style: .continuous)
                .fill(isPressed || isTrackpadActive ? palette.keyFacePressed : palette.keyFace)
                .shadow(color: (isPressed || isTrackpadActive) ? .clear : palette.keyShadow, radius: 0, x: 0, y: 1)

            Text(trackpadVisual ? "◀  ●  ▶" : key.label)
                .font(.system(size: trackpadVisual ? metrics.trackpadLabelFontSize : metrics.functionKeyFontSize, weight: .medium))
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

private struct BackspaceKeyView: View {
    let key: KeyboardKeyDef
    let palette: KeyboardTheme.Palette
    let metrics: KeyboardMetrics
    let width: CGFloat
    let height: CGFloat
    let swipeDeleteEnabled: Bool
    let cancelToken: UInt64
    let onPressDown: () -> Void
    let onTap: () -> Void
    let onRepeatBegin: () -> Void
    let onRepeatEnd: () -> Void
    let onSwipeDeleteBegin: () -> Void
    let onSwipeDeleteDrag: (CGFloat) -> Void
    let onSwipeDeleteEnd: () -> Void

    @State private var isPressed = false
    @State private var isTracking = false
    @State private var isRepeatActive = false
    @State private var isSwipeDeleting = false
    @State private var didExitBounds = false
    @State private var startLocation: CGPoint = .zero
    @State private var lastLocationX: CGFloat = 0
    @State private var holdTask: Task<Void, Never>?

    private let slop: CGFloat = 12
    private let swipeActivationThreshold: CGFloat = 24
    private let holdCancelDragDistance: CGFloat = 10

    var body: some View {
        let isHighlighted = isPressed || isRepeatActive || isSwipeDeleting
        ZStack {
            RoundedRectangle(cornerRadius: metrics.keyCornerRadius, style: .continuous)
                .fill(isHighlighted ? palette.actionKeyFacePressed : palette.actionKeyFace)
                .shadow(color: isHighlighted ? .clear : palette.keyShadow, radius: 0, x: 0, y: 1)

            Image(systemName: isSwipeDeleting ? "delete.left.fill" : (key.systemImage ?? "delete.left"))
                .font(.system(size: metrics.keySymbolFontSize, weight: isSwipeDeleting ? .semibold : .medium))
                .foregroundStyle(isSwipeDeleting ? palette.primaryChipBackground : palette.keyText)
        }
        .frame(width: width, height: height)
        .contentShape(Rectangle())
        .gesture(
            DragGesture(minimumDistance: 0, coordinateSpace: .local)
                .onChanged { value in
                    let isInside = value.location.x >= -slop
                        && value.location.x <= width + slop
                        && value.location.y >= -slop
                        && value.location.y <= height + slop

                    if !isTracking {
                        isTracking = true
                        isPressed = true
                        isRepeatActive = false
                        isSwipeDeleting = false
                        didExitBounds = false
                        startLocation = value.location
                        lastLocationX = value.location.x
                        onPressDown()
                        startHoldTimer()
                        return
                    }

                    if isSwipeDeleting {
                        let deltaX = value.location.x - lastLocationX
                        lastLocationX = value.location.x
                        onSwipeDeleteDrag(deltaX)
                        return
                    }

                    if isRepeatActive {
                        lastLocationX = value.location.x
                        if !isInside {
                            isRepeatActive = false
                            isPressed = false
                            didExitBounds = true
                            onRepeatEnd()
                        }
                        return
                    }

                    let dx = value.location.x - startLocation.x
                    let dy = value.location.y - startLocation.y
                    lastLocationX = value.location.x

                    if swipeDeleteEnabled
                        && !didExitBounds
                        && dx <= -swipeActivationThreshold
                        && abs(dx) >= abs(dy) {
                        cancelHoldTimer()
                        isSwipeDeleting = true
                        isPressed = true
                        onSwipeDeleteBegin()
                        return
                    }

                    // Cancel hold-to-repeat early when the finger starts sliding left so swipe-delete
                    // never triggers accidental character repeat before crossing the threshold.
                    if swipeDeleteEnabled && dx <= -holdCancelDragDistance {
                        cancelHoldTimer()
                    }

                    let verticalInside = value.location.y >= -slop && value.location.y <= height + slop
                    let allowLeftwardTravel = swipeDeleteEnabled && verticalInside && value.location.x < -slop

                    if !isInside && !allowLeftwardTravel {
                        cancelHoldTimer()
                        isPressed = false
                        didExitBounds = true
                    } else if !isInside && allowLeftwardTravel {
                        cancelHoldTimer()
                        isPressed = false
                    }
                }
                .onEnded { value in
                    cancelHoldTimer()
                    let isInside = value.location.x >= -slop
                        && value.location.x <= width + slop
                        && value.location.y >= -slop
                        && value.location.y <= height + slop

                    if isSwipeDeleting {
                        isSwipeDeleting = false
                        isPressed = false
                        isTracking = false
                        didExitBounds = false
                        onSwipeDeleteEnd()
                    } else if isRepeatActive {
                        isRepeatActive = false
                        isPressed = false
                        isTracking = false
                        didExitBounds = false
                        onRepeatEnd()
                    } else {
                        let shouldFire = isPressed && !didExitBounds && isInside
                        isPressed = false
                        isTracking = false
                        didExitBounds = false
                        if shouldFire {
                            onTap()
                        }
                    }
                }
        )
        .onChange(of: cancelToken) { _ in
            cancelTransientState()
        }
        .onChange(of: key.id) { _ in
            cancelTransientState()
        }
        .onDisappear {
            cancelTransientState()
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
            // Initial hold delay before character repeat starts (~400ms).
            try? await Task.sleep(nanoseconds: 400_000_000)
            guard !Task.isCancelled,
                  isTracking,
                  isPressed,
                  !didExitBounds,
                  !isSwipeDeleting,
                  !isRepeatActive else { return }
            isRepeatActive = true
            onRepeatBegin()
        }
    }

    private func cancelHoldTimer() {
        holdTask?.cancel()
        holdTask = nil
    }

    private func cancelTransientState() {
        cancelHoldTimer()
        let wasSwipeDeleting = isSwipeDeleting
        let wasRepeatActive = isRepeatActive
        isSwipeDeleting = false
        isRepeatActive = false
        isPressed = false
        isTracking = false
        didExitBounds = false
        if wasSwipeDeleting {
            onSwipeDeleteEnd()
        }
        if wasRepeatActive {
            onRepeatEnd()
        }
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

    @ViewBuilder
    func accessibilityHintIfPresent(_ hint: String?) -> some View {
        if let hint {
            self.accessibilityHint(hint)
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
    let cornerRadius: CGFloat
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
        button.layer.cornerRadius = cornerRadius
        button.tintColor = UIColor(palette.keyText)
        button.normalBackgroundColor = UIColor(palette.actionKeyFace)
        button.pressedBackgroundColor = UIColor(palette.actionKeyFacePressed)
        button.shadowUIColor = UIColor(palette.keyShadow)
        button.onPressDown = onPressDown
    }
}
