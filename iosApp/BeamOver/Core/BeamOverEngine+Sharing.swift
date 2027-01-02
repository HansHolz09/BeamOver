import SwiftUI

extension BeamOverEngine {
    func importSharedContent() {
        ShareInbox.removeLeftovers()
        guard let (payload, folder) = ShareInbox.take() else { return }
        let files = Self.adopt(payload.files, from: folder)
        let rich = payload.html.map(RichTextBridge.attributed(html:)).flatMap { $0.characters.isEmpty ? nil : $0 }
        if !files.isEmpty {
            shared = .files(files)
        } else if let rich {
            shared = .text(rich)
        } else if let text = payload.text, !text.isEmpty {
            shared = .text(AttributedString(text))
        } else {
            return
        }
        sharedVersion += 1
        if let target = payload.target { sendShared(to: target, files: files, plain: payload.text, html: payload.html) }
    }

    /// The share sheet picked the device but the route needs the app (joining the receiver's Wi-Fi). Sends once it shows up;
    /// the composer keeps the content for another try.
    private func sendShared(to key: String, files: [OutgoingFile], plain: String?, html: String?) {
        shareTarget?.cancel()
        shareTarget = Task {
            beginSearching()
            defer { endSearching() }
            let deadline = Date().addingTimeInterval(20)
            while !Task.isCancelled, Date() < deadline {
                if let peer = peers.first(where: { $0.id == key }) {
                    if !files.isEmpty {
                        sendFiles(to: peer, files: files)
                    } else if let plain, !plain.isEmpty {
                        sendText(to: peer, plain: plain, html: html)
                    }
                    return
                }
                try? await Task.sleep(for: .milliseconds(250))
            }
        }
    }

    /// Moves the files out of the App Group inbox into a folder that lives as long as the composer or a send has one of them.
    static func adopt(_ names: [String], from folder: ShareInbox.Folder) -> [OutgoingFile] {
        defer { folder.remove() }
        guard !names.isEmpty else { return [] }
        guard let (lease, target) = try? FileLease.temporaryFolder() else {
            beamOverLog.error("Share: no temporary folder for \(names.count) file(s)")
            return names.map(OutgoingFile.failed)
        }
        return names.map { name in
            guard !name.contains("/"), ![".", ".."].contains(name) else { return .failed(name) }
            let source = folder.files.appendingPathComponent(name)
            let destination = target.appendingPathComponent(name)
            do {
                // A file that can't be moved (locked, say) can still be copied.
                do { try FileManager.default.moveItem(at: source, to: destination) } catch { try FileManager.default.copyItem(at: source, to: destination) }
            } catch {
                beamOverLog.error("Share: taking over \(name, privacy: .public) failed: \(String(describing: error), privacy: .public)")
                return .failed(name)
            }
            return OutgoingFile(url: destination, lease: lease) ?? .failed(name)
        }
    }
}
