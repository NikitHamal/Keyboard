import SwiftUI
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
    }

    private func candidateStrip(palette: KeyboardTheme.Palette) -> some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 6) {
                if viewModel.isSecureTextEntry || viewModel.chips.isEmpty {
                    Text(stripStatusText)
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

    private var stripStatusText: String {
        if viewModel.isRomanizedNepali {
            return viewModel.engineReady ? "नेपाली · Offline" : "Loading Nepali engine…"
        }
        if viewModel.isTemporaryEnglish {
            return "English · Auto"
        }
        return "English"
    }

    private func keyGrid(palette: KeyboardTheme.Palette) -> some View {
        let rows = KeyboardLayoutCatalog.rows(
            page: viewModel.page,
            shift: viewModel.shift,
            isRomanizedNepali: viewModel.isRomanizedNepali,
            showGlobeKey: viewModel.showGlobeKey,
            returnKey: viewModel.returnKeyDescriptor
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

    private func keyButton(_ key: KeyboardKeyDef, palette: KeyboardTheme.Palette) -> some View {
        Button {
            viewModel.handleKey(key.action)
        } label: {
            Text(key.label)
                .font(.system(size: key.isFunction ? 15 : 21, weight: key.isAccent ? .semibold : .regular))
                .lineLimit(1)
                .minimumScaleFactor(0.75)
                .foregroundStyle(key.isAccent ? palette.primaryChipText : palette.keyText)
                .frame(maxWidth: .infinity)
                .frame(height: 44)
                .background(
                    RoundedRectangle(cornerRadius: 8, style: .continuous)
                        .fill(key.isAccent ? palette.primaryChipBackground : (key.isFunction ? palette.actionKeyFace : palette.keyFace))
                )
        }
        .buttonStyle(.plain)
        .layoutPriority(Double(key.weight))
    }
}
