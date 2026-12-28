import AppKit
import SwiftUI

extension View {
    /// The window ends as far below this view as this view is away from the window's leading edge. Applied
    /// once as the window opens, until the user sizes the window themselves. `active`: this view has the
    /// height the window is meant for.
    func fitsWindowHeight(as name: String, active: Bool) -> some View {
        background(WindowHeightFitter(name: name, active: active))
    }
}

private struct WindowHeightFitter: NSViewRepresentable {
    let name: String
    let active: Bool

    func makeNSView(context: Context) -> NSView { FitView(key: name + "SizedByUser", active: active) }

    func updateNSView(_ view: NSView, context: Context) {
        // Another tab, or a card to accept: the default height isn't about that.
        if !active { (view as? FitView)?.finish() }
    }

    private final class FitView: NSView {
        /// The toolbar and the content take their place in steps as the window opens: the height is
        /// final once nothing has moved for `still`, and after `limit` in any case.
        private static let still: TimeInterval = 0.3
        private static let limit: TimeInterval = 1.5

        let key: String
        let active: Bool
        private var fitting: Task<Void, Never>?
        private var fitted: CGFloat?
        private var resizing = false
        private var observers: [NSObjectProtocol] = []
        private var input: Any?

        init(key: String, active: Bool) {
            self.key = key
            self.active = active
            super.init(frame: .zero)
        }

        required init?(coder: NSCoder) { nil }

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            finish()
            observers.forEach(NotificationCenter.default.removeObserver)
            observers = []
            fitted = nil
            guard let window else { return }
            observers = [
                NotificationCenter.default.addObserver(forName: NSWindow.didResizeNotification, object: window, queue: .main) { [weak self] _ in
                    MainActor.assumeIsolated { self?.resized() }
                },
            ]
            if active { start() }
        }

        private func start() {
            // A click or key may change the content at once: it ends the fitting before that.
            input = NSEvent.addLocalMonitorForEvents(matching: [.leftMouseDown, .keyDown]) { [weak self] event in
                MainActor.assumeIsolated { self?.finish() }
                return event
            }
            fitting = Task { @MainActor [weak self] in
                let opened = Date.now
                var moved = opened
                while !Task.isCancelled, let self, Date.now.timeIntervalSince(opened) < Self.limit, Date.now.timeIntervalSince(moved) < Self.still {
                    if self.fit() { moved = .now }
                    try? await Task.sleep(for: .milliseconds(16))
                }
                if !Task.isCancelled { self?.finish() }
            }
        }

        func finish() {
            fitting?.cancel()
            fitting = nil
            if let input { NSEvent.removeMonitor(input) }
            input = nil
        }

        /// While the height is being fitted, only a drag counts as the user's: the system restores the
        /// window then, too.
        private func resized() {
            guard let window, !resizing, fitting == nil || window.inLiveResize, let fitted, abs(window.frame.height - fitted) > 1 else { return }
            finish()
            UserDefaults.standard.set(true, forKey: key)
        }

        /// Whether the height had to change (or can't be told yet).
        private func fit() -> Bool {
            guard let window, bounds.height > 0 else { return true }
            guard !window.styleMask.contains(.fullScreen), !UserDefaults.standard.bool(forKey: key) else { return false }
            // In the window, y counts from its bottom edge.
            let place = convert(bounds, to: nil)
            var frame = window.frame
            var height = max(frame.height + place.minX - place.minY, window.minSize.height)
            if let screen = window.screen?.visibleFrame { height = min(height, screen.height) }
            fitted = height
            guard abs(height - frame.height) > 0.5 else { return false }
            // The top edge stays where it is, unless the window would end below the screen.
            frame.origin.y = frame.maxY - height
            frame.size.height = height
            if let screen = window.screen?.visibleFrame { frame.origin.y = max(frame.origin.y, screen.minY) }
            resizing = true
            window.setFrame(frame, display: true)
            resizing = false
            return true
        }
    }
}
