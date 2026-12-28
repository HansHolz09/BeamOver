import SwiftUI
import UniformTypeIdentifiers

enum ShareContent {
    case text(attributed: AttributedString, plain: String, html: String?)
    case files([OutgoingFile])
}

/// A file that can be read where it is gets sent from there; only a short-lived copy from the system is kept in
/// the sheet's folder.
enum ShareCollector {
    static func collect(_ items: [NSExtensionItem], into folder: ShareInbox.Folder) async -> ShareContent? {
        let providers = items.flatMap { $0.attachments ?? [] }
        var files: [OutgoingFile] = []
        var unreadable: [OutgoingFile] = []
        var onlyFolders = true
        var text = AttributedString()

        func add(_ piece: AttributedString) {
            guard !piece.characters.isEmpty else { return }
            if !text.characters.isEmpty { text.append(AttributedString("\n")) }
            text.append(piece)
        }

        for provider in providers where !Task.isCancelled {
            var failed: OutgoingFile?
            if ProviderFiles.isFile(provider) {
                do {
                    files.append(try await ProviderFiles.file(from: provider, into: folder.files))
                    continue
                } catch {
                    beamOverLog.error("Share: no file from \(provider.registeredTypeIdentifiers.joined(separator: ", "), privacy: .public): \(String(describing: error), privacy: .public)")
                    let known = error as? ProviderFiles.Unreadable
                    failed = .failed(known?.name ?? provider.suggestedName ?? L10n.fileFallbackName)
                    if known?.isFolder != true { onlyFolders = false }
                }
            }
            // Also for a "file" that could not be read but still offers a text flavor.
            if let piece = await RichTextBridge.text(from: provider) { add(piece) } else if let failed { unreadable.append(failed) }
        }
        // Some apps put a text selection only into the item's content text, with no attachment.
        if files.isEmpty && text.characters.isEmpty {
            for item in items {
                if let content = item.attributedContentText, let piece = RichTextBridge.plausible(RichTextBridge.normalize(content)) { add(piece) }
            }
        }

        // Files win over a caption or link that came along. One of several that cannot be read is
        // listed too, so it is not missed.
        if !files.isEmpty { return .files(files + unreadable) }
        let plain = RichTextBridge.plain(text).trimmingCharacters(in: .whitespacesAndNewlines)
        // Nothing but folders is content BeamOver cannot send; a file it cannot read gets its reason.
        guard !plain.isEmpty else { return unreadable.isEmpty || onlyFolders ? nil : .files(unreadable) }
        return .text(attributed: text, plain: plain, html: RichTextBridge.html(text, context: EnvironmentValues().fontResolutionContext))
    }

    /// Copies, as the app moves the files away and the sheet must still be able to send elsewhere if the
    /// app's send fails.
    static func handOver(_ content: ShareContent, target: String?, delegation: String? = nil) async throws -> ShareInbox.Folder {
        let folder = try ShareInbox.makeFolder()
        do {
            var payload = ShareInbox.Payload()
            switch content {
            case .text(_, let plain, let html):
                payload.text = plain
                payload.html = html
            case .files(let files):
                for file in files {
                    let file = try await file.loaded()
                    let name = try await offMain {
                        // Tells a missing file or permission apart, and downloads it if
                        // it must.
                        try OpenedFile.check(file, download: true)
                        return try ProviderFiles.place(file.url, name: file.name, into: folder.files).lastPathComponent
                    }
                    payload.files.append(name)
                }
            }
            try Task.checkCancellation()
            payload.target = target
            payload.delegation = delegation
            payload.created = Date()
            try folder.write(payload)
            return folder
        } catch {
            folder.remove()
            throw error
        }
    }
}
