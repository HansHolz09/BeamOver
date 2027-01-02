import Foundation
import BeamOverCore

extension LocalSendHub {
    func startMulticast(_ run: Int) {
        multicast?.close()
        multicastReady = false
        guard !multicastBlocked else { return }
        let socket = LocalSendMulticast(onDatagram: { [weak self] data, source in
            Task { await self?.datagram(data, from: source, run: run) }
        }, onState: { [weak self] state in
            Task { await self?.multicastState(state, run: run) }
        })
        multicast = socket
        socket?.start()
    }

    private func multicastState(_ state: LocalSendMulticast.State, run: Int) {
        guard run == generation else { return }
        switch state {
        case .ready:
            localSendLog.info("Multicast ready")
            multicastReady = true
            if receives, let multicast, let receiver {
                let local = receiver.local
                Task { await LocalSendProbe.announce(local, on: multicast) }
            }
        case .blocked:
            // Expected without Apple's multicast entitlement.
            if !multicastBlocked {
                localSendLog.notice("Multicast not permitted (no multicast entitlement); finding devices by subnet scan")
                emit(.multicastBlocked)
            }
            multicastBlocked = true
            multicast = nil
            multicastReady = false
        case .failed(let reason):
            localSendLog.error("Multicast failed: \(reason, privacy: .public)")
            multicast = nil
            multicastReady = false
            // The rounds scan again, and the next one tries a new socket.
            multicastHeard = false
        }
    }

    private func datagram(_ data: Data, from source: String, run: Int) {
        guard run == generation, let receiver else { return }
        if !multicastHeard {
            multicastHeard = true
            localSendLog.debug("Multicast heard after \(localSendNow() - self.discoveryStarted) ms")
        }
        let action = LocalSendBridge.shared.onDatagram(local: receiver.local, datagram: data, sourceAddress: source, networks: Interfaces.wifiNetworks(),
                                                       serverRunning: server != nil && receives, nowMillis: localSendNow())
        if let peer = action.peer { record(peer) }
        // Whoever is turned away announces itself again.
        if let answer = action.answer, let identity, answering < Self.maxAnswering {
            let local = receiver.local
            answering += 1
            Task {
                await self.answer(answer, local: local, identity: identity, run: run)
                answering -= 1
            }
        }
    }

    /// If the register request fails, answers with the UDP fallback.
    func answer(_ call: RegisterCall, local: DeviceInfo, identity: LocalSendIdentity, run: Int) async {
        if let peer = await LocalSendProbe.register(call, local: local, identity: identity) {
            guard run == generation else { return }
            record(peer)
        } else if run == generation, let fallback = call.udpFallback {
            multicast?.send(LocalSendBridge.shared.data(bytes: fallback))
        }
    }

    /// Every second while there is a session or somebody looks for devices; the timeouts are far longer than the idle pace.
    func tickLoop(_ run: Int) -> Task<Void, Never> {
        Task {
            while !Task.isCancelled {
                let idle = !searching && receiver?.activeSessionId == nil
                try? await Task.sleep(for: .seconds(idle ? 5 : 1), tolerance: .seconds(idle ? 2 : 0.1))
                guard run == generation, let receiver else { return }
                let now = localSendNow()
                if let end = receiver.tick(nowMillis: now) { finish(end) }
                if registry.expire(nowMillis: now) { emit(.peers(registry.peers())) }
            }
        }
    }

    func discoveryLoop(_ run: Int) -> Task<Void, Never> {
        Task {
            while !Task.isCancelled, run == generation {
                nextRound()
                try? await Task.sleep(for: Self.roundInterval, tolerance: .seconds(3))
            }
        }
    }

    /// Announces, asks every known device directly, and scans as `LocalSendDiscovery.scanPlan` says. Scans and direct probes register BeamOver
    /// with the devices, which is how they learn about it without multicast.
    func discoveryRound(_ run: Int, index: Int) async {
        guard run == generation, let receiver, let identity else { return }
        let local = receiver.local
        let discovery = LocalSendDiscovery.shared
        if multicast == nil, !multicastBlocked { startMulticast(run) }
        let before = registry.sightings
        let known = knownAddresses()
        async let direct: Void = probeKnown(known, local: local, identity: identity, run: run)
        async let burst: Void = announce(local)
        let idle = index > 0 && !searching
        if idle, multicastHeard || !receives { scanSkipped = true }
        // Sending only, a scan tells nobody about BeamOver: the later ones serve the list alone.
        switch idle && !receives ? .none : discovery.scanPlan(round: Int32(index), multicastHeard: multicastHeard, scanEvery: searching ? 1 : Self.idleScanEvery) {
        case .now:
            await scan(local: local, identity: identity, preferred: known.map(\.address), run: run)
        case .ifSilent:
            try? await Task.sleep(for: .milliseconds(discovery.SCAN_GRACE_MILLIS))
            if !Task.isCancelled, run == generation, discovery.shouldScan(sightingsBefore: before, sightingsNow: registry.sightings) {
                await scan(local: local, identity: identity, preferred: known.map(\.address), run: run)
            }
        default:
            break
        }
        await direct
        await burst
    }

    private func announce(_ local: DeviceInfo) async {
        guard receives, multicastReady, let multicast else { return }
        await LocalSendProbe.announce(local, on: multicast)
    }

    /// The listed peers, and the devices seen on this network in the last days.
    private func knownAddresses() -> [(address: String, port: Int32, https: Bool)] {
        var result = registry.peers().map { (address: $0.address, port: $0.port, https: $0.https) }
        let window = Set(LocalSendProbe.subnetCandidates())
        for recent in LocalSendStore.recent where window.contains(recent.address) && !result.contains(where: { $0.address == recent.address }) {
            result.append((recent.address, recent.port, recent.https))
        }
        return result
    }

    /// The fastest way to (re)find a device, and it keeps peers listed that do not answer announcements.
    private func probeKnown(_ known: [(address: String, port: Int32, https: Bool)], local: DeviceInfo, identity: LocalSendIdentity, run: Int) async {
        let discovery = LocalSendDiscovery.shared
        let quiet = !receives
        await withTaskGroup(of: Void.self) { group in
            for target in known {
                let call = quiet ? discovery.infoProbe(local: local, address: target.address, port: target.port, https: target.https)
                                 : discovery.probe(local: local, address: target.address, port: target.port, https: target.https)
                group.addTask { [weak self] in
                    if let peer = await LocalSendProbe.register(call, local: local, identity: identity) { await self?.record(peer, run: run) }
                }
            }
        }
    }

    private func scan(local: DeviceInfo, identity: LocalSendIdentity, preferred: [String], run: Int) async {
        let candidates = LocalSendDiscovery.shared.scanOrder(candidates: LocalSendProbe.subnetCandidates(), preferred: preferred)
        guard !candidates.isEmpty else { return }
        await LocalSendProbe.scan(candidates, local: local, identity: identity, quiet: !receives) { [weak self] peer in
            await self?.record(peer, run: run)
        }
    }

    func record(_ peer: LocalSendPeer, run: Int) {
        guard run == generation else { return }
        record(peer)
    }

    func record(_ peer: LocalSendPeer) {
        if registry.record(sighting: peer) {
            localSendLog.info("Peer \(peer.displayName, privacy: .public) (\(peer.deviceModel ?? "-", privacy: .public), v\(peer.version, privacy: .public)) at \(peer.address, privacy: .public):\(peer.port) \(peer.https ? "https" : "http", privacy: .public), \(localSendNow() - self.discoveryStarted) ms after discovery start")
            emit(.peers(registry.peers()))
        }
    }

    func localInfo(identity: LocalSendIdentity, port: Int32) -> DeviceInfo {
        // `beamOverId` lets BeamOver clients hide this LocalSend description while they list this device as a BeamOver device.
        LocalSendBridge.shared.local(alias: alias, deviceModel: deviceModel, deviceType: .thisDevice,
                                   fingerprint: identity.fingerprint, port: port, https: true, beamOverId: Identity.storedIdKey)
    }

    static func ownAddresses() -> [String] {
        Interfaces.wifiNetworks().compactMap { $0.split(separator: "/").first.map(String.init) }
    }
}
