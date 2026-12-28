import Foundation

/// A continuation that is resumed exactly once: by the I/O callback, the watchdog or cancellation.
final class Pending<T: Sendable>: @unchecked Sendable {
    private let lock = NSLock()
    private var continuation: CheckedContinuation<T, Error>?
    private var result: Result<T, Error>?
    private var movedAt = DispatchTime.now().uptimeNanoseconds

    /// Restarts the stall watchdog of `guardedIO`.
    func progressed() { lock.withLock { movedAt = DispatchTime.now().uptimeNanoseconds } }
    /// Seconds without progress.
    var quiet: Double { Double(DispatchTime.now().uptimeNanoseconds - lock.withLock { movedAt }) / 1e9 }

    /// Nil as long as nothing has finished it.
    var outcome: Result<T, Error>? { lock.withLock { result } }

    func attach(_ continuation: CheckedContinuation<T, Error>) {
        lock.lock()
        if let result { lock.unlock(); continuation.resume(with: result); return }
        self.continuation = continuation
        lock.unlock()
    }

    /// False if another path finished first.
    @discardableResult
    func finish(_ value: Result<T, Error>) -> Bool {
        lock.lock()
        guard result == nil else { lock.unlock(); return false }
        result = value
        let waiting = continuation
        continuation = nil
        lock.unlock()
        waiting?.resume(with: value)
        return true
    }
}

extension Pending {
    func value() async throws -> T {
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { attach($0) }
        } onCancel: { finish(.failure(CancellationError())) }
    }
}
