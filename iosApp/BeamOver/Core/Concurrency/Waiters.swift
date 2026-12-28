import Foundation

/// Async mutex for one link's sends.
@MainActor
final class SendLock {
    private var busy = false
    private let waiters = Waiters()

    /// `cancellable` false ignores a cancelled task.
    func acquire(cancellable: Bool, until deadline: Date? = nil) async throws {
        while busy {
            if cancellable { try Task.checkCancellation() }
            let left = deadline?.timeIntervalSinceNow ?? 1
            guard left > 0 else { throw BeamOverError(bluetoothBusy) }
            await waiters.wait(timeout: min(left, 1), cancellable: cancellable)
        }
        busy = true
    }

    func release() {
        busy = false
        waiters.wakeAll()
    }
}

/// Parks callers until `wakeAll()`. A wait also ends after its timeout or on cancellation, so callers re-check their condition in a loop.
@MainActor
final class Waiters {
    private var waiters: [Int: (CheckedContinuation<Void, Never>, Task<Void, Never>)] = [:]
    private var nextId = 0

    func wait(timeout: Double, cancellable: Bool = true) async {
        nextId += 1
        let id = nextId
        await withTaskCancellationHandler {
            await withCheckedContinuation { continuation in
                let timer = Task { [weak self] in
                    try? await Task.sleep(for: .seconds(max(0, timeout)))
                    self?.wake(id)
                }
                waiters[id] = (continuation, timer)
            }
        } onCancel: {
            if cancellable { Task { @MainActor [weak self] in self?.wake(id) } }
        }
    }

    func wakeAll() {
        let all = waiters.values
        waiters.removeAll()
        all.forEach { $0.1.cancel(); $0.0.resume() }
    }

    private func wake(_ id: Int) {
        guard let (continuation, timer) = waiters.removeValue(forKey: id) else { return }
        timer.cancel()
        continuation.resume()
    }
}
