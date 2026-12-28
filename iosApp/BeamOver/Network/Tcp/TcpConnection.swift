import Foundation
import Network

final class TcpConnection: Conduit, @unchecked Sendable {
    let connection: NWConnection
    /// Network.framework reports a write only as a whole: small ones show progress on a slow link.
    let chunkSize = 256 * 1024
    init(_ connection: NWConnection) { self.connection = connection }

    private func io<T: Sendable>(idle: Double, _ message: String, _ start: (Pending<T>) -> Void) async throws -> T {
        try await guardedIO(idle: idle, message, abort: { [connection] in connection.cancel() }, unsent: { [self] in unsent }, start)
    }

    var unsent: Int {
        let tcp = connection.metadata(definition: NWProtocolTCP.definition) as? NWProtocolTCP.Metadata
        return Int(tcp?.availableSendBuffer ?? 0) // despite its name: the bytes not acknowledged yet
    }

    var backlog: Int { window.backlog + unsent }

    func send(_ data: Data, idle: Double) async throws {
        try await io(idle: idle, connectionLost) { (pending: Pending<Void>) in
            connection.send(content: data, completion: .contentProcessed { error in
                if let error {
                    beamOverLog.error("TCP send failed: \(String(describing: error), privacy: .public)")
                    pending.finish(.failure(BeamOverError(connectionLost)))
                } else {
                    pending.finish(.success(()))
                }
            })
        }
    }

    func receive(max: Int, idle: Double, _ message: String) async throws -> Data {
        try await io(idle: idle, message) { (pending: Pending<Data>) in
            connection.receive(minimumIncompleteLength: 1, maximumLength: max) { data, _, isComplete, error in
                if let data, !data.isEmpty { pending.finish(.success(data)) }
                else if let error {
                    beamOverLog.error("TCP receive failed: \(String(describing: error), privacy: .public)")
                    pending.finish(.failure(BeamOverError(connectionLost)))
                }
                else if isComplete { pending.finish(.failure(BeamOverError(connectionLost))) }
                else { pending.finish(.success(Data())) }
            }
        }
    }

    /// 4 MB in flight keep the link busy (measured, see docs/TECHNICAL.md).
    private let window = SendWindow(depth: TestSwitches.tcpSendDepth ?? 16)

    func sendQueued(_ data: Data, idle: Double) async throws {
        try await window.enter(data.count, idle: idle, abort: { [connection] in connection.cancel() }, unsent: { [self] in unsent })
        connection.send(content: data, completion: .contentProcessed { [window] error in
            if let error { beamOverLog.error("TCP send failed: \(String(describing: error), privacy: .public)") }
            window.progressed(data.count)
            window.left(error.map { _ in BeamOverError(connectionLost) })
        })
    }

    func flushQueued(idle: Double) async throws {
        try await window.drain(idle: idle, abort: { [connection] in connection.cancel() }, unsent: { [self] in unsent })
    }

    func close() { connection.cancel() }
}
