import Foundation
import Network
import BeamOverCore

enum Tcp {
    /// Room for SYN retransmissions to a dozing peer.
    static let lanTimeout: Double = 6
    /// One SYN retransmission (after 1 s) fits.
    static let attemptTimeout: Double = 3

    /// Notices a vanished peer (hotspot gone, out of range) within about half a minute.
    static func keepAliveOptions() -> NWProtocolTCP.Options {
        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true
        tcp.enableKeepalive = true
        tcp.keepaliveIdle = 10
        tcp.keepaliveInterval = 5
        tcp.keepaliveCount = 3
        return tcp
    }

    static func options() -> NWProtocolTCP.Options {
        let tcp = keepAliveOptions()
        tcp.connectionTimeout = Int(attemptTimeout)
        tcp.connectionDropTime = 30
        return tcp
    }

    static func parameters(wifiOnly: Bool) -> NWParameters {
        let parameters = NWParameters(tls: nil, tcp: options())
        if wifiOnly { parameters.restrictToLocalNetwork() }
        parameters.serviceClass = .responsiveData
        return parameters
    }

    /// `patient`: waits for a way to the peer instead of failing at once (peer-to-peer Wi-Fi comes up on demand).
    static func open(_ connection: NWConnection, timeout: Double, patient: Bool = false, on queue: DispatchQueue = transferQueue) async throws {
        let pending = Pending<Void>()
        // The handler holds the connection, which holds the handler.
        defer { connection.stateUpdateHandler = nil }
        connection.stateUpdateHandler = { state in
            switch state {
            case .ready: pending.finish(.success(()))
            case .waiting(let error):
                if patient {
                    beamOverLog.info("TCP waiting for a way to the peer: \(String(describing: error), privacy: .public)")
                    break
                }
                let denied = connection.currentPath?.unsatisfiedReason == .localNetworkDenied
                if pending.finish(.failure(denied ? LocalNetworkDenied() : error)) { connection.cancel() }
            case .failed(let error): if pending.finish(.failure(error)) { connection.cancel() }
            case .cancelled: pending.finish(.failure(CancellationError()))
            default: break
            }
        }
        let timer = DispatchWorkItem { if pending.finish(.failure(BeamOverError(.timedOut))) { connection.cancel() } }
        queue.asyncAfter(deadline: .now() + timeout, execute: timer)
        defer { timer.cancel() }
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                pending.attach(continuation)
                connection.start(queue: queue)
            }
        } onCancel: {
            pending.finish(.failure(CancellationError()))
            connection.cancel()
        }
    }

    /// Only to addresses in this device's own networks: the peer must not make it connect anywhere else.
    static func connectOverLan(to endpoint: TcpEndpoint, key: String) async throws -> SecureStream {
        let networks = Interfaces.wifiNetworks()
        return try await connect(addresses: endpoint.addresses.filter { Ipv4.shared.isIn(address: $0, networks: networks) }, port: endpoint.port,
                                 key: key, wifiOnly: true, timeout: lanTimeout)
    }

    /// Tries every address in parallel and repeats until `timeout`: DHCP on a fresh hotspot can take a moment. `giveUp` is polled
    /// between rounds.
    static func connect(addresses: [String], port: Int32, key: String, wifiOnly: Bool, timeout: Double,
                        giveUp: @escaping @Sendable () async -> String? = { nil }) async throws -> SecureStream {
        var unique: [String] = []
        for address in addresses where !unique.contains(address) { unique.append(address) }
        guard !unique.isEmpty else { throw BeamOverError(.missingAddress) }
        beamOverLog.info("TCP connect to \(unique.joined(separator: ", "), privacy: .public) port \(port) for \(timeout) s")
        var deadline = Date().addingTimeInterval(timeout)
        var lastError: Error?
        var round = 0
        var deniedLastRound = false
        while Date() < deadline {
            try Task.checkCancellation()
            round += 1
            let first = FirstOnly()
            let (winner, errors): (SecureStream?, [Error]) = await withTaskGroup(of: Result<SecureStream, Error>.self) { group in
                for address in unique {
                    group.addTask {
                        do { return .success(try await attempt(address, port: port, key: key, wifiOnly: wifiOnly, first: first)) }
                        catch { return .failure(error) }
                    }
                }
                var found: SecureStream?
                var errors: [Error] = []
                for await result in group {
                    switch result {
                    case .success(let connection):
                        if found == nil { found = connection; group.cancelAll() } else { connection.close() }
                    case .failure(let error):
                        errors.append(error)
                    }
                }
                return (found, errors)
            }
            if let winner {
                beamOverLog.info("TCP connected after \(round) round(s)")
                return winner
            }
            // iOS also reports "denied" while its Local Network alert is still on screen: leave the user time to answer.
            deniedLastRound = errors.contains { $0 is LocalNetworkDenied }
            if deniedLastRound {
                beamOverLog.info("TCP connect: local network access not (yet) granted")
                deadline = max(deadline, Date().addingTimeInterval(min(25, max(0, 25 - Double(round) * 0.5))))
            }
            lastError = errors.first(where: { !($0 is CancellationError) }) ?? lastError
            if round == 1 || round % 5 == 0 {
                beamOverLog.info("TCP round \(round) failed: \(errors.map { describe($0) }.joined(separator: ", "), privacy: .public)")
            }
            if let reason = await giveUp() { throw BeamOverError(reason) }
            try await Task.sleep(for: .milliseconds(400))
        }
        if deniedLastRound {
            beamOverLog.error("TCP connect: local network access denied")
            throw LocalNetworkDenied()
        }
        let reason = lastError.map(describe) ?? String(localized: "timeout", comment: "Short reason in parentheses: a connection attempt timed out")
        beamOverLog.error("TCP connect gave up: \(reason, privacy: .public)")
        throw BeamOverError(String(localized: "Device not reachable over Wi-Fi (\(reason))", comment: "%@ is a short reason such as “connection refused”"))
    }

    /// This device has no way to the address at all; the peer was never asked.
    static func hasNoPath(_ error: Error) -> Bool {
        if case .posix(let code)? = error as? NWError { return code == .ENETDOWN || code == .ENETUNREACH }
        return error is LocalNetworkDenied
    }

    /// Shown in parentheses.
    static func describe(_ error: Error) -> String {
        if let error = error as? NWError, case .posix(let code) = error {
            switch code {
            case .ECONNREFUSED: return String(localized: "connection refused", comment: "Short reason in parentheses")
            case .EHOSTUNREACH, .ENETUNREACH: return String(localized: "no route", comment: "Short reason in parentheses: the network has no route to the device")
            case .ETIMEDOUT: return String(localized: "timeout", comment: "Short reason in parentheses: a connection attempt timed out")
            case .ENETDOWN: return String(localized: "Wi-Fi not ready", comment: "Short reason in parentheses")
            default: return "\(code)"
            }
        }
        if let error = error as? BeamOverError {
            return error.code == FailureCode.timedOut ? String(localized: "timeout", comment: "Short reason in parentheses: a connection attempt timed out") : error.message
        }
        if let error = error as? NWError { return "\(error)" }
        return error.localizedDescription
    }

    private static func attempt(_ address: String, port: Int32, key: String, wifiOnly: Bool, first: FirstOnly) async throws -> SecureStream {
        guard let nwPort = NWEndpoint.Port(rawValue: UInt16(truncatingIfNeeded: port)) else { throw BeamOverError(.invalidPort) }
        let connection = NWConnection(host: NWEndpoint.Host(address), port: nwPort, using: parameters(wifiOnly: wifiOnly))
        do {
            try await open(connection, timeout: attemptTimeout)
            return try await StreamHandshake.connect(TcpConnection(connection), key: key, first: first)
        } catch {
            connection.cancel()
            throw error
        }
    }
}
