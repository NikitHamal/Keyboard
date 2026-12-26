import SwiftUI
import UIKit
import NepaliKeyboardTLM

/// Visual presentation mode for the iOS 16 `UIPasteControl` bridge.
enum PasteControlStyle: Equatable {
    /// Compact capsule chip rendered inside `candidateStrip`.
    case chip(isCompactHeight: Bool)
    /// Full-size tile rendered inside `TextEditingPanelView`.
    case tile
}

/// UIKit container implementing `UIPasteConfigurationSupporting` so tapping `UIPasteControl`
/// reads plain text from the system pasteboard without triggering the iOS 16+ paste alert.
final class PasteControlContainerView: UIView {
    private struct ConfigSignature: Equatable {
        let backgroundHex: String
        let foregroundHex: String
        let isCapsule: Bool
    }

    private var pasteControl: UIPasteControl?
    private var appliedSignature: ConfigSignature?
    var onPasteText: ((String) -> Void)?

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .clear
        pasteConfiguration = UIPasteConfiguration(forAccepting: NSString.self)
        setContentHuggingPriority(.defaultLow, for: .horizontal)
        setContentHuggingPriority(.defaultLow, for: .vertical)
        setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        setContentCompressionResistancePriority(.defaultLow, for: .vertical)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override var intrinsicContentSize: CGSize {
        pasteControl?.intrinsicContentSize ?? super.intrinsicContentSize
    }

    func apply(
        style: PasteControlStyle,
        backgroundColor bgColor: UIColor,
        foregroundColor fgColor: UIColor,
        onPasteText: @escaping (String) -> Void
    ) {
        self.onPasteText = onPasteText

        let isCapsule: Bool
        switch style {
        case .chip:
            isCapsule = true
        case .tile:
            isCapsule = false
        }

        let signature = ConfigSignature(
            backgroundHex: Self.colorKey(bgColor.resolvedColor(with: traitCollection)),
            foregroundHex: Self.colorKey(fgColor.resolvedColor(with: traitCollection)),
            isCapsule: isCapsule
        )
        guard signature != appliedSignature else { return }
        appliedSignature = signature

        pasteControl?.removeFromSuperview()

        let configuration = UIPasteControl.Configuration()
        configuration.displayMode = .iconAndLabel
        configuration.cornerStyle = isCapsule ? .capsule : .medium
        configuration.baseBackgroundColor = bgColor
        configuration.baseForegroundColor = fgColor

        let control = UIPasteControl(configuration: configuration)
        control.target = self
        control.translatesAutoresizingMaskIntoConstraints = false
        control.accessibilityLabel = "Paste"
        addSubview(control)
        NSLayoutConstraint.activate([
            control.leadingAnchor.constraint(equalTo: leadingAnchor),
            control.trailingAnchor.constraint(equalTo: trailingAnchor),
            control.topAnchor.constraint(equalTo: topAnchor),
            control.bottomAnchor.constraint(equalTo: bottomAnchor),
        ])
        pasteControl = control
        invalidateIntrinsicContentSize()
    }

    override func canPaste(_ itemProviders: [NSItemProvider]) -> Bool {
        itemProviders.contains { $0.canLoadObject(ofClass: NSString.self) }
    }

    override func paste(itemProviders: [NSItemProvider]) {
        guard let provider = itemProviders.first(where: { $0.canLoadObject(ofClass: NSString.self) }) else {
            return
        }
        provider.loadObject(ofClass: NSString.self) { [weak self] object, _ in
            guard let nsString = object as? NSString else { return }
            let text = nsString as String
            DispatchQueue.main.async {
                self?.onPasteText?(text)
            }
        }
    }

    private static func colorKey(_ color: UIColor) -> String {
        var r: CGFloat = 0
        var g: CGFloat = 0
        var b: CGFloat = 0
        var a: CGFloat = 0
        color.getRed(&r, green: &g, blue: &b, alpha: &a)
        return String(format: "%.3f,%.3f,%.3f,%.3f", r, g, b, a)
    }
}

/// SwiftUI bridge around iOS 16 `UIPasteControl` for permission-safe clipboard pasting.
struct PasteControlView: UIViewRepresentable {
    let style: PasteControlStyle
    let palette: KeyboardTheme.Palette
    let onPasteText: (String) -> Void

    func makeUIView(context: Context) -> PasteControlContainerView {
        let view = PasteControlContainerView()
        configure(view)
        return view
    }

    func updateUIView(_ uiView: PasteControlContainerView, context: Context) {
        configure(uiView)
    }

    func sizeThatFits(_ proposal: ProposedViewSize, uiView: PasteControlContainerView, context: Context) -> CGSize? {
        switch style {
        case .chip(let isCompactHeight):
            let height: CGFloat = isCompactHeight ? 26 : 30
            let intrinsicWidth = uiView.intrinsicContentSize.width
            let minWidth: CGFloat = isCompactHeight ? 74 : 84
            let width = intrinsicWidth.isFinite && intrinsicWidth > 0 ? max(minWidth, intrinsicWidth) : minWidth
            return CGSize(width: width, height: height)
        case .tile:
            return nil
        }
    }

    private func configure(_ view: PasteControlContainerView) {
        let bgColor: UIColor
        let fgColor: UIColor
        switch style {
        case .chip:
            bgColor = UIColor(palette.primaryChipBackground)
            fgColor = UIColor(palette.primaryChipText)
        case .tile:
            bgColor = UIColor(palette.keyFace)
            fgColor = UIColor(palette.keyText)
        }
        view.apply(
            style: style,
            backgroundColor: bgColor,
            foregroundColor: fgColor,
            onPasteText: onPasteText
        )
    }
}
