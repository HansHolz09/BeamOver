import Foundation
import BeamOverCore

/// A file the user picked or shared to BeamOver; `OpenedFile` is what a send works with.
struct OutgoingFile: Identifiable, Hashable, Sendable {
    /// A photo picked in the composer is listed while it still loads.
    enum State: Sendable {
        case ready
        case loading(FileLoading)
        case failed(String)
    }

    let id: UUID
    let url: URL
    let name: String
    let size: Int64
    let mime: String?
    let state: State
    /// What the file needs to stay readable (a temporary copy, or access to the original). Released with the last holder.
    let lease: FileLease?

    private init(id: UUID, url: URL, name: String, size: Int64, mime: String?, state: State, lease: FileLease?) {
        self.id = id
        self.url = url
        self.name = name
        self.size = size
        self.mime = mime
        self.state = state
        self.lease = lease
    }

    init?(url: URL) { self.init(url: url, lease: nil) }

    /// The files among `urls`, and how many were folders, which BeamOver doesn't send: the caller says so.
    static func files(at urls: [URL]) -> (files: [OutgoingFile], folders: Int) {
        var files: [OutgoingFile] = []
        var folders = 0
        for url in urls {
            if let file = OutgoingFile(url: url) {
                files.append(file)
            } else if isFolder(url) {
                folders += 1
            }
        }
        return (files, folders)
    }

    private static func isFolder(_ url: URL) -> Bool {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        return (try? url.resourceValues(forKeys: [.isDirectoryKey]))?.isDirectory == true
    }

    init?(url: URL, lease: FileLease?) {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        guard let values = try? url.resourceValues(forKeys: [.fileSizeKey, .contentTypeKey, .isDirectoryKey]),
              values.isDirectory != true, let size = values.fileSize else { return nil }
        self.init(id: UUID(), url: url, name: Format.shared.safeFileName(name: url.lastPathComponent, fallback: L10n.fileFallbackName),
                  size: Int64(size), mime: values.contentType?.preferredMIMEType, state: .ready, lease: lease)
    }

    /// A file that `load` still has to bring. A send with it waits; `finished` gets the entry that replaces this one under the same `id`.
    static func loading(_ name: String, mime: String?, load: @escaping @Sendable () async throws -> OutgoingFile,
                        finished: @escaping @MainActor (OutgoingFile) -> Void) -> OutgoingFile {
        let id = UUID()
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("loading-\(id.uuidString)")
        let loading = FileLoading {
            do {
                let loaded = try await load()
                let file = OutgoingFile(id: id, url: loaded.url, name: loaded.name, size: loaded.size, mime: loaded.mime, state: .ready, lease: loaded.lease)
                await finished(file)
                return file
            } catch {
                beamOverLog.error("Loading \(name, privacy: .public) failed: \(String(describing: error), privacy: .public)")
                let problem = OpenedFile.unreadable(name)
                if !(error is CancellationError) {
                    await finished(OutgoingFile(id: id, url: url, name: name, size: 0, mime: mime, state: .failed(problem), lease: nil))
                }
                throw BeamOverError(problem)
            }
        }
        return OutgoingFile(id: id, url: url, name: name, size: 0, mime: mime, state: .loading(loading), lease: nil)
    }

    /// A file that could not be taken over stays in the list, and a send with it fails: without it, the others would go out as
    /// if they were everything.
    static func failed(_ name: String) -> OutgoingFile {
        let id = UUID()
        let name = Format.shared.safeFileName(name: name, fallback: L10n.fileFallbackName)
        return OutgoingFile(id: id, url: FileManager.default.temporaryDirectory.appendingPathComponent("failed-\(id.uuidString)"),
                            name: name, size: 0, mime: nil, state: .failed(OpenedFile.unreadable(name)), lease: nil)
    }

    var isLoading: Bool { if case .loading = state { true } else { false } }
    var problem: String? { if case .failed(let reason) = state { reason } else { nil } }

    func loaded() async throws -> OutgoingFile {
        switch state {
        case .ready: self
        case .loading(let loading): try await loading.file()
        case .failed(let reason): throw BeamOverError(reason)
        }
    }

    static func == (a: OutgoingFile, b: OutgoingFile) -> Bool {
        a.id == b.id && a.url == b.url && a.size == b.size && a.isLoading == b.isLoading && a.problem == b.problem
    }
    func hash(into hasher: inout Hasher) { hasher.combine(id) }
}

/// Loaded once for the list and every send that waits for it; stops when nobody holds it any more.
final class FileLoading: Sendable {
    private let task: Task<OutgoingFile, Error>

    init(_ load: @escaping @Sendable () async throws -> OutgoingFile) { task = Task { try await load() } }
    deinit { task.cancel() }

    func file() async throws -> OutgoingFile { try await task.valueOrCancellation() }
}
