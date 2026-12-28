import Foundation
import BeamOverCore

/// Proves to both ends of a data connection that the other one knows the key of the offer (`StreamKeys` in shared/). Closes the
/// connection if that fails.
enum StreamHandshake {
    /// For all of it: a stranger that sends a byte now and then can't hold a place for longer.
    static let timeout: Double = 5
    private static let helloSize = 52
    private static let replySize = 65
    private static let confirmationSize = 32

    /// The server commits to the connection that gets the confirmation: of several that are tried at the same time, `first` lets one
    /// through.
    static func connect(_ conduit: any Conduit, key: String, first: FirstOnly = FirstOnly()) async throws -> SecureStream {
        try await within(timeout, conduit) {
            let client = try AppleStreamClient(key: key)
            try await conduit.send(client.hello, idle: timeout)
            let reply = try await conduit.receive(exactly: replySize, idle: timeout, noHandshakeReply)
            guard let finish = client.finish(reply: reply) else { throw BeamOverError(handshakeRefused) }
            try Task.checkCancellation()
            guard first.claim() else { throw CancellationError() }
            do {
                try await conduit.send(finish.confirmation, idle: timeout)
            } catch {
                first.release()
                throw error
            }
            return SecureStream(conduit, keys: finish.keys)
        }
    }

    static func accept(_ conduit: any Conduit, key: String) async throws -> SecureStream {
        try await within(timeout, conduit) {
            let server = try AppleStreamServer(key: key)
            let hello = try await conduit.receive(exactly: helloSize, idle: timeout)
            guard let reply = server.reply(hello: hello) else { throw BeamOverError(handshakeRefused) }
            try await conduit.send(reply, idle: timeout)
            let confirmation = try await conduit.receive(exactly: confirmationSize, idle: timeout)
            guard let keys = server.finish(confirmation: confirmation) else { throw BeamOverError(handshakeRefused) }
            return SecureStream(conduit, keys: keys)
        }
    }

    private static func within(_ seconds: Double, _ conduit: any Conduit, _ shake: @escaping @Sendable () async throws -> SecureStream) async throws -> SecureStream {
        do {
            return try await withTimeout(seconds, noHandshakeReply, shake)
        } catch {
            conduit.close()
            throw error
        }
    }
}

/// Lets one of several attempts through, and the next one if that fails.
final class FirstOnly: @unchecked Sendable {
    private let lock = NSLock()
    private var taken = false

    func claim() -> Bool {
        lock.withLock {
            defer { taken = true }
            return !taken
        }
    }

    func release() { lock.withLock { taken = false } }
}
