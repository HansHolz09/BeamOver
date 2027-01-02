import SwiftUI
import Network
import BeamOverCore

/// Only a Mac can also have the official LocalSend app; on iOS BeamOver is always the `peer`.
enum LocalSendRole: Equatable {
    /// BeamOver receives, announces itself and registers with others.
    case peer
    /// The official app receives. BeamOver finds devices and sends, but never announces or registers: otherwise this Mac would show up twice
    /// in other devices' lists, and both apps would fight over port 53317.
    case sendOnly
}

/// LocalSend compatibility for the UI, and when the layer runs at all: only on a local network, only in the foreground (iOS takes the
/// sockets of suspended apps), never while BeamOver is on a peer's hotspot.
@MainActor
@Observable
final class LocalSendModel {
    private(set) var devices: [LocalSendDevice] = []
    /// By device id.
    var outgoing: [String: TransferState] = [:] {
        didSet { if let new = liveSends.following(outgoing) { liveSends = new } }
    }
    var incoming: [IncomingTransfer] = [] {
        didSet { if let new = cards.following(incoming) { cards = new } }
    }
    private(set) var liveSends: [String: Live<TransferState>] = [:]
    private(set) var cards: [Live<IncomingTransfer>] = []
    /// Without the entitlement, devices are found by scanning.
    private(set) var multicastBlocked = false
    let pinQuestion = LocalSendPinQuestion()

    /// In the App Group, so the share extension follows the switch too.
    var enabled: Bool {
        didSet {
            LocalSendStore.enabled = enabled
            if !enabled {
                LocalSendStore.forgetRecent()
                ShareSuggestions.forgetLocalSendDevices()
            }
            evaluate()
        }
    }

    /// A change restarts the layer, after a receive that runs.
    var role: LocalSendRole = .peer {
        didSet {
            guard role != oldValue else { return }
            localSendLog.info("Role: \(String(describing: self.role), privacy: .public)")
            if running {
                if receiving.isEmpty {
                    stopHub()
                } else {
                    restartDue = true
                    if role == .sendOnly { enqueue { hub in await hub.stepAside() } }
                }
            }
            evaluate()
        }
    }

    /// Empty for none.
    var pin: String {
        didSet {
            LocalSendStore.pin = pin
            let pin = receivePin
            let alias = alias
            enqueue { hub in await hub.update(alias: alias, pin: pin) }
        }
    }

    @ObservationIgnored weak var engine: BeamOverEngine?

    @ObservationIgnored let hub: LocalSendHub
    @ObservationIgnored private let monitor = NWPathMonitor()
    /// One after another, so a quick stop and start never overlap.
    @ObservationIgnored private var lifecycle: Task<Void, Never>?
    @ObservationIgnored private var running = false
    /// The layer restarts once the running receive is over.
    @ObservationIgnored private var restartDue = false
    @ObservationIgnored private var retryAt = Date.distantPast
    @ObservationIgnored private var foreground = false
    @ObservationIgnored private var networks: [String] = []
    @ObservationIgnored private var announcedAlias = ""
    @ObservationIgnored private var watcher: Task<Void, Never>?
    /// Shared by all LocalSend transfers.
    @ObservationIgnored var hold: TransferHold?
    /// A transfer kept the layer running when BeamOver went to the background.
    @ObservationIgnored private var stayedInBackground = false
    @ObservationIgnored var sends: [String: LocalSendOutgoing] = [:]
    /// Accepted sessions that are still moving bytes.
    @ObservationIgnored var receiving: Set<String> = []
    /// Finished cards that are about to go.
    @ObservationIgnored private var leaving: Set<String> = []
    /// By session id.
    @ObservationIgnored var askingSenders: [String: AskingSender] = [:]

    struct AskingSender {
        /// `KnownDevices.localSendKey`; empty without a fingerprint.
        let key: String
        let name: String
        /// The client certificate proved the fingerprint.
        let verified: Bool
        let isNamesake: Bool
    }

    /// An offer ends with its connection, so a stranger could ask again every second.
    @ObservationIgnored let questionAlerts = TextAlerts()

    /// LocalSend itself waits without limit.
    static let decisionWait: Double = 600

    init() {
        enabled = LocalSendStore.enabled
        pin = LocalSendStore.pin
        let (events, sink) = AsyncStream.makeStream(of: LocalSendEvent.self)
        let gate = TextGate()
        hub = LocalSendHub(emit: { sink.yield($0) }, admitsText: { text in await gate.admits(text) })
        gate.model = self
        Task { [weak self] in
            for await event in events { self?.handle(event) }
        }
    }

    /// Asks the receive rules about texts for the hub, which answers right away.
    @MainActor
    private final class TextGate {
        weak var model: LocalSendModel?

        func admits(_ text: ReceivedText) -> Bool {
            guard let identity = model?.engine?.identity else { return false }
            // A BeamOver device blocked as such is blocked here too, by what it says it is (never the other way round).
            if identity.knownDevices.blocksBeamOver(beamOverId: text.sender.beamOverId) { return false }
            if TestSwitches.autoAcceptOffers { return true }
            let key = KnownDevices.companion.localSendKey(fingerprint: text.senderFingerprint)
            return identity.receiveRules.receivesText(rule: identity.rule(for: key), nowMillis: Identity.now)
        }
    }

    /// For settings iOS kept locked until the first unlock.
    func reloadSettings() {
        enabled = LocalSendStore.enabled
        pin = LocalSendStore.pin
    }

    func becameActive() {
        let wasInBackground = stayedInBackground
        foreground = true
        stayedInBackground = false
        if wasInBackground && running { enqueue { hub in await hub.resumed() } }
        if monitor.queue == nil {
            monitor.pathUpdateHandler = { [weak self] _ in Task { @MainActor in self?.evaluate() } }
            monitor.start(queue: .main)
        }
        evaluate()
        watcher?.cancel()
        // Catches what no path update announces: a hotspot lease taken or returned, a new name.
        watcher = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(3), tolerance: .seconds(1))
                self?.evaluate()
            }
        }
    }

    #if os(macOS)
    @ObservationIgnored private var searchers = 0 {
        didSet {
            let searching = searchers > 0
            if searching != (oldValue > 0) { enqueue { hub in await hub.setSearching(searching) } }
        }
    }

    func beginSearching() { searchers += 1 }
    func endSearching() { searchers = max(0, searchers - 1) }
    #endif

    func enteredBackground() {
        foreground = false
        watcher?.cancel()
        watcher = nil
        guard running else { return }
        if hasTransfers {
            stayedInBackground = true
        } else {
            stopHub()
        }
    }

    func refresh() async {
        guard running else { return }
        enqueue { hub in await hub.discover() }
        try? await Task.sleep(for: .seconds(1.5))
    }

    var hasTransfers: Bool { !sends.isEmpty || !receiving.isEmpty }
    private var receivePin: String? { pin.isEmpty ? nil : pin }
    private var alias: String { engine?.identity.name ?? DeviceName.system }

    private var onPeerNetwork: Bool { HotspotJoiner.isBusy }

    /// Starts, stops or updates the layer to match the situation.
    func evaluate() {
        let current = Interfaces.wifiNetworks()
        let wanted = enabled && foreground && !current.isEmpty && !onPeerNetwork
        if wanted {
            if !running {
                guard Date() >= retryAt else { return }
                startHub(current)
            } else if current != networks {
                networks = current
                localSendLog.info("Wi-Fi changed to \(current.joined(separator: ", "), privacy: .public)")
                enqueue { hub in await hub.networkChanged() }
            }
            if alias != announcedAlias {
                announcedAlias = alias
                let alias = alias
                let pin = receivePin
                enqueue { hub in await hub.update(alias: alias, pin: pin) }
            }
        } else if running && (foreground || !hasTransfers) {
            stopHub()
        }
    }

    private func startHub(_ current: [String]) {
        running = true
        restartDue = false
        networks = current
        announcedAlias = alias
        let alias = alias
        let pin = receivePin
        let model = DeviceName.model
        let receive = role == .peer
        enqueue { hub in await hub.start(alias: alias, deviceModel: model, pin: pin, receive: receive) }
    }

    private func stopHub() {
        running = false
        devices = []
        // The hub's stop answers undecided offers.
        incoming.removeAll { $0.state.phase == .ask }
        askingSenders.removeAll()
        enqueue { hub in await hub.stop() }
    }

    private func enqueue(_ step: @escaping @Sendable (LocalSendHub) async -> Void) {
        let previous = lifecycle
        let hub = hub
        lifecycle = Task {
            await previous?.value
            await step(hub)
        }
    }

    /// Background time is up: synchronously, before the suspension.
    private func expire() {
        localSendLog.notice("Background time expired; stopping transfers")
        for (key, send) in sends {
            send.task?.cancel()
            outgoing[key] = TransferState(phase: .failed, detail: L10n.cancelledInBackground)
        }
        for sessionId in receiving { cancelReceive(sessionId: sessionId) }
        stopHub()
    }

    func transfersChanged(succeeded: Bool = false) {
        if restartDue, receiving.isEmpty {
            Task {
                try? await Task.sleep(for: .seconds(1)) // the answer to the last upload is still on its way
                guard restartDue, receiving.isEmpty else { return }
                restartDue = false
                if running { stopHub() }
                evaluate()
            }
        }
        guard !hasTransfers else {
            if hold == nil { hold = TransferHold("beamover.localsend") { [weak self] in self?.expire() } }
            return
        }
        if !foreground, running { stopHub() }
        hold?.succeeded = succeeded
        hold?.end()
        hold = nil
    }

    func reportProgress() {
        let moving = (Array(outgoing.values) + incoming.map(\.state)).filter { $0.phase == .transferring }
        hold?.progress(moving.reduce(0) { $0 + $1.done }, moving.reduce(0) { $0 + $1.total })
    }

    private func handle(_ event: LocalSendEvent) {
        switch event {
        case .peers(let peers):
            devices = running ? peers.map {
                LocalSendDevice(id: "ls:" + $0.fingerprint, fingerprint: $0.fingerprint, name: $0.displayName, address: $0.address, beamOverId: $0.beamOverId)
            } : []
            // The share sheet shows these before its own scan confirms them.
            if running { LocalSendStore.remember(peers) }
        case .offer(let offer):
            offered(offer)
        case .oversized(let offer):
            refusedForCount(offer)
        case .text(let text):
            let key = KnownDevices.companion.localSendKey(fingerprint: text.senderFingerprint)
            // Only a sender that proved its fingerprint may rename a known device.
            if text.verified { engine?.identity.seen(key, name: text.sender.displayName) }
            let isKnown = text.verified && engine?.identity.isStranger(key) == false
            // Unproven, the fingerprint could be another one each time.
            let stranger = text.verified ? key : text.remoteAddress
            let item = ReceivedItem(id: UUID().uuidString.lowercased(), time: Date(), from: text.sender.displayName, plain: text.text, html: nil,
                                    stranger: isKnown ? nil : stranger)
            if let engine { engine.arrived(item, admitted: engine.admitsText(of: item.stranger)) }
        case .progress(let sessionId, let done, let total):
            update(sessionId, .moving(done, total, confirming: L10n.saving))
            reportProgress()
        case .ended(let end, let files):
            ended(end, files: files)
        case .outgoingCancelled(let sessionId, let address):
            guard let match = sends.first(where: { $0.value.sessionId == sessionId && $0.value.address == address }) else { return }
            localSendLog.info("Send \(sessionId, privacy: .public) cancelled by the receiver")
            match.value.receiverEnded = true
            match.value.task?.cancel()
            if outgoing[match.key]?.isFinished != true { Feedback.notify(.error) } // not after the user's own cancel
            outgoing[match.key] = TransferState(phase: .failed, detail: L10n.text(FailureCode.cancelledByReceiver))
        case .multicastBlocked:
            multicastBlocked = true
        case .halted:
            // iOS reclaims the sockets of suspended apps, or the port could not be opened: start afresh soon, not in a tight loop.
            running = false
            devices = []
            // The hub has declined what was still undecided.
            incoming.removeAll { $0.state.phase == .ask }
            askingSenders.removeAll()
            retryAt = Date().addingTimeInterval(5)
            evaluate()
        }
    }

    func update(_ sessionId: String, _ state: TransferState, force: Bool = false) {
        guard let index = incoming.firstIndex(where: { $0.sessionId == sessionId }),
              force || !incoming[index].state.isFinished else { return }
        incoming[index].state = state
    }

    func removeCardLater(_ sessionId: String) {
        // Two events may both end a session (see `offerGone`).
        guard leaving.insert(sessionId).inserted else { return }
        Task {
            await timeToRead(5)
            leaving.remove(sessionId)
            guard let card = incoming.first(where: { $0.sessionId == sessionId && $0.state.isFinished }) else { return }
            DustStage.removeCard(sessionId, done: card.state.phase == .done) {
                self.incoming.removeAll { $0.sessionId == sessionId && $0.state.isFinished }
            }
        }
    }
}
