import Foundation
import BeamOverCore

extension Task where Failure == Error {
    /// For one of several waiters: cancelling it ends its wait and leaves the task running for the others.
    func valueOrCancellation() async throws -> Success {
        try await waitCancellably { pending in
            _Concurrency.Task<Void, Never> { pending.finish(await self.result) }
        }
    }
}

/// Runs blocking `work` on a thread of its own. A cancelled caller doesn't wait for it: opening a file may take as long as an iCloud download.
func offMain<T: Sendable>(_ work: @escaping @Sendable () throws -> T) async throws -> T {
    try await waitCancellably { pending in
        DispatchQueue.global(qos: .userInitiated).async { pending.finish(Result { try work() }) }
    }
}

private func waitCancellably<T: Sendable>(_ start: (Pending<T>) -> Void) async throws -> T {
    let pending = Pending<T>()
    return try await withTaskCancellationHandler {
        try await withCheckedThrowingContinuation { continuation in
            pending.attach(continuation)
            start(pending)
        }
    } onCancel: {
        pending.finish(.failure(CancellationError()))
    }
}
