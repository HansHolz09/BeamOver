import SwiftUI

@MainActor
enum Motion {
    static var isReduced: Bool {
        #if os(iOS)
        UIAccessibility.isReduceMotionEnabled
        #else
        NSWorkspace.shared.accessibilityDisplayShouldReduceMotion
        #endif
    }

    /// Nil with Reduce Motion: nothing glides then, while transitions of their own (`unfolding`) still fade.
    static func reduced(_ animation: Animation) -> Animation? { isReduced ? nil : animation }
}

/// `withAnimation` that respects Reduce Motion.
@MainActor
func withMotion(_ animation: Animation = .snappy, _ change: () -> Void) {
    withAnimation(Motion.reduced(animation), change)
}

extension AnyTransition {
    /// In its own place: a move from an edge would slide it across its neighbors while the stack opens.
    static var card: AnyTransition { .opacity.combined(with: .scale(scale: 0.96)) }

    /// For a row of a stack that opens and closes with it. What is below glides over its place, so it shows
    /// only once it has most of its room, and is gone before anything else is there.
    @MainActor
    static func unfolding(_ transition: AnyTransition = .card) -> AnyTransition {
        if Motion.isReduced { return .asymmetric(insertion: .opacity.animation(.easeOut(duration: 0.2)), removal: .identity) }
        return .asymmetric(insertion: transition.animation(.smooth(duration: 0.3).delay(0.1)),
                           removal: transition.animation(.easeOut(duration: 0.12)))
    }

    /// Below everything else, where there is nothing to slide across.
    @MainActor
    static var rising: AnyTransition { Motion.isReduced ? .opacity : .move(edge: .bottom).combined(with: .opacity) }
}
