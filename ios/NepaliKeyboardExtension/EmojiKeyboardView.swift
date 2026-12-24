import SwiftUI
import NepaliKeyboardTLM

struct EmojiKeyboardView: View {
    let selectedCategory: EmojiCategory
    let recentEmojis: [String]
    let palette: KeyboardTheme.Palette
    let panelHeight: CGFloat
    let isCompactHeight: Bool
    let onSelectCategory: (EmojiCategory) -> Void
    let onSelectEmoji: (String) -> Void
    let onReturnToLetters: () -> Void
    let onBackspacePressDown: () -> Void
    let onBackspacePressEnd: () -> Void
    let onBackspaceTap: () -> Void
    let onSkinToneOverlayOpen: () -> Void

    @State private var skinToneTarget: String?

    private var entries: [EmojiEntry] {
        if selectedCategory == .recent {
            return EmojiCatalog.recentEntries(from: recentEmojis)
        }
        return EmojiCatalog.entries(for: selectedCategory)
    }

    private var gridColumns: [GridItem] {
        Array(repeating: GridItem(.flexible(), spacing: 2), count: 7)
    }

    private var bottomBarButtonHeight: CGFloat {
        isCompactHeight ? 30 : 36
    }

    var body: some View {
        ZStack {
            VStack(spacing: 0) {
                emojiGridArea
                    .frame(maxWidth: .infinity, maxHeight: .infinity)

                bottomBar
            }

            if let target = skinToneTarget {
                let variants = EmojiCatalog.skinToneVariants(for: target)
                if !variants.isEmpty {
                    skinToneOverlay(target: target, variants: variants)
                }
            }
        }
        .frame(height: panelHeight)
        .background(palette.background)
        .clipped()
        .onChange(of: selectedCategory) { _ in
            skinToneTarget = nil
        }
        .onDisappear {
            skinToneTarget = nil
        }
    }

    @ViewBuilder
    private var emojiGridArea: some View {
        if entries.isEmpty {
            VStack(spacing: 4) {
                Text("No recent emojis yet")
                    .font(.footnote)
                    .foregroundStyle(palette.subtleText)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .accessibilityElement(children: .combine)
        } else {
            ScrollView(.vertical, showsIndicators: false) {
                LazyVGrid(columns: gridColumns, spacing: isCompactHeight ? 4 : 6) {
                    ForEach(entries) { entry in
                        let hasSkinTones = EmojiCatalog.supportsSkinTone(entry.emoji)
                        EmojiGridCell(
                            entry: entry,
                            hasSkinTones: hasSkinTones,
                            isSelectedForSkinTone: skinToneTarget == entry.emoji,
                            palette: palette,
                            isCompactHeight: isCompactHeight,
                            onTap: {
                                onSelectEmoji(entry.emoji)
                            },
                            onLongPress: hasSkinTones ? {
                                onSkinToneOverlayOpen()
                                skinToneTarget = entry.emoji
                            } : nil
                        )
                    }
                }
                .padding(.horizontal, 6)
                .padding(.top, isCompactHeight ? 4 : 6)
                .padding(.bottom, 4)
            }
            .id(selectedCategory)
        }
    }

    private var bottomBar: some View {
        HStack(spacing: 6) {
            Button {
                skinToneTarget = nil
                onReturnToLetters()
            } label: {
                Text("ABC")
                    .font(.system(size: isCompactHeight ? 13 : 15, weight: .semibold))
                    .foregroundStyle(palette.keyText)
                    .frame(width: isCompactHeight ? 44 : 50, height: bottomBarButtonHeight)
                    .background(
                        RoundedRectangle(cornerRadius: 7, style: .continuous)
                            .fill(palette.actionKeyFace)
                            .shadow(color: palette.keyShadow, radius: 0, x: 0, y: 1)
                    )
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Letters")
            .accessibilityAddTraits(.isKeyboardKey)

            HStack(spacing: 0) {
                ForEach(EmojiCategory.allCases) { category in
                    let isSelected = category == selectedCategory
                    Button {
                        skinToneTarget = nil
                        onSelectCategory(category)
                    } label: {
                        Image(systemName: category.systemImage)
                            .font(.system(size: isCompactHeight ? 13 : 15, weight: isSelected ? .semibold : .regular))
                            .foregroundStyle(isSelected ? palette.primaryChipBackground : palette.subtleText)
                            .frame(maxWidth: .infinity)
                            .frame(height: isCompactHeight ? 28 : 32)
                            .background(
                                RoundedRectangle(cornerRadius: 7, style: .continuous)
                                    .fill(isSelected ? palette.primaryChipBackground.opacity(0.18) : Color.clear)
                            )
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(category.displayName)
                    .accessibilityAddTraits(isSelected ? [.isButton, .isSelected] : .isButton)
                }
            }
            .frame(maxWidth: .infinity)

            EmojiBackspaceKey(
                palette: palette,
                width: isCompactHeight ? 40 : 44,
                height: bottomBarButtonHeight,
                isCompactHeight: isCompactHeight,
                onPressDown: {
                    skinToneTarget = nil
                    onBackspacePressDown()
                },
                onPressEnd: onBackspacePressEnd,
                onAccessibilityTap: {
                    skinToneTarget = nil
                    onBackspaceTap()
                }
            )
        }
        .padding(.horizontal, 6)
        .padding(.top, 2)
        .padding(.bottom, isCompactHeight ? 4 : 6)
    }

    private func skinToneOverlay(target: String, variants: [String]) -> some View {
        ZStack {
            Color.black.opacity(0.22)
                .contentShape(Rectangle())
                .onTapGesture {
                    skinToneTarget = nil
                }
                .accessibilityLabel("Dismiss skin tone picker")
                .accessibilityAddTraits(.isButton)

            HStack(spacing: isCompactHeight ? 2 : 4) {
                ForEach(variants, id: \.self) { variant in
                    let isCurrent = variant == target
                    Button {
                        skinToneTarget = nil
                        onSelectEmoji(variant)
                    } label: {
                        Text(variant)
                            .font(.system(size: isCompactHeight ? 23 : 27))
                            .frame(
                                width: isCompactHeight ? 38 : 44,
                                height: isCompactHeight ? 38 : 44
                            )
                            .background(
                                Circle()
                                    .fill(isCurrent ? palette.primaryChipBackground.opacity(0.20) : Color.clear)
                            )
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(EmojiCatalog.accessibilityLabel(for: variant))
                    .accessibilityAddTraits(.isKeyboardKey)
                }
            }
            .padding(.horizontal, 8)
            .padding(.vertical, 6)
            .background(
                Capsule(style: .continuous)
                    .fill(palette.calloutBackground)
                    .overlay(
                        Capsule(style: .continuous)
                            .stroke(palette.calloutBorder, lineWidth: 1)
                    )
                    .shadow(color: palette.keyShadow, radius: 6, x: 0, y: 3)
            )
            .padding(.horizontal, 8)
            .accessibilityElement(children: .contain)
            .accessibilityLabel("Skin tone variants")
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

private struct EmojiGridCell: View {
    let entry: EmojiEntry
    let hasSkinTones: Bool
    let isSelectedForSkinTone: Bool
    let palette: KeyboardTheme.Palette
    let isCompactHeight: Bool
    let onTap: () -> Void
    let onLongPress: (() -> Void)?

    private var cellHeight: CGFloat {
        isCompactHeight ? 34 : 40
    }

    private var fontSize: CGFloat {
        isCompactHeight ? 24 : 28
    }

    private var cellBackground: Color {
        isSelectedForSkinTone ? palette.keyFace.opacity(0.75) : Color.clear
    }

    private var cellContent: some View {
        ZStack(alignment: .bottomTrailing) {
            Text(entry.emoji)
                .font(.system(size: fontSize))
                .lineLimit(1)
                .minimumScaleFactor(0.75)
                .frame(maxWidth: .infinity, minHeight: cellHeight, maxHeight: cellHeight)

            if hasSkinTones {
                Circle()
                    .fill(palette.subtleText.opacity(0.55))
                    .frame(width: 4, height: 4)
                    .padding(.trailing, 4)
                    .padding(.bottom, 4)
            }
        }
        .background(
            RoundedRectangle(cornerRadius: 7, style: .continuous)
                .fill(cellBackground)
        )
        .contentShape(Rectangle())
    }

    @ViewBuilder
    var body: some View {
        if let onLongPress {
            cellContent
                .onTapGesture(perform: onTap)
                .onLongPressGesture(minimumDuration: 0.35, perform: onLongPress)
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(entry.accessibilityLabel)
                .accessibilityHint("Double-tap to insert, press and hold for skin tones")
                .accessibilityAddTraits(.isKeyboardKey)
                .accessibilityAction {
                    onTap()
                }
                .accessibilityAction(named: Text("Skin tone variants"), onLongPress)
        } else {
            cellContent
                .onTapGesture(perform: onTap)
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(entry.accessibilityLabel)
                .accessibilityAddTraits(.isKeyboardKey)
                .accessibilityAction {
                    onTap()
                }
        }
    }
}

private struct EmojiBackspaceKey: View {
    let palette: KeyboardTheme.Palette
    let width: CGFloat
    let height: CGFloat
    let isCompactHeight: Bool
    let onPressDown: () -> Void
    let onPressEnd: () -> Void
    let onAccessibilityTap: () -> Void

    @State private var isPressed = false
    @State private var didExitBounds = false

    var body: some View {
        ZStack {
            RoundedRectangle(cornerRadius: 7, style: .continuous)
                .fill(isPressed ? palette.pressedActionKeyFace : palette.actionKeyFace)
                .shadow(color: isPressed ? .clear : palette.keyShadow, radius: 0, x: 0, y: 1)

            Image(systemName: "delete.left")
                .font(.system(size: isCompactHeight ? 15 : 18, weight: .medium))
                .foregroundStyle(palette.keyText)
        }
        .frame(width: width, height: height)
        .contentShape(Rectangle())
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
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Delete")
        .accessibilityAddTraits(.isKeyboardKey)
        .accessibilityAction {
            onAccessibilityTap()
        }
    }
}
