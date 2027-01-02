import Foundation
import Network
import BeamOverCore
#if os(macOS)
import AppKit
#endif

/// BeamOver devices on the local network, next to Bluetooth (see `LanControl` in shared/).
///
/// A record is listed once a TCP connect to its port succeeded: mDNS may keep the record of a device that left for a long time.
@MainActor
@Observable
final class LanHub {
    /// Devices that answered, by bubble key (`NearbyPeer.key(deviceId:)`).
    private(set) var peers: [String: LanAdvert] = [:]

    /// Nil as long as this device has no identity: then it neither advertises nor answers.
    @ObservationIgnored var me: () -> LocalDevice? = { nil }
    /// Nil in the share sheets, which never listen.
    @ObservationIgnored var handler: InboundLink.Handler?
    /// By bubble key: no need to re-check such a device on the LAN.
    @ObservationIgnored var seenOnBluetooth: (String) -> Bool = { _ in false }
    /// By bubble key: such a device stays listed.
    @ObservationIgnored var isSendingTo: (String) -> Bool = { _ in false }

    @ObservationIgnored private let serves: Bool
    @ObservationIgnored private var advertiseWanted = false
    @ObservationIgnored private var browsers = 0
    @ObservationIgnored private var listener: NWListener?
    /// To re-register only on a change.
    @ObservationIgnored private var advertised: [String: String] = [:]
    @ObservationIgnored private var browser: NWBrowser?
    /// Every record the browser reports (by bubble key), answered or not.
    @ObservationIgnored private var records: [String: [LanAdvert]] = [:]
    /// The one of `records` to connect to.
    @ObservationIgnored private var found: [String: LanAdvert] = [:]
    /// Records under which another device answered than the one they promise, and until when they are passed over.
    @ObservationIgnored private var refused: [(advert: LanAdvert, until: Date)] = []
    @ObservationIgnored private var probing: Set<String> = []
    /// Listed devices whose last probe failed; a second failure in a row unlists them.
    @ObservationIgnored private var missed: Set<String> = []
    @ObservationIgnored private var recheck: Task<Void, Never>?
    /// Oldest first.
    @ObservationIgnored private var inbound: [(link: InboundLink, address: String)] = []
    @ObservationIgnored private let pathMonitor = NWPathMonitor()
    @ObservationIgnored private var networks: [String] = []
    @ObservationIgnored private let listenerRetry = Retry()
    @ObservationIgnored private let browserRetry = Retry()

    /// When a listener or browser that failed starts again: 5 s later, then twice as long each time up to 2 min.
    private final class Retry {
        private var delay: Double = 5
        private var pending: Task<Void, Never>?

        func schedule(_ start: @escaping @MainActor () -> Void) {
            guard pending == nil else { return }
            let wait = delay
            delay = min(120, delay * 2)
            pending = Task { @MainActor [weak self] in
                try? await Task.sleep(for: .seconds(wait))
                guard !Task.isCancelled else { return }
                self?.pending = nil
                start()
            }
        }

        func reset() {
            pending?.cancel()
            pending = nil
            delay = 5
        }
    }

    private static let maxInbound = 8
    /// App, share extension and a probe. One device must not lock the others out.
    private static let maxInboundPerAddress = 3
    /// The peer opens the connection again if it still wants to send. Only here: a peripheral can't end a Bluetooth connection, so the
    /// other side would not notice.
    private static let idleTime: Duration = .seconds(60)
    static let recheckInterval: Double = 30
    private static let secondProbeDelay: Double = 3

    init(serves: Bool = true) {
        self.serves = serves
        networks = Interfaces.wifiNetworks()
        pathMonitor.pathUpdateHandler = { [weak self] _ in
            Task { @MainActor in self?.networkChanged() }
        }
        pathMonitor.start(queue: .main)
        #if os(macOS)
        // Sleep may have ended the listener or browser, with the retry waiting its longest.
        NSWorkspace.shared.notificationCenter.addObserver(forName: NSWorkspace.didWakeNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated {
                guard let self else { return }
                self.networkChanged()
                self.startOver()
            }
        }
        #endif
    }

    private func startOver() {
        listenerRetry.reset()
        browserRetry.reset()
        reconcile()
    }

    private var myKey: String? { PeerDirectory.shared.keyOf(id: me()?.info.id) }

    private func networkChanged() {
        let now = Interfaces.wifiNetworks()
        guard now != networks else { return }
        beamOverLog.info("LAN: networks \(now.joined(separator: ", "), privacy: .public)")
        networks = now
        stopListener()
        stopBrowser()
        startOver()
    }

    private func reconcile() {
        if TestSwitches.noLan { return }
        if serves, advertiseWanted, !networks.isEmpty, me() != nil {
            if listener == nil { startListener() } else { refresh() }
        } else {
            stopListener()
        }
        if browsers > 0, !networks.isEmpty {
            if browser == nil { startBrowser() }
        } else {
            stopBrowser()
        }
    }

    func setAdvertising(_ on: Bool) {
        advertiseWanted = on
        reconcile()
    }

    func refresh() {
        guard let info = me()?.info else { return }
        guard let listener else { return reconcile() }
        guard let port = listener.port?.rawValue, port > 0 else { return }
        let addresses = Ipv4.shared.addressesOf(networks: networks)
        let txt = LanControl.shared.txt(info: info, addresses: addresses, port: Int32(port))
        guard txt != advertised else { return }
        advertised = txt
        listener.service = NWListener.Service(name: LanControl.shared.instanceName(id: info.id), type: LanControl.shared.TYPE,
                                              domain: nil, txtRecord: NWTXTRecord(txt))
        beamOverLog.info("LAN: advertising port \(port) on \(addresses.joined(separator: ", "), privacy: .public)")
    }

    private func startListener() {
        let parameters = NWParameters(tls: nil, tcp: Tcp.keepAliveOptions())
        parameters.includePeerToPeer = false
        parameters.prohibitedInterfaceTypes = [.cellular, .loopback]
        do {
            let listener = try NWListener(using: parameters)
            listener.stateUpdateHandler = { [weak self, weak listener] state in
                MainActor.assumeIsolated {
                    guard let self, let listener, self.listener === listener else { return }
                    switch state {
                    case .ready:
                        self.listenerRetry.reset()
                        self.refresh()
                    case .failed(let error):
                        beamOverLog.error("LAN: listener failed: \(error.localizedDescription, privacy: .public)")
                        self.stopListener()
                        self.listenerRetry.schedule { [weak self] in self?.reconcile() }
                    default: break
                    }
                }
            }
            listener.newConnectionHandler = { [weak self] connection in
                MainActor.assumeIsolated { self?.accept(connection) }
            }
            self.listener = listener
            listener.start(queue: .main)
        } catch {
            beamOverLog.error("LAN: no listener: \(error.localizedDescription, privacy: .public)")
            listenerRetry.schedule { [weak self] in self?.reconcile() }
        }
    }

    private func stopListener() {
        listener?.cancel()
        listener = nil
        advertised = [:]
    }

    private func accept(_ connection: NWConnection) {
        guard let me = me(), let handler else { return connection.cancel() }
        let address = LocalSendNet.host(of: connection.endpoint) ?? ""
        guard Self.isLocal(connection.endpoint, networks), makeRoom(for: address) else {
            beamOverLog.info("LAN: refused connection from \(String(describing: connection.endpoint), privacy: .public)")
            connection.cancel()
            return
        }
        let transport = LanTransport(TcpConnection(connection))
        let link = InboundLink(transport, source: address, me: me, handler: handler)
        inbound.append((link, address))
        Task {
            let idle = Task { await link.closeWhenIdle(after: Self.idleTime) }
            await serve(link, on: transport, connection)
            idle.cancel()
            inbound.removeAll { $0.link === link }
        }
    }

    /// If all places are taken, a stranger's silent connection ends for the new one: the oldest one of the address that has the most.
    private func makeRoom(for address: String) -> Bool {
        let held = Dictionary(inbound.map { ($0.address, 1) }, uniquingKeysWith: +)
        guard held[address, default: 0] < Self.maxInboundPerAddress else { return false }
        guard inbound.count >= Self.maxInbound else { return true }
        guard let victim = inbound.filter({ $0.link.isExpendable }).max(by: { held[$0.address, default: 0] < held[$1.address, default: 0] }) else { return false }
        beamOverLog.info("LAN: all connections taken, closing a silent one of \(victim.address, privacy: .public)")
        inbound.removeAll { $0.link === victim.link }
        victim.link.close()
        return true
    }

    private func serve(_ link: InboundLink, on transport: LanTransport, _ connection: NWConnection) async {
        do {
            try await Tcp.open(connection, timeout: 5)
            while !link.closed {
                link.received(try await transport.nextFrame(max: link.maxFrame))
                await link.settled()
            }
        } catch {
            if link.peer != nil { beamOverLog.info("LAN: control connection ended: \(error.localizedDescription, privacy: .public)") }
        }
        link.close()
    }

    nonisolated static func isLocal(_ endpoint: NWEndpoint, _ networks: [String]) -> Bool {
        guard case .hostPort(let host, _) = endpoint else { return false }
        var text: String
        switch host {
        case .ipv4(let address): text = "\(address)"
        case .ipv6(let address):
            guard let mapped = address.asIPv4 else { return false }
            text = "\(mapped)"
        default: return false
        }
        if let percent = text.firstIndex(of: "%") { text = String(text[..<percent]) }
        guard let ip = ipv4Value(text) else { return false }
        return networks.contains { network in
            let parts = network.split(separator: "/")
            guard parts.count == 2, let base = ipv4Value(String(parts[0])), let prefix = Int(parts[1]), (1...32).contains(prefix) else { return false }
            let mask: UInt32 = prefix == 32 ? .max : ~(UInt32.max >> UInt32(prefix))
            return ip & mask == base & mask
        }
    }

    nonisolated static func ipv4Value(_ text: String) -> UInt32? {
        let parts = text.split(separator: ".")
        guard parts.count == 4 else { return nil }
        var value: UInt32 = 0
        for part in parts {
            guard let byte = UInt8(part) else { return nil }
            value = value << 8 | UInt32(byte)
        }
        return value
    }

    @ObservationIgnored private var foreground = false
    @ObservationIgnored private var watcher: Task<Void, Never>?

    /// The iOS app advertises and browses only while in the foreground.
    func setForeground(_ on: Bool) {
        guard on != foreground else { return }
        foreground = on
        advertiseWanted = on
        watcher?.cancel()
        watcher = nil
        if on {
            // No path update may have reached the suspended app.
            networkChanged()
            startOver()
            // The path monitor doesn't reliably announce the address a Personal Hotspot's bridge gets when its first guest joins.
            watcher = Task { [weak self] in
                while !Task.isCancelled {
                    try? await Task.sleep(for: .seconds(3))
                    self?.networkChanged()
                }
            }
            beginBrowsing()
        } else {
            endBrowsing()
        }
    }

    /// Pair with `endBrowsing`.
    func beginBrowsing() {
        browsers += 1
        reconcile()
    }

    func endBrowsing() {
        browsers = max(0, browsers - 1)
        reconcile()
    }

    private func startBrowser() {
        let parameters = NWParameters()
        parameters.includePeerToPeer = false
        let browser = NWBrowser(for: .bonjourWithTXTRecord(type: LanControl.shared.TYPE, domain: nil), using: parameters)
        browser.browseResultsChangedHandler = { [weak self, weak browser] results, _ in
            MainActor.assumeIsolated {
                guard let self, let browser, self.browser === browser else { return }
                self.update(results)
            }
        }
        browser.stateUpdateHandler = { [weak self, weak browser] state in
            MainActor.assumeIsolated {
                guard let self, let browser, self.browser === browser else { return }
                switch state {
                case .ready: self.browserRetry.reset()
                case .failed(let error):
                    beamOverLog.error("LAN: browser failed: \(error.localizedDescription, privacy: .public)")
                    self.stopBrowser()
                    self.browserRetry.schedule { [weak self] in self?.reconcile() }
                default: break
                }
            }
        }
        self.browser = browser
        browser.start(queue: .main)
        recheck = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(Self.recheckInterval))
                guard !Task.isCancelled else { return }
                self?.recheckRecords()
            }
        }
        beamOverLog.info("LAN: browsing")
    }

    private func stopBrowser() {
        guard browser != nil || !found.isEmpty || !peers.isEmpty else { return }
        browser?.cancel()
        browser = nil
        recheck?.cancel()
        recheck = nil
        records = [:]
        found = [:]
        probing = []
        missed = []
        if !peers.isEmpty { peers = [:] }
        beamOverLog.info("LAN: stopped browsing")
    }

    private func update(_ results: Set<NWBrowser.Result>) {
        var all: [String: [LanAdvert]] = [:]
        let me = myKey
        for result in results {
            guard case .bonjour(let record) = result.metadata,
                  let advert = LanControl.shared.parse(txt: record.dictionary, networks: networks, fallbackAddresses: [], fallbackPort: 0),
                  advert.key != me, let key = NearbyPeer.key(deviceId: advert.id) else { continue }
            all[key, default: []].append(advert)
        }
        records = all
        let now = Dictionary(uniqueKeysWithValues: all.map { ($0.key, choose($0.value, for: $0.key)) })
        let before = found
        found = now
        missed = missed.filter { now[$0] != nil }
        var list = peers.filter { now[$0.key] != nil || isSendingTo($0.key) }
        for (key, advert) in now where before[key] != advert || list[key] == nil {
            // Listed once it answers. A changed record of a listed device stays listed meanwhile, with its new address.
            if list[key] != nil { list[key] = advert }
            probe(key, advert)
        }
        if list != peers { peers = list }
    }

    /// Anybody can announce the short key of another device. The record in use stays, so that several don't take turns.
    private func choose(_ adverts: [LanAdvert], for key: String) -> LanAdvert {
        let genuine = adverts.filter { !isRefused($0) }
        return genuine.first { $0 == found[key] } ?? genuine.first ?? adverts[0]
    }

    private func isRefused(_ advert: LanAdvert) -> Bool { refused.contains { $0.advert == advert && $0.until > Date() } }

    /// Another device answered under `advert`. Returns the record that takes its place, if there is another one.
    func refuse(_ advert: LanAdvert, for key: String) -> LanAdvert? {
        refused.removeAll { $0.until <= Date() }
        refused.append((advert, Date().addingTimeInterval(300)))
        guard let other = records[key].map({ choose($0, for: key) }), !isRefused(other) else { return nil }
        found[key] = other
        if peers[key] != nil { peers[key] = other }
        return other
    }

    /// A listed device is unlisted after two failures in a row (a phone saving power misses a probe now and then), and never during a
    /// send to it.
    private func probe(_ key: String, _ advert: LanAdvert) {
        guard !probing.contains(key) else { return }
        probing.insert(key)
        Task {
            let reachable: Bool
            if let connection = try? await LanClient.connect(advert, timeout: LanClient.connectTimeout) {
                connection.close()
                reachable = true
            } else {
                reachable = false
            }
            probing.remove(key)
            guard browser != nil, let current = found[key] else { return }
            if current != advert { return probe(key, current) } // changed meanwhile
            if reachable {
                missed.remove(key)
                if peers[key] != advert {
                    beamOverLog.info("LAN: found \(advert.name, privacy: .public) at \(advert.addresses.joined(separator: ", "), privacy: .public):\(advert.port)")
                    peers[key] = advert
                }
            } else if peers[key] != nil, !isSendingTo(key) {
                guard missed.contains(key) else {
                    missed.insert(key)
                    return probeAgain(key, on: browser)
                }
                missed.remove(key)
                beamOverLog.info("LAN: \(advert.name, privacy: .public) no longer answers")
                peers[key] = nil
            }
        }
    }

    private func probeAgain(_ key: String, on browser: NWBrowser?) {
        Task { [weak self] in
            try? await Task.sleep(for: .seconds(Self.secondProbeDelay))
            guard let self, self.browser === browser, self.missed.contains(key), let advert = self.found[key] else { return }
            self.probe(key, advert)
        }
    }

    func recheckNow() {
        // Refused by the system (no Local Network access yet), they wait and may not notice the permission.
        if case .waiting? = listener?.state { stopListener() }
        if case .waiting? = browser?.state { stopBrowser() }
        startOver()
        for (key, advert) in found { probe(key, advert) }
    }

    /// What only the LAN sees may have left without saying goodbye; what missed its probes would otherwise stay off the LAN until its
    /// record changes.
    private func recheckRecords() {
        // Its record went during a send that kept it listed.
        for key in peers.keys where found[key] == nil && !isSendingTo(key) { peers[key] = nil }
        for (key, advert) in found where !seenOnBluetooth(key) || peers[key] == nil { probe(key, advert) }
    }

    /// Unlists the device until it answers again.
    func unreachable(_ key: String) {
        guard peers[key] != nil else { return }
        peers[key] = nil
        missed.remove(key)
        Task { [weak self] in
            try? await Task.sleep(for: .seconds(10))
            guard let self, self.peers[key] == nil, let advert = self.found[key] else { return }
            self.probe(key, advert)
        }
    }
}
