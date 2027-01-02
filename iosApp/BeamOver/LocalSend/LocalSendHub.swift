import Foundation
import BeamOverCore

/// The LocalSend layer's state, serialized: receiver, peer registry, server, multicast socket and discovery.
actor LocalSendHub {
    /// LocalSend devices send no beacons, and the registry forgets peers after three missed rounds.
    static let roundInterval: Duration = .seconds(30)
    /// How many rounds pass between two scans while nobody looks for devices and announcements find nobody.
    static let idleScanEvery: Int32 = 10

    let emit: @Sendable (LocalSendEvent) -> Void
    /// The receive rules; a text turned away is answered 403.
    let admitsText: @Sendable (ReceivedText) async -> Bool

    var identity: LocalSendIdentity?
    var receiver: LocalSendReceiver?
    let registry = PeerRegistry()
    let dialBacks = DialBacks()
    /// Announcements being answered.
    var answering = 0
    static let maxAnswering = 8

    var alias = "BeamOver"
    var deviceModel = "iPhone"
    private var pin: String?
    /// False for `LocalSendRole.sendOnly`: no server, no announcement, and scans only ask instead of registering.
    var receives = true

    var server: LocalSendServer?
    var multicast: LocalSendMulticast?
    var multicastReady = false
    var multicastBlocked = false
    /// Only a datagram that arrived (BeamOver's own looped-back ones count) proves that multicast works here.
    var multicastHeard = false
    /// Round 0 scans at once (`LocalSendDiscovery.scanPlan`).
    private var rounds = 0
    /// Somebody looks for devices: always on iOS, on a Mac only while a device list is on screen.
    #if os(iOS)
    var searching = true
    #else
    var searching = false
    #endif
    /// A round left out its scan because nobody was looking.
    var scanSkipped = false
    var discoveryStarted: Int64 = 0
    /// Bumped on every start and stop, so late callbacks of an old run are ignored.
    var generation = 0
    private var loops: [Task<Void, Never>] = []
    var round: Task<Void, Never>?

    /// By session id; the continuation answers the prepare-upload request.
    var pending: [String: PendingOffer] = [:]
    var sessions: [String: ReceiveProgress] = [:]
    let largeBody = LargeBodySlot()

    struct PendingOffer {
        let continuation: CheckedContinuation<HttpReply, Never>
        let total: Int64
        /// The one that waits for the answer.
        let connection: ObjectIdentifier
    }

    final class ReceiveProgress {
        let total: Int64
        /// The one the offer came on, while it may still carry the answer.
        let connection: ObjectIdentifier
        var done: Int64 = 0
        var files: [String: ReceivedFile] = [:]
        var uploads: [ObjectIdentifier: LocalSendStream] = [:]
        init(total: Int64, connection: ObjectIdentifier) {
            self.total = total
            self.connection = connection
        }
    }

    init(emit: @escaping @Sendable (LocalSendEvent) -> Void, admitsText: @escaping @Sendable (ReceivedText) async -> Bool) {
        self.emit = emit
        self.admitsText = admitsText
    }

    func start(alias: String, deviceModel: String, pin: String?, receive: Bool) async {
        guard server == nil, loops.isEmpty else { return }
        self.alias = alias
        self.deviceModel = deviceModel
        self.pin = pin
        receives = receive
        do {
            let identity = try self.identity ?? LocalSendIdentity.loadOrCreate()
            self.identity = identity
            generation += 1
            let current = generation
            if receive {
                let server = try await LocalSendServer.start(identity: identity, hub: self) { [weak self] in
                    Task { await self?.serverFailed(current) }
                }
                // Stopped while the listener was coming up.
                guard current == generation else { server.close(); return }
                self.server = server
            }
            // Without a server the port only fills the `info` that sends carry.
            let local = localInfo(identity: identity, port: server?.port ?? LocalSend.shared.DEFAULT_PORT)
            if let receiver {
                receiver.local = local
            } else {
                let receiver = LocalSendReceiver(local: local, ids: RandomIds())
                receiver.decisionTimeoutMillis = Int64(BeamOverEngine.askTimeout * 1000)
                self.receiver = receiver
            }
            receiver?.pin = pin
            registry.setLocal(fingerprint: identity.fingerprint, addresses: Self.ownAddresses())
            if let server {
                localSendLog.info("Started on port \(server.port), fingerprint \(identity.fingerprint, privacy: .public)")
            } else {
                localSendLog.info("Started to send only, fingerprint \(identity.fingerprint, privacy: .public)")
            }
            multicastHeard = false
            rounds = 0
            scanSkipped = false
            discoveryStarted = localSendNow()
            startMulticast(current)
            loops = [tickLoop(current), discoveryLoop(current)]
        } catch {
            localSendLog.error("Start failed: \(error.localizedDescription, privacy: .public)")
            stop()
            emit(.halted)
        }
    }

    /// Running transfers end as lost connections.
    func stop() {
        let wasRunning = isRunning
        generation += 1
        loops.forEach { $0.cancel() }
        loops = []
        round?.cancel()
        round = nil
        multicast?.close()
        multicast = nil
        multicastReady = false
        server?.close()
        if wasRunning { localSendLog.info("Stopped") }
        server = nil
        for sessionId in pending.keys { decide(sessionId, accept: false) }
        if let id = receiver?.activeSessionId, let end = receiver?.end(sessionId: id, reason: .senderGone) { finish(end) }
        registry.clear()
        dialBacks.clear()
        emit(.peers([]))
    }

    /// The official app starts while a receive runs here: it gets the port at once, but the uploads under way go on.
    func stepAside() {
        guard isRunning, receives else { return }
        localSendLog.info("Stepping aside; the running receive goes on")
        receives = false
        server?.stopListening()
        round?.cancel() // it announces and registers; the next one only asks
    }

    func update(alias: String, pin: String?) {
        if pin != self.pin {
            self.pin = pin
            receiver?.pin = pin
        }
        guard alias != self.alias else { return }
        self.alias = alias
        if let identity, let receiver { receiver.local = localInfo(identity: identity, port: server?.port ?? LocalSend.shared.DEFAULT_PORT) }
    }

    func networkChanged() {
        guard let identity, isRunning else { return }
        registry.setLocal(fingerprint: identity.fingerprint, addresses: Self.ownAddresses())
        registry.clear()
        dialBacks.clear()
        emit(.peers([]))
        multicastHeard = false
        discoveryStarted = localSendNow()
        // The socket joined the group on the old interface.
        if !multicastBlocked { startMulticast(generation) }
        discover()
    }

    /// The multicast socket may have been reclaimed in the background. (A reclaimed listener reports itself and halts the layer.)
    func resumed() {
        guard isRunning else { return }
        if !multicastBlocked { startMulticast(generation) }
        discover()
    }

    /// A fresh round now, which scans at once; a running one is replaced.
    func discover() {
        rounds = 0
        scanSkipped = false
        nextRound()
    }

    /// Without a list on screen, most scans (253 connections each) are left out where multicast works; one that was left out follows as soon
    /// as a list opens.
    func setSearching(_ on: Bool) {
        searching = on
        if on, scanSkipped { discover() }
    }

    func nextRound() {
        guard isRunning else { return }
        round?.cancel()
        let current = generation
        let index = rounds
        rounds += 1
        round = Task { await discoveryRound(current, index: index) }
    }

    private var isRunning: Bool { !loops.isEmpty }

    private func serverFailed(_ run: Int) {
        guard run == generation else { return }
        localSendLog.error("Server failed; stopping")
        stop()
        emit(.halted)
    }

    func sendContext(for fingerprint: String) -> (identity: LocalSendIdentity, local: DeviceInfo, hasServer: Bool, peer: LocalSendPeer)? {
        guard let identity, let local = receiver?.local, let peer = registry.peer(fingerprint: fingerprint) else { return nil }
        return (identity, local, receives && server != nil, peer)
    }

    var currentIdentity: LocalSendIdentity? { identity }
}

/// Random UUIDs, as LocalSend uses.
private final class RandomIds: NSObject, IdSource {
    func nextId() -> String { UUID().uuidString.lowercased() }
}
