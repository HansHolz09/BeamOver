import Foundation

/// Keeps something a file depends on until the last reference is gone.
final class FileLease: Sendable {
    private let release: @Sendable () -> Void

    init(release: @escaping @Sendable () -> Void) { self.release = release }
    deinit { release() }

    static func access(to url: URL) -> FileLease? {
        guard url.startAccessingSecurityScopedResource() else { return nil }
        return FileLease { url.stopAccessingSecurityScopedResource() }
    }

    private static let parent = "Outgoing"

    static func temporaryFolder() throws -> (lease: FileLease, url: URL) {
        _ = removeLeftovers
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("\(parent)/\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        return (FileLease { try? FileManager.default.removeItem(at: url) }, url)
    }

    /// Copies left by a run that crashed; once per launch.
    private static let removeLeftovers: Void = {
        removeOld(in: FileManager.default.temporaryDirectory.appendingPathComponent(parent, isDirectory: true), olderThan: 24 * 3600)
    }()

    /// Deletes what is in `directory` and has not been changed for `age` seconds.
    private static func removeOld(in directory: URL, olderThan age: Double) {
        let manager = FileManager.default
        let entries = (try? manager.contentsOfDirectory(at: directory, includingPropertiesForKeys: [.contentModificationDateKey])) ?? []
        for entry in entries {
            let modified = (try? entry.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate ?? .now
            if modified.timeIntervalSinceNow < -age { try? manager.removeItem(at: entry) }
        }
    }
}
