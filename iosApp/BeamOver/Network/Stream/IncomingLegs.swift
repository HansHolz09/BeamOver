import Foundation
import BeamOverCore

/// The connections of one receive: the sender decides which one carries the bytes (`StreamControl`), and whoever reads here sees one
/// stream. If the active one breaks while the other still stands, the sender is asked to go on there.
///
/// One task reads; `sendToAll` and `close` may come from others.
final class IncomingLegs: @unchecked Sendable {
    typealias Follow = @Sendable (StreamControl.Try) async throws -> SecureStream

    /// How long the second connection may still take on this side once the sender uses it.
    private static let standingTime: Double = 5

    /// Senders wait longer between two attempts (`RouteContest.COOLDOWN_MS`). Without a limit one could make this device open
    /// connections and Bonjour services without end.
    private static let tryPause: Int64 = 5_000

    private var active: SecureStream
    private var spare: SecureStream?
    private var opening: OpeningConnection?
    private var triedAt: Int64?
    /// Bytes read, the manifest included.
    private var offset: Int64 = 0
    /// Sets up a second connection as the sender wishes; nil where the route allows none.
    private let follow: Follow?

    private let lock = NSLock()
    private var streams: [SecureStream]
    /// The last word was said, or the end is wanted: a connection that ends now is no break.
    private var ending = false
    private var closed = false
    private var lastSend: Task<Void, Error>?

    init(_ stream: SecureStream, follow: Follow?) {
        active = stream
        streams = [stream]
        self.follow = follow
    }

    /// `key`: that of the session, for a second connection; nil where the route allows none.
    convenience init(_ stream: SecureStream, key: String?) {
        var follow: Follow?
        if let key { follow = { try await SecondConnection.follow($0, key: key) } }
        self.init(stream, follow: follow)
    }

    func receive(max: Int) async throws -> Data {
        while true {
            do {
                switch try await active.receive(max: max, idle: spare == nil ? stallTimeout : OutgoingLegs.shortStall) {
                case .bytes(let data):
                    offset += Int64(data.count)
                    return data
                case .control(let control): try await obey(control)
                }
            } catch where !(error is StreamAborted) {
                guard !lock.withLock({ ending }) else { throw error }
                // It may stand for the sender already.
                await finishOpening(within: 1)
                guard let other = spare else { throw error }
                beamOverLog.info("Receive: the active connection broke, asking for byte \(self.offset) on the other one")
                try await rewind(on: other)
            }
        }
    }

    func receive(exactly count: Int) async throws -> Data {
        var buffer = Data()
        while buffer.count < count { buffer.append(try await receive(max: count - buffer.count)) }
        return buffer
    }

    /// The last word, on every connection: the active one may just have broken. Fails only if it gets out on none.
    func sendToAll(_ data: Data, idle: Double = stallTimeout) async throws {
        let all = lock.withLock {
            ending = true
            return streams
        }
        try await inTurn {
            let failures = await withTaskGroup(of: Error?.self) { group in
                for stream in all { group.addTask { do { try await stream.send(data, idle: idle); return nil } catch { return error } } }
                return await group.reduce(into: [Error]()) { if let error = $1 { $0.append(error) } }
            }
            if failures.count == all.count, let first = failures.first { throw first }
        }
    }

    /// Waits until the sender hangs up, whatever it still sends.
    func waitForEnd(idle: Double) async {
        await withDiscardingTaskGroup { group in
            for stream in lock.withLock({ streams }) { group.addTask { await stream.waitForEnd(idle: idle) } }
        }
    }

    func close() {
        let (all, pending) = lock.withLock {
            (ending, closed) = (true, true)
            return (streams, opening)
        }
        pending?.cancel()
        all.forEach { $0.close() }
    }

    private func obey(_ control: StreamControl) async throws {
        switch control {
        case let invitation as StreamControl.Try:
            let now = monotonicMillis()
            guard let follow, triedAt.map({ now - $0 >= Self.tryPause }) ?? true else { throw broken() }
            triedAt = now
            await dropSpare()
            beamOverLog.info("Receive: the sender tries \(invitation.route.name, privacy: .public)")
            let next = OpeningConnection { try await follow(invitation) }
            let isClosed = lock.withLock {
                opening = next
                return closed
            }
            if isClosed { next.cancel() }
        case is StreamControl.Move:
            await finishOpening(within: Self.standingTime)
            guard let next = spare else {
                beamOverLog.error("Receive: the second connection does not stand here, staying on the first")
                return try await rewind(on: active)
            }
            spare = active
            active = next
        case is StreamControl.Drop: await dropSpare()
        default: throw broken()
        }
    }

    private func rewind(on stream: SecureStream) async throws {
        if stream !== active { active.close() } else { spare?.close() }
        active = stream
        spare = nil
        let at = offset
        try await inTurn { try await stream.sendControl(StreamControl.Rewind(offset: at), idle: stallTimeout) }
        // What the sender sent here before it knew.
        while true {
            if case .control(let resume as StreamControl.Resume) = try await stream.receive(max: tcpChunkSize, idle: stallTimeout) {
                guard resume.offset == at else { throw broken() }
                return
            }
        }
    }

    private func finishOpening(within seconds: Double) async {
        guard let opening else { return }
        lock.withLock { self.opening = nil }
        guard let stream = try? await opening.stream(within: seconds) else { return }
        spare = stream
        let isClosed = lock.withLock {
            streams.append(stream)
            return closed
        }
        if isClosed { stream.close() }
    }

    private func dropSpare() async {
        lock.withLock {
            defer { opening = nil }
            return opening
        }?.cancel()
        guard let unwanted = spare else { return }
        spare = nil
        lock.withLock { streams.removeAll { $0 === unwanted } }
        unwanted.close()
    }

    private func broken() -> BeamOverError {
        beamOverLog.error("Receive: the sender broke the rules for moving a transfer")
        close()
        return BeamOverError(connectionLost)
    }

    /// One send after the other: two writers of one connection would mix up its records.
    private func inTurn(_ send: @escaping @Sendable () async throws -> Void) async throws {
        let turn = lock.withLock {
            let task = Task { [lastSend] in
                _ = await lastSend?.result
                try await send()
            }
            lastSend = task
            return task
        }
        try await turn.value
    }
}
