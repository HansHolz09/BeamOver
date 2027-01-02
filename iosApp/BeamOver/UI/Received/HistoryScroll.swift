import SwiftUI

/// Keeps the reader's place when an item arrives at the top of the history. A scroll view keeps its offset when
/// its content grows, so an entry inserted above pushes everything down. While the history's top is out of
/// view, the offset follows the content's height instead. Not while the user deletes (`removeFromHistory`):
/// there the entries below close the gap.
extension View {
    func keepsHistoryPlace(pastTop: Bool, removing: Bool) -> some View {
        Group {
            if #available(iOS 18.0, macOS 15.0, *) {
                modifier(KeepsHistoryPlace(pastTop: pastTop, removing: removing))
            } else {
                environment(\.keepsHistoryPlace, pastTop && !removing)
            }
        }
    }

    func reportsScrolledPast(_ pastTop: Binding<Bool>) -> some View {
        onGeometryChange(for: Bool.self) { $0.frame(in: .scrollView).maxY < 0 } action: { pastTop.wrappedValue = $0 }
            .background { if #unavailable(iOS 18.0, macOS 15.0) { HistoryPlaceKeeper() } }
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

@available(iOS 18.0, macOS 15.0, *)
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

/// Before iOS 18 and macOS 15, SwiftUI can't move a scroll view by points: this view in the history's header
/// finds the system's own around it.
private struct HistoryPlaceKeeper {
    @Environment(\.keepsHistoryPlace) private var keeps

    final class Keeper: PlatformView {
        var keeps = false

        #if os(iOS)
        private var observer: NSKeyValueObservation?

        override func didMoveToWindow() {
            super.didMoveToWindow()
            let scroll = sequence(first: self as UIView, next: \.superview).lazy.compactMap { $0 as? UIScrollView }.first
            observer = scroll?.observe(\.contentSize, options: [.old, .new]) { [weak self] scroll, change in
                MainActor.assumeIsolated {
                    guard let self, self.keeps, let old = change.oldValue, let new = change.newValue, new.height != old.height else { return }
                    scroll.contentOffset.y += new.height - old.height
                }
            }
        }
        #else
        private var height: CGFloat = 0

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            NotificationCenter.default.removeObserver(self)
            guard window != nil, let document = enclosingScrollView?.documentView else { return }
            height = document.frame.height
            document.postsFrameChangedNotifications = true
            // Not by observing `frame`: SwiftUI sets the size alone, which doesn't report there.
            NotificationCenter.default.addObserver(self, selector: #selector(resized), name: NSView.frameDidChangeNotification, object: document)
        }

        @objc private func resized() {
            guard let scroll = enclosingScrollView, let document = scroll.documentView else { return }
            let grown = document.frame.height - height
            height = document.frame.height
            guard keeps, grown != 0 else { return }
            var origin = scroll.contentView.bounds.origin
            origin.y += grown
            scroll.contentView.scroll(to: origin)
            scroll.reflectScrolledClipView(scroll.contentView)
        }
        #endif
    }
}

#if os(iOS)
extension HistoryPlaceKeeper: UIViewRepresentable {
    func makeUIView(context: Context) -> Keeper { Keeper() }
    func updateUIView(_ view: Keeper, context: Context) { view.keeps = keeps }
}
#else
extension HistoryPlaceKeeper: NSViewRepresentable {
    func makeNSView(context: Context) -> Keeper { Keeper() }
    func updateNSView(_ view: Keeper, context: Context) { view.keeps = keeps }
}
#endif

private struct KeepsHistoryPlaceKey: EnvironmentKey {
    static let defaultValue = false
}

private extension EnvironmentValues {
    var keepsHistoryPlace: Bool {
        get { self[KeepsHistoryPlaceKey.self] }
        set { self[KeepsHistoryPlaceKey.self] = newValue }
    }
}
