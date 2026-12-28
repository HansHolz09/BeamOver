import Foundation
import Network
import BeamOverCore

/// Answered 431 or 413.
struct HttpTooLarge: Error {}

/// A connection read in chunks; read-ahead bytes can be handed back for the next message. Used by one task at a time.
final class LocalSendStream: @unchecked Sendable {
    let connection: NWConnection
    private var pushedBack = Data()
    static let chunkSize = 256 * 1024

    init(_ connection: NWConnection) { self.connection = connection }

    /// TLS handshake included.
    func open(timeout: Double) async throws {
        try await Tcp.open(connection, timeout: timeout, on: localSendQueue)
    }

    /// Nil once the peer closed its side.
    func read(idle: Double) async throws -> Data? {
        if !pushedBack.isEmpty {
            defer { pushedBack = Data() }
            return pushedBack
        }
        while true {
            let chunk: Data? = try await guardedIO(idle: idle, connectionLost, abort: { [connection] in connection.cancel() }) { (pending: Pending<Data?>) in
                connection.receive(minimumIncompleteLength: 1, maximumLength: Self.chunkSize) { data, _, isComplete, error in
                    if let data, !data.isEmpty { pending.finish(.success(data)) }
                    else if isComplete { pending.finish(.success(nil)) }
                    else if let error { pending.finish(.failure(error)) }
                    else { pending.finish(.success(Data())) }
                }
            }
            guard let chunk else { return nil }
            if !chunk.isEmpty { return chunk }
        }
    }

    /// Hands bytes back that belong to the next message.
    func unread(_ data: Data) {
        guard !data.isEmpty else { return }
        pushedBack = data + pushedBack
    }

    /// About 1 MB, which also bounds what three parallel uploads of the share extension hold.
    private let window = SendWindow(depth: 4)

    /// `flush` waits until all queued writes are out.
    func writeQueued(_ data: Data, idle: Double = 30) async throws {
        try await window.enter(data.count, idle: idle, abort: { [connection] in connection.cancel() })
        connection.send(content: data, completion: .contentProcessed { [window] error in window.left(error) })
    }

    func flush(idle: Double = 30) async throws {
        try await window.drain(idle: idle, abort: { [connection] in connection.cancel() })
    }

    func write(_ data: Data, idle: Double = 30) async throws {
        try await guardedIO(idle: idle, connectionLost, abort: { [connection] in connection.cancel() }) { (pending: Pending<Void>) in
            connection.send(content: data, completion: .contentProcessed { error in
                pending.finish(error.map { .failure($0) } ?? .success(()))
            })
        }
    }

    /// Reads and drops what the peer still sends. Closing a connection with unread bytes resets it, and the peer would get that instead of the
    /// answer.
    func drain(for seconds: Double) async {
        let end = localSendNow() + Int64(seconds * 1000)
        while true {
            let left = end - localSendNow()
            guard left > 0, (try? await read(idle: Double(left) / 1000)) != nil else { return }
        }
    }

    func close() { connection.cancel() }

    /// Nil if the peer closed the connection before sending anything.
    func readHead(idle: Double) async throws -> AppleHttpHeadReader? {
        let reader = AppleHttpHeadReader()
        var started = false
        while true {
            guard let chunk = try await read(idle: idle) else {
                if started { throw BeamOverError("HTTP head truncated") }
                return nil
            }
            started = true
            switch reader.feed(chunk: chunk) {
            case .complete: return reader
            case .tooLarge: throw HttpTooLarge()
            default: continue
            }
        }
    }

    /// `first`: the head reader's remainder. Bytes behind the body are kept for the next message. False if the body was malformed or cut off.
    func readBody(_ body: HttpBody, first: Data, idle: Double, sink: (Data) async throws -> Void) async throws -> Bool {
        if body.kind == .length {
            // Not through the shared decoder, which would copy every chunk of a received file three times.
            var left = body.length
            var chunk = first
            while true {
                let payload = chunk.prefix(Int(min(left, Int64(chunk.count))))
                if !payload.isEmpty { try await sink(payload) }
                left -= Int64(payload.count)
                if left == 0 {
                    unread(Data(chunk.dropFirst(payload.count)))
                    return true
                }
                guard let next = try await read(idle: idle) else { return false }
                chunk = next
            }
        }
        let decoder = AppleHttpBodyDecoder(body: body)
        var chunk = first
        while true {
            let payload = decoder.feed(input: chunk)
            if !payload.isEmpty { try await sink(payload) }
            if decoder.failed { return false }
            if decoder.finished {
                unread(chunk.suffix(Int(decoder.surplus)))
                return true
            }
            guard let next = try await read(idle: idle) else { return decoder.completeAtEnd() }
            chunk = next
        }
    }
}
