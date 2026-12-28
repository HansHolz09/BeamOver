import Foundation
import BeamOverCore

struct LocalSendDevice: Identifiable, Equatable {
    /// "ls:" + certificate fingerprint; never collides with BeamOver's "id:"/"addr:" keys.
    let id: String
    let fingerprint: String
    let name: String
    /// Both tell a LocalSend twin of a listed BeamOver device (`PeerDirectory.visibleLocalSend`).
    var address: String = ""
    var beamOverId: String?
}

extension LocalSendDevice {
    @MainActor
    static func visible(_ devices: [LocalSendDevice], besides beamOverPeers: [NearbyPeer]) -> [LocalSendDevice] {
        withoutBeamOverTwins(devices, besides: beamOverPeers) { LocalSendCandidate(id: $0.id, name: $0.name, address: $0.address, beamOverId: $0.beamOverId) }
    }
}
