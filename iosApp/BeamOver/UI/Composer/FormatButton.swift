import SwiftUI

struct TextFormat: Identifiable {
    let symbol: String
    let label: String
    let active: Bool
    let toggle: () -> Void

    var id: String { symbol }
}

struct FormatButton: View {
    let symbol: String
    let label: String
    let active: Bool
    let action: () -> Void
    var bare = false
    /// Not `active`, which also changes as the cursor moves through formatted text.
    @State private var taps = 0

    var body: some View {
        let button = Button {
            action()
            taps += 1
        } label: {
            let image = Image(systemName: symbol).font(.body.weight(.semibold))
            if bare {
                image.bareBarButton()
            } else {
                image.frame(width: 22, height: 22)
            }
        }
        .foregroundStyle(active ? Color.accentColor : Color.primary)
        .accessibilityLabel(label)
        .accessibilityAddTraits(active ? .isSelected : [])
        .selectionFeedback(trigger: taps)
        if bare {
            button.buttonStyle(.plain)
        } else {
            button.glassCircleButton().tint(active ? .accentColor : nil)
        }
    }
}

extension View {
    /// Narrower where eight of them would not fit otherwise.
    func bareBarButton() -> some View {
        frame(minWidth: 30, idealWidth: 42, maxWidth: 42, minHeight: 44).contentShape(.rect)
    }
}

#if os(iOS)
/// Before iOS 26, where a `PasteButton` is an oval wider than the buttons beside it.
struct RoundPasteButton: UIViewRepresentable {
    let action: ([NSItemProvider]) -> Void

    func makeCoordinator() -> Target { Target() }

    func makeUIView(context: Context) -> UIPasteControl {
        let configuration = UIPasteControl.Configuration()
        configuration.displayMode = .iconOnly
        configuration.cornerStyle = .capsule
        configuration.baseBackgroundColor = UIColor(Color.prominentFill)
        configuration.baseForegroundColor = .white
        let control = UIPasteControl(configuration: configuration)
        control.target = context.coordinator
        // Where its symbol doesn't fit, the system shows an empty square.
        control.maximumContentSizeCategory = .large
        return control
    }

    func updateUIView(_ control: UIPasteControl, context: Context) { context.coordinator.action = action }

    func sizeThatFits(_ proposal: ProposedViewSize, uiView: UIPasteControl, context: Context) -> CGSize? { CGSize(width: 36, height: 36) }

    final class Target: UIResponder {
        var action: ([NSItemProvider]) -> Void = { _ in }

        override init() {
            super.init()
            pasteConfiguration = UIPasteConfiguration(acceptableTypeIdentifiers: ComposerView.pasteTypes.map(\.identifier))
        }

        override func paste(itemProviders: [NSItemProvider]) { action(itemProviders) }
    }
}
#endif
