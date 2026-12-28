#if DEBUG && os(iOS)
import UIKit
import BeamOverCore

/// `-previewUi <states>` (debug builds; docs/TECHNICAL.md › Diagnostics): sample content where no other device
/// is around. A comma-separated list of `devices`, `ask`, `progress`, `history`, `file`, `files`, `text`, `airdrop`
/// and `draft`.
@MainActor
enum PreviewUi {
    private static let states = Set((UserDefaults.standard.string(forKey: "previewUi") ?? "").split(separator: ",").map(String.init))

    static func shows(_ state: String) -> Bool { states.contains(state) }

    /// In place of the real ones, so a tap sends nothing to anybody.
    static let peers: [NearbyPeer]? = !shows("devices") ? nil : [
        ("Pixel 9 Pro", Platform.android, DeviceKind.phone), ("Annas iPad", .ios, .tablet), ("MacBook Air", .ios, .computer),
        ("Galaxy Tab", .android, .tablet), ("iPhone von Ben", .ios, .phone), ("Pixel Tablet", .android, .tablet),
    ].enumerated().map { NearbyPeer(id: "preview-\($0.offset)", name: $0.element.0, platform: $0.element.1, kind: $0.element.2, lastSeen: .now) }

    static let draft = "Sample draft: the train leaves at 9:40 from platform 7."

    private static var samplePicture: Data {
        let size = CGSize(width: 300, height: 200)
        return UIGraphicsImageRenderer(size: size).pngData { context in
            UIColor.systemTeal.setFill()
            context.fill(CGRect(origin: .zero, size: size))
        }
    }

    private static let longText = Array(repeating: "Sample text: we meet at the station at half past nine, the tickets are in the shared folder.", count: 14)
        .joined(separator: " ")

    /// Entries are stored like real ones, under fixed ids, so a second launch adds none.
    static func runIfRequested(engine: BeamOverEngine) {
        if shows("history") {
            let now = Date.now
            for index in (1...6).reversed() {
                engine.history.add(ReceivedItem(id: "preview-entry-\(index)", time: now.addingTimeInterval(Double(-900 * index)),
                                                from: index % 2 == 0 ? "Pixel 9 Pro" : "MacBook Air",
                                                plain: index % 3 == 1 ? longText : "Sample entry \(index): a short received text."))
            }
        }
        if shows("file") {
            let file = ReceivedFile(name: "Sample notes.txt", size: 11, mime: "text/plain", path: "Sample notes.txt")
            try? Data("Sample file".utf8).write(to: file.url)
            engine.history.add(ReceivedItem(id: "preview-file", time: .now, from: "MacBook Air", files: [file]))
        }
        if shows("files") {
            let files = [("Sample picture.png", "image/png", samplePicture), ("Sample list.txt", "text/plain", Data("Bread, milk".utf8)),
                         ("Sample table.csv", "text/csv", Data("a,b\n1,2".utf8))].map { name, mime, data in
                let file = ReceivedFile(name: name, size: Int64(data.count), mime: mime, path: name)
                try? data.write(to: file.url)
                return file
            }
            engine.history.add(ReceivedItem(id: "preview-files", time: .now, from: "Pixel 9 Pro", files: files))
            engine.history.add(ReceivedItem(id: "preview-formatted", time: .now, from: "Annas iPad", plain: "Sample with bold words and a link",
                                            html: "Sample with <b>bold</b> words and a <a href=\"https://example.com\">link</a>"))
        }
        if shows("ask") {
            engine.incoming.append(IncomingTransfer(sessionId: "preview-ask", from: "Pixel 9 Pro", title: "holiday.zip", totalSize: 48_000_000,
                                                    state: TransferState(phase: .ask, detail: "", check: PeerCheck(code: "123456")), offersOnce: true, canBlock: true))
        }
        if shows("progress") {
            engine.incoming.append(IncomingTransfer(sessionId: "preview-progress", from: "MacBook Air", title: "slides.key", totalSize: 90_000_000,
                                                    state: .moving(38_000_000, 90_000_000)))
        }
        if shows("text") { engine.arrivedText = ReceivedItem(id: "preview-text", time: .now, from: "Pixel 9 Pro", plain: longText) }
        if shows("airdrop") {
            let url = FileManager.default.temporaryDirectory.appendingPathComponent("holiday.zip")
            try? Data(count: 2_000_000).write(to: url)
            engine.airDropHint = AirDropHint(peerName: "Annas iPad", reason: "Annas iPad isn't on your Wi-Fi.", triedDirect: true,
                                             files: [OutgoingFile(url: url)].compactMap(\.self))
        }
    }
}
#endif
