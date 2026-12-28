import AppKit

/// Observed with KVO on `NSWorkspace.runningApplications`: LocalSend 1.18 is an agent app (`LSUIElement`), and
/// NSWorkspace posts no launch or terminate notifications for those. The change arrives about a second before
/// LocalSend binds port 53317, so BeamOver's listener is gone by then. Both receiving would list this Mac twice
/// on other devices.
@MainActor
@Observable
final class OfficialLocalSend {

    private(set) var installed = false
    private(set) var running = false

    @ObservationIgnored var onRoleChange: (LocalSendRole) -> Void = { _ in }

    var role: LocalSendRole { running ? .sendOnly : .peer }

    @ObservationIgnored private var observers: [NSObjectProtocol] = []
    @ObservationIgnored private var runningObservation: NSKeyValueObservation?

    init() {
        runningObservation = NSWorkspace.shared.observe(\.runningApplications, options: [.new]) { [weak self] _, _ in
            // KVO may call on any thread.
            DispatchQueue.main.async { MainActor.assumeIsolated { self?.refresh() } }
        }
        let center = NSWorkspace.shared.notificationCenter
        for name in [NSWorkspace.didLaunchApplicationNotification, NSWorkspace.didTerminateApplicationNotification] {
            observers.append(center.addObserver(forName: name, object: nil, queue: .main) { [weak self] notification in
                let app = notification.userInfo?[NSWorkspace.applicationUserInfoKey] as? NSRunningApplication
                guard let app, app.bundleIdentifier == OfficialLocalSendApp.bundleId else { return }
                // A terminating app may still be listed for a moment.
                let gone = notification.name == NSWorkspace.didTerminateApplicationNotification ? app.processIdentifier : nil
                MainActor.assumeIsolated { self?.refresh(ignoring: gone) }
            })
        }
        refresh()
    }

    private func refresh(ignoring gone: pid_t? = nil) {
        installed = NSWorkspace.shared.urlForApplication(withBundleIdentifier: OfficialLocalSendApp.bundleId) != nil
        let wasRunning = running
        running = NSRunningApplication.runningApplications(withBundleIdentifier: OfficialLocalSendApp.bundleId)
            .contains { !$0.isTerminated && $0.processIdentifier != gone }
        if running != wasRunning { onRoleChange(role) }
    }
}
