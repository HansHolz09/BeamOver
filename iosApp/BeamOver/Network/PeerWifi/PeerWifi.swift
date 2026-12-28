import Foundation
import Network
#if os(macOS)
import CoreWLAN
#endif

/// Route.peerWifi: file bytes between two Apple devices over peer-to-peer Wi-Fi (AWDL), which needs no common network. The link slows
/// the normal Wi-Fi down, so nothing here runs outside a transfer.
///
/// The receiver listens and the sender connects, because Network framework sends faster on outgoing connections than on accepted ones.
enum PeerWifi {
    /// Declared in `NSBonjourServices`. Not `_beamover._tcp`: device lists browse that one.
    static let serviceType = "_beamover-peer._tcp"
    /// Finding and connecting usually takes 1–2 s, once 8.6 s on an iPad right after writing 3 GB.
    static let connectTimeout: Double = 15
    static let attemptTimeout: Double = 5
    /// Longer than `connectTimeout`: the sender's next offer ends the wait, not this limit.
    static let acceptTimeout: Double = 25
    static let listenTimeout: Double = 5

    /// iOS doesn't tell whether Wi-Fi is on; there a failed attempt moves on to the next route.
    static var available: Bool {
        #if os(macOS)
        CWWiFiClient.shared().interface()?.powerOn() ?? false
        #else
        true
        #endif
    }

    static func parameters() -> NWParameters {
        let tcp = Tcp.options()
        tcp.connectionTimeout = Int(attemptTimeout) // the default would leave the rest of an attempt idle
        let parameters = NWParameters(tls: nil, tcp: tcp)
        parameters.serviceClass = .responsiveData
        parameters.includePeerToPeer = true
        parameters.prohibitedInterfaceTypes = [.cellular]
        return parameters
    }

    /// `onlyDirect`: not over the network both are in, where the same service can be found, too.
    static func connect(service: String, key: String, onlyDirect: Bool) async throws -> SecureStream {
        let search = PeerWifiSearch(service: service, key: key, onlyDirect: onlyDirect && !TestSwitches.peerWifiAnyInterface)
        defer { search.stop() }
        return try await search.run(timeout: connectTimeout)
    }

    /// "awdl0", "en0" …, for the log.
    static func interface(of connection: NWConnection) -> String {
        guard let path = connection.currentPath else { return "?" }
        // en0 and awdl0 are both "Wi-Fi"; link-local addresses carry the interface.
        for endpoint in [path.localEndpoint, path.remoteEndpoint] {
            if case .hostPort(let host, _)? = endpoint, let name = host.interface?.name { return name }
        }
        return path.availableInterfaces.first { path.usesInterfaceType($0.type) }?.name ?? "?"
    }
}

/// The latest reason a setup step did not work yet, for the message when time is up.
final class LastError: @unchecked Sendable {
    private let lock = NSLock()
    private var stored: Error?
    var error: Error? {
        get { lock.withLock { stored } }
        set { lock.withLock { stored = newValue } }
    }
}
