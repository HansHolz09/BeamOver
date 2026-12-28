import Foundation
import Network

final class PeerWifiListener: @unchecked Sendable {
    private(set) var service: String
    private let listener: NWListener
    private let key: String
    private let accepted = Pending<SecureStream>()
    private let lock = NSLock()
    private var handshakes: [Int: Task<Void, Never>] = [:]
    private var count = 0
    private var closed = false
    /// A sender opens one per interface.
    private static let maxHandshakes = 16

    private init(key: String, service: String) throws {
        self.key = key
        self.service = service
        listener = try NWListener(using: PeerWifi.parameters())
        listener.service = NWListener.Service(name: service, type: PeerWifi.serviceType)
    }

    /// Returns once the service is registered, so that the sender finds it.
    static func start(key: String, service: String = UUID().uuidString.lowercased()) async throws -> PeerWifiListener {
        let server = try PeerWifiListener(key: key, service: service)
        do {
            server.service = try await server.register()
            return server
        } catch {
            server.close()
            throw error
        }
    }

    private func register() async throws -> String {
        let registered = Pending<String>()
        let name = service
        let last = LastError()
        listener.serviceRegistrationUpdateHandler = { change in
            if case .add(.service(let name, _, _, _)) = change { registered.finish(.success(name)) }
        }
        listener.stateUpdateHandler = { state in
            switch state {
            // The name is random, so it is final even if nobody confirms the registration.
            case .ready: transferQueue.asyncAfter(deadline: .now() + 2) { registered.finish(.success(name)) }
            case .waiting(let error): last.error = error // e.g. Local Network access denied; may still pass
            case .failed(let error): registered.finish(.failure(error))
            case .cancelled: registered.finish(.failure(CancellationError()))
            default: break
            }
        }
        listener.newConnectionHandler = { [weak self] connection in
            guard let self else { return connection.cancel() }
            self.take(connection)
        }
        listener.start(queue: transferQueue)
        transferQueue.asyncAfter(deadline: .now() + PeerWifi.listenTimeout) { registered.finish(.failure(last.error ?? BeamOverError(.timedOut))) }
        return try await registered.value()
    }

    private func take(_ connection: NWConnection) {
        lock.lock(); defer { lock.unlock() }
        guard !closed, handshakes.count < Self.maxHandshakes else { return connection.cancel() }
        count += 1
        handshakes[count] = Task { [weak self, count] in
            await self?.handshake(connection)
            self?.lock.withLock { self?.handshakes[count] = nil }
        }
    }

    /// Side by side, so a connection that stalls does not hold up the sender's others, of which only one is completed.
    private func handshake(_ connection: NWConnection) async {
        let tcp = TcpConnection(connection)
        do {
            try await Tcp.open(connection, timeout: 5)
            let stream = try await StreamHandshake.accept(tcp, key: key)
            beamOverLog.info("Peer-to-peer Wi-Fi: accepted over \(PeerWifi.interface(of: connection), privacy: .public)")
            if !accepted.finish(.success(stream)) { stream.close() }
        } catch {
            tcp.close()
            beamOverLog.info("Peer-to-peer Wi-Fi: handshake failed: \(Tcp.describe(error), privacy: .public)")
        }
    }

    func accept(timeout: Double) async throws -> SecureStream {
        defer { listener.cancel() }
        transferQueue.asyncAfter(deadline: .now() + timeout) { [accepted] in
            accepted.finish(.failure(BeamOverError(String(localized: "The other device didn't connect"))))
        }
        return try await accepted.value()
    }

    /// A connection `accept` returned stays.
    func close() {
        lock.lock()
        closed = true
        let running = handshakes.values
        handshakes = [:]
        lock.unlock()
        listener.cancel()
        running.forEach { $0.cancel() }
        accepted.finish(.failure(CancellationError()))
    }
}
