import Foundation
import BeamOverCore

/// All socket callbacks run here.
let transferQueue = DispatchQueue(label: "dev.hansholz.beamover.transfer", qos: .userInitiated)

/// Largest single read, and how much of a file goes to a socket at once: large chunks keep the Wi-Fi link saturated.
let tcpChunkSize = 1 << 20

/// A send or receive in which no byte moves for this long fails.
let stallTimeout: Double = 10

var connectionLost: String { L10n.text(FailureCode.connectionLost) }
var noHandshakeReply: String { String(localized: "No reply to the handshake", comment: "Technical: the other device did not answer when the connection was set up") }
var handshakeRefused: String { String(localized: "Handshake refused", comment: "Technical: the other device refused the connection") }
var notConfirmed: String { String(localized: "Receipt not confirmed", comment: "The receiver did not confirm that it got the files") }

/// A connected byte stream to the peer: TCP, or a Bluetooth L2CAP channel. Its bytes are open to everyone; `SecureStream` seals them.
protocol Conduit: AnyObject, Sendable {
    /// How much of a file goes out at once. Small on slow links, so that progress shows and the stall watchdog stays fed.
    var chunkSize: Int { get }
    /// Most bytes of content in one record.
    var recordSize: Int { get }
    /// Bytes handed over that the peer has not confirmed yet; 0 where nobody knows.
    var unsent: Int { get }
    /// Bytes `sendQueued` took that are not `unsent` yet, and those.
    var backlog: Int { get }
    /// Fails, and closes the stream, if no byte gets out for `idle` seconds.
    func send(_ data: Data, idle: Double) async throws
    /// May return before the bytes are out; `flushQueued` waits for all of them. Both fail like `send`.
    func sendQueued(_ data: Data, idle: Double) async throws
    func flushQueued(idle: Double) async throws
    /// Between 1 and `max` bytes; fails with `message` after `idle` seconds without data.
    func receive(max: Int, idle: Double, _ message: String) async throws -> Data
    func close()
}

extension Conduit {
    var recordSize: Int { RecordCipher.maxPlain }
    var backlog: Int { unsent }

    func receive(exactly count: Int, idle: Double = stallTimeout, _ message: String = connectionLost) async throws -> Data {
        var buffer = Data()
        buffer.reserveCapacity(count)
        while buffer.count < count {
            buffer.append(try await receive(max: count - buffer.count, idle: idle, message))
        }
        return buffer
    }
}
