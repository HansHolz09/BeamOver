import AppKit
import SwiftUI

final class ShareViewController: NSViewController {
    private let model = ShareModel()

    /// The share menu sizes its remote window from the view's frame and `preferredContentSize` before
    /// SwiftUI has laid out anything; without this the sheet opened with no size and nothing appeared.
    static let sheetSize = NSSize(width: 420, height: 560)

    override func loadView() {
        let host = NSHostingView(rootView: ShareView(model: model))
        host.frame = NSRect(origin: .zero, size: Self.sheetSize)
        host.autoresizingMask = [.width, .height]
        view = host
        preferredContentSize = Self.sheetSize
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        model.onFinish = { [weak self] outcome in self?.finish(outcome) }
        let items = extensionContext?.inputItems as? [NSExtensionItem] ?? []
        Task { await model.load(items) }
    }

    private func finish(_ outcome: ShareModel.Outcome) {
        switch outcome {
        case .sent:
            extensionContext?.completeRequest(returningItems: nil)
        case .cancelled:
            extensionContext?.cancelRequest(withError: CocoaError(.userCancelled))
        case .openApp:
            openApp()
            extensionContext?.completeRequest(returningItems: nil)
        case .airDrop(let urls):
            sendWithAirDrop(urls)
        }
    }

    private func openApp() {
        NSWorkspace.shared.open([ShareInbox.openURL], withApplicationAt: Bundle.containingApp, configuration: NSWorkspace.OpenConfiguration())
    }

    private func sendWithAirDrop(_ urls: [URL]) {
        guard let service = NSSharingService(named: .sendViaAirDrop), service.canPerform(withItems: urls) else { return }
        service.delegate = self
        service.perform(withItems: urls)
    }
}

extension ShareViewController: NSSharingServiceDelegate {
    func sharingService(_ sharingService: NSSharingService, didShareItems items: [Any]) {
        model.airDropSent()
    }

    func sharingService(_ sharingService: NSSharingService, didFailToShareItems items: [Any], error: any Error) {
        // Cancelled in AirDrop's window: back to the sheet.
        beamOverLog.info("Share: AirDrop ended without sending: \(error.localizedDescription, privacy: .public)")
    }
}
