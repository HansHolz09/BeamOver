#if DEBUG
import AppKit

/// Launch arguments for screenshots and animation checks.
@MainActor
enum LaunchPreviews {
    static func runIfRequested(_ app: MacApp) {
        let defaults = UserDefaults.standard
        if defaults.bool(forKey: "showSettingsAtLaunch") {
            after(1) {
                app.openSettings?()
                NSApp.activate()
            }
        }
        if defaults.bool(forKey: "showMenuBarWindowAtLaunch") { after(1.5) { app.menuBar.open() } }
        if defaults.bool(forKey: "previewWiFiBannerAtLaunch") {
            after(3) { WiFiRestoreStatus.shared.reconnecting(to: "Preview") }
            after(8) { WiFiRestoreStatus.shared.clear() }
        }
        insertHistory(defaults.integer(forKey: "previewHistoryInsertsAtLaunch"), app.engine)
        if defaults.bool(forKey: "previewIncomingAtLaunch") { playIncoming(app.engine) }
        if defaults.bool(forKey: "previewOfferAtLaunch") { after(1.5) { showOffer(app.engine) } }
        DustPreview.runIfRequested(engine: app.engine)
        if defaults.bool(forKey: "showTextAtLaunch") { after(1.5) { showText(app.engine) } }
    }

    private static func after(_ seconds: Double, _ action: @escaping @MainActor () -> Void) {
        DispatchQueue.main.asyncAfter(deadline: .now() + seconds) { action() }
    }

    /// `-previewHistoryInsertsAtLaunch <n>`: a sample text every 4 s, removed again after the last.
    private static func insertHistory(_ count: Int, _ engine: BeamOverEngine) {
        guard count > 0 else { return }
        let ids = (1...count).map { _ in UUID().uuidString }
        for (index, id) in ids.enumerated() {
            after(6 + 4 * Double(index)) {
                engine.history.add(ReceivedItem(id: id, time: .now, from: "Preview", plain: "Preview entry \(index + 1)"))
            }
        }
        after(6 + 4 * Double(count)) {
            for item in engine.history.items where ids.contains(item.id) { engine.history.remove(item) }
        }
    }

    /// `-previewIncomingAtLaunch YES`: a sample incoming card runs through its phases.
    private static func playIncoming(_ engine: BeamOverEngine) {
        let total: Int64 = 40_000_000
        func show(_ state: TransferState?) {
            engine.incoming.removeAll { $0.sessionId == "preview" }
            if let state { engine.incoming.append(IncomingTransfer(sessionId: "preview", from: "Preview", title: "preview.bin", totalSize: total, state: state)) }
        }
        Task {
            try? await Task.sleep(for: .seconds(3))
            show(TransferState(phase: .ask, detail: "Preview"))
            try? await Task.sleep(for: .seconds(2))
            for step in 0...40 {
                show(.moving(total * Int64(step) / 40, total))
                try? await Task.sleep(for: .milliseconds(80))
            }
            show(TransferState(phase: .done, detail: "Preview done"))
            try? await Task.sleep(for: .seconds(5))
            show(nil)
        }
    }

    /// `-previewOfferAtLaunch YES`: a sample offer with all its choices (its answers do nothing).
    private static func showOffer(_ engine: BeamOverEngine) {
        engine.incoming.append(IncomingTransfer(sessionId: "preview-offer", from: "Pixel 9 Pro", title: "Holiday.jpg", totalSize: 4_200_000,
                                                state: TransferState(phase: .ask, detail: "Preview", check: PeerCheck(code: "123456")), offersOnce: true, canBlock: true))
    }

    /// `-showTextAtLaunch YES`: the dialog of a received text.
    private static func showText(_ engine: BeamOverEngine) {
        engine.arrivedText = ReceivedItem(id: UUID().uuidString, time: .now, from: "Pixel 9 Pro",
                                          plain: "Hello from BeamOver!\nThis sample text shows the dialog of a received text.",
                                          html: "<p><b>Hello from BeamOver!</b><br>This sample text shows the dialog of a received text.</p>")
    }
}
#endif
