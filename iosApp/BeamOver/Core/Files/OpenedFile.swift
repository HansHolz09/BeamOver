import Foundation
import BeamOverCore

/// A file opened and read once before it is offered: a receiver must never accept a file that can't be sent.
/// Small files are kept in memory, others by descriptor, so deleting the original no longer matters. Both have limits (a share
/// extension gets 256 descriptors and about 120 MB); files beyond them are opened again when it is their turn.
final class OpenedFile: @unchecked Sendable {
    let file: OutgoingFile
    let size: Int64
    /// Milliseconds since 1970.
    let modified: Int64
    var name: String { file.name }
    var mime: String? { file.mime }
    var meta: FileMeta { FileMeta(name: name, size: size, mime: mime) }

    private enum Source {
        case memory(Data)
        case descriptor(Int32)
        case path
    }
    // Set in init and, for `.path`, by the one send that reads the file.
    private var source: Source
    /// The descriptor of a `.path` file while it is being read.
    private var reopened: Int32?

    private static let smallSize = 256 * 1024
    private static let memory = Budget(8 << 20)
    /// Half of the descriptors the process may have; the rest is for connections.
    private static let descriptors: Budget = {
        var limit = rlimit()
        guard getrlimit(RLIMIT_NOFILE, &limit) == 0 else { return Budget(64) }
        if limit.rlim_cur < 2048, limit.rlim_max > limit.rlim_cur {
            var raised = limit
            raised.rlim_cur = min(2048, limit.rlim_max)
            if setrlimit(RLIMIT_NOFILE, &raised) == 0 { limit = raised }
        }
        return Budget(Int(min(limit.rlim_cur, 2048)) / 2)
    }()

    /// Waits for files that still load. Throws a reason that names the file if one of them can't be sent.
    static func open(_ files: [OutgoingFile]) async throws -> [OpenedFile] {
        var opened: [OpenedFile] = []
        opened.reserveCapacity(files.count)
        for file in files {
            let file = try await file.loaded()
            opened.append(try await offMain { try OpenedFile(file) })
        }
        return opened
    }

    /// `download`: also gets a file that is only in the cloud.
    static func check(_ file: OutgoingFile, download: Bool) throws {
        let scoped = file.url.startAccessingSecurityScopedResource()
        defer { if scoped { file.url.stopAccessingSecurityScopedResource() } }
        close(try open(file, download: download))
    }

    private init(_ file: OutgoingFile) throws {
        self.file = file
        let scoped = file.url.startAccessingSecurityScopedResource()
        defer { if scoped { file.url.stopAccessingSecurityScopedResource() } }
        var attempt = 0
        while true {
            attempt += 1
            let descriptor = try Self.open(file)
            do {
                var status = stat()
                guard fstat(descriptor, &status) == 0 else { throw Self.failure(file, "fstat", errno) }
                let changed = Int64(status.st_mtimespec.tv_sec) * 1000 + Int64(status.st_mtimespec.tv_nsec) / 1_000_000
                // A file that had content when it was picked and has none now is most likely being written.
                if status.st_size == 0, file.size > 0 {
                    guard attempt < 5 else { throw Self.failure(file, "empty, had \(file.size) bytes", 0) }
                    close(descriptor)
                    usleep(100_000)
                    continue
                }
                if status.st_size <= Self.smallSize {
                    // To its real end, whatever the size says.
                    let data = try Self.read(descriptor, file, at: 0, count: Self.smallSize + 1)
                    if data.count <= Self.smallSize, Self.memory.take(data.count) {
                        size = Int64(data.count)
                        modified = changed
                        source = .memory(data)
                        close(descriptor)
                        return
                    }
                } else {
                    _ = try Self.read(descriptor, file, at: 0, count: 64 * 1024)
                }
                size = Int64(status.st_size)
                modified = changed
                if Self.descriptors.take(1) {
                    source = .descriptor(descriptor)
                } else {
                    source = .path
                    close(descriptor)
                }
                return
            } catch {
                close(descriptor)
                throw error
            }
        }
    }

    deinit {
        switch source {
        case .memory(let data): Self.memory.give(data.count)
        case .descriptor(let descriptor):
            close(descriptor)
            Self.descriptors.give(1)
        case .path: finished()
        }
    }

    /// The size is promised to the receiver: a file that has become shorter fails.
    func read(at offset: Int64, count: Int) throws -> Data {
        let count = Int(min(Int64(count), size - offset))
        guard count > 0 else { return Data() }
        let data: Data
        switch source {
        case .memory(let content): return content.subdata(in: Int(offset)..<Int(offset) + count)
        case .descriptor(let descriptor): data = try Self.read(descriptor, file, at: offset, count: count)
        case .path: data = try Self.read(try reopen(), file, at: offset, count: count)
        }
        if data.count < count { throw changed }
        return data
    }

    /// Closes a descriptor that was opened only for this file's turn.
    func finished() {
        guard let descriptor = reopened else { return }
        close(descriptor)
        reopened = nil
    }

    private var changed: BeamOverError {
        beamOverLog.error("Send: \(self.name, privacy: .public) is shorter than the \(self.size) bytes it had when it was opened")
        return BeamOverError(String(localized: "\(name) changed while it was being sent", comment: "%@ is a file name"))
    }

    private func reopen() throws -> Int32 {
        if let reopened { return reopened }
        let scoped = file.url.startAccessingSecurityScopedResource()
        defer { if scoped { file.url.stopAccessingSecurityScopedResource() } }
        let descriptor = try Self.open(file)
        reopened = descriptor
        var status = stat()
        guard fstat(descriptor, &status) == 0, status.st_size == size else { throw changed }
        return descriptor
    }

    /// A file that is only in the cloud is downloaded first, which blocks.
    private static func open(_ file: OutgoingFile, download: Bool = true) throws -> Int32 {
        var status = stat()
        guard stat(file.url.path, &status) == 0 else { throw failure(file, "stat", errno) }
        // Opening a pipe would wait for its writer.
        guard status.st_mode & S_IFMT == S_IFREG else { throw failure(file, "not a regular file", 0) }
        guard download, status.st_flags & UInt32(SF_DATALESS) != 0 else { return try openNow(file, file.url) }
        beamOverLog.info("Send: downloading \(file.name, privacy: .public) (\(status.st_size) bytes)")
        var result: Result<Int32, Error> = .failure(failure(file, "not downloaded", 0))
        var problem: NSError?
        NSFileCoordinator().coordinate(readingItemAt: file.url, options: .withoutChanges, error: &problem) { url in
            result = Result { try openNow(file, url) }
        }
        if let problem { beamOverLog.error("Send: downloading \(file.name, privacy: .public) failed: \(problem, privacy: .public)") }
        return try result.get()
    }

    private static func openNow(_ file: OutgoingFile, _ url: URL) throws -> Int32 {
        while true {
            let descriptor = Darwin.open(url.path, O_RDONLY | O_CLOEXEC)
            if descriptor >= 0 { return descriptor }
            if errno != EINTR { throw failure(file, "open", errno) }
        }
    }

    /// Up to `count` bytes; fewer only at the end of the file.
    private static func read(_ descriptor: Int32, _ file: OutgoingFile, at offset: Int64, count: Int) throws -> Data {
        var data = Data(count: count)
        var filled = 0
        while filled < count {
            let n = data.withUnsafeMutableBytes { pread(descriptor, $0.baseAddress! + filled, count - filled, offset + Int64(filled)) }
            if n == 0 { break }
            if n < 0 {
                if errno == EINTR { continue }
                throw failure(file, "read", errno)
            }
            filled += n
        }
        return filled == count ? data : Data(data.prefix(filled))
    }

    /// The reason for the user; the log gets what really happened.
    private static func failure(_ file: OutgoingFile, _ step: String, _ code: Int32) -> BeamOverError {
        beamOverLog.error("Send: cannot read \(file.url.path, privacy: .public): \(step, privacy: .public) \(code == 0 ? "" : String(cString: strerror(code)), privacy: .public)")
        return switch code {
        case ENOENT, ENOTDIR: BeamOverError(String(localized: "\(file.name) is no longer there", comment: "A file to send was deleted or moved; %@ is a file name"))
        case EACCES, EPERM: BeamOverError(String(localized: "BeamOver isn't allowed to read \(file.name)", comment: "The system denied access to a file to send; %@ is a file name"))
        default: BeamOverError(unreadable(file.name))
        }
    }

    static func unreadable(_ name: String) -> String {
        String(localized: "\(name) couldn't be read", comment: "A file to send could not be opened or loaded; %@ is a file name")
    }

    /// A limit shared by all sends of the process.
    private final class Budget: @unchecked Sendable {
        private let lock = NSLock()
        private var left: Int
        init(_ amount: Int) { left = amount }

        func take(_ amount: Int) -> Bool {
            lock.withLock {
                guard left >= amount else { return false }
                left -= amount
                return true
            }
        }
        func give(_ amount: Int) { lock.withLock { left += amount } }
    }
}
