import SwiftUI
import UniformTypeIdentifiers

struct DropContent {
    var files: [OutgoingFile] = []
    var text: AttributedString?
    var folders = 0

    var folderNotice: String? { L10n.folders(folders, besideFiles: !files.isEmpty) }

    /// Several texts or links become one, each on its own line.
    private mutating func add(_ new: AttributedString) {
        text = text.map { $0 + AttributedString("\n") + new } ?? new
    }

    #if os(macOS)
    static let types: [UTType] = [.fileURL, .html, .rtf, .flatRTFD, .plainText, .url]

    /// Files asked for first: a text file comes as its text when text is asked for too.
    static func providers(in info: DropInfo) -> [NSItemProvider] {
        // macOS 14 also returns an empty provider for what has no file.
        let files = info.itemProviders(for: [.fileURL]).filter { $0.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier) }
        return files.isEmpty ? info.itemProviders(for: types) : files
    }

    /// Files win: a drag from the Finder also carries the names as text.
    static func load(_ providers: [NSItemProvider]) async -> DropContent {
        var urls: [URL] = []
        for provider in providers where provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier) {
            if let url = await fileURL(provider) { urls.append(url) }
        }
        if !urls.isEmpty {
            let (files, folders) = OutgoingFile.files(at: urls)
            return DropContent(files: files, folders: folders)
        }
        var drop = DropContent()
        for provider in providers {
            if let text = await RichTextBridge.text(from: provider) { drop.add(text) }
        }
        return drop
    }

    private static func fileURL(_ provider: NSItemProvider) async -> URL? {
        await withCheckedContinuation { continuation in
            _ = provider.loadObject(ofClass: URL.self) { url, _ in continuation.resume(returning: url) }
        }
    }

    @MainActor
    static func load(_ providers: [NSItemProvider], then take: @escaping @MainActor (DropContent) -> Void) {
        Task { take(await load(providers)) }
    }
    #else
    /// Everything: iOS apps offer a photo or a document as its contents, under its own type.
    static let types: [UTType] = [.item]

    static func providers(in info: DropInfo) -> [NSItemProvider] { info.itemProviders(for: types) }

    var isEmpty: Bool { files.isEmpty && text == nil }

    var notice: String? { folderNotice ?? (isEmpty ? String(localized: "BeamOver can only send files and text.") : nil) }

    /// All files start to load right here: iOS only guarantees access to what an app began to load while
    /// the drop was being handled.
    @MainActor
    static func load(_ providers: [NSItemProvider], then take: @escaping @MainActor (DropContent) -> Void) {
        guard let (lease, folder) = try? FileLease.temporaryFolder() else { return take(DropContent()) }
        let loads = providers.map { provider in
            let file = ProviderFiles.isFile(provider) ? ProviderFiles.begin(provider, into: folder) : nil
            if #available(iOS 26.0, *) {
                return Task.immediate { await item(provider, file: file, folder: folder, lease: lease) }
            }
            let text = file == nil ? RichTextBridge.begin(provider) : provider
            return Task { await item(provider, text: text, file: file, folder: folder, lease: lease) }
        }
        Task {
            var drop = DropContent()
            for load in loads {
                switch await load.value {
                case .file(let file): drop.files.append(file)
                case .folder: drop.folders += 1
                case .text(let text): drop.add(text)
                case .nothing: break
                }
            }
            if !drop.files.isEmpty { drop.text = nil }
            take(drop)
        }
    }

    private enum Item {
        case file(OutgoingFile), folder, text(AttributedString), nothing
    }

    @MainActor
    private static func item(_ provider: NSItemProvider, text: NSItemProvider? = nil, file begun: ProviderFiles.Begun?, folder: URL, lease: FileLease) async -> Item {
        if provider.registeredContentTypes.contains(where: { $0.conforms(to: .folder) }) { return .folder }
        var failed: Item = .nothing
        if let begun {
            do {
                let file = try await ProviderFiles.file(from: provider, begun: begun, into: folder)
                // A copy lives as long as somebody wants it; a file read in place brought its
                // own lease.
                return .file(file.lease == nil ? OutgoingFile(url: file.url, lease: lease) ?? file : file)
            } catch {
                beamOverLog.error("Drop: no file from \(provider.registeredTypeIdentifiers.joined(separator: ", "), privacy: .public): \(String(describing: error), privacy: .public)")
                let known = error as? ProviderFiles.Unreadable
                failed = known?.isFolder == true ? .folder : .file(.failed(known?.name ?? provider.suggestedName ?? L10n.fileFallbackName))
            }
        }
        return await RichTextBridge.text(from: text ?? provider).map(Item.text) ?? failed
    }
    #endif
}
