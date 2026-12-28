import AppKit

/// NSServices in Config/BeamOverMac-Info.plist.
@MainActor
final class ServicesProvider: NSObject {
    private let app: MacApp

    init(app: MacApp) {
        self.app = app
    }

    @objc func sendWithBeamOver(_ pasteboard: NSPasteboard, userData: String?, error: AutoreleasingUnsafeMutablePointer<NSString?>) {
        app.composer.take(from: pasteboard)
        app.showMainWindow()
    }
}
