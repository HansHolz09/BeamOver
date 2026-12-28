import Foundation

/// Runs one callback-based stream operation; on a stall or cancellation it fails and calls `abort`, which must close the stream.
///
/// `unsent`: bytes in the socket's send buffer. On a slow link nothing completes while they go out one by one, so a change of their
/// number is progress; not a change of a few KB, which TCP squeezes into the last gap of a receiver that no longer reads.
func guardedIO<T: Sendable>(idle: Double, _ message: String, abort: @escaping @Sendable () -> Void,
                            unsent: (@Sendable () -> Int)? = nil,
                            _ start: (Pending<T>) -> Void) async throws -> T {
    let pending = Pending<T>()
    let watchdog = DispatchSource.makeTimerSource(queue: transferQueue)
    let look = unsent == nil ? idle : min(idle, 2)
    watchdog.schedule(deadline: .now() + look)
    var lastUnsent: Int? // only touched by the handler
    watchdog.setEventHandler {
        if let now = unsent?() {
            if let last = lastUnsent, abs(now - last) >= 16 * 1024 { pending.progressed(); lastUnsent = now }
            if lastUnsent == nil { lastUnsent = now }
        }
        let left = idle - pending.quiet
        if left > 0.01 { return watchdog.schedule(deadline: .now() + min(left, look)) }
        if pending.finish(.failure(BeamOverError(message))) {
            beamOverLog.error("Stream stall (\(idle, privacy: .public) s): \(message, privacy: .public)")
            abort()
        }
    }
    watchdog.resume()
    defer { watchdog.cancel() }
    return try await withTaskCancellationHandler {
        try await withCheckedThrowingContinuation { continuation in
            pending.attach(continuation)
            start(pending)
        }
    } onCancel: {
        pending.finish(.failure(CancellationError()))
        abort()
    }
}

/// The writes that are handed over and not through yet: waiting for each one would leave the link idle in between.
final class SendWindow: @unchecked Sendable {
    private let depth: Int
    private let lock = NSLock()
    private var inFlight = 0
    private var queuedBytes = 0
    private var failure: Error?
    private var waiter: (pending: Pending<Void>, until: Int)?

    init(depth: Int) { self.depth = depth }

    /// Bytes of the writes that are not through yet.
    var backlog: Int { lock.withLock { queuedBytes } }

    /// Waits until one more write of `bytes` fits and counts it. Fails if an earlier one failed.
    func enter(_ bytes: Int, idle: Double, abort: @escaping @Sendable () -> Void, unsent: (@Sendable () -> Int)? = nil) async throws {
        try await wait(until: depth - 1, idle: idle, abort: abort, unsent: unsent)
        lock.withLock {
            inFlight += 1
            queuedBytes += bytes
        }
    }

    func drain(idle: Double, abort: @escaping @Sendable () -> Void, unsent: (@Sendable () -> Int)? = nil) async throws {
        try await wait(until: 0, idle: idle, abort: abort, unsent: unsent)
    }

    func left(_ error: Error?) {
        lock.lock()
        inFlight -= 1
        if failure == nil { failure = error }
        var wake: (Pending<Void>, Result<Void, Error>)?
        if let waiter {
            if let failure { wake = (waiter.pending, .failure(failure)) }
            else if inFlight <= waiter.until { wake = (waiter.pending, .success(())) }
            if wake != nil { self.waiter = nil } else { waiter.pending.progressed() }
        }
        lock.unlock()
        if let wake { wake.0.finish(wake.1) }
    }

    /// `bytes` of a write are in the socket's buffer.
    func progressed(_ bytes: Int) {
        lock.withLock {
            queuedBytes -= bytes
            return waiter
        }?.pending.progressed()
    }

    private func wait(until: Int, idle: Double, abort: @escaping @Sendable () -> Void, unsent: (@Sendable () -> Int)?) async throws {
        try await guardedIO(idle: idle, connectionLost, abort: abort, unsent: unsent) { (pending: Pending<Void>) in
            lock.lock()
            if let failure { lock.unlock(); pending.finish(.failure(failure)); return }
            if inFlight <= until { lock.unlock(); pending.finish(.success(())); return }
            waiter = (pending, until)
            lock.unlock()
        }
    }
}
