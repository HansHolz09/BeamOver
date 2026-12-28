import CoreBluetooth
import BeamOverCore

extension BleHub {
    /// Pauses scanning while we join a peer's Wi-Fi: both share the radio, and the scan makes the Wi-Fi scan miss a fresh network.
    func holdScan() {
        scanHolds += 1
        if centralManager.isScanning { centralManager.stopScan() }
    }

    func releaseScan() {
        scanHolds = max(0, scanHolds - 1)
        if scanHolds == 0 { startScanning() }
    }

    func startScanning() {
        guard wantsScan, scanHolds == 0, centralManager.state == .poweredOn, !centralManager.isScanning else { return }
        centralManager.scanForPeripherals(withServices: [beamOverService], options: [CBCentralManagerScanOptionAllowDuplicatesKey: true])
    }

    /// Nil while the address is hidden (iOS peer without INFO yet).
    func peer(_ address: UUID, _ sighting: Sighting) -> NearbyPeer? {
        let key: String
        var name: String
        let platform: Platform?
        let kind: DeviceKind?
        if let advert = sighting.advert {
            key = advert.idKey
            name = advert.name
            if name.isEmpty { name = identities[key]?.name ?? "" }
            platform = .android
            kind = identities[key]?.kind
        } else {
            guard let resolved = names.cached(address) else { return nil }
            key = NearbyPeer.key(deviceId: resolved.id) ?? NearbyPeer.key(address: address)
            name = resolved.name
            platform = resolved.platform
            kind = resolved.kind
        }
        guard !name.isEmpty else { return nil }
        return NearbyPeer(id: key, name: name, platform: platform, kind: kind, lastSeen: sighting.lastSeen,
                          peripheral: sighting.peripheral)
    }

    /// The address seen last, but one that was refused only where there is no other.
    private func current() -> [String: NearbyPeer] {
        var best: [String: (peer: NearbyPeer, isRefused: Bool)] = [:]
        for (address, sighting) in seen {
            guard let peer = peer(address, sighting) else { continue }
            let isRefused = refused[address].map { $0 > Date() } ?? false
            if let other = best[peer.id], isRefused == other.isRefused ? other.peer.lastSeen >= peer.lastSeen : isRefused { continue }
            best[peer.id] = (peer, isRefused)
        }
        return best.mapValues(\.peer)
    }

    /// Anybody can copy the short key in an advert, and advertise it more often than its owner does.
    func refuse(_ peripheral: CBPeripheral) {
        refused = refused.filter { $0.value > Date() }
        refused[peripheral.identifier] = Date().addingTimeInterval(300)
        publish()
    }

    func publish() {
        let best = current()
        for peer in best.values { identities[peer.id] = (peer.name, peer.platform, peer.kind ?? identities[peer.id]?.kind) }
        let list = best.values.sorted { ($0.name.localizedLowercase, $0.id) < ($1.name.localizedLowercase, $1.id) }
        if list != peers || zip(list, peers).contains(where: { $0.peripheral !== $1.peripheral }) { peers = list }
    }

    /// Android peers' INFO is never read for the list, so a send is the first to learn their kind.
    func learn(_ info: PeerInfo) {
        guard let key = NearbyPeer.key(deviceId: info.id), let kind = info.kind, let known = identities[key], known.kind != kind else { return }
        identities[key] = (known.name, known.platform, kind)
        publish()
    }

    /// Addresses rotate.
    func currentPeripheral(for key: String) -> CBPeripheral? { current()[key]?.peripheral }

    /// Nil if the peripheral is gone, already connected by us, or a transfer runs.
    func lookupTarget(_ address: UUID) -> CBPeripheral? {
        // They carry their name in the advertisement.
        guard active, centralManager.state == .poweredOn, centralLinks[address] == nil, !isBusy(),
              let sighting = seen[address], sighting.advert == nil else { return nil }
        return sighting.peripheral
    }

    /// Ends a running name lookup.
    func releaseForSend() async { await names.release() }

    /// Waits until the last connection to it is gone, at most 1.6 s: its late disconnect callback would hit the next link.
    func settle(_ peripheral: CBPeripheral) async throws {
        let deadline = Date().addingTimeInterval(1.5)
        while peripheral.state != .disconnected, Date() < deadline { try await Task.sleep(for: .milliseconds(50)) }
        try await Task.sleep(for: .milliseconds(100))
    }

    func register(_ link: CentralLink, for peripheral: CBPeripheral) { centralLinks[peripheral.identifier] = link }
    /// A late close of an older link must not drop its successor.
    func unregister(_ link: CentralLink) {
        if centralLinks[link.peripheral.identifier] === link { centralLinks.removeValue(forKey: link.peripheral.identifier) }
    }
}

extension BleHub: @preconcurrency CBCentralManagerDelegate {
    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        state = central.state
        if central.state == .poweredOn { powerAlert = nil; startScanning(); return }
        // CoreBluetooth drops every connection without didDisconnectPeripheral.
        let dropped = Array(centralLinks.values)
        centralLinks.removeAll()
        dropped.forEach { $0.didDisconnect(BeamOverError(bluetoothOffMessage)) }
        seen.removeAll(); publish()
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral, advertisementData: [String: Any], rssi RSSI: NSNumber) {
        let address = peripheral.identifier
        let before = seen[address]
        var sighting = before ?? Sighting(peripheral: peripheral, lastSeen: Date())
        sighting.peripheral = peripheral
        sighting.lastSeen = Date()
        if let data = advertisementData[CBAdvertisementDataManufacturerDataKey] as? Data,
           let advert = AndroidAdvert(manufacturerData: data) {
            sighting.advert = advert
        } else if sighting.advert == nil {
            // Shown only once INFO was read.
            names.request(address)
        } // an Android packet without manufacturer data keeps what we have
        seen[address] = sighting
        if before == nil || before?.advert != sighting.advert || before?.peripheral !== peripheral { publish() }
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        centralLinks[peripheral.identifier]?.didConnect()
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        centralLinks[peripheral.identifier]?.didDisconnect(error)
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        centralLinks[peripheral.identifier]?.didDisconnect(error)
    }
}

/// Company 0xFFFF, then [0x02][4 id bytes][UTF-8 name].
struct AndroidAdvert: Equatable {
    let name: String
    let idKey: String

    init?(manufacturerData data: Data) {
        let bytes = [UInt8](data)
        guard bytes.count >= 7, bytes[0] == 0xFF, bytes[1] == 0xFF, bytes[2] == 0x02 else { return nil }
        name = String(decoding: bytes[7...], as: UTF8.self)
        idKey = "id:" + bytes[3..<7].map { String(format: "%02x", $0) }.joined()
    }
}
