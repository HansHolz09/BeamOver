import CoreBluetooth
import BeamOverCore

/// An open control link and who proved to be at its other end.
struct Connected: @unchecked Sendable {
    let link: ControlLink
    let peer: PeerInfo
}

/// Opens the control link of a send: over the LAN (milliseconds) if the device is seen there, else or if that fails over Bluetooth
/// (about two seconds). Devices whose LAN route keeps failing go over Bluetooth right away.
@MainActor
struct ControlPath {
    let peer: NearbyPeer
    let ble: BleHub
    let lan: LanHub
    let identity: Identity
    let tag: String

    /// `sessionId`: the id this send already talked to, for a further link of the same send.
    func open(sessionId: String? = nil) async throws -> Connected {
        var impostor: Error?
        if let advert = peer.lan,
           identity.routes(to: advert.id).get(route: .lan).verdict(now: Identity.now)?.boolValue != false {
            do {
                return try await openLan(advert, sessionId: sessionId)
            } catch {
                try Task.checkCancellation()
                if error.failureCode == .wrongDevice { impostor = error }
                if !seenOnBluetooth { throw error }
            }
        }
        do {
            return try await openBluetooth(sessionId: sessionId)
        } catch {
            try Task.checkCancellation()
            // That another device answered matters more than why Bluetooth failed.
            throw impostor ?? error
        }
    }

    /// Anybody can announce the short key of another device: if the wrong one answers, the next record with that key gets its chance.
    private func openLan(_ advert: LanAdvert, sessionId: String?, isRetry: Bool = false) async throws -> Connected {
        let started = Date()
        do {
            let connected = try await connect(LanClient(advert), advertisedId: advert.id, sessionId: sessionId)
            beamOverLog.info("\(tag, privacy: .public): control over LAN, open \(Self.millis(since: started)) ms")
            return connected
        } catch {
            try Task.checkCancellation()
            beamOverLog.error("\(tag, privacy: .public): LAN control failed after \(Self.millis(since: started)) ms: \(error.localizedDescription, privacy: .public)")
            if error.failureCode == .wrongDevice, let other = lan.refuse(advert, for: peer.id) {
                // If the other one fails, it matters more that another device answered.
                guard !isRetry, let connected = try? await openLan(other, sessionId: sessionId, isRetry: true) else { throw error }
                return connected
            }
            lan.unreachable(peer.id)
            throw error
        }
    }

    var seenOnBluetooth: Bool { peer.peripheral != nil || ble.currentPeripheral(for: peer.id) != nil }

    func openBluetooth(sessionId: String? = nil) async throws -> Connected {
        guard let peripheral = ble.currentPeripheral(for: peer.id) ?? peer.peripheral else {
            throw BeamOverError(deviceNotResponding)
        }
        do {
            return try await open(peripheral, sessionId: sessionId)
        } catch where error.failureCode == .wrongDevice {
            ble.refuse(peripheral)
            guard let other = ble.currentPeripheral(for: peer.id), other.identifier != peripheral.identifier,
                  let connected = try? await open(other, sessionId: sessionId) else {
                try Task.checkCancellation()
                throw error
            }
            return connected
        }
    }

    private func open(_ peripheral: CBPeripheral, sessionId: String?) async throws -> Connected {
        if peripheral.state != .disconnected { try await ble.settle(peripheral) }
        let started = Date()
        let connected = try await connect(CentralLink(peripheral: peripheral, hub: ble), advertisedId: nil, sessionId: sessionId)
        beamOverLog.info("\(tag, privacy: .public): control over Bluetooth, open \(Self.millis(since: started)) ms")
        ble.learn(connected.peer)
        return connected
    }

    private func connect(_ transport: any ClientTransport, advertisedId: String?, sessionId: String?) async throws -> Connected {
        guard let me = identity.me else { throw BeamOverError(connectionLost) }
        let link = ControlLink(transport, me: me, wanted: WantedPeer.companion.of(
            key: peer.idKey, advertisedId: advertisedId, sessionId: sessionId, devices: identity.knownDevices, contacts: identity.contacts))
        return Connected(link: link, peer: try await link.open())
    }

    private static func millis(since start: Date) -> Int { Int(Date().timeIntervalSince(start) * 1000) }

    /// Opens the link while `prepare` gets the content ready; whichever fails first ends both. `waiting` runs if the link stands first.
    func open<T: Sendable>(waiting: @escaping () -> Void, prepare: @escaping @Sendable () async throws -> T) async throws -> (Connected, T) {
        let parts = Parts<T>()
        do {
            try await withThrowingTaskGroup(of: Void.self) { group in
                group.addTask { @MainActor in
                    parts.connected = try await open()
                    if parts.content == nil { waiting() }
                }
                group.addTask { @MainActor in parts.content = try await prepare() }
                while try await group.next() != nil {} // the first error leaves here and cancels the other task
            }
            try Task.checkCancellation()
        } catch {
            parts.connected?.link.close()
            throw error
        }
        guard var connected = parts.connected, let content = parts.content else { throw BeamOverError(connectionLost) }
        // A long wait (a video coming from iCloud) can outlast the link. Nothing was offered over it yet.
        if connected.link.isDisconnected {
            beamOverLog.info("\(tag, privacy: .public): the link went down while the content got ready, opening it again")
            connected.link.close()
            connected = try await open(sessionId: connected.peer.id)
        }
        return (connected, content)
    }

    @MainActor
    private final class Parts<T> {
        var connected: Connected?
        var content: T?
    }

    /// Tells the peer of a running session that it is over, when no connection to it is left. Best effort.
    func tellFailure(to id: String, sessionId: String, reason: String, code: FailureCode?) async {
        await Task { @MainActor in
            let connected = try? await withTimeout(8) { try await open(sessionId: id) }
            guard let connected else { return }
            await connected.link.sendFailure(sessionId: sessionId, reason: reason, code: code)
            connected.link.close()
        }.value
    }
}
