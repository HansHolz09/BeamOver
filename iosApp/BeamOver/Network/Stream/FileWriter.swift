import Foundation
import BeamOverCore

/// Creates, writes and names the received files on a queue of its own, in order. The caller waits only while `limit` bytes are not
/// written yet. A failed step fails the calls after it.
final class FileWriter: @unchecked Sendable {
    private static let limit = 4 << 20
    /// What a step without data counts for, so many empty files can't pile up either.
    private static let stepCost = 4096

    private let directory: URL
    private let queue = DispatchQueue(label: "dev.hansholz.beamover.files", qos: .userInitiated)
    private let lock = NSLock()
    private var queued = 0
    private var failure: Error?
    private var waiter: Pending<Void>?
    // Only touched on `queue`.
    private var current: (meta: FileMeta, partial: URL, handle: FileHandle)?
    private var saved: [(meta: FileMeta, url: URL)] = []

    init(directory: URL) { self.directory = directory }

    func begin(_ meta: FileMeta) async throws {
        try await enqueue(Self.stepCost) { [self] in
            let partial = try ReceivedFiles.createPartial(in: directory)
            do {
                current = (meta, partial, try FileHandle(forWritingTo: partial))
            } catch {
                try? FileManager.default.removeItem(at: partial)
                throw error
            }
        }
    }

    func write(_ data: Data) async throws {
        try await enqueue(data.count) { [self] in try current?.handle.write(contentsOf: data) }
    }

    func complete() async throws {
        try await enqueue(Self.stepCost) { [self] in
            guard let file = current else { return }
            try file.handle.close()
            let name = Format.shared.safeFileName(name: file.meta.name, fallback: L10n.fileFallbackName)
            saved.append((file.meta, try ReceivedFiles.publish(file.partial, in: directory, name: name)))
            current = nil
        }
    }

    func finish() async throws -> [(meta: FileMeta, url: URL)] {
        let saved = await flushed { [self] in saved }
        if let failure = lock.withLock({ failure }) { throw failure }
        return saved
    }

    /// Drops the unfinished file and returns the complete ones.
    func abort() async -> [(meta: FileMeta, url: URL)] {
        await flushed { [self] in
            if let file = current {
                try? file.handle.close()
                try? FileManager.default.removeItem(at: file.partial)
                current = nil
            }
            return saved
        }
    }

    private func flushed<T>(_ last: @escaping () -> T) async -> T {
        await withCheckedContinuation { continuation in
            queue.async { continuation.resume(returning: last()) }
        }
    }

    private func enqueue(_ cost: Int, _ step: @escaping () throws -> Void) async throws {
        try await room()
        lock.withLock { queued += cost }
        queue.async { [self] in
            var problem: Error?
            if lock.withLock({ failure == nil }) {
                do { try ReceivedFiles.saving(step) } catch { problem = error }
            }
            lock.lock()
            queued -= cost
            if let problem { failure = problem }
            let result: Result<Void, Error> = failure.map { .failure($0) } ?? .success(())
            let wake = failure != nil || queued < Self.limit ? waiter : nil
            if wake != nil { waiter = nil }
            lock.unlock()
            wake?.finish(result)
        }
    }

    private func room() async throws {
        let pending = Pending<Void>()
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                pending.attach(continuation)
                lock.lock()
                if let failure { lock.unlock(); pending.finish(.failure(failure)); return }
                if queued < Self.limit { lock.unlock(); pending.finish(.success(())); return }
                waiter = pending
                lock.unlock()
            }
        } onCancel: {
            pending.finish(.failure(CancellationError()))
        }
    }
}
