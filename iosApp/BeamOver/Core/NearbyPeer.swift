import CoreBluetooth
import BeamOverCore

/// One per identity, even if it shows up under several Bluetooth addresses.
struct NearbyPeer: Identifiable, Hashable {
    /// "id:" + the first 8 hex chars of the device id, or "addr:" + the address if unknown.
    let id: String
    var name: String
    var platform: Platform?
    var kind: DeviceKind?
    var lastSeen: Date
    /// The most recently seen address; nil if only the LAN sees it.
    var peripheral: CBPeripheral?
    /// Sends then take the LAN control channel.
    var lan: LanAdvert?
    /// To spot its LocalSend twin.
    var addresses: [String] = []

    static func == (a: NearbyPeer, b: NearbyPeer) -> Bool {
        a.id == b.id && a.name == b.name && a.platform == b.platform && a.kind == b.kind && (a.lan == nil) == (b.lan == nil)
    }
    func hash(into hasher: inout Hasher) { hasher.combine(id) }

    /// Android adverts carry only the first 4 bytes of the id.
    static func key(deviceId: String) -> String? {
        let hex = deviceId.lowercased().prefix(8)
        guard hex.count == 8, hex.allSatisfy(\.isHexDigit) else { return nil }
        return "id:" + hex
    }

    static func key(address: UUID) -> String { "addr:" + address.uuidString }
}

extension NearbyPeer {
    var idKey: String? { id.hasPrefix("id:") ? String(id.dropFirst(3)) : nil }

    /// One bubble per device, whether Bluetooth, the LAN or both see it.
    static func merged(bluetooth: [NearbyPeer], lan: [String: LanAdvert]) -> [NearbyPeer] {
        if lan.isEmpty { return bluetooth }
        let byKey = Dictionary(bluetooth.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        let ble = bluetooth.map { BeamOverSighting(key: $0.id, idKey: $0.idKey, name: $0.name, platform: $0.platform, kind: $0.kind, addresses: $0.addresses) }
        let onLan = lan.map { key, advert in
            BeamOverSighting(key: key, idKey: advert.key, name: advert.name, platform: advert.platform, kind: advert.kind, addresses: advert.addresses)
        }
        return PeerDirectory.shared.merge(bluetooth: ble, lan: onLan).map { merged in
            let seen = byKey[merged.key]
            return NearbyPeer(id: merged.key, name: merged.name, platform: merged.platform, kind: merged.kind,
                              lastSeen: seen?.lastSeen ?? Date(), peripheral: seen?.peripheral,
                              lan: merged.onLan ? lan[merged.key] : nil, addresses: merged.addresses)
        }
    }

    var directoryEntry: MergedPeer {
        MergedPeer(key: id, idKey: idKey, name: name, platform: platform, kind: kind,
                   onBluetooth: peripheral != nil, onLan: lan != nil, addresses: addresses)
    }
}

@MainActor
func withoutBeamOverTwins<T: Identifiable>(_ devices: [T], besides beamOverPeers: [NearbyPeer], candidate: (T) -> LocalSendCandidate) -> [T] where T.ID == String {
    guard !beamOverPeers.isEmpty, !devices.isEmpty else { return devices }
    let kept = Set(PeerDirectory.shared.visibleLocalSend(candidates: devices.map(candidate), beamOver: beamOverPeers.map(\.directoryEntry)).map(\.id))
    return devices.filter { kept.contains($0.id) }
}
