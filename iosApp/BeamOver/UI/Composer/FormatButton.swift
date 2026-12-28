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
            button.buttonStyle(.glass).buttonBorderShape(.circle).tint(active ? .accentColor : nil)
        }
    }
}

extension View {
    /// Narrower where eight of them would not fit otherwise.
    func bareBarButton() -> some View {
        frame(minWidth: 30, idealWidth: 42, maxWidth: 42, minHeight: 44).contentShape(.rect)
    }
}
