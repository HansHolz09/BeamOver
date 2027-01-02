import Foundation
import BeamOverCore

/// The receiver's side of a data channel. It must carry exactly the `expected` files the user accepted, else nothing is written.
final class FilePull: @unchecked Sendable {
    /// How long the sender has to hang up once it was told that we gave up. Meanwhile its bytes are read and dropped: closing with unread
    /// bytes would reset the connection, and the reason would never arrive.
    private static let farewellTime: Double = 2

    private let legs: IncomingLegs
    private let directory: URL
    private let expected: [FileMeta]
    private let progress: @Sendable (Int64, Int64) -> Void
    private let lock = NSLock()
    private var replied = false
    private var completed = false
    private var farewell: Task<Void, Never>?
    private let readingEnded = Pending<Void>()

    /// Closes `legs` at the end, whatever the end is.
    init(_ legs: IncomingLegs, into directory: URL, expected: [FileMeta], progress: @escaping @Sendable (Int64, Int64) -> Void) {
        self.legs = legs
        self.directory = directory
        self.expected = expected
        self.progress = progress
    }

    /// Files that were complete before the transfer broke off stay; `ReceiveInterrupted` hands them to the caller. Only `giveUp` and
    /// `hangUp` end it early, not the cancellation of the caller.
    func run() async throws -> [(meta: FileMeta, url: URL)] {
        try await Task { try await transfer() }.value
    }

    /// Ends the transfer and tells the sender why, in the background.
    func giveUp(_ reason: FailureCode) {
        lock.withLock {
            guard !replied else { return }
            replied = true
            farewell = Task { [legs, readingEnded] in
                let timer = Task {
                    try? await Task.sleep(for: .seconds(Self.farewellTime))
                    legs.close()
                }
                try? await legs.sendToAll(BeamOverBridge.shared.streamFailure(code: reason), idle: Self.farewellTime)
                try? await readingEnded.value()
                await legs.waitForEnd(idle: Self.farewellTime)
                timer.cancel()
                legs.close()
            }
        }
    }

    /// Returns once the sender knows, for whoever keeps the app awake until then.
    func gaveUp() async { await lock.withLock { farewell }?.value }

    /// The sender is gone, or tries another way.
    func hangUp() { legs.close() }

    /// At least one file is complete, or about to be.
    var hasFiles: Bool { lock.withLock { completed } }

    private var hasReplied: Bool { lock.withLock { replied } }

    private func transfer() async throws -> [(meta: FileMeta, url: URL)] {
        defer { Task { @MainActor [directory] in ReceivedFiles.removeLeftoversOnce(in: directory) } }
        defer { readingEnded.finish(.success(())) }
        do {
            let saved = try await receiveFiles(try await manifest())
            try await confirm(saved)
            return saved
        } catch {
            if let reason = error.failureCode, [.filesMismatch, .noSpace, .notSaved].contains(reason), !(error is StreamAborted) { giveUp(reason) }
            if !hasReplied { legs.close() }
            throw error
        }
    }

    private func manifest() async throws -> [FileMeta] {
        let length = try BeamOverBridge.shared.manifestLength(header: try await legs.receive(exactly: 4))
        let metas = try BeamOverBridge.shared.parseManifest(body: try await legs.receive(exactly: Int(length)))
        guard metas.map({ "\($0.name)\u{0}\($0.size)" }) == expected.map({ "\($0.name)\u{0}\($0.size)" }) else {
            beamOverLog.error("Receive: the stream's files are not the offered ones")
            throw BeamOverError(.filesMismatch)
        }
        return metas
    }

    private func receiveFiles(_ metas: [FileMeta]) async throws -> [(meta: FileMeta, url: URL)] {
        let total = metas.reduce(Int64(0)) { $0 + $1.size }
        var done: Int64 = 0
        var lastReport = Date.distantPast
        try ReceivedFiles.saving { try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true) }
        // Before the first byte: otherwise the transfer runs until the disk is full.
        guard ReceivedFiles.hasRoom(for: total, in: directory) else {
            beamOverLog.error("Receive: \(total) bytes don't fit on the disk")
            throw BeamOverError(.noSpace)
        }
        // Side by side with the network: a socket left unread during a write fills its window and stalls the sender.
        let writer = FileWriter(directory: directory)
        do {
            for meta in metas {
                try await writer.begin(meta)
                var remaining = meta.size
                while remaining > 0 {
                    let data = try await legs.receive(max: Int(min(Int64(tcpChunkSize), remaining)))
                    if hasReplied { throw CancellationError() }
                    try await writer.write(data)
                    remaining -= Int64(data.count)
                    done += Int64(data.count)
                    if Date().timeIntervalSince(lastReport) > 0.08 { lastReport = Date(); progress(done, total) }
                }
                lock.withLock { completed = true }
                try await writer.complete()
            }
            let saved = try await writer.finish()
            progress(total, total)
            return saved
        } catch {
            let complete = await writer.abort()
            if complete.isEmpty { throw error }
            throw ReceiveInterrupted(saved: complete, underlying: error)
        }
    }

    private func confirm(_ saved: [(meta: FileMeta, url: URL)]) async throws {
        let first = lock.withLock {
            defer { replied = true }
            return !replied
        }
        guard first else { throw ReceiveInterrupted(saved: saved, underlying: CancellationError()) }
        defer { legs.close() }
        do {
            try await legs.sendToAll(Data([UInt8(StreamWire.shared.DONE)]))
        } catch {
            throw ReceiveInterrupted(saved: saved, underlying: error)
        }
        // The sender hangs up first: leaving the hotspot right away can drop DONE in flight.
        await legs.waitForEnd(idle: 3)
    }
}

/// A receive broke off after some files were complete: they stay where they are.
struct ReceiveInterrupted: LocalizedError {
    let saved: [(meta: FileMeta, url: URL)]
    let underlying: Error
    var errorDescription: String? { underlying.localizedDescription }
}
