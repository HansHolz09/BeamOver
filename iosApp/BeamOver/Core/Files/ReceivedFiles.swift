import Foundation
import BeamOverCore

/// Saving received files. Each grows under a hidden name and gets its real one only once it is complete, so a crash never leaves a
/// truncated file that looks finished.
enum ReceivedFiles {
    private static let partialPrefix = ".beamover-partial-"
    /// For the system and other apps.
    private static let spaceMargin: Int64 = 100 * 1024 * 1024

    /// True if the volume doesn't tell: then the write itself finds out.
    static func hasRoom(for bytes: Int64, in directory: URL) -> Bool {
        let values = try? directory.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey, .volumeAvailableCapacityKey])
        // Counts space the system can free; some volumes report 0 for it.
        let important = values?.volumeAvailableCapacityForImportantUsage.flatMap { $0 > 0 ? $0 : nil }
        guard let free = important ?? values?.volumeAvailableCapacity.map(Int64.init) else { return true }
        return bytes <= free - spaceMargin
    }

    /// A new, empty file in `directory` itself: the same volume as its final place, so `publish` is a rename.
    static func createPartial(in directory: URL) throws -> URL {
        let url = directory.appendingPathComponent(partialPrefix + UUID().uuidString)
        guard FileManager.default.createFile(atPath: url.path, contents: nil) else { throw BeamOverError(.notSaved) }
        return url
    }

    /// Numbered if the name is taken. Exclusive (RENAME_EXCL): parallel receives never end up on the same name.
    static func publish(_ partial: URL, in directory: URL, name: String) throws -> URL {
        var n = 1
        while true {
            let candidate = directory.appendingPathComponent(n == 1 ? name : Format.shared.numbered(name: name, n: Int32(n)))
            if renamex_np(partial.path, candidate.path, UInt32(RENAME_EXCL)) == 0 { return candidate }
            let code = errno
            guard code == EEXIST, n < 10_000 else { throw POSIXError(POSIXErrorCode(rawValue: code) ?? .EIO) }
            n += 1
        }
    }

    @MainActor private static var leftoversRemoved = false

    /// Files of receives the app was killed in, once per launch. Only after the first receive and off the main thread: listing
    /// ~/Downloads can make macOS ask for access, and it blocks until the user has answered.
    @MainActor static func removeLeftoversOnce(in directory: URL) {
        guard !leftoversRemoved else { return }
        leftoversRemoved = true
        Task.detached(priority: .utility) { removeLeftovers(in: directory) }
    }

    private static func removeLeftovers(in directory: URL) {
        guard let names = try? FileManager.default.contentsOfDirectory(atPath: directory.path) else { return }
        for name in names where name.hasPrefix(partialPrefix) {
            // A receive that runs right now keeps touching its file.
            let url = directory.appendingPathComponent(name)
            let modified = (try? url.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate ?? .distantPast
            if modified.timeIntervalSinceNow < -600 { try? FileManager.default.removeItem(at: url) }
        }
    }

    /// Turns what the file system throws into "not saved" or "no space", which both devices can show.
    static func saving<T>(_ step: () throws -> T) throws -> T {
        do {
            return try step()
        } catch let error as BeamOverError {
            throw error
        } catch {
            beamOverLog.error("Receive: cannot save: \(error.localizedDescription, privacy: .public)")
            let full = (error as? CocoaError)?.code == .fileWriteOutOfSpace || (error as? POSIXError)?.code == .ENOSPC
                || ((error as NSError).domain == NSPOSIXErrorDomain && (error as NSError).code == Int(ENOSPC))
            throw BeamOverError(full ? .noSpace : .notSaved)
        }
    }
}
