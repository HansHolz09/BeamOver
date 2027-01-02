import SwiftUI

/// Corner radii: large beside the round glass of iOS 26 and macOS 26, and as their own controls and windows
/// have them on the systems before.
enum Corner {
    static let composer = radius(28, iOS: 16, macOS: 10)
    static let card = radius(22, iOS: 14, macOS: 10)
    /// An area inside a card or a window.
    static let field = radius(18, iOS: 10, macOS: 6)
    static let menuBarWindow = radius(16, macOS: 10)
    static let menuBarCard = radius(12, macOS: 7)
    static let dragPicture = radius(14, iOS: 10, macOS: 8)

    private static func radius(_ current: CGFloat, iOS: CGFloat = 10, macOS: CGFloat) -> CGFloat {
        if #available(iOS 26.0, macOS 26.0, *) { return current }
        #if os(iOS)
        return iOS
        #else
        return macOS
        #endif
    }
}

/// What iOS 26 and macOS 26 brought, with what comes closest before them.
extension View {
    @ViewBuilder
    func glassButton() -> some View {
        if #available(iOS 26.0, macOS 26.0, *) { buttonStyle(.glass) } else { buttonStyle(.bordered) }
    }

    /// For one that stands on its own, like a chip.
    @ViewBuilder
    func glassCapsuleButton() -> some View {
        if #available(iOS 26.0, macOS 26.0, *) { buttonStyle(.glass) } else { buttonStyle(.bordered).buttonBorderShape(.capsule) }
    }

    /// For a button with nothing but a symbol.
    @ViewBuilder
    func glassCircleButton() -> some View {
        if #available(iOS 26.0, macOS 26.0, *) {
            buttonStyle(.glass).buttonBorderShape(.circle)
        } else {
            buttonStyle(SymbolButtonStyle())
        }
    }

    #if os(iOS)
    /// For buttons at the bottom of a scroll view. Before iOS 26 its content doesn't fade out below them.
    @ViewBuilder
    func bottomBar() -> some View {
        if #available(iOS 26.0, *) {
            self
        } else {
            padding(.top, 10).frame(maxWidth: .infinity).background(.bar)
        }
    }
    #endif

    /// For buttons in a card: before iOS 26 they are wider and, with a symbol, taller than their neighbors.
    @ViewBuilder
    func evenLabel() -> some View {
        #if os(iOS)
        if #available(iOS 26.0, *) { self } else { font(.subheadline).frame(minHeight: 22) }
        #else
        self
        #endif
    }

    /// The text below a section of a Mac's settings, before macOS 26 as large as the settings and aligned to the
    /// right.
    @ViewBuilder
    func sectionFooter() -> some View {
        #if os(macOS)
        if #available(macOS 26.0, *) {
            self
        } else {
            font(.subheadline)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.leading)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.horizontal, 10)
        }
        #else
        self
        #endif
    }

    @ViewBuilder
    func glassBackground(in shape: some InsettableShape, interactive: Bool = false) -> some View {
        if #available(iOS 26.0, macOS 26.0, *) {
            glassEffect(interactive ? .regular.interactive() : .regular, in: shape)
        } else {
            background {
                shape.fill(.regularMaterial)
                    .overlay { shape.strokeBorder(.primary.opacity(0.1), lineWidth: 0.5) }
                    .shadow(color: .black.opacity(0.14), radius: 10, y: 3)
            }
        }
    }
}

/// Unlike `.bordered` it keeps its size and the color of its symbol on a Mac.
private struct SymbolButtonStyle: ButtonStyle {
    @Environment(\.isEnabled) private var isEnabled

    func makeBody(configuration: Configuration) -> some View {
        #if os(iOS)
        let shape = Circle(), padding: CGFloat = 5
        #else
        let shape = RoundedRectangle(cornerRadius: Corner.field), padding: CGFloat = 3
        #endif
        configuration.label
            .padding(padding)
            .background(.primary.opacity(configuration.isPressed ? 0.18 : 0.08), in: shape)
            .contentShape(shape)
            .opacity(isEnabled ? 1 : 0.4)
    }
}

/// Closes a sheet whose changes already apply: the system's checkmark, before 26 the word.
struct DoneButton: View {
    let action: () -> Void

    var body: some View {
        if #available(iOS 26.0, macOS 26.0, *) {
            Button(role: .confirm, action: action)
        } else {
            Button(action: action) { Text("Done", comment: "Button: closes a sheet whose changes already apply") }
        }
    }
}
