import Foundation
import Network

/// The system asks for "Local Network" access when an app first talks to a LAN address. Triggering that at launch keeps the prompt from
/// interrupting the first transfer.
enum LocalNetworkPermission {
    private static var requested = false

    static func requestIfNeeded() {
        guard !requested, !Interfaces.wifiNetworks().isEmpty else { return }
        requested = true
        let connection = NWConnection(host: "255.255.255.255", port: 9, using: .udp)
        connection.stateUpdateHandler = { state in
            if case .ready = state { connection.send(content: Data([0]), completion: .idempotent) }
        }
        connection.start(queue: transferQueue)
        transferQueue.asyncAfter(deadline: .now() + 3) { connection.cancel() }
    }

    /// Nil when it stays unclear. There is no API: a UDP "connection" to the router reports `localNetworkDenied`, also while the system
    /// prompt is still open.
    static func isDenied() async -> Bool? {
        guard let target = Interfaces.wifiGateway() ?? Interfaces.gatewayCandidates(of: Interfaces.wifiNetworks()).first else { return nil }
        let parameters = NWParameters.udp
        parameters.restrictToLocalNetwork()
        let connection = NWConnection(host: NWEndpoint.Host(target), port: 9, using: parameters)
        return await withCheckedContinuation { continuation in
            // Every callback runs on transferQueue, so `finished` needs no lock.
            var finished = false
            let finish: (Bool?) -> Void = { result in
                guard !finished else { return }
                finished = true
                connection.cancel()
                continuation.resume(returning: result)
            }
            connection.stateUpdateHandler = { state in
                switch state {
                case .ready: finish(false)
                case .waiting: finish(connection.currentPath?.unsatisfiedReason == .localNetworkDenied ? true : nil)
                case .failed: finish(nil)
                default: break
                }
            }
            connection.start(queue: transferQueue)
            transferQueue.asyncAfter(deadline: .now() + 2) { finish(nil) }
        }
    }
}
