import Foundation
import BeamOverCore

extension LocalSendHub {
    func info(query: [String: String]) -> HttpReply {
        receiver?.info(query: query) ?? LocalSendReceiver.companion.notFound()
    }

    /// `certificate`: fingerprint of the client certificate, nil if none.
    func register(body: Data, address: String, certificate: String?) -> HttpReply {
        guard let receiver else { return LocalSendReceiver.companion.notFound() }
        let result = receiver.register(body: LocalSendBridge.shared.bytes(data: body), remoteAddress: address,
                                       certificateFingerprint: certificate, nowMillis: localSendNow())
        if let peer = result.peer {
            // Without a client certificate this is only a claim. A known device at a new address is asked right back.
            let ask = dialBacks.shouldAsk(seen: peer, known: registry.peer(fingerprint: peer.fingerprint), nowMillis: localSendNow())
            record(peer)
            if ask, let identity {
                let local = receiver.local
                let run = generation
                Task {
                    let call = LocalSendDiscovery.shared.dialBack(local: local, peer: peer)
                    if let proven = await LocalSendProbe.register(call, local: local, identity: identity) { record(proven, run: run) }
                }
            }
        }
        return result.reply
    }

    /// Texts and refusals are answered at once; an offer waits for the user, a timeout, a cancel, or its connection to close.
    func prepareUpload(query: [String: String], body: Data, address: String, certificate: String?, stream: LocalSendStream) async -> HttpReply {
        guard let receiver else { return LocalSendReceiver.companion.notFound() }
        let result = receiver.prepareUpload(query: query, body: LocalSendBridge.shared.bytes(data: body), remoteAddress: address,
                                            certificateFingerprint: certificate, nowMillis: localSendNow())
        releaseLargeBody(stream)
        if let oversized = result.oversized {
            localSendLog.info("Offer from \(oversized.sender.alias, privacy: .public) at \(address, privacy: .public) refused: \(oversized.fileCount) files")
            emit(.oversized(oversized))
        }
        if let text = result.text {
            guard await admitsText(text) else {
                localSendLog.info("Text from \(text.sender.alias, privacy: .public) at \(address, privacy: .public) turned away by the receive rules")
                return HttpReply.companion.error(status: 403, message: "Rejected")
            }
            localSendLog.info("Text from \(text.sender.alias, privacy: .public) at \(address, privacy: .public)")
            emit(.text(text))
        }
        guard let offer = result.offer else { return result.reply ?? LocalSendReceiver.companion.badRequest() }
        localSendLog.info("Offer \(offer.sessionId, privacy: .public) from \(offer.sender.alias, privacy: .public) at \(address, privacy: .public): \(offer.files.count) file(s), \(offer.totalBytes) bytes")
        emit(.offer(offer))
        return await withCheckedContinuation { continuation in
            pending[offer.sessionId] = PendingOffer(continuation: continuation, total: offer.totalBytes, connection: ObjectIdentifier(stream))
        }
    }

    /// Whether `stream` may buffer an offer above `LARGE_BODY_BYTES`.
    func reserveLargeBody(_ stream: LocalSendStream) -> Bool { largeBody.acquire(connection: stream) }

    func releaseLargeBody(_ stream: LocalSendStream) { largeBody.release(connection: stream) }

    /// False if the offer is gone.
    @discardableResult
    func decide(_ sessionId: String, accept: Bool) -> Bool {
        guard let receiver, let offer = pending.removeValue(forKey: sessionId) else { return false }
        if accept {
            sessions[sessionId] = ReceiveProgress(total: offer.total, connection: offer.connection)
            offer.continuation.resume(returning: receiver.accept(sessionId: sessionId, nowMillis: localSendNow()))
        } else {
            offer.continuation.resume(returning: receiver.reject(sessionId: sessionId))
        }
        return true
    }

    func refuseForSpace(_ sessionId: String) {
        guard let receiver, let offer = pending.removeValue(forKey: sessionId) else { return }
        offer.continuation.resume(returning: receiver.rejectForSpace(sessionId: sessionId))
    }

    /// If the connection carried an undecided offer, the sender gave up.
    func connectionClosed(_ connection: ObjectIdentifier) {
        guard let sessionId = pending.first(where: { $0.value.connection == connection })?.key,
              let end = receiver?.end(sessionId: sessionId, reason: .senderGone) else { return }
        localSendLog.info("Offer \(sessionId, privacy: .public): sender gone")
        finish(end)
    }

    /// The answer did not reach the sender, which will never upload anything: free the receiver now, not after the idle timeout.
    func answerLost(_ connection: ObjectIdentifier) {
        guard let sessionId = sessions.first(where: { $0.value.connection == connection })?.key,
              let end = receiver?.end(sessionId: sessionId, reason: .senderGone) else { return }
        localSendLog.info("Session \(sessionId, privacy: .public): sender gone before the answer")
        finish(end)
    }

    func beginUpload(query: [String: String], address: String, stream: LocalSendStream) -> UploadStart? {
        guard let receiver else { return nil }
        let start = receiver.beginUpload(query: query, remoteAddress: address, nowMillis: localSendNow())
        if let ticket = start.ticket { sessions[ticket.sessionId]?.uploads[ObjectIdentifier(stream)] = stream }
        return start
    }

    func uploaded(_ sessionId: String, bytes: Int64) {
        guard let progress = sessions[sessionId] else { return }
        progress.done += bytes
        emit(.progress(sessionId: sessionId, done: progress.done, total: progress.total))
    }

    func finishUpload(_ ticket: UploadTicket, status: UploadStatus, file: ReceivedFile?, stream: LocalSendStream) -> HttpReply {
        let progress = sessions[ticket.sessionId]
        progress?.uploads[ObjectIdentifier(stream)] = nil
        if status == .saved, let file { progress?.files[ticket.fileId] = file }
        guard let receiver else { return LocalSendReceiver.companion.badRequest() }
        let end = receiver.finishUpload(ticket: ticket, status: status, nowMillis: localSendNow())
        if let session = end.session { finish(session) }
        return end.reply
    }

    func cancel(query: [String: String], address: String) -> HttpReply {
        guard let receiver else { return LocalSendReceiver.companion.notFound() }
        let result = receiver.cancel(query: query, remoteAddress: address)
        if let session = result.session {
            localSendLog.info("Session \(session.sessionId, privacy: .public) cancelled by the sender")
            finish(session)
        }
        if let outgoing = result.outgoingSessionId { emit(.outgoingCancelled(sessionId: outgoing, address: result.remoteAddress)) }
        return result.reply
    }

    /// The notice tells the sender, to be sent outside the actor.
    func cancelReceive(_ sessionId: String) -> (known: Bool, notice: CancelCall?) {
        guard let end = receiver?.end(sessionId: sessionId, reason: .cancelledByReceiver) else { return (false, nil) }
        localSendLog.info("Session \(sessionId, privacy: .public) cancelled by the user")
        finish(end)
        return (true, LocalSendSender.shared.cancelNotice(ended: end))
    }

    func finish(_ end: SessionEnd) {
        let sessionId = end.sessionId
        // An offer that ends undecided is answered 403.
        pending.removeValue(forKey: sessionId)?.continuation.resume(returning: receiver?.reject(sessionId: sessionId) ?? LocalSendReceiver.companion.notFound())
        let progress = sessions.removeValue(forKey: sessionId)
        progress?.uploads.values.forEach { $0.close() }
        let files = end.saved.compactMap { progress?.files[$0.id] }
        localSendLog.info("Session \(sessionId, privacy: .public) ended: \(end.reason.name, privacy: .public), \(files.count) saved, \(end.missing.count) missing")
        emit(.ended(end, files: files))
    }
}
