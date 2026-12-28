import Foundation
import BeamOverCore

/// Messages waiting for `next(timeout:)`, with one waiter at a time.
@MainActor
final class MessageQueue {
    private var queued: [BeamOverMessage] = []
    private var waiter: CheckedContinuation<BeamOverMessage, Error>?
    private var waiterToken = 0
    private(set) var failure: Error?

    func deliver(_ message: BeamOverMessage) {
        if let waiter {
            self.waiter = nil
            waiter.resume(returning: message)
        } else {
            queued.append(message)
        }
    }

    /// Whether such a message waits to be read.
    func contains(where matches: (BeamOverMessage) -> Bool) -> Bool { queued.contains(where: matches) }

    /// Wakes the waiter and fails every later `next`.
    func fail(_ error: Error) {
        guard failure == nil else { return }
        failure = error
        if let waiter {
            self.waiter = nil
            waiter.resume(throwing: error)
        }
    }

    func next(timeout: Double) async throws -> BeamOverMessage {
        if !queued.isEmpty { return queued.removeFirst() }
        if let failure { throw failure }
        waiterToken += 1
        let token = waiterToken
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                waiter = continuation
                Task { [weak self] in
                    try? await Task.sleep(for: .seconds(timeout))
                    self?.failWaiter(token: token, BeamOverError(String(localized: "No reply from the device")))
                }
            }
        } onCancel: {
            Task { @MainActor [weak self] in self?.failWaiter(token: token, CancellationError()) }
        }
    }

    private func failWaiter(token: Int, _ error: Error) {
        guard token == waiterToken, let waiter else { return }
        self.waiter = nil
        waiter.resume(throwing: error)
    }
}
