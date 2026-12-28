import Foundation

/// Goes on while the device sleeps, and nobody can set it.
func monotonicMillis() -> Int64 { Int64(clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW) / 1_000_000) }

func withTimeout<T: Sendable>(_ seconds: Double, _ message: String? = nil, _ operation: @escaping @Sendable () async throws -> T) async throws -> T {
    try await withThrowingTaskGroup(of: T.self) { group in
        group.addTask { try await operation() }
        group.addTask {
            try await Task.sleep(for: .seconds(seconds))
            throw message.map { BeamOverError($0) } ?? BeamOverError(.timedOut)
        }
        defer { group.cancelAll() }
        guard let first = try await group.next() else { throw message.map { BeamOverError($0) } ?? BeamOverError(.timedOut) }
        return first
    }
}
