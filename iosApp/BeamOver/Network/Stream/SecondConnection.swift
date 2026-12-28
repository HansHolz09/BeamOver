import Foundation
import BeamOverCore

/// How the two ends set up a second connection for a running transfer: the sender invites (`StreamControl.Try`), the receiver follows.
enum SecondConnection {
    /// The invitation waits behind all that is still under way on a slow first connection.
    private static let lanAcceptTimeout: Double = 15

    struct Invitation {
        let control: StreamControl.Try
        /// Waits for the receiver.
        let connect: @Sendable () async throws -> SecureStream
    }

    static func invite(over route: Route, key: String) async throws -> Invitation {
        guard route == Route.lan else {
            let service = UUID().uuidString.lowercased()
            return Invitation(control: StreamControl.Try(route: route, service: service, endpoint: nil)) {
                try await PeerWifi.connect(service: service, key: key, onlyDirect: true)
            }
        }
        let addresses = Ipv4.shared.addressesOf(networks: Interfaces.wifiNetworks())
        guard !addresses.isEmpty else { throw BeamOverError(.missingAddress) }
        let server = try await TcpServer.start()
        let endpoint = TcpEndpoint(addresses: addresses, port: server.port)
        return Invitation(control: StreamControl.Try(route: route, service: nil, endpoint: endpoint)) {
            defer { server.close() }
            return try await server.accept(key: key, timeout: lanAcceptTimeout)
        }
    }

    static func follow(_ invitation: StreamControl.Try, key: String) async throws -> SecureStream {
        if let endpoint = invitation.endpoint, invitation.route == Route.lan {
            return try await Tcp.connect(addresses: endpoint.addresses, port: endpoint.port, key: key, wifiOnly: true, timeout: Tcp.lanTimeout)
        }
        guard let service = invitation.service else { throw BeamOverError(.invalidChannel) }
        let listener = try await PeerWifiListener.start(key: key, service: service)
        defer { listener.close() }
        return try await listener.accept(timeout: PeerWifi.acceptTimeout)
    }
}

/// A connection that is being set up in the background.
final class OpeningConnection: @unchecked Sendable {
    private let pending = Pending<SecureStream>()
    private let task: Task<Void, Never>

    init(_ connect: @escaping @Sendable () async throws -> SecureStream) {
        task = Task { [pending] in
            do {
                let stream = try await connect()
                if !pending.finish(.success(stream)) { stream.close() }
            } catch {
                pending.finish(.failure(error))
            }
        }
    }

    /// Nil while it is not decided.
    var result: Result<SecureStream, Error>? { pending.outcome }

    /// Gives up after `seconds`.
    func stream(within seconds: Double) async throws -> SecureStream {
        transferQueue.asyncAfter(deadline: .now() + seconds) { [pending, task] in
            if pending.finish(.failure(BeamOverError(.timedOut))) { task.cancel() }
        }
        return try await pending.value()
    }

    /// Closes the connection, too, if it stands already.
    func cancel() {
        task.cancel()
        if !pending.finish(.failure(CancellationError())), case .success(let stream)? = pending.outcome { stream.close() }
    }
}
