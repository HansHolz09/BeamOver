import AppKit

@MainActor
@Observable
final class MenuBarSizing {
    /// The room on the screen below the icon; taller content scrolls.
    var maxHeight: CGFloat = .infinity
    var isOpen = false
    /// Called in every frame of an animation.
    @ObservationIgnored var onDraw: (CGFloat) -> Void = { _ in }

    func drawn(height: CGFloat) { onDraw(height) }
}

/// Hangs from its top edge below the icon, so it grows downwards with its content.
final class MenuBarPanel: NSPanel {
    /// As the system's menu bar windows have.
    static let cornerRadius = Corner.menuBarWindow
    let sizing = MenuBarSizing()
    var host: NSView?
    /// Top left corner, below the icon.
    var anchor: NSPoint = .zero
    var screenFrame: NSRect?

    init() {
        super.init(contentRect: NSRect(x: 0, y: 0, width: MenuBarContent.width, height: 300),
                   styleMask: [.borderless, .nonactivatingPanel], backing: .buffered, defer: true)
        isFloatingPanel = true
        level = .popUpMenu
        backgroundColor = .clear
        isOpaque = false
        hasShadow = true
        hidesOnDeactivate = false
        isReleasedWhenClosed = false
        collectionBehavior = [.moveToActiveSpace, .fullScreenAuxiliary, .transient]
        animationBehavior = .utilityWindow
        sizing.onDraw = { [weak self] height in self?.follow(height) }
    }

    // The quick text field needs the keyboard.
    override var canBecomeKey: Bool { true }

    /// The height the content was last drawn at, until the window has taken it over.
    private var pendingHeight: CGFloat?

    /// Before it shows. Should the content still be drawn at another height than its final one (reopened in
    /// the middle of an animation), the window starts from there.
    func fit() {
        guard let host else { return }
        host.layoutSubtreeIfNeeded()
        let final = host.fittingSize.height
        resize(to: pendingHeight ?? final)
        pendingHeight = nil
    }

    /// Comes in the middle of the window's layout, so the window takes it over right after that
    /// (`layoutIfNeeded`).
    private func follow(_ height: CGFloat) {
        guard height > 0 else { return }
        pendingHeight = height
        // For a height reported outside of the window's display cycle, or while it resized.
        RunLoop.main.perform(inModes: [.common]) { [weak self] in
            MainActor.assumeIsolated { self?.takePendingHeight() }
        }
    }

    /// Part of the display cycle: the size changed here reaches the screen in the same frame as the
    /// content. A turn of the run loop later it would lag one frame behind.
    override func layoutIfNeeded() {
        super.layoutIfNeeded()
        takePendingHeight()
    }

    private func takePendingHeight() {
        guard isVisible, let height = pendingHeight else { return }
        pendingHeight = nil
        resize(to: height)
    }

    private func resize(to height: CGFloat) {
        let height = min(height.rounded(), sizing.maxHeight.rounded(.down))
        guard height != frame.height else { return }
        setFrame(NSRect(x: 0, y: 0, width: MenuBarContent.width, height: height), display: isVisible)
    }

    /// Keeps the top edge at the anchor (AppKit keeps the bottom edge) and the window on the screen.
    override func setFrame(_ frameRect: NSRect, display flag: Bool) {
        var frame = frameRect
        frame.origin.y = anchor.y - frame.height
        frame.origin.x = anchor.x
        if let screen = screenFrame {
            frame.origin.x = min(max(frame.origin.x, screen.minX + 6), screen.maxX - frame.width - 6)
        }
        super.setFrame(frame, display: flag)
        // Once the content has drawn at the new size.
        DispatchQueue.main.async { [weak self] in self?.invalidateShadow() }
    }
}
