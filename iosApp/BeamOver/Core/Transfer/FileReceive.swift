import Foundation
import BeamOverCore

/// One receive run over the route of one offer; a re-offer starts a new one.
@MainActor
final class FileReceive {
    private let engine: BeamOverEngine
    private let session: IncomingSession
    private let offer: BeamOverMessage.Offer
    private let link: InboundLink
    private var key: String { session.key }

    private var hotspot: HotspotLease?
    private var peerWifi: PeerWifiListener?
    private var pull: FilePull?
    private(set) var waitingForOffer = false
    /// For the measured speed.
    private var bytesDoneAt: Date?

    var isConnected: Bool { pull != nil }

    init(engine: BeamOverEngine, session: IncomingSession) {
        self.engine = engine
        self.session = session
        offer = session.offer
        link = session.link
    }

    /// Ends the connection at once, after a last word (`reason`) where a stream can carry it. False if there is none: then the sender
    /// has to hear it over the control link.
    @discardableResult
    func stop(telling reason: FailureCode?) -> Bool {
        guard let pull else {
            tearDown()
            return false
        }
        // `run` tears down once the stream is through.
        if let reason { pull.giveUp(reason) } else { pull.hangUp() }
        return true
    }

    private func tearDown() {
        peerWifi?.close()
        hotspot?.release()
    }

    /// False once a re-offer or an abort has taken over: late updates must not bring back an aborted session.
    private var isCurrent: Bool { engine.sessions[key] === session && session.attempt === self }

    private func show(_ state: TransferState) {
        if isCurrent { engine.upsertCard(session, state) }
    }

    func run() async {
        let hold = session.hold ?? TransferHold("beamover.receive") { [weak engine, weak session] in
            guard let engine, let session, engine.sessions[session.key] === session else { return }
            engine.abortReceive(session.key, BeamOverError(L10n.cancelledInBackground, code: .cancelledByReceiver), tellSender: true)
        }
        session.hold = hold
        // A run that was superseded leaves it to its successor.
        defer { if engine.sessions[key] !== session { hold.end() } }
        defer { if offer.route == Route.bluetooth, !link.closed, let sender = link.bluetooth { engine.ble.hurry(sender.central, false) } }
        beamOverLog.info("Receive \(self.key, privacy: .public): route \(self.offer.route.name, privacy: .public), endpoint \(self.offer.endpoint?.addresses.joined(separator: ", ") ?? "-", privacy: .public)")
        let total = session.totalBytes
        if session.acceptedByUser {
            let title = engine.incoming.first { $0.sessionId == key }?.title ?? L10n.files(offer.files.count)
            hold.continueInBackground(title: L10n.isSending(session.peer.name, title), subtitle: L10n.bytes(total), bytes: total,
                                      bluetooth: offer.route == Route.bluetooth)
        }
        do {
            let stream = try await connect(totalBytes: total)
            do { try Task.checkCancellation() } catch {
                stream.close()
                throw error
            }
            beamOverLog.info("Receive \(self.key, privacy: .public): connected")
            let saved = try await receive(stream, totalBytes: total, hold: hold)
            // The files are on disk, so they go into the history even if we were aborted just now.
            engine.addToHistory(session, saved)
            hold.succeeded = true
            show(TransferState(phase: .done, detail: L10n.savedInFiles))
            Feedback.notify(.success)
            // A late offer for it would be a mistake of the sender.
            if isCurrent { engine.finished(session, .invalidOffer) }
        } catch {
            // Files that were complete before the transfer broke off stay.
            if let interrupted = error as? ReceiveInterrupted { engine.addToHistory(session, interrupted.saved) }
            if !Task.isCancelled, isCurrent { failed(error) }
        }
        await pull?.gaveUp()
        tearDown()
        // Both would hold this run, and with it the session and the stream, forever.
        pull = nil
        if session.attempt === self { session.attempt = nil }
    }

    private func failed(_ error: Error) {
        beamOverLog.error("Receive \(self.key, privacy: .public) failed: \(error.localizedDescription, privacy: .public)")
        show(TransferState(phase: .failed, detail: error.localizedDescription))
        Feedback.notify(.error)
        // With a stream, that has told the sender, or its end does. But a sender whose link is still open may not have taken the stream.
        if pull == nil || !link.closed { engine.tell(session, BeamOverError(error.localizedDescription, code: error.failureCode)) }
        engine.finished(session, error.failureCode ?? .connectionLost)
    }

    private func receive(_ stream: SecureStream, totalBytes total: Int64, hold: TransferHold) async throws -> [(meta: FileMeta, url: URL)] {
        let bluetooth = offer.route == Route.bluetooth
        // The sender's reasons are not known here: "slow" if it will take a while at the speed we know.
        let note = bluetooth ? L10n.text(RoutePlanner.shared.bluetoothNote(
            first: false, totalBytes: total,
            bytesPerSecond: RoutePlanner.shared.bluetoothSpeed(memory: engine.identity.routes(to: session.peer.id), link: nil, now: Identity.now))) : nil
        if bluetooth { engine.ble.holdScan() } // scanning would take airtime from the transfer
        defer { if bluetooth { engine.ble.releaseScan() } }
        show(.moving(0, total, note: note))
        let startedAt = Date()
        let legs = IncomingLegs(stream, key: offer.route == Route.lan || offer.route == Route.peerWifi ? offer.key : nil)
        let pull = FilePull(legs, into: ReceivedFolder.url, expected: offer.files) { done, total in
            let at = Date()
            Task { @MainActor in
                if done >= total { self.bytesDoneAt = at }
                if self.isCurrent { self.session.received = done }
                self.show(.moving(done, total, confirming: L10n.saving, note: note))
                hold.progress(done, total)
            }
        }
        self.pull = pull
        let saved = try await pull.run()
        if bluetooth {
            let millis = Int64((bytesDoneAt ?? Date()).timeIntervalSince(startedAt) * 1000)
            beamOverLog.info("Receive \(self.key, privacy: .public): \(total) bytes over bluetooth in \(millis) ms")
            // The link is the same in both directions: this also plans our next send to that device.
            engine.identity.learn(session.peer.id) { known, now in
                known.connected(route: Route.bluetooth, now: now, setupMs: 0).transferred(route: Route.bluetooth, now: now, bytes: total, millis: millis)
            }
        }
        return saved
    }

    private func connect(totalBytes: Int64) async throws -> SecureStream {
        if offer.route == Route.lan, let endpoint = offer.endpoint { return try await connectOverLan(endpoint) }
        if offer.route == Route.senderHotspot, let endpoint = offer.endpoint, let wifi = offer.wifi {
            return try await joinHotspot(wifi, endpoint, totalBytes: totalBytes)
        }
        if offer.route == Route.bluetooth { return try await openChannel() }
        if offer.route == Route.peerWifi { return try await listenOnPeerWifi() }
        throw BeamOverError(BeamOverEngine.cannotHost)
    }

    private func connectOverLan(_ endpoint: TcpEndpoint) async throws -> SecureStream {
        do {
            return try await Tcp.connect(addresses: endpoint.addresses, port: endpoint.port, key: offer.key, wifiOnly: true, timeout: Tcp.lanTimeout)
        } catch {
            try Task.checkCancellation()
            if error is LocalNetworkDenied { throw error } // a hotspot would not help
            // Client isolation or a guest Wi-Fi in the same subnet.
            beamOverLog.info("Receive \(self.key, privacy: .public): LAN failed (\(error.localizedDescription, privacy: .public)), asking for another route")
            try await askForAnotherRoute(String(localized: "Switching to a direct connection …", comment: "Transfer state"))
        }
    }

    private func joinHotspot(_ wifi: WifiCredentials, _ endpoint: TcpEndpoint, totalBytes: Int64) async throws -> SecureStream {
        #if os(macOS)
        if !HotspotJoiner.canJoin {
            // Joining was switched off, or macOS started to require an administrator, after our caps went out.
            beamOverLog.info("Receive \(self.key, privacy: .public): can't join \(wifi.ssid, privacy: .public) on this Mac, asking for another route")
            try await askForAnotherRoute()
        }
        #endif
        // The sender's only other route is Bluetooth, which it never uses above this size.
        let hasOther = totalBytes <= RoutePlanner.shared.BLUETOOTH_MAX_BYTES && session.peer.caps.l2cap
        do {
            let lease = try await engine.reserveWifi(owner: key, hasOther: hasOther) {
                self.show(TransferState(phase: .waiting, detail: L10n.waitingForOtherTransfer))
            }
            hotspot = lease
            show(TransferState(phase: .joining, detail: L10n.joiningWifi(of: session.peer.name)))
            let gateways = try await engine.joinQuietly(lease, wifi: wifi) { number, total in
                show(TransferState(phase: .joining, detail: L10n.joiningWifi(of: session.peer.name, attempt: number, of: total)))
            }
            try Task.checkCancellation()
            show(TransferState(phase: .joining, detail: L10n.connecting(to: session.peer.name)))
            return try await Tcp.connect(addresses: endpoint.addresses + gateways, port: endpoint.port, key: offer.key, wifiOnly: true, timeout: 30)
        } catch {
            try Task.checkCancellation()
            // Without another route the join error says more.
            let declined = (error as? BeamOverError)?.message == HotspotJoiner.declined
            guard !declined, !link.closed, hasOther else { throw error }
            beamOverLog.info("Receive \(self.key, privacy: .public): hotspot failed (\(error.localizedDescription, privacy: .public)), asking for another route")
            hotspot?.release()
            hotspot = nil
            try await askForAnotherRoute(busy: error.failureCode == .busy)
        }
    }

    private func openChannel() async throws -> SecureStream {
        show(TransferState(phase: .connecting, detail: L10n.connectingViaBluetooth))
        do {
            guard let central = link.bluetooth?.central else { throw BeamOverError(.invalidOffer) }
            let psm = try await engine.ble.channel()
            // Registered before the sender learns the PSM, so its channel can't be missed.
            let expectation = engine.ble.expectChannel(from: central)
            defer { engine.ble.forget(expectation) }
            engine.ble.hurry(central, true)
            try await link.send(BeamOverMessage.ChannelReady(sessionId: offer.sessionId, psm: Int32(psm)))
            return try await L2cap.accept(expectation, key: offer.key)
        } catch {
            try Task.checkCancellation()
            if link.closed { throw error } // the sender is gone
            beamOverLog.error("Receive \(self.key, privacy: .public): no L2CAP channel (\(error.localizedDescription, privacy: .public)), asking for another route")
            engine.identity.learn(session.peer.id) { known, now in known.failed(route: Route.bluetooth, now: now) }
            try await askForAnotherRoute()
        }
    }

    private func listenOnPeerWifi() async throws -> SecureStream {
        do {
            let listener = try await PeerWifiListener.start(key: offer.key)
            peerWifi = listener // closed by tearDown
            try Task.checkCancellation()
            try await link.send(BeamOverMessage.PeerWifiReady(sessionId: offer.sessionId, service: listener.service))
            return try await listener.accept(timeout: PeerWifi.acceptTimeout)
        } catch {
            try Task.checkCancellation()
            if link.closed { throw error } // the sender is gone
            beamOverLog.error("Receive \(self.key, privacy: .public): no peer-to-peer Wi-Fi (\(error.localizedDescription, privacy: .public)), asking for another route")
            peerWifi?.close()
            try await askForAnotherRoute()
        }
    }

    /// The route failed before any file byte moved. A re-offer, a Failure or a closed link cancels this run.
    private func askForAnotherRoute(_ detail: String = String(localized: "Trying another way …", comment: "Transfer state: the first route did not work"),
                                    busy: Bool = false) async throws -> Never {
        show(TransferState(phase: .waiting, detail: detail))
        waitingForOffer = true
        try await link.send(BeamOverMessage.NeedHotspot(sessionId: offer.sessionId, failed: offer.route, unseen: false, busy: busy))
        try await Task.sleep(for: .seconds(90))
        throw BeamOverError(String(localized: "\(session.peer.name) isn't responding", comment: "%@ is a device name"))
    }
}
