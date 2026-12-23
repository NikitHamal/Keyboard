import SwiftUI
import NepaliKeyboardTLM

struct KeyboardRootView: View {
    @ObservedObject var viewModel: KeyboardExtensionViewModel
    @Environment(\.colorScheme) private var colorScheme

    private static let keyGridHeight: CGFloat = 214

    var body: some View {
        let palette = viewModel.theme.palette(for: colorScheme)
        VStack(spacing: 0) {
            if viewModel.isSettingsOpen {
                settingsHeaderStrip(palette: palette)
                settingsPanel(palette: palette)
            } else {
                candidateStrip(palette: palette)
                keyGrid(palette: palette)
            }
        }
        .background(palette.background)
    }

    private func candidateStrip(palette: KeyboardTheme.Palette) -> some View {
        HStack(spacing: 0) {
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
                .padding(.leading, 8)
                .padding(.trailing, 4)
                .frame(height: 44)
            }

            Button {
                viewModel.toggleSettings()
            } label: {
                Image(systemName: "gearshape")
                    .font(.system(size: 17, weight: .medium))
                    .foregroundStyle(palette.subtleText)
                    .frame(width: 40, height: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Keyboard Settings")
        }
        .frame(height: 44)
        .background(palette.stripBackground)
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

                Text("Saved privately on-device · Full Access OFF")
                    .font(.caption2)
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

    private func keyButton(_ key: KeyboardKeyDef, palette: KeyboardTheme.Palette) -> some View {
        Button {
            viewModel.handleKey(key.action)
        } label: {
            Text(key.label)
                .font(.system(size: key.isFunction ? 15 : 21, weight: .regular))
                .foregroundStyle(palette.keyText)
                .frame(maxWidth: .infinity)
                .frame(height: 44)
                .background(
                    RoundedRectangle(cornerRadius: 8, style: .continuous)
                        .fill(key.isFunction ? palette.actionKeyFace : palette.keyFace)
                )
        }
        .buttonStyle(.plain)
        .layoutPriority(Double(key.weight))
    }
}
