import SwiftUI

/// On iOS a pressed Liquid Glass button swells well past its own frame. Anything that clips around one leaves
/// it this much room, or the glass is cut off flat while it is held.
enum PressedGlass {
    static let room: CGFloat = 16
}

struct PressableStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed ? 0.93 : 1)
            .animation(.snappy(duration: 0.2), value: configuration.isPressed)
            .onChange(of: configuration.isPressed) { if configuration.isPressed { Feedback.prepare() } }
    }
}
