import SwiftUI

/// Keeps the reader's place when an item arrives at the top of the history. A scroll view keeps its offset when
/// its content grows, so an entry inserted above pushes everything down. While the history's top is out of
/// view, the offset follows the content's height instead. Not while the user deletes (`removeFromHistory`):
/// there the entries below close the gap.
extension View {
    func keepsHistoryPlace(pastTop: Bool, removing: Bool) -> some View {
        modifier(KeepsHistoryPlace(pastTop: pastTop, removing: removing))
    }

    func reportsScrolledPast(_ pastTop: Binding<Bool>) -> some View {
        onGeometryChange(for: Bool.self) { $0.frame(in: .scrollView).maxY < 0 } action: { pastTop.wrappedValue = $0 }
    }
}

@MainActor
func removeFromHistory(_ removing: Binding<Bool>, _ change: () -> Void) {
    removing.wrappedValue = true
    withAnimation { change() }
    Task {
        try? await Task.sleep(for: .seconds(0.8))
        removing.wrappedValue = false
    }
}

private struct KeepsHistoryPlace: ViewModifier {
    let pastTop: Bool
    let removing: Bool

    @State private var position = ScrollPosition()

    private struct Metrics: Equatable {
        var height: CGFloat
        /// As `ScrollPosition.scrollTo(y:)` takes it: without the top inset, which `contentOffset`
        /// includes.
        var offset: CGFloat
    }

    func body(content: Content) -> some View {
        content
            .scrollPosition($position)
            .onScrollGeometryChange(for: Metrics.self) { Metrics(height: $0.contentSize.height, offset: $0.contentOffset.y + $0.contentInsets.top) } action: { old, new in
                guard pastTop, !removing, new.height != old.height else { return }
                // Follows the content as it grows, also frame by frame while it animates.
                var transaction = Transaction()
                transaction.disablesAnimations = true
                withTransaction(transaction) { position.scrollTo(y: new.offset + new.height - old.height) }
            }
    }
}
