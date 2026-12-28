import Foundation
import BeamOverCore

/// The app's way over a receiver's Wi-Fi.
@MainActor
final class HotspotJoin: HotspotRoute {
    private let engine: BeamOverEngine
    private let owner: String
    private var lease: HotspotLease?

    init(engine: BeamOverEngine, owner: String) {
        self.engine = engine
        self.owner = owner
    }

    var isBlocked: Bool { engine.localSend.hasTransfers }

    func reserve(hasOther: Bool, waiting: () async throws -> Void) async throws {
        lease = try await engine.reserveWifi(owner: owner, hasOther: hasOther, waiting: waiting)
    }

    func connect(to ready: BeamOverMessage.HotspotReady, key: String, retrying: (Int, Int) -> Void, joined: () -> Void,
                 giveUp: @escaping @Sendable () async -> String?) async throws -> SecureStream {
        guard let lease else { throw CancellationError() }
        let gateways = try await engine.joinQuietly(lease, wifi: ready.wifi, onRetry: retrying)
        joined()
        return try await Tcp.connect(addresses: ready.endpoint.addresses + gateways, port: ready.endpoint.port, key: key,
                                     wifiOnly: true, timeout: 30, giveUp: giveUp)
    }

    func isRefusal(_ error: Error) -> Bool { (error as? BeamOverError)?.message == HotspotJoiner.declined }

    func release() {
        lease?.release()
        lease = nil
    }
}
