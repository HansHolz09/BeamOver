import Foundation
import BeamOverCore

extension BeamOverEngine {
    func handle(_ link: InboundLink, _ message: BeamOverMessage) {
        switch message {
        case let text as BeamOverMessage.Text: take(text, via: link)
        case let offer as BeamOverMessage.Offer: take(offer, via: link)
        case let failure as BeamOverMessage.Failure:
            let key = IncomingSession.key(of: link.peer, failure.sessionId)
            if sessions[key] != nil {
                link.explained()
                abortReceive(key, BeamOverError(L10n.reason(of: failure), code: failure.failureCode), tellSender: false)
            } else {
                receiverEnded(failure, by: link.peer)
            }
        default: break
        }
    }

    private func take(_ received: BeamOverMessage.Text, via link: InboundLink) {
        let sender: PeerInfo = link.peer
        guard TestSwitches.autoAcceptOffers || identity.receiveRules.receivesText(rule: identity.rule(for: sender.id), nowMillis: Identity.now) else {
            beamOverLog.info("Text from \(sender.id, privacy: .public) turned away by the receive rules")
            return refuse("", BeamOverError(.declined), via: link)
        }
        identity.seen(sender.id, name: sender.name)
        Task { try? await link.send(BeamOverMessage.Ack.shared) }
        // Anyone in range may send texts: keep them bounded.
        let stranger = identity.isStranger(sender.id) ? sender.id : nil
        let admitted = admitsText(of: stranger)
        let text = RichText.shared.received(text: received, formatted: admitted)
        let item = ReceivedItem(id: Ids.shared.session(), time: Date(), from: sender.name, plain: text.plain, html: text.html, stranger: stranger)
        // A silent text doesn't show the user who tried a code.
        if arrived(item, admitted: admitted) { link.explained() }
    }

    private func take(_ offer: BeamOverMessage.Offer, via link: InboundLink) {
        let key = IncomingSession.key(of: link.peer, offer.sessionId)
        if let ended = endedSessions.reason(key) { return refuse(offer.sessionId, BeamOverError(ended), via: link) }
        let existing = sessions[key]
        if existing != nil { link.explained() }
        if let invalid = problem(with: offer, continuing: existing) {
            guard let existing else { return refuse(offer.sessionId, invalid, via: link) }
            existing.link = link
            return abortReceive(key, invalid, tellSender: true)
        }
        if let existing {
            existing.offer = offer
            existing.link = link
            if !existing.accepted {
                showQuestion(existing)
            } else if existing.attempt?.hasFiles == true {
                // Each repetition would save the same files once more.
                abortReceive(key, BeamOverError(.invalidOffer), tellSender: true)
            } else if joinsUnasked(existing) {
                existing.accepted = false
                existing.attempt?.stop(telling: nil)
                existing.task?.cancel()
                ask(existing)
            } else {
                startReceive(existing)
            }
            return
        }
        let session = IncomingSession(offer: offer, link: link)
        let peer = session.peer
        var consent = identity.receiveRules.consent(rule: identity.rule(for: peer.id), proven: true, totalBytes: session.totalBytes, nowMillis: Identity.now)
        if consent != .accept && TestSwitches.autoAcceptOffers {
            beamOverLog.info("Receive \(key, privacy: .public): accepted by -autoAcceptOffers")
            consent = .accept
        }
        if consent == .decline {
            beamOverLog.info("Receive \(key, privacy: .public): declined by the receive rules")
            return refuse(offer.sessionId, BeamOverError(.declined), via: link)
        }
        guard admits(peer) else {
            beamOverLog.error("Receive \(key, privacy: .public): too many open offers, refused")
            return refuse(offer.sessionId, BeamOverError(.busy), via: link)
        }
        identity.seen(peer.id, name: peer.name)
        sessions[key] = session
        link.explained()
        if consent == .accept, !joinsUnasked(session) {
            beamOverLog.info("Receive \(key, privacy: .public): accepted by the receive rules")
            guard hasRoom(for: session) else { return }
            session.accepted = true
            startReceive(session)
        } else {
            ask(session)
        }
    }

    /// A Mac joins the sender's Wi-Fi without a system question, with all its traffic: for a stranger let in by "Everyone" the user decides.
    private func joinsUnasked(_ session: IncomingSession) -> Bool {
        #if os(macOS)
        session.offer.route == Route.senderHotspot && !session.acceptedByUser && identity.rule(for: session.peer.id) != .accept
            && !TestSwitches.autoAcceptOffers
        #else
        false
        #endif
    }

    /// Whether another offer of `peer` may be taken in.
    private func admits(_ peer: PeerInfo) -> Bool {
        let undecided = sessions.values.filter { !$0.accepted }
        let strangers = sessions.values.count { $0.accepted && identity.rule(for: $0.peer.id) == nil }
        // Offers that fail at once would otherwise pile up cards.
        let ended = incoming.count { $0.state.isFinished }
        return OfferLimit.shared.admits(rule: identity.rule(for: peer.id), undecidedOfPeer: Int32(undecided.count { $0.peer.id == peer.id }),
                                        open: Int32(undecided.count + strangers + ended))
    }

    private func problem(with offer: BeamOverMessage.Offer, continuing existing: IncomingSession?) -> BeamOverError? {
        if let invalid = OfferValidator.shared.check(offer: offer) { return BeamOverError(invalid.failure) }
        if offer.route == Route.receiverHotspot { return BeamOverError(Self.cannotHost) }
        guard let existing else { return nil }
        if !OfferValidator.shared.sameSession(offer: offer, earlier: existing.offer) { return BeamOverError(.invalidOffer) }
        // The user was asked about the first files, and may be about to say yes: a re-offer with others must not slip them in.
        return Self.sameFiles(existing.offer, offer) ? nil : BeamOverError(.declined)
    }

    static func sameFiles(_ a: BeamOverMessage.Offer, _ b: BeamOverMessage.Offer) -> Bool {
        a.files.map { [$0.name, String($0.size)] } == b.files.map { [$0.name, String($0.size)] }
    }

    private func refuse(_ sessionId: String, _ reason: BeamOverError, via link: InboundLink) {
        Task { try? await link.send(BeamOverMessage.Failure(sessionId: sessionId, reason: reason.message, code: reason.code?.wire)) }
    }

    private func showQuestion(_ session: IncomingSession) {
        // The user has decided about a device with a rule before.
        let check = identity.rule(for: session.peer.id) == nil
            ? PeerCheck(code: session.link.code, isNamesake: identity.isNamesake(session.peer), stays: false) : nil
        upsertCard(session, TransferState(phase: .ask, detail: L10n.waitingForAnswer, check: check))
    }

    private func ask(_ session: IncomingSession) {
        let key = session.key
        showQuestion(session)
        Feedback.notify(.warning)
        // If the user leaves without an answer, iOS suspends this timer, and the sender would wait for minutes.
        let background = BackgroundTask("beamover.ask") { [weak self] in self?.decline(sessionId: key) }
        session.task = Task {
            defer { background.end() }
            do { try await Task.sleep(for: .seconds(Self.askTimeout)) } catch { return }
            decline(sessionId: key)
        }
    }

    func linkClosed(_ link: InboundLink) {
        let mine = sessions.filter { $0.value.link === link }
        for (key, session) in mine where !session.accepted {
            beamOverLog.error("Receive \(key, privacy: .public): control link lost while waiting")
            abortReceive(key, BeamOverError(.connectionLost), tellSender: false)
        }
        // The sender closes the control link only once the stream stands: give a running handshake a moment. So does one that offers the
        // next route over another link, where the offer may take longer than the end of this one. Joining a hotspot takes longer and
        // disturbs Bluetooth; a failed join ends the run itself.
        for (key, session) in mine where session.accepted && session.attempt?.isConnected == false {
            let attempt = session.attempt
            let joins = session.offer.route == Route.senderHotspot && session.attempt?.waitingForOffer != true
            let grace: Double = joins ? 55 : 8
            Task {
                try? await Task.sleep(for: .seconds(grace))
                guard self.sessions[key] === session, session.attempt === attempt, session.link === link,
                      attempt?.isConnected == false else { return }
                beamOverLog.error("Receive \(key, privacy: .public): sender gone before connecting")
                self.abortReceive(key, BeamOverError(.connectionLost), tellSender: false)
            }
        }
    }

    /// `sessionId` here and below is that of the card (`IncomingSession.key`).
    func answer(sessionId: String, _ answer: IncomingAnswer) {
        switch answer {
        case .accept: accept(sessionId: sessionId)
        case .acceptOnce: accept(sessionId: sessionId, always: false)
        case .decline: decline(sessionId: sessionId)
        case .block:
            guard let session = sessions[sessionId], !session.accepted else { return }
            identity.setRule(.block, for: session.peer.id, name: session.peer.name)
            beamOverLog.info("Receive \(sessionId, privacy: .public): sender blocked")
            decline(sessionId: sessionId)
        }
    }

    /// `always` trusts the sender for its next offers; by default as the receive rules say.
    func accept(sessionId: String, always: Bool? = nil) {
        guard let session = sessions[sessionId], !session.accepted, hasRoom(for: session) else { return }
        session.accepted = true
        session.acceptedByUser = true
        identity.accepted(session.peer.id, name: session.peer.name, always: always ?? (identity.receiveRules.autoAccept == .trusted))
        startReceive(session)
    }

    /// If the offered files don't fit on the disk, the offer ends here and the sender learns why.
    private func hasRoom(for session: IncomingSession) -> Bool {
        let total = session.totalBytes
        guard !ReceivedFiles.hasRoom(for: total + outstandingBytes(besides: session.key), in: ReceivedFolder.url) else { return true }
        beamOverLog.error("Receive \(session.key, privacy: .public): \(total) bytes don't fit on the disk")
        upsertCard(session, TransferState(phase: .connecting, detail: L10n.connecting))
        abortReceive(session.key, BeamOverError(.noSpace), tellSender: true)
        noRoom = incoming.first { $0.sessionId == session.key }
        return false
    }

    /// What the other running receives, LocalSend's included, will still take from the disk.
    func outstandingBytes(besides key: String) -> Int64 {
        sessions.values.reduce(localSend.outstandingBytes(besides: key)) { $1.key == key ? $0 : $0 + $1.outstanding }
    }

    func cancelReceive(sessionId: String) {
        guard let session = sessions[sessionId] else { return }
        guard session.accepted else { return decline(sessionId: sessionId) }
        beamOverLog.info("Receive \(sessionId, privacy: .public) cancelled by user")
        abortReceive(sessionId, BeamOverError(L10n.cancelled, code: .cancelledByReceiver), tellSender: true)
    }

    func decline(sessionId: String) {
        guard let session = sessions[sessionId], !session.accepted else { return }
        end(session, .declined)
        session.task?.cancel()
        tell(session, BeamOverError(.declined))
        incoming.removeAll { $0.sessionId == sessionId }
    }

    private func end(_ session: IncomingSession, _ reason: FailureCode) {
        sessions[session.key] = nil
        endedSessions.add(session.key, reason)
    }

    /// The files are here, or the run failed and has told the sender.
    func finished(_ session: IncomingSession, _ reason: FailureCode) {
        end(session, reason)
        removeCardLater(session.key)
    }

    private func startReceive(_ session: IncomingSession) {
        session.task?.cancel()
        // Frees the old run's hotspot before the new run joins (maybe the same SSID).
        session.attempt?.stop(telling: nil)
        let attempt = FileReceive(engine: self, session: session)
        session.attempt = attempt
        session.received = 0
        upsertCard(session, TransferState(phase: .connecting, detail: L10n.connecting))
        session.task = Task { await attempt.run() }
    }

    /// Synchronous on purpose: the background expiry handler relies on it.
    func abortReceive(_ key: String, _ reason: BeamOverError, tellSender: Bool) {
        guard let session = sessions[key] else { return }
        end(session, reason.code ?? .connectionLost)
        defer { session.hold?.end() } // after the message below has got its own time
        session.task?.cancel()
        let toldByStream = session.attempt?.stop(telling: tellSender ? reason.code ?? .connectionLost : nil) ?? false
        if toldByStream, let run = session.task {
            BackgroundTask.bestEffort("beamover.failure", seconds: 3) { await run.value }
        } else if tellSender {
            tell(session, reason.code == .cancelledByReceiver ? BeamOverError(.cancelledByReceiver) : reason)
        }
        guard let index = incoming.firstIndex(where: { $0.sessionId == key }), !incoming[index].state.isFinished else { return }
        incoming[index].state = TransferState(phase: .failed, detail: reason.message)
        if reason.code != .cancelledByReceiver { Feedback.notify(.error) }
        removeCardLater(key)
    }

    /// Over a new connection if the sender has closed its own.
    func tell(_ session: IncomingSession, _ reason: BeamOverError) {
        let (link, peer, sid) = (session.link, session.peer, session.offer.sessionId)
        BackgroundTask.bestEffort("beamover.failure", seconds: link.closed ? 8 : 2) { [self] in
            if !link.closed {
                _ = try? await link.send(BeamOverMessage.Failure(sessionId: sid, reason: reason.message, code: reason.code?.wire))
            } else if let nearby = peers.first(where: { $0.id == NearbyPeer.key(deviceId: peer.id) }) {
                await ControlPath(peer: nearby, ble: ble, lan: lan, identity: identity, tag: "Receive \(sid)")
                    .tellFailure(to: peer.id, sessionId: sid, reason: reason.message, code: reason.code)
            }
        }
    }

    func upsertCard(_ session: IncomingSession, _ state: TransferState) {
        let files = session.offer.files
        // As it will be saved: an invisible character could make "….command" read like a PDF, or a line break bring a made-up code.
        let title = files.count == 1 ? Format.shared.safeFileName(name: files[0].name, fallback: L10n.fileFallbackName) : L10n.files(files.count)
        let card = IncomingTransfer(sessionId: session.key, from: session.peer.name, title: title,
                                    totalSize: files.reduce(0) { $0 + $1.size }, state: state,
                                    offersOnce: identity.receiveRules.autoAccept == .trusted, canBlock: true)
        if let index = incoming.firstIndex(where: { $0.sessionId == card.sessionId }) {
            incoming[index] = card
        } else {
            DustStage.cardArrives(card.sessionId, sender: NearbyPeer.key(deviceId: session.peer.id), name: card.from)
            incoming.append(card)
        }
    }

    private func removeCardLater(_ key: String) {
        Task {
            await timeToRead(5)
            guard let card = incoming.first(where: { $0.sessionId == key && $0.state.isFinished }) else { return }
            DustStage.removeCard(key, done: card.state.phase == .done) {
                self.incoming.removeAll { $0.sessionId == key && $0.state.isFinished }
            }
        }
    }

    func addToHistory(_ session: IncomingSession, _ saved: [(meta: FileMeta, url: URL)]) {
        history.add(ReceivedItem(
            id: session.key, time: Date(), from: session.peer.name,
            files: saved.map { ReceivedFile(name: $0.url.lastPathComponent, size: $0.meta.size, mime: $0.meta.mime, path: $0.url.lastPathComponent) }))
    }
}
