import AppKit
import SwiftUI

/// Not SwiftUI's `MenuBarExtra`: its window closes as soon as the mouse goes down anywhere else, so a file
/// could never be dragged into it from the Finder.
@MainActor
final class MenuBarController: NSObject, NSWindowDelegate, NSDraggingDestination {
    private let app: MacApp
    let draft = MenuBarDraft()
    private var item: NSStatusItem?
    private lazy var panel = makePanel()
    private var monitors: [Any] = []
    private var observers: [NSObjectProtocol] = []
    /// A mouse press outside the window since it opened, and whether it turned into a drag.
    private var outsidePress = false
    private var outsideDrag = false

    init(app: MacApp) {
        self.app = app
        super.init()
    }

    var isInserted: Bool {
        get { item != nil }
        set {
            guard newValue != isInserted else { return }
            if newValue { insert() } else { remove() }
        }
    }

    var isOpen: Bool { panel.isVisible }

    private func insert() {
        let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        item.behavior = []
        if let button = item.button {
            button.image = Self.glyph
            button.setAccessibilityLabel("BeamOver")
            button.target = self
            button.action = #selector(iconClicked)
            // Opens on the press, like the system's menu bar items.
            button.sendAction(on: [.leftMouseDown, .rightMouseDown])
            // The icon's window forwards a drag to its delegate.
            button.window?.registerForDraggedTypes([.fileURL, .URL, .string, .html, .rtf, .rtfd])
            button.window?.delegate = self
        }
        self.item = item
    }

    private func remove() {
        close()
        if let item { NSStatusBar.system.removeStatusItem(item) }
        item = nil
    }

    private static var glyph: NSImage? {
        guard let image = NSImage(resource: .menuBarGlyph).copy() as? NSImage else { return nil }
        image.isTemplate = true
        return image
    }

    @objc private func iconClicked() {
        if isOpen { close() } else { open() }
    }

    func open() {
        guard let button = item?.button, let iconWindow = button.window, !isOpen else { return }
        let icon = iconWindow.convertToScreen(button.convert(button.bounds, to: nil))
        let screen = (iconWindow.screen ?? NSScreen.main)?.visibleFrame
        // A small gap below the menu bar, as the system's own menu bar windows have.
        panel.anchor = NSPoint(x: icon.minX, y: min(icon.minY, screen?.maxY ?? icon.minY) - 5)
        panel.screenFrame = screen
        panel.sizing.maxHeight = screen.map { panel.anchor.y - $0.minY - 6 } ?? .infinity
        // Opening the panel does not bring BeamOver to the front, so nothing else reads it again.
        app.readiness.refresh()
        panel.fit()
        panel.makeKeyAndOrderFront(nil)
        // The shadow follows the glass's rounded outline only once it has drawn.
        DispatchQueue.main.async { [panel] in panel.invalidateShadow() }
        // From the next turn of the run loop on, so nothing that led up to the opening animates.
        DispatchQueue.main.async { [panel] in panel.sizing.isOpen = panel.isVisible }
        button.highlight(true)
        app.engine.beginSearching()
        outsidePress = false
        outsideDrag = false
        startMonitoring()
    }

    func close() {
        guard isOpen else { return }
        stopMonitoring()
        panel.orderOut(nil)
        panel.sizing.isOpen = false
        item?.button?.highlight(false)
        app.engine.endSearching()
    }

    private func makePanel() -> MenuBarPanel {
        let panel = MenuBarPanel()
        let root = MenuBarContent(draft: draft, sizing: panel.sizing, close: { [weak self] in self?.close() })
            .environment(app.engine)
            .environment(app)
            .providesOpenWindow(to: app)
        let host = NSHostingView(rootView: root)
        // Only `MenuBarPanel` sizes the window.
        host.sizingOptions = [.intrinsicContentSize]
        panel.host = host
        let surface = Self.surface(around: host)
        panel.contentView = surface
        return panel
    }

    private static func surface(around host: NSView) -> NSView {
        if #available(macOS 26.0, *) {
            let glass = NSGlassEffectView()
            glass.cornerRadius = MenuBarPanel.cornerRadius
            glass.contentView = host
            glass.wantsLayer = true
            glass.layer?.cornerRadius = MenuBarPanel.cornerRadius
            glass.layer?.cornerCurve = .continuous
            glass.layer?.masksToBounds = true
            return glass
        }
        // The material of the system's own menu bar windows then.
        let material = NSVisualEffectView()
        material.material = .popover
        material.state = .active
        // Unlike a layer's corners it also shapes the window's shadow and edge.
        material.maskImage = .rounded(MenuBarPanel.cornerRadius)
        host.frame = material.bounds
        host.autoresizingMask = [.width, .height]
        material.addSubview(host)
        return material
    }

    /// A plain click outside closes the window; a press that becomes a drag keeps it open, so the file can
    /// be dropped into it.
    private func startMonitoring() {
        stopMonitoring()
        if let monitor = NSEvent.addGlobalMonitorForEvents(matching: [.leftMouseDown, .rightMouseDown, .otherMouseDown, .leftMouseDragged, .leftMouseUp, .rightMouseUp], handler: { [weak self] event in
            MainActor.assumeIsolated { self?.outside(event) }
        }) {
            monitors.append(monitor)
        }
        if let monitor = NSEvent.addLocalMonitorForEvents(matching: [.keyDown], handler: { [weak self] event in
            guard event.keyCode == 53 else { return event }  // Escape
            let window = event.windowNumber
            let closed = MainActor.assumeIsolated { self?.closeOnEscape(in: window) ?? false }
            return closed ? nil : event
        }) {
            monitors.append(monitor)
        }
        let center = NSWorkspace.shared.notificationCenter
        observers.append(center.addObserver(forName: NSWorkspace.didActivateApplicationNotification, object: nil, queue: .main) { [weak self] _ in
            // Clicking another app's window activates it while the button is still down: that press
            // decides; without one, the switch came from the keyboard.
            MainActor.assumeIsolated {
                if NSEvent.pressedMouseButtons == 0 { self?.close() }
            }
        })
    }

    private func closeOnEscape(in window: Int) -> Bool {
        guard window == panel.windowNumber else { return false }
        close()
        return true
    }

    private func stopMonitoring() {
        monitors.forEach(NSEvent.removeMonitor)
        monitors = []
        observers.forEach(NSWorkspace.shared.notificationCenter.removeObserver)
        observers = []
    }

    private func outside(_ event: NSEvent) {
        switch event.type {
        case .leftMouseDown, .rightMouseDown, .otherMouseDown:
            outsidePress = true
            outsideDrag = false
            if event.type != .leftMouseDown { close() }
        case .leftMouseDragged:
            if outsidePress { outsideDrag = true }
        case .leftMouseUp:
            if outsidePress && !outsideDrag { close() }
            outsidePress = false
        default:
            break
        }
    }

    func draggingEntered(_ sender: NSDraggingInfo) -> NSDragOperation {
        open()
        return .copy
    }

    func draggingUpdated(_ sender: NSDraggingInfo) -> NSDragOperation { .copy }

    func prepareForDragOperation(_ sender: NSDraggingInfo) -> Bool { true }

    func performDragOperation(_ sender: NSDraggingInfo) -> Bool {
        let drop = DropContent(sender.draggingPasteboard)
        guard !drop.files.isEmpty || drop.text != nil || drop.folders > 0 else { return false }
        draft.take(drop)
        draft.hint = drop.folderNotice
        open()
        return true
    }
}

private extension NSImage {
    /// A filled rectangle that stretches between its corners.
    static func rounded(_ radius: CGFloat) -> NSImage {
        let side = 2 * radius + 1
        let image = NSImage(size: NSSize(width: side, height: side), flipped: false) { rect in
            NSBezierPath(roundedRect: rect, xRadius: radius, yRadius: radius).fill()
            return true
        }
        image.capInsets = NSEdgeInsets(top: radius, left: radius, bottom: radius, right: radius)
        image.resizingMode = .stretch
        return image
    }
}
