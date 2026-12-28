import AppKit
import ServiceManagement

/// macOS may hold a new login item until the user allows it in System Settings; the settings then say so.
@MainActor
@Observable
final class LoginItem {
    private(set) var status = SMAppService.mainApp.status

    var isOn: Bool { status == .enabled || status == .requiresApproval }
    var needsApproval: Bool { status == .requiresApproval }

    func set(_ on: Bool) {
        do {
            if on {
                try SMAppService.mainApp.register()
            } else {
                try SMAppService.mainApp.unregister()
            }
        } catch {
            beamOverLog.error("Login item: \(on ? "register" : "unregister", privacy: .public) failed: \(error.localizedDescription, privacy: .public)")
        }
        refresh()
    }

    func refresh() {
        let current = SMAppService.mainApp.status
        if current != status { status = current }
    }

    func openSystemSettings() {
        SMAppService.openSystemSettingsLoginItems()
    }

    /// macOS marks the launch event of login items, readable only while the app finishes launching.
    /// `-launchedAtLogin YES` does the same, to try the quiet start without logging out.
    static var launchedNow: Bool {
        if UserDefaults.standard.bool(forKey: "launchedAtLogin") { return true }
        guard let event = NSAppleEventManager.shared().currentAppleEvent, event.eventID == kAEOpenApplication else { return false }
        return event.paramDescriptor(forKeyword: keyAEPropData)?.enumCodeValue == keyAELaunchedAsLogInItem
    }
}
