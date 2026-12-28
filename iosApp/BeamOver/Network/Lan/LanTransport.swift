import Foundation
import Network
import BeamOverCore

/// Control frames on a TCP connection: a preamble once in each direction, then `[u32 length][frame]` (`LanControl` in shared/).
@MainActor
final class LanTransport: FrameTransport {
    /// How long a connection may be silent between two frames.
    private static let quietTime: Double = 600
    private let connection: TcpConnection
    private var greeted = false
    private var greetingRead = false

    init(_ connection: TcpConnection) { self.connection = connection }

    func ready(cancellable: Bool, until deadline: Date) async throws {}

    func write(_ frame: Data, until deadline: Date) async throws {
        var data = greeted ? Data() : BeamOverBridge.shared.lanPreamble()
        greeted = true
        data.append(BeamOverBridge.shared.lanFrame(frame: frame))
        let idle = min(stallTimeout, max(0.1, deadline.timeIntervalSinceNow))
        // A cancelled task would close the connection.
        try await Task { [connection] in
            do { try await connection.send(data, idle: idle) } catch {
                connection.close()
                throw error
            }
        }.value
    }

    func nextFrame(max: Int32) async throws -> Data {
        if !greetingRead {
            let preamble = try await connection.receive(exactly: BeamOverBridge.shared.lanPreamble().count, idle: Self.quietTime, noHandshakeReply)
            guard BeamOverBridge.shared.isLanPreamble(data: preamble) else { throw BeamOverError(handshakeRefused) }
            greetingRead = true
        }
        let header = try await connection.receive(exactly: 4, idle: Self.quietTime)
        let length = Int(BeamOverBridge.shared.lanFrameLength(header: header, maxFrame: max))
        guard length > 0 else { throw BeamOverError(connectionLost) }
        return try await connection.receive(exactly: length)
    }

    func close() { connection.close() }
}

/// Opens the control connection to a device seen on the LAN.
@MainActor
final class LanClient: ClientTransport {
    static let connectTimeout: Double = 1.5
    private let advert: LanAdvert
    private var transport: LanTransport?
    private var reader: Task<Void, Never>?

    init(_ advert: LanAdvert) { self.advert = advert }

    func connect(for link: ControlLink) async throws {
        let transport = LanTransport(try await Self.connect(advert, timeout: Self.connectTimeout))
        self.transport = transport
        reader = Task { [weak link] in
            do {
                while !Task.isCancelled, let max = link?.maxFrame {
                    link?.received(try await transport.nextFrame(max: max))
                    await link?.settled()
                }
            } catch {
                link?.close()
            }
        }
    }

    func ready(cancellable: Bool, until deadline: Date) async throws {}

    func write(_ frame: Data, until deadline: Date) async throws {
        guard let transport else { throw BeamOverError(connectionLost) }
        try await transport.write(frame, until: deadline)
    }

    func close() {
        reader?.cancel()
        transport?.close()
    }

    static func connect(_ advert: LanAdvert, timeout: Double) async throws -> TcpConnection {
        let addresses = advert.addresses
        guard !addresses.isEmpty, let port = NWEndpoint.Port(rawValue: UInt16(truncatingIfNeeded: advert.port)) else { throw BeamOverError(.missingAddress) }
        return try await withThrowingTaskGroup(of: TcpConnection?.self) { group in
            for address in addresses {
                group.addTask {
                    let connection = NWConnection(host: NWEndpoint.Host(address), port: port, using: Tcp.parameters(wifiOnly: true))
                    do {
                        try await Tcp.open(connection, timeout: timeout)
                        return TcpConnection(connection)
                    } catch {
                        connection.cancel()
                        if Tcp.hasNoPath(error) {
                            beamOverLog.error("LAN: no network path to \(address, privacy: .public): \(error.localizedDescription, privacy: .public)")
                        }
                        return nil
                    }
                }
            }
            // The device may answer on two addresses at almost the same time: the later connection must be closed.
            var winner: TcpConnection?
            for try await result in group {
                guard let result else { continue }
                if winner == nil { winner = result; group.cancelAll() } else { result.close() }
            }
            if let winner {
                if Task.isCancelled { winner.close(); throw CancellationError() }
                return winner
            }
            let reason = Tcp.describe(BeamOverError(.timedOut))
            throw BeamOverError(String(localized: "Device not reachable over Wi-Fi (\(reason))", comment: "%@ is a short reason such as “connection refused”"))
        }
    }
}
