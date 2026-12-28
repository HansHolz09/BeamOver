import Foundation
import BeamOverCore

/// Seals and writes the messages of one channel, one after the other.
@MainActor
final class FrameSender {
    private static let failureTime: Double = 3
    private let channel: AppleSecureChannel
    private let transport: any FrameTransport
    private let lock = SendLock()
    /// On Bluetooth the connection may already belong to another client then, whose channel a frame of this one would break.
    private var ended = false

    init(_ channel: AppleSecureChannel, over transport: any FrameTransport) {
        self.channel = channel
        self.transport = transport
    }

    func end() { ended = true }

    func send(_ message: BeamOverMessage) async throws {
        // Best-effort cleanup: a Failure still goes out from a cancelled task, but within 3 s + 2 s.
        let isFailure = message is BeamOverMessage.Failure
        let readyBy = Date().addingTimeInterval(isFailure ? Self.failureTime : 5)
        try await lock.acquire(cancellable: !isFailure, until: isFailure ? readyBy : nil)
        defer { lock.release() }
        try await transport.ready(cancellable: !isFailure, until: isFailure ? readyBy : Date().addingTimeInterval(5))
        if !isFailure { try Task.checkCancellation() }
        if ended { throw BeamOverError(connectionLost) }
        // From here on nothing may stop it: the peer counts the sealed frames.
        let frame = try await sealed(message)
        try await transport.write(frame, until: isFailure ? Date().addingTimeInterval(2) : .distantFuture)
    }

    /// A handshake frame, which the channel already sealed.
    func write(_ frame: Data) async throws {
        try await lock.acquire(cancellable: true)
        defer { lock.release() }
        try await transport.ready(cancellable: true, until: Date().addingTimeInterval(5))
        if ended { throw BeamOverError(connectionLost) }
        try await transport.write(frame, until: .distantFuture)
    }

    /// Texts, which may be long, are packed off the main actor.
    private func sealed(_ message: BeamOverMessage) async throws -> Data {
        guard message is BeamOverMessage.Text else { return try channel.seal(message: message) }
        let job = UncheckedSendable((channel, message))
        return try await Task.detached(priority: .userInitiated) { try job.value.0.seal(message: job.value.1) }.value
    }
}
