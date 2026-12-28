import Foundation
import BeamOverCore

extension TransferHold: SendHold {}

extension BeamOverEngine {
    func sendText(to peer: NearbyPeer, plain: String, html: String?) {
        launch(peer, holding: false) { .text(plain: plain, html: html) }
    }

    /// The files are opened and checked while the link is set up: nothing is offered that can't be read.
    func sendFiles(to peer: NearbyPeer, files: [OutgoingFile]) {
        launch(peer, holding: true) { .files(try await OpenedFile.open(files)) }
    }

    /// The ring shows it right away; the send task tells the peer and closes the sockets.
    func cancel(_ peer: NearbyPeer) {
        guard sendTasks[peer.id] != nil else { return }
        beamOverLog.info("Send to \(peer.name, privacy: .public) cancelled by user")
        end(peer.id, L10n.cancelled)
    }

    func isSending(to peer: NearbyPeer) -> Bool { sendTasks[peer.id] != nil && outgoing[peer.id]?.isFinished == false }

    /// A receiver may give up over another connection than the one its offer came in on.
    func receiverEnded(_ failure: BeamOverMessage.Failure, by peer: PeerInfo) {
        guard let (key, send) = peerSends.first(where: { $0.value.sid == failure.sessionId && $0.value.receiver?.id == peer.id }) else { return }
        let error = BeamOverError(L10n.reason(of: failure), code: failure.failureCode)
        send.receiverEnded(error)
        end(key, error.message)
    }

    private func end(_ key: String, _ detail: String) {
        sendTasks[key]?.cancel()
        if outgoing[key]?.isFinished == false { outgoing[key] = failed(key, detail) }
    }

    /// Background time is up: what the peer still hears gets a little of its own.
    private func expire(_ key: String) {
        outgoing[key] = failed(key, L10n.cancelledInBackground)
        guard let task = sendTasks[key] else { return }
        task.cancel()
        BackgroundTask.bestEffort("beamover.failure", seconds: 4) { await task.value }
    }

    private func failed(_ key: String, _ detail: String) -> TransferState {
        TransferState(phase: .failed, detail: detail, check: outgoing[key]?.check.flatMap { $0.stays ? $0 : nil })
    }

    private func launch(_ peer: NearbyPeer, holding: Bool, _ prepare: @escaping @Sendable () async throws -> SendContent) {
        let key = peer.id
        // A cancelled send still tells the peer, which takes seconds: the new one shows at once and starts after it.
        let last = sendTasks[key]
        guard last?.isCancelled != false else { return }
        let send = PeerSend(host: self, peer: peer)
        peerSends[key] = send
        outgoing[key] = last == nil ? nil : TransferState(phase: .connecting, detail: L10n.connecting)
        send.update = { [weak self, weak send] state in
            guard let self, self.peerSends[key] === send, self.outgoing[key]?.isFinished != true || state.isFinished else { return }
            self.outgoing[key] = state
        }
        sendTasks[key] = Task {
            await last?.value
            // Keeps the sightings coming: a Bluetooth send follows the peer's rotating address (`currentPeripheral`).
            ble.beginScanning()
            defer { ble.endScanning() }
            let hold = holding ? TransferHold("beamover.send") { self.expire(key) } : nil
            defer { hold?.end() }
            send.hold = hold
            do {
                try Task.checkCancellation() // cancelled while it waited for the last one
                await ble.releaseForSend() // a background name lookup must not share the radio
                try await send.run(prepare)
                hold?.succeeded = true
                guard peerSends[key] === send else { return }
                Feedback.notify(.success)
                if let state = outgoing[key] { Spoken.announce(device: peer.name, result: state.detail) }
            } catch {
                guard peerSends[key] === send else { return }
                // An expiry handler may already have shown the real reason.
                if outgoing[key]?.isFinished != true {
                    let cancelled = error is CancellationError
                    outgoing[key] = failed(key, cancelled ? L10n.cancelled : error.localizedDescription)
                    if !cancelled {
                        Feedback.notify(.error)
                        Spoken.announce(device: peer.name, result: error.localizedDescription)
                    }
                }
            }
            sendTasks[key] = nil
            peerSends[key] = nil
            let result = outgoing[key]
            // In a task of its own: this one may be cancelled, and then it doesn't wait.
            Task {
                await timeToRead(4)
                if sendTasks[key] == nil, let result, result.isFinished, outgoing[key] == result { outgoing[key] = nil }
            }
        }
    }
}

extension BeamOverEngine: SendHost {
    func hotspotRoute(owner: String) -> (any HotspotRoute)? { HotspotJoin(engine: self, owner: owner) }

    /// iOS can't open a hotspot, so between two Apple devices AirDrop is the way out.
    func deadEnd(_ end: NoRouteLeft) async -> (error: Error, code: FailureCode) {
        let name = end.peer.name
        if let error = end.error, error.failureCode == .busy { return (error, .busy) }
        // Only the join of a hotspot says itself what the user can do.
        if end.route == Route.receiverHotspot, let error = end.error { return (error, .noDirectConnection) }
        let reason = if end.route == nil {
            end.noCommonWifi
        } else if let denied = end.error as? LocalNetworkDenied {
            denied.localizedDescription
        } else if end.route == Route.lan {
            NoRouteLeft.notReached(name)
        } else if end.route == Route.bluetooth, end.error != nil {
            String(localized: "The transfer to \(name) over Bluetooth didn't work.", comment: "%@ is a device name")
        } else {
            String(localized: "The connection to \(name) didn't work.", comment: "%@ is a device name")
        }
        if end.peer.platform != Platform.android {
            airDropHint = AirDropHint(peerName: name, reason: reason, triedDirect: end.triedDirect, files: end.files.map(\.file))
        }
        let result = RoutePlanner.shared.deadEnd(inputs: end.inputs)
        #if os(macOS)
        return (BeamOverError(L10n.text(result, to: end.peer, needsLocation: HotspotJoiner.needsLocation)), .noDirectConnection)
        #else
        return (BeamOverError(L10n.text(result, peer: name)), .noDirectConnection)
        #endif
    }
}
