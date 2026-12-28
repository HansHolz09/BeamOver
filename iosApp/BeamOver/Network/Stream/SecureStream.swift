import Foundation
import BeamOverCore

/// What a peer sent: bytes of the stream, or a word about the stream itself.
enum StreamPiece {
    case bytes(Data)
    case control(StreamControl)
}

/// The records of a data channel on a connection whose handshake is done (`StreamHandshake`). Runs on the caller's task, so off the
/// main actor. One task may send while another one receives.
final class SecureStream: @unchecked Sendable {
    private let conduit: any Conduit
    private var sealing: RecordCipher
    private var opening: RecordCipher
    /// What the connection delivered last, from `position` on not used yet.
    private var chunk = Data()
    private var position = 0
    /// Opened, but more than the caller asked for.
    private var plain = Data()

    var chunkSize: Int { conduit.chunkSize }
    var unsent: Int { conduit.unsent }
    private var written: Int64 = 0
    /// Bytes on the way to the peer.
    var backlog: Int64 { Int64(conduit.backlog) }
    /// Bytes that reached the peer, those of the records included. Only for the task that sends.
    var delivered: Int64 { written - backlog }

    init(_ conduit: any Conduit, keys: AppleRecordKeys) {
        self.conduit = conduit
        sealing = RecordCipher(key: keys.send)
        opening = RecordCipher(key: keys.receive)
    }

    func send(_ data: Data, idle: Double = stallTimeout) async throws {
        try await conduit.send(try sealed(data), idle: idle)
    }

    /// See `Conduit.sendQueued`.
    func sendQueued(_ data: Data, idle: Double = stallTimeout) async throws {
        try await conduit.sendQueued(try sealed(data), idle: idle)
    }

    /// Behind everything that is queued.
    func sendControl(_ control: StreamControl, idle: Double) async throws {
        try await conduit.sendQueued(counted(try sealing.seal(control)), idle: idle)
    }

    func flushQueued(idle: Double) async throws { try await conduit.flushQueued(idle: idle) }

    /// Tells the receiver that this was all, and why. Nothing may be sent after it.
    func sendAbort(_ reason: FailureCode, idle: Double) async throws {
        try await conduit.sendQueued(try sealing.sealAbort(reason), idle: idle)
        try await conduit.flushQueued(idle: idle)
    }

    private func sealed(_ data: Data) throws -> Data {
        let size = conduit.recordSize
        let records = (data.count + size - 1) / size
        var out = Data()
        out.reserveCapacity(data.count + records * (RecordCipher.headerSize + RecordCipher.tagSize))
        try sealing.seal(data, upTo: size, into: &out)
        return counted(out)
    }

    private func counted(_ sealed: Data) -> Data {
        written += Int64(sealed.count)
        return sealed
    }

    /// Between 1 and `max` bytes, all of them verified. Throws `StreamAborted` if the sender gave up, and like a lost connection for a
    /// record that is not genuine.
    func receive(max: Int, idle: Double = stallTimeout, _ message: String = connectionLost) async throws -> StreamPiece {
        while plain.isEmpty {
            switch try await nextRecord(idle: idle, message) {
            case .bytes(let data): plain = data
            case .control(let control): return .control(control)
            }
        }
        let part = plain.prefix(max)
        plain = plain.dropFirst(part.count)
        return .bytes(part)
    }

    func receive(exactly count: Int, idle: Double = stallTimeout, _ message: String = connectionLost) async throws -> Data {
        var buffer = Data()
        buffer.reserveCapacity(count)
        while buffer.count < count {
            guard case .bytes(let data) = try await receive(max: count - buffer.count, idle: idle, message) else { throw broken() }
            buffer.append(data)
        }
        return buffer
    }

    /// Waits until the peer hangs up, whatever it still sends.
    func waitForEnd(idle: Double) async {
        while (try? await conduit.receive(max: tcpChunkSize, idle: idle, connectionLost)) != nil {}
    }

    func close() { conduit.close() }

    private func nextRecord(idle: Double, _ message: String) async throws -> StreamPiece {
        let header = Data(try await take(RecordCipher.headerSize, idle: idle, message))
        let length = Int(CryptoBridge.shared.recordLength(header: header))
        guard length > 0 else { throw broken() }
        guard let content = opening.open(header: header, sealed: try await take(length, idle: idle, message)) else { throw broken() }
        switch CryptoBridge.shared.recordKind(header: header) {
        case .abort: throw StreamAborted(reason: BeamOverBridge.shared.parseStreamFailure(wire: content) ?? .connectionLost)
        case .control:
            guard let control = BeamOverBridge.shared.parseStreamControl(content: content) else { throw broken() }
            return .control(control)
        default: return .bytes(content)
        }
    }

    private func broken() -> BeamOverError {
        beamOverLog.error("Stream: a record is not genuine or makes no sense here")
        close()
        return BeamOverError(connectionLost)
    }

    /// Only a record cut by the end of a chunk is copied.
    private func take(_ count: Int, idle: Double, _ message: String) async throws -> Data {
        if chunk.count - position >= count { return cut(count) }
        var joined = Data()
        joined.reserveCapacity(count)
        while true {
            joined.append(cut(min(count - joined.count, chunk.count - position)))
            if joined.count == count { return joined }
            chunk = try await conduit.receive(max: tcpChunkSize, idle: idle, message)
            position = 0
        }
    }

    private func cut(_ count: Int) -> Data {
        let start = chunk.startIndex + position
        position += count
        return chunk[start..<start + count]
    }
}

/// The sender gave up and said why.
struct StreamAborted: LocalizedError {
    let reason: FailureCode
    var errorDescription: String? { L10n.text(reason) }
}
