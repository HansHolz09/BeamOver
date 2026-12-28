import AppKit

@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate {
    let app = MacApp()
    private var observers: [NSObjectProtocol] = []
    private lazy var services = ServicesProvider(app: app)

    func applicationWillFinishLaunching(_ notification: Notification) {
        // The launch event, which tells a login item's launch apart, is only readable now.
        app.launchedAtLogin = LoginItem.launchedNow
        NSApp.servicesProvider = services
    }

    func applicationDidFinishLaunching(_ notification: Notification) {
        #if DEBUG
        QuarantineProbe.runIfRequested()
        #endif
        app.start()
        // Joining a peer's network needs Location access (Wi-Fi names); asked here rather than in the
        // middle of a transfer.
        if HotspotJoiner.canJoinWithoutLocation { WiFiLocation.shared.requestOnce() }
        #if DEBUG
        TestSend.runIfRequested(engine: app.engine)
        #endif
        if app.startsQuietly {
            // SwiftUI builds its scenes before the launch event can be read, so the window it
            // presents (or restores) is closed again.
            for window in NSApp.windows where window.identifier?.rawValue.hasPrefix(MainWindow.id) == true { window.close() }
        }
        // Windows open and close without telling the app delegate; this drives the Dock icon and the
        // floating panel.
        let center = NotificationCenter.default
        for name in [NSWindow.didBecomeKeyNotification, NSWindow.willCloseNotification] {
            observers.append(center.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in
                // After the close has gone through, so the closing window no longer counts.
                DispatchQueue.main.async {
                    MainActor.assumeIsolated { self?.windowsChanged() }
                }
            })
        }
        #if DEBUG
        LaunchPreviews.runIfRequested(app)
        #endif
        // Without a window to close, nothing else takes the Dock icon away from a quiet start.
        if app.startsQuietly { windowsChanged() }
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
        !app.staysWithoutWindow
    }

    func applicationWillTerminate(_ notification: Notification) {
        app.notifier.removeOffers()
    }

    func application(_ application: NSApplication, open urls: [URL]) {
        let beamOver = urls.filter { $0.scheme == "beamover" }
        if let id = beamOver.lazy.compactMap(ShareDelegation.id(in:)).first {
            app.delegatedShare.handle(id: id)
        } else if !beamOver.isEmpty {
            app.importShared()
        }
        let files = urls.filter(\.isFileURL)
        if !files.isEmpty { app.compose(files: files) }
    }

    func applicationDidBecomeActive(_ notification: Notification) {
        app.incoming.windowsChanged()
        // Either may have been changed in System Settings meanwhile.
        app.notifier.refresh()
        app.loginItem.refresh()
    }

    func applicationDidResignActive(_ notification: Notification) {
        app.incoming.windowsChanged()
    }

    private func windowsChanged() {
        if NSApp.windows.contains(where: DockIcon.isAppWindow) { app.windowOpened() }
        DockIcon.update(menuBar: app.staysWithoutWindow)
        app.incoming.windowsChanged()
    }
}
