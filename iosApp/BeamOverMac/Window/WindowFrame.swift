import AppKit
import SwiftUI

extension View {
    /// AppKit's frame autosave. Without a saved frame the window opens at `size`: SwiftUI's `defaultSize`
    /// gives way to an inspector's width.
    func remembersWindowFrame(as name: String, default size: CGSize) -> some View {
        background(WindowFrameAutosave(name: name, size: size))
    }
}

/// AppKit stores "x y width height" and the screen's frame.
enum WindowFrameStore {
    static func saved(_ name: String) -> String? { UserDefaults.standard.string(forKey: "NSWindow Frame \(name)") }

    static func width(of name: String, default width: CGFloat) -> CGFloat {
        let numbers = saved(name)?.split(separator: " ").compactMap { Double($0) } ?? []
        return numbers.count >= 4 ? numbers[2] : width
    }
}

private struct WindowFrameAutosave: NSViewRepresentable {
    let name: String
    let size: CGSize

    func makeNSView(context: Context) -> NSView { FrameAutosaveView(name: name, size: size) }
    func updateNSView(_ view: NSView, context: Context) {}

    private final class FrameAutosaveView: NSView {
        let name: String
        let size: CGSize
        private var restored: NSObjectProtocol?

        init(name: String, size: CGSize) {
            self.name = name
            self.size = size
            super.init(frame: .zero)
        }

        required init?(coder: NSCoder) { nil }

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            // Setting the name also applies the frame saved under it.
            guard let window, window.frameAutosaveName != name else { return }
            let saved = WindowFrameStore.saved(name)
            window.setFrameAutosaveName(name)
            // At launch the system restores the window after this, and after a crash with an older
            // frame than the saved one; a first window gets SwiftUI's size after this as well.
            // (With the restoring switched off, no window came back at all.)
            restored = NotificationCenter.default.addObserver(forName: NSApplication.didFinishRestoringWindowsNotification, object: nil, queue: .main) { [weak self, weak window] _ in
                MainActor.assumeIsolated {
                    if let window, let self {
                        if let saved { window.setFrame(from: saved) } else {
                            window.setFrame(NSRect(origin: window.frame.origin, size: self.size), display: false)
                            window.center()
                        }
                    }
                    if let observer = self?.restored { NotificationCenter.default.removeObserver(observer) }
                    self?.restored = nil
                }
            }
        }
    }
}

extension View {
    /// Measured on the window rather than in SwiftUI's layout, so columns the width decides on can't feed
    /// back into it. `live`: the user is dragging its size.
    func onWindowWidthChange(_ action: @escaping (_ width: CGFloat, _ live: Bool) -> Void) -> some View {
        background(WindowWidthReader(action: action))
    }
}

private struct WindowWidthReader: NSViewRepresentable {
    let action: (CGFloat, Bool) -> Void

    func makeNSView(context: Context) -> NSView { WidthView(action: action) }
    func updateNSView(_ view: NSView, context: Context) { (view as? WidthView)?.action = action }

    private final class WidthView: NSView {
        var action: (CGFloat, Bool) -> Void
        private var observer: NSObjectProtocol?
        private var reported: CGFloat?

        init(action: @escaping (CGFloat, Bool) -> Void) {
            self.action = action
            super.init(frame: .zero)
        }

        required init?(coder: NSCoder) { nil }

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            if let observer { NotificationCenter.default.removeObserver(observer) }
            observer = nil
            guard let window else { return }
            observer = NotificationCenter.default.addObserver(forName: NSWindow.didResizeNotification, object: window, queue: .main) { [weak self] _ in
                MainActor.assumeIsolated { self?.report() }
            }
            report()
        }

        private func report() {
            guard let window, window.frame.width != reported else { return }
            reported = window.frame.width
            action(window.frame.width, window.inLiveResize)
        }
    }
}
