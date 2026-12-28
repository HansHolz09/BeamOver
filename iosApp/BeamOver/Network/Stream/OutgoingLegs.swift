import Foundation
import BeamOverCore

/// The connections of one send: the active one carries the bytes, and next to it there may be a second one (`SpeedContest`). If the
/// active one breaks while the other still stands, the receiver says from where to go on there (`Rewound`).
///
/// All but `close` and `stop` belong to the one task that sends: two writers of one connection would mix up its records.
final class OutgoingLegs: @unchecked Sendable {
    struct Leg {
        let route: Route
        let stream: SecureStream
        /// Since when it carries the bytes, and what it had delivered by then; nil if it never did.
        fileprivate(set) var start: (at: Int64, delivered: Int64)?
    }

    /// The bytes from `offset` on have to be sent (again).
    struct Rewound: Error { let offset: Int64 }
    /// The receiver has everything.
    struct Confirmed: Error {}

    private enum News { case done, failed(FailureCode?), rewind(SecureStream, Int64), lost(SecureStream, Error), stopped }

    /// With another connection to go on with, a stall ends sooner.
    static let shortStall: Double = 5
    /// Less than `shortStall`: a receiver that has read all of the former connection already waits for the next one.
    private static let drainStall: Double = 3
    /// How long the receiver may take to notice a break, too, and say from where to go on.
    private static let rewindTime: Double = 12
    /// How long the receiver's reason may take after a write failed.
    private static let lastWordTime: Double = 1

    private(set) var active: Leg
    private(set) var spare: Leg?
    /// What may become the next `spare`.
    private(set) var opening: (connection: OpeningConnection, route: Route)?
    private let lessons: RouteLessons
    private let lock = NSLock()
    private var streams: [SecureStream] = []
    private var listeners: [Task<Void, Never>] = []
    private var closed = false
    private var rewinds = 0
    private var news: [News] = []
    private var reader: Pending<Void>?

    init(_ stream: SecureStream, route: Route, lessons: RouteLessons) {
        self.lessons = lessons
        active = Leg(route: route, stream: stream, start: (monotonicMillis(), 0))
        listen(to: stream)
    }

    var chunkSize: Int { active.stream.chunkSize }
    private var idle: Double { spare == nil ? stallTimeout : Self.shortStall }

    /// Returns before the bytes are out.
    func send(_ data: Data) async throws {
        while let next = lock.withLock({ news.isEmpty ? nil : news.removeFirst() }) { try await take(next) }
        try await onActive { try await $0.sendQueued(data, idle: $1) }
    }

    func send(_ control: StreamControl) async throws {
        try await onActive { try await $0.sendControl(control, idle: $1) }
    }

    /// Returns once the receiver has saved everything. `limit`: how long it may take after the last byte moved.
    func confirmation(limit: Double) async throws {
        try await onActive { try await $0.flushQueued(idle: $1) }
        var unsent = active.stream.unsent
        var movedAt = monotonicMillis()
        while true {
            if let next = await nextNews(within: 2) {
                do { try await take(next) } catch is Confirmed { break }
            }
            let now = active.stream.unsent
            if abs(now - unsent) >= 16 * 1024 { (unsent, movedAt) = (now, monotonicMillis()) }
            if Double(monotonicMillis() - movedAt) >= limit * 1000 { throw BeamOverError(notConfirmed) }
        }
        learnSpeed()
    }

    func open(over route: Route, _ connect: @escaping @Sendable () async throws -> SecureStream) {
        opening = (OpeningConnection(connect), route)
    }

    func cancelOpening() {
        opening?.connection.cancel()
        opening = nil
    }

    func adopt(_ stream: SecureStream, route: Route) {
        opening = nil
        spare = Leg(route: route, stream: stream)
        listen(to: stream)
    }

    /// The second connection becomes the active one, once the receiver has all that went over the first.
    func move(reached: Int64? = nil) async throws {
        guard let next = spare else { return }
        try await send(StreamControl.Move.shared)
        let former = active
        let isWhole = await isDrained(former.stream)
        learnSpeed(reached)
        if isWhole { spare = former } else {
            // Whether the receiver got the Move can't be known: then it reads on over the next one, otherwise it asks for a rewind there.
            beamOverLog.info("Send: \(former.route.name, privacy: .public) broke while its last bytes were under way, going on over \(next.route.name, privacy: .public)")
            lessons.failed(former.route)
            former.stream.close()
            spare = nil
        }
        active = next
        active.start = (monotonicMillis(), next.stream.delivered)
    }

    /// Waits until the receiver has all that went over `stream`, so that the next connection is measured on its own; whatever there is to
    /// hear ends the wait. False if the connection broke.
    private func isDrained(_ stream: SecureStream) async -> Bool {
        var (left, movedAt) = (stream.backlog, monotonicMillis())
        while left > 0 {
            if let next = lock.withLock({ news.first }) {
                if case .lost(let lost, _) = next { return lost !== stream }
                return true
            }
            try? await Task.sleep(for: .milliseconds(5))
            let now = stream.backlog
            if now != left { (left, movedAt) = (now, monotonicMillis()) }
            else if Double(monotonicMillis() - movedAt) > Self.drainStall * 1000 { return false }
        }
        return true
    }

    /// Goes on over the second connection without waiting for what is still under way on the first: that is sent again.
    func abandon(reached: Int64? = nil) async throws -> Never {
        learnSpeed(reached)
        throw await recover(from: BeamOverError(connectionLost))
    }

    /// The receiver hangs up the second connection: only it knows when it has read all of it.
    func drop() async throws {
        cancelOpening()
        spare = nil
        try await send(StreamControl.Drop.shared)
    }

    /// Tells the receiver on every connection that nothing more comes.
    func sendAbort(_ reason: FailureCode, idle: Double) async {
        for stream in [spare?.stream, active.stream].compactMap({ $0 }) { try? await stream.sendAbort(reason, idle: idle) }
    }

    /// Returns once the receiver has closed every connection.
    func hungUp() async {
        for listener in lock.withLock({ listeners }) { await listener.value }
    }

    /// Wakes a sender that waits for the receiver.
    func stop() { post(.stopped) }

    func close() {
        let all = lock.withLock {
            closed = true
            return streams
        }
        all.forEach { $0.close() }
    }

    private func onActive(_ work: (SecureStream, Double) async throws -> Void) async throws {
        do { try await work(active.stream, idle) } catch { throw await recover(from: error) }
    }

    private func learnSpeed(_ reached: Int64? = nil) {
        guard let start = active.start else { return }
        if let reached { return lessons.reached(active.route, bytesPerSecond: reached) }
        lessons.transferred(active.route, bytes: active.stream.delivered - start.delivered, millis: monotonicMillis() - start.at)
    }

    /// Throws where the news changes what has to be done next.
    private func take(_ next: News) async throws {
        switch next {
        case .done: throw Confirmed()
        case .failed(let reason): throw reason.map { BeamOverError($0) } ?? BeamOverError(notConfirmed)
        case .stopped: throw CancellationError()
        case .rewind(let stream, let offset): throw await resume(on: stream, at: offset)
        case .lost(let stream, let error):
            if stream === active.stream { throw await recover(from: error) }
            if stream === spare?.stream { spare = nil }
        }
    }

    /// The active connection is gone. What to throw: the receiver's reason or its wish, otherwise `error`.
    private func recover(from error: Error) async -> Error {
        active.stream.close()
        // It may stand for the receiver already.
        if spare == nil, let opening, let stream = try? await opening.connection.stream(within: Self.lastWordTime) { adopt(stream, route: opening.route) }
        let deadline = Date().addingTimeInterval(spare == nil ? Self.lastWordTime : Self.rewindTime)
        while let next = await nextNews(within: max(0, deadline.timeIntervalSinceNow)) {
            if case .lost(let stream, _) = next {
                if stream === spare?.stream { return error }
                continue
            }
            do { try await take(next) } catch { return error }
        }
        return error
    }

    private func resume(on stream: SecureStream, at offset: Int64) async -> Error {
        // The one that broke may be dropped already, while the receiver still had to read from it.
        let broken = stream === active.stream ? spare : active
        if stream !== active.stream {
            guard let spare, stream === spare.stream else { return BeamOverError(connectionLost) }
            active = spare
        }
        spare = nil
        beamOverLog.info("Send: \(broken?.route.name ?? "the former route", privacy: .public) broke, going on over \(self.active.route.name, privacy: .public) from byte \(offset)")
        if let broken {
            lessons.failed(broken.route)
            broken.stream.close()
        }
        active.start = (monotonicMillis(), stream.delivered)
        do { try await stream.sendControl(StreamControl.Resume(offset: offset), idle: stallTimeout) } catch { return error }
        return Rewound(offset: offset)
    }

    // MARK: What the receiver says

    private func listen(to stream: SecureStream) {
        let isClosed = lock.withLock {
            streams.append(stream)
            listeners.append(Task { await listen(on: stream) })
            return closed
        }
        if isClosed { stream.close() }
    }

    private func listen(on stream: SecureStream) async {
        do {
            // As long as all goes well there is nothing to hear.
            while true {
                switch try await stream.receive(max: 1, idle: 24 * 3600) {
                case .control(let rewind as StreamControl.Rewind) where mayRewind(): post(.rewind(stream, rewind.offset))
                case .control: throw BeamOverError(connectionLost)
                case .bytes(let kind):
                    post(try await verdict(kind.first, on: stream))
                    return close() // no use sending on
                }
            }
        } catch {
            stream.close()
            post(.lost(stream, error))
        }
    }

    /// Each one gives up a connection for good. More of them could keep this device sending forever.
    private func mayRewind() -> Bool {
        lock.withLock {
            rewinds += 1
            return rewinds < streams.count
        }
    }

    private func verdict(_ kind: UInt8?, on stream: SecureStream) async throws -> News {
        if kind == UInt8(StreamWire.shared.DONE) { return .done }
        guard kind == UInt8(StreamWire.shared.FAILED), let length = try await stream.receive(exactly: 1, idle: 3).first, (1...64).contains(length) else {
            throw BeamOverError(notConfirmed)
        }
        return .failed(BeamOverBridge.shared.parseStreamFailure(wire: try await stream.receive(exactly: Int(length), idle: 3)))
    }

    private func post(_ next: News) {
        let waiting = lock.withLock {
            news.append(next)
            defer { reader = nil }
            return reader
        }
        waiting?.finish(.success(()))
    }

    /// Nil if there is none in time.
    private func nextNews(within seconds: Double) async -> News? {
        let pending = Pending<Void>()
        let first: News? = lock.withLock {
            if !news.isEmpty { return news.removeFirst() }
            reader = pending
            return nil
        }
        if let first { return first }
        transferQueue.asyncAfter(deadline: .now() + seconds) { pending.finish(.failure(BeamOverError(.timedOut))) }
        try? await pending.value()
        return lock.withLock { news.isEmpty ? nil : news.removeFirst() }
    }
}
