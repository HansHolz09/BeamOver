import SwiftUI
import BeamOverCore

/// Discovery, sending and receiving: everything that is not UI.
@MainActor
@Observable
final class BeamOverEngine {
    let identity = Identity()
    let history = History()
    let ble = BleHub()
    let lan = LanHub()
    let localSend = LocalSendModel()

    /// Send state per device (`NearbyPeer.id`), which stays when the peer's address rotates. Written only by the engine.
    var outgoing: [String: TransferState] = [:] {
        didSet {
            if let new = sends.following(outgoing) { sends = new }
            updateTransferring()
        }
    }
    /// Written only by the engine.
    var incoming: [IncomingTransfer] = [] {
        didSet {
            if let new = cards.following(incoming) { cards = new }
            updateTransferring()
        }
    }
    /// `outgoing` and `incoming` for the views, which would else be evaluated with every step of a transfer (`Live`).
    private(set) var sends: [String: Live<TransferState>] = [:]
    private(set) var cards: [Live<IncomingTransfer>] = []
    var arrivedText: ReceivedItem?
    /// The last incoming transfer (BeamOver or LocalSend) that would not fit on the disk.
    var noRoom: IncomingTransfer?
    /// Files that BeamOver can't carry but AirDrop can.
    var airDropHint: AirDropHint?
    /// Content from the share extension, for the composer.
    var shared: SharedContent?
    /// Bumped whenever `shared` gets new content.
    var sharedVersion = 0

    @ObservationIgnored var sendTasks: [String: Task<Void, Never>] = [:]
    /// What `sendTasks` run: a cancelled one that a new send replaced must leave its state alone.
    @ObservationIgnored var peerSends: [String: PeerSend] = [:]
    /// By `IncomingSession.key`.
    @ObservationIgnored var sessions: [String: IncomingSession] = [:]
    @ObservationIgnored var endedSessions = EndedSessions()
    @ObservationIgnored var shareTarget: Task<Void, Never>?
    @ObservationIgnored private let textAlerts = TextAlerts()

    nonisolated static let askTimeout: Double = 60
    nonisolated static var cannotHost: String {
        #if os(iOS)
        String(localized: "An iPhone can't open a hotspot")
        #else
        String(localized: "A Mac can't open a hotspot")
        #endif
    }

    init() {
        let handler = InboundLink.Handler(
            isKnown: { [unowned self] id in identity.rule(for: id).map { $0 != .block } ?? false },
            isInUse: { [unowned self] link in sessions.values.contains { $0.link === link } },
            onMessage: { [unowned self] link, message in handle(link, message) },
            onClosed: { [unowned self] link in linkClosed(link) })
        ble.me = { [unowned self] in identity.me }
        ble.handler = handler
        ble.nameProvider = { [unowned self] in identity.name }
        ble.isBusy = { [unowned self] in isBusy }
        ble.isSendingTo = { [unowned self] key in sendTasks[key] != nil }
        lan.me = { [unowned self] in identity.me }
        lan.handler = handler
        lan.seenOnBluetooth = { [unowned self] key in ble.peers.contains { $0.id == key } }
        lan.isSendingTo = { [unowned self] key in sendTasks[key] != nil }
        localSend.engine = self
        if !identity.asksForName { ble.powerOn() }
        #if os(iOS)
        HotspotJoiner.removeLeftovers()
        NotificationCenter.default.addObserver(forName: UIApplication.protectedDataDidBecomeAvailableNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.readStorageAgain() }
        }
        #endif
        #if os(macOS)
        // Also for the share extension, which plans with what the app can do (`ShareDelegation`).
        Identity.canJoin = {
            let canJoin = HotspotJoiner.canJoin
            ShareDelegation.publish(canJoin: canJoin, needsLocation: HotspotJoiner.needsLocation)
            return canJoin
        }
        #endif
        waitForIdentity()
    }

    /// Without a key nothing is advertised (`Identity.me`). Bluetooth looks after itself (`BleHub.heal`).
    private func waitForIdentity() {
        guard identity.me == nil else { return readStorageAgain() }
        Task {
            while identity.me == nil { try? await Task.sleep(for: .seconds(3)) }
            readStorageAgain()
            lan.refresh()
        }
    }

    /// Reads what the system kept locked when it started BeamOver, like iOS before the first unlock after a restart.
    func readStorageAgain() {
        history.load()
        guard identity.unlock() else { return }
        localSend.reloadSettings()
        ble.refreshAdvertisement()
        lan.refresh()
    }

    var isBusy: Bool { !sendTasks.isEmpty || !sessions.isEmpty }

    var peers: [NearbyPeer] { NearbyPeer.merged(bluetooth: ble.peers, lan: lan.peers) }

    /// For whoever needs the device list; pair with `endSearching`. On a Mac, Bluetooth and LocalSend search only on demand.
    func beginSearching() {
        lan.beginBrowsing()
        ble.beginScanning()
        #if os(macOS)
        localSend.beginSearching()
        #endif
    }

    func endSearching() {
        lan.endBrowsing()
        ble.endScanning()
        #if os(macOS)
        localSend.endSearching()
        #endif
    }

    /// Takes a moment also where there is little to do, so the user sees it ran.
    func refreshDevices() async {
        async let moment: Void? = try? Task.sleep(for: .seconds(1.5))
        lan.recheckNow()
        await localSend.refresh()
        _ = await moment
    }

    /// Without the LocalSend twins of listed BeamOver devices.
    var localSendDevices: [LocalSendDevice] { localSend.devices(besides: peers) }

    /// Ask once per text, it counts. False if strangers' texts called for attention too often (`TextAlerts`).
    func admitsText(of stranger: String?) -> Bool { textAlerts.admits(nowMillis: monotonicMillis(), stranger: stranger) }

    /// Into the history, and if `admitted` on the screen. Returns whether it was announced.
    @discardableResult
    func arrived(_ text: ReceivedItem, admitted: Bool) -> Bool {
        history.add(text, silently: !admitted)
        guard admitted else {
            beamOverLog.info("Text from a stranger: too many lately, only in the history")
            return false
        }
        arrivedText = text
        Feedback.notify(.text)
        return true
    }

    /// Unlike `isBusy` this is observable, and a pending question doesn't count.
    private(set) var isTransferring = false
    /// A send goes to a device we don't know, under the name of one we do.
    private(set) var sendsToNamesake = false

    private func updateTransferring() {
        let new = outgoing.values.contains { !$0.isFinished } || incoming.contains { !$0.state.isFinished && $0.state.phase != .ask }
        if new != isTransferring { isTransferring = new }
        let namesake = outgoing.values.contains { $0.check?.isNamesake == true }
        if namesake != sendsToNamesake { sendsToNamesake = namesake }
    }

    func rename(_ name: String?) {
        let trimmed = name?.trimmingCharacters(in: .whitespacesAndNewlines)
        identity.customName = (trimmed?.isEmpty ?? true) ? nil : trimmed.map { String($0.prefix(DeviceNameField.limit)) }
        ble.refreshAdvertisement()
        lan.refresh()
    }

    /// Waits for whatever would lose the network by the join: another transfer over a hotspot, or one of LocalSend. Fails as busy after a
    /// while, soon if there is another route (`hasOther`); a host accepts a connection for 120 s.
    func reserveWifi(owner: String, hasOther: Bool, waiting: () async throws -> Void) async throws -> HotspotLease {
        let deadline = Date().addingTimeInterval(hasOther ? 10 : 45)
        while true {
            while localSend.hasTransfers {
                guard Date() < deadline else { throw BeamOverError(.busy) }
                try await waiting()
                try await Task.sleep(for: .milliseconds(100))
            }
            let lease = try await HotspotJoiner.reserve(owner: owner, until: deadline, waiting: waiting)
            if !localSend.hasTransfers {
                // At once, before it takes an offer whose network goes away.
                localSend.evaluate()
                return lease
            }
            lease.release()
        }
    }

    /// With Bluetooth scanning paused: it shares the radio and makes the Wi-Fi scan miss a network that was just started.
    func joinQuietly(_ lease: HotspotLease, wifi: WifiCredentials, onRetry: (Int, Int) -> Void) async throws -> [String] {
        ble.holdScan()
        defer { ble.releaseScan() }
        #if os(macOS)
        return try await lease.join(ssid: wifi.ssid, passphrase: wifi.passphrase, frequency: wifi.frequency?.intValue, onRetry: onRetry)
        #else
        return try await lease.join(ssid: wifi.ssid, passphrase: wifi.passphrase, onRetry: onRetry)
        #endif
    }
}
