import Foundation
#if os(iOS)
import UIKit
#else
import AppKit
#endif

/// "Copy Received Items": every received text or file goes to the clipboard once it is saved, also in the background, except
/// strangers' texts over the limit (`TextAlerts`).
@MainActor
enum AutoCopy {
    static let key = "autoCopyReceived"
    static var isOn: Bool { UserDefaults.standard.bool(forKey: key) }

    static func copy(_ item: ReceivedItem) {
        if let plain = item.plain {
            RichTextBridge.copy(plain: plain, html: item.html)
            return
        }
        let urls = item.files.map(\.url).filter { FileManager.default.fileExists(atPath: $0.path) }
        guard !urls.isEmpty else { return }
        #if os(iOS)
        UIPasteboard.general.setItemProviders(urls.compactMap { NSItemProvider(contentsOf: $0) }, localOnly: false, expirationDate: nil)
        #else
        let board = NSPasteboard.general
        board.clearContents()
        board.writeObjects(urls as [NSURL])
        #endif
    }
}
