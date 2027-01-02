import SwiftUI

/// A drop onto the screen, which fills the composer. What was dragged out of the history goes there only from
/// right above the composer: let go anywhere else, the user has changed their mind.
struct ScreenDrop: DropDelegate {
    struct State: Equatable {
        /// A drag is over the screen, whether it may drop there or not.
        var isDragging = false
        var isTargeted = false
    }

    /// Where the drop view and the composer in it are. No view depends on it, so scrolling costs nothing.
    final class Place {
        var screen = CGRect.zero
        var composer = CGRect.zero

        func isOverComposer(_ location: CGPoint) -> Bool {
            composer.offsetBy(dx: -screen.minX, dy: -screen.minY).contains(location)
        }

        var showsComposer: Bool { composer.intersection(screen).height > 80 }
    }

    @Binding var state: State
    let place: Place
    let take: @MainActor (DropContent) -> Void

    private func accepts(_ info: DropInfo) -> Bool {
        !info.hasItemsConforming(to: [.fromHistory]) || place.isOverComposer(info.location)
    }

    @discardableResult
    private func update(_ info: DropInfo) -> Bool {
        let new = State(isDragging: true, isTargeted: accepts(info))
        state = new
        return new.isTargeted
    }

    func dropEntered(info: DropInfo) { update(info) }

    func dropUpdated(info: DropInfo) -> DropProposal? {
        // Not `.cancel`: nothing would tell when the user lets go. A move shows no plus sign either.
        DropProposal(operation: update(info) ? .copy : .move)
    }

    func dropExited(info: DropInfo) { state = State() }

    func performDrop(info: DropInfo) -> Bool {
        let accepted = accepts(info)
        state = State()
        guard accepted else { return false }
        DropContent.load(DropContent.providers(in: info), then: take)
        return true
    }
}

#if os(macOS)
/// A drop onto a part of the screen.
private struct AreaDrop: DropDelegate {
    @Binding var isTargeted: Bool
    let fromHistory: Bool
    let take: @MainActor (DropContent) -> Void

    func dropEntered(info: DropInfo) { isTargeted = true }

    func dropUpdated(info: DropInfo) -> DropProposal? { DropProposal(operation: .copy) }

    func dropExited(info: DropInfo) { isTargeted = false }

    func performDrop(info: DropInfo) -> Bool {
        isTargeted = false
        guard fromHistory || !info.hasItemsConforming(to: [.fromHistory]) else { return false }
        DropContent.load(DropContent.providers(in: info), then: take)
        return true
    }
}
#endif

struct DropHighlight: View {
    var cornerRadius = Corner.composer

    var body: some View {
        RoundedRectangle(cornerRadius: cornerRadius)
            .strokeBorder(Color.accentColor, style: StrokeStyle(lineWidth: 3, dash: [10, 6]))
            .background(Color.accentColor.opacity(0.06), in: .rect(cornerRadius: cornerRadius))
            .allowsHitTesting(false)
            .transition(.opacity)
    }
}

extension View {
    func takesDrops(_ state: Binding<ScreenDrop.State>, place: ScreenDrop.Place, take: @escaping @MainActor (DropContent) -> Void) -> some View {
        onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { place.screen = $0 }
            .onDrop(of: DropContent.types + [.fromHistory], delegate: ScreenDrop(state: state, place: place, take: take))
    }

    /// - Parameter fromHistory: whether it also takes what was dragged out of the history.
    func takesDrops(isTargeted: Binding<Bool>, fromHistory: Bool = true, take: @escaping @MainActor (DropContent) -> Void) -> some View {
        #if os(macOS)
        onDrop(of: DropContent.types + [.fromHistory], delegate: AreaDrop(isTargeted: isTargeted, fromHistory: fromHistory, take: take))
        #else
        onDrop(of: DropContent.types, isTargeted: isTargeted) { providers in
            DropContent.load(providers, then: take)
            return true
        }
        #endif
    }

    /// The composer inside `takesDrops`.
    func composerForDrops(_ place: ScreenDrop.Place) -> some View {
        onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { place.composer = $0 }
    }
}
