import SwiftUI
import BeamOverCore

extension LocalSendModel {
    func offered(_ offer: IncomingOffer) {
        let sessionId = offer.sessionId
        let key = KnownDevices.companion.localSendKey(fingerprint: offer.senderFingerprint)
        let name = offer.sender.displayName
        // A BeamOver device blocked as such is blocked here too, whatever else the rules let in.
        if engine?.identity.knownDevices.blocksBeamOver(beamOverId: offer.sender.beamOverId) == true {
            localSendLog.info("Offer \(sessionId, privacy: .public): declined, its BeamOver device is blocked")
            enqueueDecision(sessionId, accept: false)
            return
        }
        var consent = Consent.ask
        if let identity = engine?.identity {
            consent = identity.receiveRules.consent(rule: identity.rule(for: key), proven: offer.verified, totalBytes: offer.totalBytes, nowMillis: Identity.now)
        }
        if consent != .accept && TestSwitches.autoAcceptOffers {
            localSendLog.info("Offer \(sessionId, privacy: .public): accepted by -autoAcceptOffers")
            consent = .accept
        }
        if consent == .decline {
            localSendLog.info("Offer \(sessionId, privacy: .public): declined by the receive rules")
            enqueueDecision(sessionId, accept: false)
            return
        }
        if offer.verified { engine?.identity.seen(key, name: name) }
        let title = offer.files.count == 1 ? Format.shared.safeFileName(name: offer.files[0].fileName, fallback: L10n.fileFallbackName) : L10n.files(offer.files.count)
        DustStage.cardArrives(sessionId, sender: "ls:" + offer.senderFingerprint, name: name)
        let trusted = engine?.identity.receiveRules.autoAccept == .trusted
        let isNamesake = engine?.identity.isNamesake(key, name: name) == true
        let stranger = offer.verified && engine?.identity.isStranger(key) == false ? nil : offer.remoteAddress
        let isQuiet = consent == .ask && !questionAlerts.admits(nowMillis: monotonicMillis(), stranger: stranger)
        incoming.append(IncomingTransfer(sessionId: sessionId, from: name, title: title,
                                         totalSize: offer.totalBytes, state: TransferState(phase: .ask, detail: L10n.waitingForAnswer, note: isNamesake ? L10n.localSendNamesake : nil),
                                         // Without a certificate, or with the name of another device, Accept doesn't trust the sender anyway.
                                         offersOnce: offer.verified && trusted && !isNamesake, canBlock: !key.isEmpty, isQuiet: isQuiet))
        if consent == .accept {
            localSendLog.info("Offer \(sessionId, privacy: .public): accepted by the receive rules")
            if hasRoom(sessionId) { startReceiving(sessionId) }
        } else {
            askingSenders[sessionId] = AskingSender(key: key, name: name, verified: offer.verified, isNamesake: isNamesake)
            if !isQuiet { Feedback.notify(.warning) }
        }
    }

    /// Shown as failed, so that the user can ask for fewer files, but only for a sender who could have asked too.
    func refusedForCount(_ offer: OversizedOffer) {
        guard let identity = engine?.identity, !identity.knownDevices.blocksBeamOver(beamOverId: offer.sender.beamOverId) else { return }
        let key = KnownDevices.companion.localSendKey(fingerprint: offer.senderFingerprint)
        guard identity.receiveRules.consent(rule: identity.rule(for: key), proven: offer.verified, totalBytes: 0, nowMillis: Identity.now) != .decline else { return }
        // One card per address: refused offers need no session, so there may be many.
        let id = "oversized-" + offer.remoteAddress
        guard !incoming.contains(where: { $0.sessionId == id }) else { return }
        incoming.append(IncomingTransfer(sessionId: id, from: offer.sender.displayName, title: L10n.files(Int(offer.fileCount)), totalSize: 0,
                                         state: TransferState(phase: .failed, detail: L10n.tooManyFiles)))
        Feedback.notify(.error)
        removeCardLater(id)
    }

    func ended(_ end: SessionEnd, files: [ReceivedFile]) {
        let sessionId = end.sessionId
        receiving.remove(sessionId)
        askingSenders[sessionId] = nil
        defer { transfersChanged(succeeded: end.reason == .finished && end.missing.isEmpty) }
        if !files.isEmpty {
            engine?.history.add(ReceivedItem(id: sessionId, time: Date(), from: end.sender.displayName, files: files))
        }
        guard incoming.contains(where: { $0.sessionId == sessionId }) else { return }
        let state: TransferState
        switch end.reason {
        case .finished where end.missing.isEmpty:
            state = TransferState(phase: .done, detail: L10n.savedInFiles)
            Feedback.notify(.success)
        case .finished:
            let all = L10n.files(Int(end.missing.count) + files.count)
            state = TransferState(phase: .failed, detail: String(localized: "\(Int(end.missing.count)) of \(all) missing", comment: "%1$lld files of %2$@ (e.g. “5 files”) did not arrive"))
        case .cancelledByReceiver:
            state = TransferState(phase: .failed, detail: L10n.cancelled)
        case .timedOut:
            state = TransferState(phase: .failed, detail: end.accepted ? String(localized: "No more data", comment: "Incoming transfer stalled") : String(localized: "No answer", comment: "The sender did not answer"))
        case .cancelledBySender:
            state = TransferState(phase: .failed, detail: String(localized: "\(end.sender.displayName) cancelled", comment: "%@ is a device name"))
        default:
            state = TransferState(phase: .failed, detail: connectionLost)
        }
        if state.phase == .failed && end.reason != .cancelledByReceiver {
            Feedback.notify(.error)
        }
        update(sessionId, state, force: true)
        removeCardLater(sessionId)
    }

    func answer(sessionId: String, _ answer: IncomingAnswer) {
        switch answer {
        case .accept: accept(sessionId: sessionId)
        case .acceptOnce: accept(sessionId: sessionId, always: false)
        case .decline: decline(sessionId: sessionId)
        case .block:
            if let sender = askingSenders[sessionId], !sender.key.isEmpty {
                let rename = sender.verified || engine?.identity.rule(for: sender.key) == nil
                engine?.identity.setRule(.block, for: sender.key, name: rename ? sender.name : "")
                localSendLog.info("Offer \(sessionId, privacy: .public): sender blocked")
            }
            decline(sessionId: sessionId)
        }
    }

    /// `always` (by default as the receive rules say) trusts the sender for its next offers, which only a proven fingerprint allows.
    func accept(sessionId: String, always: Bool? = nil) {
        guard incoming.contains(where: { $0.sessionId == sessionId && $0.state.phase == .ask }), hasRoom(sessionId) else { return }
        if let sender = askingSenders.removeValue(forKey: sessionId), let identity = engine?.identity {
            let trust = sender.verified && !sender.isNamesake && (always ?? (identity.receiveRules.autoAccept == .trusted))
            // An unverified sender claiming a known fingerprint doesn't rename that device.
            let rename = sender.verified || identity.rule(for: sender.key) == nil
            identity.accepted(sender.key, name: rename ? sender.name : "", always: trust)
        }
        startReceiving(sessionId)
        if let card = incoming.first(where: { $0.sessionId == sessionId }) {
            hold?.continueInBackground(title: L10n.isSending(card.from, card.title), subtitle: L10n.bytes(card.totalSize), bytes: card.totalSize)
        }
    }

    /// If the offered files don't fit on the disk, the offer is refused (507, Insufficient Storage).
    private func hasRoom(_ sessionId: String) -> Bool {
        guard let index = incoming.firstIndex(where: { $0.sessionId == sessionId }),
              !ReceivedFiles.hasRoom(for: incoming[index].totalSize + (engine?.outstandingBytes(besides: sessionId) ?? 0), in: ReceivedFolder.url) else { return true }
        localSendLog.error("Offer \(sessionId, privacy: .public): \(self.incoming[index].totalSize) bytes don't fit on the disk")
        askingSenders[sessionId] = nil
        incoming[index].state = TransferState(phase: .failed, detail: L10n.text(FailureCode.noSpace))
        engine?.noRoom = incoming[index]
        Feedback.notify(.error)
        removeCardLater(sessionId)
        let hub = hub
        Task { await hub.refuseForSpace(sessionId) }
        return false
    }

    func outstandingBytes(besides sessionId: String) -> Int64 {
        incoming.filter { receiving.contains($0.sessionId) && $0.sessionId != sessionId }.reduce(0) { $0 + max(0, $1.totalSize - $1.state.done) }
    }

    private func startReceiving(_ sessionId: String) {
        guard let index = incoming.firstIndex(where: { $0.sessionId == sessionId }), incoming[index].state.phase == .ask else { return }
        receiving.insert(sessionId)
        incoming[index].state = TransferState(phase: .connecting, detail: String(localized: "Waiting for data …", comment: "Incoming LocalSend transfer: accepted, the sender has yet to start"))
        transfersChanged()
        let hub = hub
        Task {
            // The offer may have ended a moment ago, with the layer: then no `.ended` follows any more.
            if await !hub.decide(sessionId, accept: true) { offerGone(sessionId, L10n.text(FailureCode.connectionLost)) }
        }
    }

    private func offerGone(_ sessionId: String, _ reason: String) {
        guard receiving.remove(sessionId) != nil else { return } // ended the normal way meanwhile
        localSendLog.notice("Offer \(sessionId, privacy: .public): gone before the answer")
        update(sessionId, TransferState(phase: .failed, detail: reason))
        removeCardLater(sessionId)
        transfersChanged()
    }

    func decline(sessionId: String) {
        guard let index = incoming.firstIndex(where: { $0.sessionId == sessionId }), incoming[index].state.phase == .ask else { return }
        askingSenders[sessionId] = nil
        incoming.remove(at: index)
        enqueueDecision(sessionId, accept: false)
    }

    func cancelReceive(sessionId: String) {
        guard let card = incoming.first(where: { $0.sessionId == sessionId }), !card.state.isFinished else { return }
        guard card.state.phase != .ask else { return decline(sessionId: sessionId) }
        let hub = hub
        Task {
            let (known, call) = await hub.cancelReceive(sessionId)
            if !known { offerGone(sessionId, L10n.cancelled) }
            guard let notice = call, let identity = await hub.currentIdentity else { return }
            BackgroundTask.bestEffort("beamover.localsend.cancel", seconds: 3) {
                _ = try? await LocalSendClient.exchange(address: notice.address, port: notice.port, https: notice.https, identity: identity, pinned: notice.expectedFingerprint,
                                                        request: LocalSendBridge.shared.data(bytes: notice.request), connectTimeout: 2, responseTimeout: 2)
            }
        }
    }

    private func enqueueDecision(_ sessionId: String, accept: Bool) {
        let hub = hub
        Task { await hub.decide(sessionId, accept: accept) }
    }
}
