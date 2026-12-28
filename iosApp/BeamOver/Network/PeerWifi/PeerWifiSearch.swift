import Foundation
import Network

/// Connects over every interface the service shows up on (`onlyDirect`: only AWDL), side by side; the first that passes the handshake wins.
final class PeerWifiSearch: @unchecked Sendable {
    private let service: String
    private let key: String
    private let onlyDirect: Bool
    private let browser: NWBrowser
    private let connected = Pending<SecureStream>()
    private let last = LastError()
    private let first = FirstOnly()
    // Only touched on `transferQueue`.
    private var tried: Set<String> = []
    private var attempts: [Task<Void, Never>] = []
    private var stopped = false

    init(service: String, key: String, onlyDirect: Bool) {
        self.service = service
        self.key = key
        self.onlyDirect = onlyDirect
        let parameters = NWParameters()
        parameters.includePeerToPeer = true
        browser = NWBrowser(for: .bonjour(type: PeerWifi.serviceType, domain: nil), using: parameters)
    }

    func run(timeout: Double) async throws -> SecureStream {
        beamOverLog.info("Peer-to-peer Wi-Fi: looking for \(self.service, privacy: .public) for \(timeout) s")
        browser.browseResultsChangedHandler = { [weak self] results, _ in self?.found(results) }
        browser.stateUpdateHandler = { [last] state in
            switch state {
            case .waiting(let error), .failed(let error):
                beamOverLog.error("Peer-to-peer Wi-Fi: browser: \(String(describing: error), privacy: .public)")
                last.error = error
            default: break
            }
        }
        browser.start(queue: transferQueue)
        transferQueue.asyncAfter(deadline: .now() + timeout) { [connected, last] in
            connected.finish(.failure(Self.failure(last.error)))
        }
        return try await connected.value()
    }

    private static func failure(_ error: Error?) -> Error {
        if case .dns(let code)? = error as? NWError, code == DNSServiceErrorType(kDNSServiceErr_PolicyDenied) { return LocalNetworkDenied() }
        if error is LocalNetworkDenied { return LocalNetworkDenied() }
        let reason = Tcp.describe(error ?? BeamOverError(.timedOut))
        return BeamOverError(String(localized: "Device not reachable over Wi-Fi (\(reason))", comment: "%@ is a short reason such as “connection refused”"))
    }

    private func found(_ results: Set<NWBrowser.Result>) {
        guard !stopped else { return }
        for result in results {
            guard case .service(let name, _, _, _) = result.endpoint, name == service else { continue }
            for interface in result.interfaces where !onlyDirect || interface.name.hasPrefix("awdl") {
                attempt(result.endpoint, over: interface)
            }
            // And once with the system's own choice of the interface.
            if !onlyDirect { attempt(result.endpoint, over: nil) }
        }
    }

    private func attempt(_ endpoint: NWEndpoint, over interface: NWInterface?) {
        guard tried.insert(interface?.name ?? "").inserted else { return }
        beamOverLog.info("Peer-to-peer Wi-Fi: found, connecting over \(interface?.name ?? "any interface", privacy: .public)")
        attempts.append(Task { [weak self] in
            while !Task.isCancelled {
                guard let self else { return }
                do {
                    let parameters = PeerWifi.parameters()
                    parameters.requiredInterface = interface
                    let connection = NWConnection(to: endpoint, using: parameters)
                    try await Tcp.open(connection, timeout: PeerWifi.attemptTimeout, patient: true)
                    let stream = try await StreamHandshake.connect(TcpConnection(connection), key: self.key, first: self.first)
                    beamOverLog.info("Peer-to-peer Wi-Fi: connected over \(PeerWifi.interface(of: connection), privacy: .public)")
                    if !self.connected.finish(.success(stream)) { stream.close() }
                    return
                } catch {
                    if !(error is CancellationError) { self.last.error = error }
                }
                try? await Task.sleep(for: .milliseconds(300))
            }
        })
    }

    func stop() {
        browser.cancel()
        transferQueue.async { [self] in
            stopped = true
            attempts.forEach { $0.cancel() }
            attempts = []
        }
        connected.finish(.failure(CancellationError()))
    }
}
