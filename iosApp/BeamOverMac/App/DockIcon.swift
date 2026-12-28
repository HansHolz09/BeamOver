import AppKit

@MainActor
enum DockIcon {
    static func update(menuBar: Bool) {
        let windowOpen = NSApp.windows.contains(where: isAppWindow)
        let policy: NSApplication.ActivationPolicy = menuBar && !windowOpen ? .accessory : .regular
        guard NSApp.activationPolicy() != policy else { return }
        NSApp.setActivationPolicy(policy)
        // Coming back from .accessory, the app is not frontmost by itself.
        if policy == .regular { NSApp.activate() }
    }

    /// Not the menu bar's panel or the floating offer panel.
    static func isAppWindow(_ window: NSWindow) -> Bool {
        (window.isVisible || window.isMiniaturized) && window.styleMask.contains(.titled) && !(window is NSPanel)
    }
}
