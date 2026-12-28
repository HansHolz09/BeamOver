import AppKit
import SwiftUI

@MainActor
@Observable
final class MacApp {
    let engine: BeamOverEngine
    let composer = Composer()
    let officialLocalSend: OfficialLocalSend
    let loginItem = LoginItem()
    let readiness = Readiness()
    let notifier: Notifier
    @ObservationIgnored let incoming: IncomingPresenter
    /// Set while the app finishes launching.
    @ObservationIgnored var launchedAtLogin = false
    /// Handed over by the first scene that appears (see `providesOpenWindow`), for code outside SwiftUI.
    @ObservationIgnored var openWindow: OpenWindowAction?
    @ObservationIgnored var openSettings: OpenSettingsAction?
    @ObservationIgnored private(set) var menuBar: MenuBarController!
    @ObservationIgnored let delegatedShare: DelegatedShare
    /// Only to send for the share extension: no window, no Dock icon, and BeamOver quits once that is done,
    /// unless it lives in the menu bar or the user opened a window meanwhile.
    private(set) var startedForShare: Bool

    /// On, closing the window keeps BeamOver receiving, and the Dock icon goes away while no window is
    /// open.
    var showsInMenuBar: Bool {
        didSet {
            UserDefaults.standard.set(showsInMenuBar, forKey: Self.menuBarKey)
            menuBar?.isInserted = showsInMenuBar
            DockIcon.update(menuBar: showsInMenuBar)
        }
    }

    private static let menuBarKey = "showInMenuBar"

    init() {
        let engine = BeamOverEngine()
        let official = OfficialLocalSend()
        self.engine = engine
        officialLocalSend = official
        delegatedShare = DelegatedShare(engine: engine)
        startedForShare = DelegatedShare.isPending
        let incoming = IncomingPresenter(engine: engine)
        self.incoming = incoming
        notifier = Notifier(engine: engine, presenter: incoming)
        // On from the first launch; after that the user's own choice counts.
        let defaults = UserDefaults.standard
        if defaults.object(forKey: Self.menuBarKey) == nil {
            defaults.set(true, forKey: Self.menuBarKey)
        }
        showsInMenuBar = defaults.bool(forKey: Self.menuBarKey)
        engine.localSend.role = official.role
        official.onRoleChange = { role in engine.localSend.role = role }
        notifier.showMainWindow = { [unowned self] in showMainWindow() }
        OpenBeamOverIntent.show = { [unowned self] in showMainWindow() }
        menuBar = MenuBarController(app: self)
        // What was looked for while macOS asked for Local Network access was refused.
        readiness.onLocalNetworkAllowed = { Task { await engine.refreshDevices() } }
        followTransfers()
        delegatedShare.onFinish = { [unowned self] in quitIfOnlyStartedForShare() }
    }

    private func followTransfers() {
        let active = withObservationTracking { engine.isTransferring } onChange: { [weak self] in
            Task { @MainActor in self?.followTransfers() }
        }
        readiness.transferring(active)
    }

    var startsQuietly: Bool { launchedAtLogin && showsInMenuBar || startedForShare }

    var staysWithoutWindow: Bool { showsInMenuBar || startedForShare }

    func windowOpened() {
        startedForShare = false
    }

    /// Waits until nothing runs any more and the Wi-Fi is back on the user's network.
    private func quitIfOnlyStartedForShare() {
        guard startedForShare, !showsInMenuBar else { return }
        Task { @MainActor in
            let deadline = Date().addingTimeInterval(15 * 60)
            while Date() < deadline {
                try? await Task.sleep(for: .seconds(2))
                guard startedForShare else { return }
                if !delegatedShare.isRunning, !engine.isBusy, !engine.isTransferring, !HotspotJoiner.isBusy,
                   WiFiRestoreStatus.shared.phase == .idle { break }
            }
            guard startedForShare, !delegatedShare.isRunning else { return }
            beamOverLog.info("Share hand-over done, quitting the BeamOver that was started for it")
            NSApp.terminate(nil)
        }
    }

    /// Unlike on iOS, nothing suspends BeamOver: it receives until it quits. Bluetooth only scans while a
    /// device list is on screen or something waits for a device (`BeamOverEngine.beginSearching`).
    func start() {
        menuBar.isInserted = showsInMenuBar
        engine.ble.activate(scanning: .onDemand)
        engine.lan.setAdvertising(true)
        ShareDelegation.publish(canJoin: HotspotJoiner.canJoin, needsLocation: HotspotJoiner.needsLocation)
        LocalNetworkPermission.requestIfNeeded()
        engine.localSend.becameActive()
        incoming.start()
        notifier.refresh()
    }

    func showMainWindow() {
        if let openWindow {
            openWindow(id: MainWindow.id)
        } else {
            // No scene has appeared yet (a quiet start at login): the Window menu's entry opens it
            // the same way.
            let entry = NSApp.windowsMenu?.items.first { $0.title == "BeamOver" && $0.action != nil }
            if let entry, let menu = entry.menu { menu.performActionForItem(at: menu.index(of: entry)) }
        }
        NSApp.activate()
    }

    /// The settings window picks it up and clears it.
    var requestedSettingsPage: MacSettingsView.Page?

    func showSettings(page: MacSettingsView.Page? = nil) {
        if let page { requestedSettingsPage = page }
        if let openSettings {
            openSettings()
        } else {
            NSApp.sendAction(Selector(("showSettingsWindow:")), to: nil, from: nil)
        }
        NSApp.activate()
    }

    func compose(files urls: [URL]) {
        composer.add(urls)
        showMainWindow()
    }

    func importShared() {
        engine.importSharedContent()
        guard let shared = engine.shared else { return }
        engine.shared = nil
        switch shared {
        case .text(let text): composer.setText(text)
        case .files(let files): composer.add(files)
        }
        showMainWindow()
    }
}

extension View {
    func providesOpenWindow(to app: MacApp) -> some View {
        modifier(OpenWindowProvider(app: app))
    }
}

private struct OpenWindowProvider: ViewModifier {
    let app: MacApp
    @Environment(\.openWindow) private var openWindow
    @Environment(\.openSettings) private var openSettings

    func body(content: Content) -> some View {
        content.onAppear {
            app.openWindow = openWindow
            app.openSettings = openSettings
        }
    }
}
