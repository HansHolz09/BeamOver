import Foundation
import BeamOverCore

/// LocalSend in the share sheet: only discovers and sends, without a server but for a receiver's cancel
/// (`LocalSendCancelListener`). While the official LocalSend app runs on a Mac, the sheet only asks (`GET info`), so the Mac does not
/// show up twice in other devices' lists.
@MainActor
@Observable
final class ShareLocalSend {
    struct Device: Identifiable, Equatable {
        let id: String
        let fingerprint: String
        let name: String
        /// False while it is only remembered from the app.
        let confirmed: Bool
        /// Nothing is sent over HTTPS unless the certificate matches the fingerprint.
        var https = false
        /// To spot the LocalSend twin of a listed BeamOver device (`withoutBeamOverTwins`).
        var address: String = ""
        var beamOverId: String?
    }

    private(set) var devices: [Device] = []
    private(set) var target: String?
    private(set) var state: TransferState?
    let pinQuestion = LocalSendPinQuestion()

    private var outgoing: LocalSendOutgoing?

    @ObservationIgnored private var alias: String?
    @ObservationIgnored private var networks: [String] = []
    /// Bumped with every search, so late answers of the one before are ignored.
    @ObservationIgnored private var run = 0
    @ObservationIgnored private var identity: LocalSendIdentity?
    @ObservationIgnored private var local: DeviceInfo?
    /// No expiry: the sheet lives for seconds.
    @ObservationIgnored private let registry = PeerRegistry(staleAfterMillis: 0)
    @ObservationIgnored private var remembered: [LocalSendStore.Recent] = []
    @ObservationIgnored private var discovery: Task<Void, Never>?
    @ObservationIgnored private var multicast: LocalSendMulticast?
    @ObservationIgnored private var announcing: Task<Void, Never>?
    /// The official LocalSend app receives for this Mac: don't make BeamOver known.
    @ObservationIgnored private var quiet = false

    private static let roundInterval: Duration = .seconds(30)
    /// How long a receiver's user may take to accept.
    private static let decisionWait: Double = 600

    var isSending: Bool { outgoing != nil }

    func start(alias: String) {
        guard self.alias == nil else { return }
        guard LocalSendStore.enabled else {
            localSendLog.info("Share: LocalSend is switched off")
            return
        }
        self.alias = alias
        search()
    }

    func networkChanged() {
        if Interfaces.wifiNetworks() != networks { search() }
    }

    /// Not during a send, which needs the devices found so far; the network is looked at again after it.
    func search() {
        guard let alias, outgoing == nil else { return }
        run += 1
        discovery?.cancel()
        announcing?.cancel()
        multicast?.close()
        multicast = nil
        registry.clear()
        remembered = []
        networks = Interfaces.wifiNetworks()
        let candidates = LocalSendProbe.subnetCandidates()
        guard !candidates.isEmpty else {
            localSendLog.info("Share: no Wi-Fi, no LocalSend")
            publish()
            return
        }
        quiet = OfficialLocalSendApp.isRunning
        if quiet { localSendLog.info("Share: the LocalSend app receives for this Mac; only asking devices") }
        let window = Set(candidates)
        remembered = LocalSendStore.recent.filter { window.contains($0.address) }
        publish()
        discovery = Task { [run] in await discover(alias: alias, candidates: candidates, run: run) }
    }

    func stop() {
        alias = nil
        discovery?.cancel()
        announcing?.cancel()
        multicast?.close()
        multicast = nil
        outgoing?.task?.cancel()
    }

    private func discover(alias: String, candidates: [String], run: Int) async {
        // The Keychain blocks; keep it off the main thread.
        let loaded = await Task.detached(operation: { LocalSendIdentity.loadShared() }).value
        guard !Task.isCancelled else { return }
        guard let identity = loaded else {
            // Only the app creates the identity (see LocalSendIdentity).
            localSendLog.notice("Share: no shared LocalSend identity yet; open BeamOver once")
            remembered = []
            publish()
            return
        }
        // BeamOver's own port: a device that registers back reaches the app's server once it runs.
        let local = LocalSendBridge.shared.local(alias: alias, deviceModel: DeviceName.model, deviceType: .thisDevice,
                                               fingerprint: identity.fingerprint, port: LocalSend.shared.DEFAULT_PORT, https: true,
                                               beamOverId: Identity.storedIdKey)
        self.identity = identity
        self.local = local
        registry.setLocal(fingerprint: identity.fingerprint,
                          addresses: Interfaces.wifiNetworks().compactMap { $0.split(separator: "/").first.map(String.init) })
        localSendLog.info("Share: discovery started, \(self.remembered.count) remembered device(s)")
        startMulticast(run: run)
        while !Task.isCancelled {
            // Remembered addresses go first, so known devices are confirmed within the first wave.
            let known = remembered.map(\.address)
            let order = known + candidates.filter { !known.contains($0) }
            async let elsewhere: Void = askOffPort(remembered, local: local, identity: identity, run: run)
            await LocalSendProbe.scan(order, local: local, identity: identity, quiet: quiet) { [weak self] peer in
                await self?.found(peer, run: run)
            }
            await elsewhere
            guard !Task.isCancelled else { return }
            if !remembered.isEmpty {
                remembered = []
                publish()
            }
            try? await Task.sleep(for: Self.roundInterval)
        }
    }

    /// The scan only asks at LocalSend's default port over HTTPS.
    private func askOffPort(_ devices: [LocalSendStore.Recent], local: DeviceInfo, identity: LocalSendIdentity, run: Int) async {
        let discovery = LocalSendDiscovery.shared
        await withTaskGroup(of: LocalSendPeer?.self) { group in
            for device in devices {
                guard device.port != LocalSend.shared.DEFAULT_PORT || !device.https else { continue }
                let call = quiet ? discovery.infoProbe(local: local, address: device.address, port: device.port, https: device.https)
                                 : discovery.probe(local: local, address: device.address, port: device.port, https: device.https)
                group.addTask { await LocalSendProbe.register(call, local: local, identity: identity) }
            }
            for await peer in group { if let peer { found(peer, run: run) } }
        }
    }

    /// Needs Apple's entitlement; without it the group is refused and the scan alone finds devices.
    private func startMulticast(run: Int) {
        let socket = LocalSendMulticast(onDatagram: { [weak self] data, source in
            Task { @MainActor in self?.datagram(data, from: source, run: run) }
        }, onState: { [weak self] state in
            Task { @MainActor in self?.multicastState(state, run: run) }
        })
        multicast = socket
        socket?.start()
    }

    private func multicastState(_ state: LocalSendMulticast.State, run: Int) {
        guard run == self.run else { return }
        switch state {
        case .ready:
            // Quiet, the group only lets the sheet hear other devices' own announcements.
            guard let multicast, let local, !quiet else { return }
            localSendLog.info("Share: multicast ready, announcing")
            announcing = Task { await LocalSendProbe.announce(local, on: multicast) }
        case .blocked:
            localSendLog.notice("Share: multicast not permitted; finding devices by subnet scan")
            multicast = nil
        case .failed(let reason):
            localSendLog.error("Share: multicast failed: \(reason, privacy: .public)")
            multicast = nil
        }
    }

    /// Without a server a datagram only tells where a device is.
    private func datagram(_ data: Data, from source: String, run: Int) {
        guard run == self.run, let local else { return }
        let action = LocalSendBridge.shared.onDatagram(local: local, datagram: data, sourceAddress: source, networks: Interfaces.wifiNetworks(),
                                                       serverRunning: false, nowMillis: localSendNow())
        if let peer = action.peer { found(peer, run: run) }
    }

    private func found(_ peer: LocalSendPeer, run: Int) {
        guard run == self.run, registry.record(sighting: peer) else { return }
        localSendLog.info("Share: peer \(peer.displayName, privacy: .public) at \(peer.address, privacy: .public):\(peer.port)")
        LocalSendStore.remember([peer])
        publish()
    }

    private func publish() {
        let confirmed = registry.peers().filter { !$0.fingerprint.isEmpty }.map {
            Device(id: SuggestedDevice.localSend(fingerprint: $0.fingerprint).key, fingerprint: $0.fingerprint, name: $0.displayName, confirmed: true, https: $0.https,
                   address: $0.address, beamOverId: $0.beamOverId)
        }
        // Remembered devices were often gone and filled the Mac's sheet with wrong ones.
        #if os(macOS)
        let list = confirmed
        #else
        let list = confirmed + remembered.filter { recent in !confirmed.contains { $0.fingerprint == recent.fingerprint } }.map {
            Device(id: SuggestedDevice.localSend(fingerprint: $0.fingerprint).key, fingerprint: $0.fingerprint, name: $0.name, confirmed: false)
        }
        #endif
        if list != devices { devices = list }
    }

    func send(_ content: @escaping @Sendable () async throws -> ShareContent, to device: Device, onSuccess: @escaping () -> Void) {
        guard outgoing == nil, let identity, let local, registry.peer(fingerprint: device.fingerprint) != nil else { return }
        let key = device.id
        target = key
        state = TransferState(phase: .connecting, detail: L10n.preparing)
        let update: (TransferState) -> Void = { [weak self] state in
            guard let self, self.target == key, self.state?.isFinished != true || state.isFinished else { return }
            self.state = state
        }
        let send = LocalSendOutgoing()
        outgoing = send
        send.task = Task {
            do {
                let files: [OpenedFile]
                let text: String?
                switch try await content() {
                case .text(_, let plain, _):
                    files = []
                    text = plain
                case .files(let shared):
                    // Opened and checked before the receiver is asked.
                    files = try await OpenedFile.open(shared)
                    text = nil
                }
                update(TransferState(phase: .connecting, detail: L10n.connecting))
                // Where the device is now: the content may have taken its time.
                guard let peer = registry.peer(fingerprint: device.fingerprint) else {
                    throw BeamOverError(String(localized: "\(device.name) is no longer reachable", comment: "%@ is a device name"))
                }
                let detail = try await send.run(
                    to: peer, name: device.name, identity: identity, local: local, hasServer: false,
                    files: files, text: text, decisionWait: Self.decisionWait,
                    askPin: { [pinQuestion] retry in await pinQuestion.ask(device.name, retry: retry) },
                    step: { step in
                        switch step {
                        case .waiting:
                            update(TransferState(phase: .waiting, detail: L10n.waiting(for: device.name)))
                        case .pinRequired:
                            update(TransferState(phase: .waiting, detail: L10n.pinRequired))
                        case .uploading(let done, let total):
                            let detail = done >= total ? L10n.waitingForConfirmation : L10n.percent(done: done, total: total)
                            update(TransferState(phase: .transferring, detail: detail, progress: Format.shared.fraction(done: done, total: total)))
                        }
                    },
                    // Awaited, so a cancelled sheet stays open until the receiver was told.
                    bestEffort: { work in await Task { await work() }.value })
                update(TransferState(phase: .done, detail: detail))
                Feedback.notify(.success)
                ShareSuggestions.donate(.localSend(fingerprint: device.fingerprint), name: device.name)
                outgoing = nil
                onSuccess()
                return
            } catch {
                let cancelled = LocalSendOutgoing.isOwnCancel(error)
                if !cancelled { localSendLog.error("Share: send to \(device.name, privacy: .public) failed: \(error.localizedDescription, privacy: .public)") }
                update(TransferState(phase: .failed, detail: cancelled ? L10n.cancelled : LocalSendOutgoing.describe(error, name: device.name)))
                if !cancelled { Feedback.notify(.error) }
            }
            outgoing = nil
            networkChanged()
        }
    }

    /// Returns once the receiver was told.
    func cancel() async {
        guard let task = outgoing?.task else { return }
        localSendLog.info("Share: send cancelled by user")
        task.cancel()
        if state?.isFinished == false { state = TransferState(phase: .failed, detail: L10n.cancelled) }
        await task.value
    }
}
