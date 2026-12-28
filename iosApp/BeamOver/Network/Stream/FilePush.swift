import Foundation
import BeamOverCore

/// The sender's side of a data channel: manifest, file bytes, then the receiver's DONE, whatever route it runs over. Meanwhile it listens:
/// a receiver that gives up says so at once.
final class FilePush: @unchecked Sendable {
    /// How long the receiver has to hear that we gave up: on a slow link, what is already on its way comes first. A connection on which
    /// nothing moves is given up sooner.
    private static let farewellTime: Double = 10
    private static let farewellIdle: Double = 3
    /// How long the receiver may take to hang up after we gave up.
    private static let lastWordTime: Double = 1

    private let legs: OutgoingLegs
    private let contest: SpeedContest?
    private let files: [OpenedFile]
    private let progress: @Sendable (Int64, Int64) -> Void
    private var reported: Int64 = 0
    private var lastReport = Date.distantPast
    private let lock = NSLock()
    private var stopped = false
    private var saysFarewell = false
    private var limits: [Task<Void, Never>] = []

    /// A file that can't be read any more, as opposed to a connection that fails.
    private struct SourceFailure: Error { let underlying: Error }

    /// Closes `legs` at the end, whatever the end is. `contest`: looks for a faster route on the way.
    init(_ legs: OutgoingLegs, contest: SpeedContest?, files: [OpenedFile], progress: @escaping @Sendable (Int64, Int64) -> Void) {
        self.legs = legs
        self.contest = contest
        self.files = files
        self.progress = progress
    }

    /// Cancelling the caller tells the receiver first, which takes up to `farewellIdle` + `farewellTime`.
    func run() async throws {
        defer {
            legs.close()
            lock.withLock { limits }.forEach { $0.cancel() }
        }
        // A task of its own: a cancelled one would close the connection right away.
        let work = Task {
            defer { contest?.end() }
            try await transfer()
        }
        try await withTaskCancellationHandler { try await work.value } onCancel: { stop() }
    }

    private func stop() {
        lock.withLock { stopped = true }
        // The write that runs may be stuck.
        close(after: Self.farewellIdle) { [self] in lock.withLock { !saysFarewell } }
        legs.stop()
    }

    private var isStopped: Bool { lock.withLock { stopped } }

    private func transfer() async throws {
        do {
            let metas = files.map(\.meta)
            let manifest = BeamOverBridge.shared.manifest(files: metas)
            try await legs.send(manifest)
            var start: Int64 = 0
            while true {
                do {
                    guard let position = StreamWire.shared.positionOf(offset: start, files: metas) else { throw BeamOverError(connectionLost) }
                    try await sendFiles(from: position, done: start)
                    // Many small files fit into the socket buffers whole, and creating them takes the receiver a while.
                    return try await legs.confirmation(limit: max(20, 0.25 * Double(files.count)))
                } catch let rewound as OutgoingLegs.Rewound {
                    contest?.connectionBroke()
                    start = rewound.offset - Int64(manifest.count)
                }
            }
        } catch is OutgoingLegs.Confirmed {
            return
        } catch {
            if isStopped {
                await farewell()
                throw CancellationError()
            }
            if let source = error as? SourceFailure {
                await farewell()
                throw source.underlying
            }
            throw error
        }
    }

    private func sendFiles(from start: FilePosition, done: Int64) async throws {
        let total = files.reduce(Int64(0)) { $0 + $1.size }
        var done = done
        for index in Int(start.index)..<files.count {
            let file = files[index]
            defer { file.finished() }
            var offset = index == Int(start.index) ? start.offset : 0
            var chunk = try read(file, at: offset, count: legs.chunkSize)
            while !chunk.isEmpty {
                if isStopped { throw CancellationError() }
                try await contest?.step(bytesLeft: total - done, filesLeft: files.count - index)
                let position = offset + Int64(chunk.count)
                offset = position
                // The next piece comes from the disk while this one is sealed and sent.
                let size = legs.chunkSize
                async let next = read(file, at: position, count: size)
                try await legs.send(chunk)
                done += Int64(chunk.count)
                report(done, of: total)
                chunk = try await next
            }
        }
        report(total, of: total)
    }

    /// Never goes back, not even where bytes are sent again.
    private func report(_ done: Int64, of total: Int64) {
        guard done >= reported, done == total || Date().timeIntervalSince(lastReport) > 0.08 else { return }
        (reported, lastReport) = (done, Date())
        progress(done, total)
    }

    /// Empty at the end of the file.
    private func read(_ file: OpenedFile, at offset: Int64, count: Int) throws -> Data {
        do { return try file.read(at: offset, count: count) } catch { throw SourceFailure(underlying: error) }
    }

    private func farewell() async {
        lock.withLock { saysFarewell = true }
        close(after: Self.farewellTime)
        await legs.sendAbort(.cancelledBySender, idle: Self.farewellIdle)
        close(after: Self.lastWordTime)
        await legs.hungUp()
    }

    private func close(after seconds: Double, if condition: @escaping @Sendable () -> Bool = { true }) {
        let limit = Task { [legs] in
            try? await Task.sleep(for: .seconds(seconds))
            if !Task.isCancelled, condition() { legs.close() }
        }
        lock.withLock { limits.append(limit) }
    }
}
