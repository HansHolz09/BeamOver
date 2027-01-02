package dev.hansholz.beamover.localsend

import dev.hansholz.beamover.core.OfferValidator
import dev.hansholz.beamover.crypto.ConstantTime

/** Source of session ids and upload tokens. Must be unguessable in production: return random UUIDs. */
fun interface IdSource {
    fun nextId(): String
}

/**
 * The receiving side of the LocalSend protocol as a state machine. It does no I/O: the platform
 * parses each request, calls the matching function and sends back the [HttpReply] it gets.
 *
 * Rules it enforces, as LocalSend 1.18 and 1.19 do (`http/server/v2.rs`):
 * - **One session at a time.** While an offer waits for a decision or a transfer runs, every
 *   other prepare-upload is answered 409.
 * - **Same address.** Uploads and cancels must come from the address that sent prepare-upload.
 * - **Tokens.** Every accepted file gets its own token; an upload needs session id, file id and token.
 * - **PIN.** If [pin] is set, prepare-upload needs `?pin=`. After [MAX_PIN_ATTEMPTS] wrong PINs
 *   from an address it is answered 429 until [PIN_LOCK_MILLIS] have passed without another attempt.
 * - **Identity.** An offer whose sender claims another fingerprint than that of the client
 *   certificate it presented is answered 403: it would show up as a different device.
 * - **Checksum retry.** After a checksum mismatch (422) the sender may upload the file again with
 *   the same token, [MAX_UPLOAD_ATTEMPTS] times in total.
 *
 * Time is passed in as `nowMillis` from a monotonic clock. Call [tick] about once a second.
 *
 * Not thread-safe. Connections are served concurrently, so wrap every call in one lock
 * (Android: `synchronized`, Swift: an actor or a serial queue).
 */
class LocalSendReceiver(
    /** BeamOver's own description. Replace it when the alias, the port or the certificate changes. */
    var local: DeviceInfo,
    private val ids: IdSource,
) {
    private enum class FileState { PENDING, IN_PROGRESS, SAVED, FAILED }

    private class SessionFile(val dto: FileDto, val token: String) {
        var state = FileState.PENDING
        var attempts = 0
    }

    private class Session(
        val id: String,
        val sender: DeviceInfo,
        val remoteAddress: String,
        val fingerprint: String,
        val offered: Map<String, FileDto>,
        var lastActivityMillis: Long,
    ) {
        /** Null while the offer waits for a decision. */
        var files: Map<String, SessionFile>? = null
    }

    private class PinFailures(var count: Int, var lastMillis: Long)

    private var session: Session? = null
    private val pinFailures = LinkedHashMap<String, PinFailures>()

    /** The PIN senders must supply, or null for none. Changing it forgets all failed attempts. */
    var pin: String? = null
        set(value) {
            field = value?.takeIf { it.isNotEmpty() }
            pinFailures.clear()
        }

    /** How long an offer may wait for a decision before it is dropped; 0 waits forever. */
    var decisionTimeoutMillis: Long = DEFAULT_DECISION_TIMEOUT_MILLIS

    /** How long an accepted session may sit without any upload running before it is dropped; 0 disables. */
    var idleTimeoutMillis: Long = DEFAULT_IDLE_TIMEOUT_MILLIS

    /** The id of the current session, pending or active, or null if the receiver is free. */
    val activeSessionId: String? get() = session?.id

    /** `GET info` (v2 and the v1 path LocalSend ≤ 1.17 scans with). [query] may carry the asker's fingerprint. */
    fun info(query: Map<String, String>): HttpReply {
        // LocalSend ≤ 1.17 answers 412 when a device finds itself; 1.18 leaves that check to the client.
        if (LocalSendCertificate.sameFingerprint(query["fingerprint"], local.fingerprint)) return selfDiscovered()
        return HttpReply.json(200, LocalSendWire.encodeInfoResponse(local))
    }

    /**
     * `POST register`: a device introduces itself, as answer to BeamOver's announcement or during its scan.
     *
     * @param certificateFingerprint fingerprint of the client certificate from the TLS handshake,
     *   or null if none was presented (plain HTTP, or a client without certificate). If present it
     *   must equal the fingerprint in the body, otherwise the registration is not recorded but
     *   still answered 200, exactly like LocalSend 1.18 does.
     */
    fun register(body: ByteArray, remoteAddress: String, certificateFingerprint: String?, nowMillis: Long): RegisterResult {
        val info = LocalSendWire.decodeDeviceInfo(body) ?: return RegisterResult(HttpReply.error(400, "Request body malformed"), null)
        if (LocalSendCertificate.sameFingerprint(info.fingerprint, local.fingerprint) ||
            LocalSendCertificate.sameFingerprint(certificateFingerprint, local.fingerprint)
        ) {
            return RegisterResult(selfDiscovered(), null)
        }
        val reply = HttpReply.json(200, LocalSendWire.encodeInfoResponse(local))
        val proven = certificateFingerprint == null || LocalSendCertificate.sameFingerprint(certificateFingerprint, info.fingerprint)
        if (!proven || !LocalSend.speaksV2(info.version)) return RegisterResult(reply, null)
        val peer = LocalSendPeer.from(info, remoteAddress, certificateFingerprint ?: info.fingerprint, certificateFingerprint != null, nowMillis)
        return RegisterResult(reply, peer)
    }

    /**
     * `POST prepare-upload`. Status codes: 401 PIN missing or wrong, 429 too many wrong PINs,
     * 400 unusable body or more than [MAX_FILES] files, 403 a fingerprint that is not the certificate's,
     * 409 another session is active, 204 for a text message. Otherwise an [IncomingOffer] is returned
     * and the answer comes from [accept] or [reject].
     */
    fun prepareUpload(query: Map<String, String>, body: ByteArray, remoteAddress: String, certificateFingerprint: String?, nowMillis: Long): PrepareResult {
        val address = LocalSendAddress.normalize(remoteAddress)
        checkPin(query["pin"], address, nowMillis)?.let { return PrepareResult(it) }
        val request = LocalSendWire.decodePrepareUploadRequest(body)
            ?: return PrepareResult(HttpReply.error(400, "Request body malformed"))
        val files = request.files
        if (files.isEmpty()) return PrepareResult(HttpReply.error(400, "Request must contain at least one file"))
        if (files.any { (id, file) -> id.isEmpty() || !OfferValidator.isFileSize(file.size) || file.fileName.isBlank() }) {
            return PrepareResult(HttpReply.error(400, "Invalid file list"))
        }
        val claimed = request.info.fingerprint
        if (certificateFingerprint != null && claimed.isNotEmpty() && !LocalSendCertificate.sameFingerprint(certificateFingerprint, claimed)) {
            return PrepareResult(HttpReply.error(403, "Fingerprint does not match the client certificate"))
        }
        val fingerprint = (certificateFingerprint ?: claimed).uppercase()
        val verified = certificateFingerprint != null
        if (files.size > MAX_FILES) {
            val refused = OversizedOffer(request.info, address, fingerprint, verified, files.size)
            return PrepareResult(HttpReply.error(400, "Too many files, at most $MAX_FILES"), oversized = refused)
        }

        val message = LocalSendFiles.messageOf(files.values)
        if (message != null) {
            // A message needs no session, so it is delivered even while a transfer is running.
            val text = ReceivedText(request.info, address, fingerprint, verified, message)
            return PrepareResult(HttpReply.empty(204), text = text)
        }
        if (session != null) return PrepareResult(HttpReply.error(409, "Blocked by another session"))

        val created = Session(ids.nextId(), request.info, address, fingerprint, files, nowMillis)
        session = created
        return PrepareResult(offer = IncomingOffer(created.id, request.info, address, fingerprint, verified, files.values.toList()))
    }

    /** Accepts every offered file. See the other [accept]. */
    fun accept(sessionId: String, nowMillis: Long): HttpReply = accept(sessionId, pendingSession(sessionId)?.offered?.keys ?: emptySet(), nowMillis)

    /**
     * Accepts the files with [fileIds] and returns the answer to the waiting prepare-upload
     * request: 200 with the session id and one token per accepted file, or 204 if none of the
     * offered files was chosen (the session then ends without upload). If the offer is gone,
     * because the sender cancelled or it timed out, the answer is 403.
     */
    fun accept(sessionId: String, fileIds: Collection<String>, nowMillis: Long): HttpReply {
        val pending = pendingSession(sessionId) ?: return HttpReply.error(403, "Rejected")
        val accepted = IdMap(pending.offered.entries.filter { it.key in fileIds }.map { (id, dto) -> id to SessionFile(dto, ids.nextId()) })
        if (accepted.isEmpty()) {
            session = null
            return HttpReply.empty(204)
        }
        pending.files = accepted
        pending.lastActivityMillis = nowMillis
        val response = PrepareUploadResponse(pending.id, IdMap(accepted.map { (id, file) -> id to file.token }))
        return HttpReply.json(200, LocalSendWire.encodePrepareUploadResponse(response))
    }

    /** Declines the offer and returns the 403 for the waiting prepare-upload request. */
    fun reject(sessionId: String): HttpReply {
        if (pendingSession(sessionId) != null) session = null
        return HttpReply.error(403, "Rejected")
    }

    /**
     * Declines the offer because its files do not fit into the storage: 507 (Insufficient Storage)
     * instead of the 403 of a "no", so that the sender can say why.
     */
    fun rejectForSpace(sessionId: String): HttpReply {
        if (pendingSession(sessionId) != null) session = null
        return HttpReply.error(INSUFFICIENT_STORAGE, "Not enough free space on the receiving device")
    }

    /**
     * Start of `POST upload`, called when the request head has arrived and before the body is
     * read. Status codes: 400 if a parameter is missing; 403 if session id, file id, token or
     * the sender's address do not match, or the file is already being uploaded or done.
     * A refusal closes the connection, since the body is not read.
     */
    fun beginUpload(query: Map<String, String>, remoteAddress: String, nowMillis: Long): UploadStart {
        val sessionId = query["sessionId"]
        val fileId = query["fileId"]
        val token = query["token"]
        if (sessionId == null || fileId == null || token == null) {
            return UploadStart(HttpReply.errorAndClose(400, "Missing parameters"), null)
        }
        val refused = UploadStart(HttpReply.errorAndClose(403, "Invalid token or IP address"), null)
        val current = session ?: return refused
        val files = current.files ?: return refused
        if (current.id != sessionId || current.remoteAddress != LocalSendAddress.normalize(remoteAddress)) return refused
        val file = files[fileId] ?: return refused
        if (!ConstantTime.equal(file.token, token) || file.state != FileState.PENDING) return refused
        file.state = FileState.IN_PROGRESS
        file.attempts++
        current.lastActivityMillis = nowMillis
        return UploadStart(null, UploadTicket(current.id, fileId, file.dto))
    }

    /**
     * End of `POST upload`: the platform reports what became of the body. Returns the answer
     * (200 saved, 422 checksum mismatch, 500 failed) and, if this settled the last open file,
     * the end of the session. Also call it with [UploadStatus.FAILED] when the connection broke
     * mid-body; the reply is then simply not sent.
     */
    fun finishUpload(ticket: UploadTicket, status: UploadStatus, nowMillis: Long): UploadEnd {
        val current = session
        val file = current?.files?.get(ticket.fileId)
        if (current == null || current.id != ticket.sessionId || file == null || file.state != FileState.IN_PROGRESS) {
            // The session was cancelled or timed out while the body was still arriving.
            return UploadEnd(HttpReply.errorAndClose(500, "Session ended"), null)
        }
        current.lastActivityMillis = nowMillis
        file.state = when (status) {
            UploadStatus.SAVED -> FileState.SAVED
            UploadStatus.CHECKSUM_MISMATCH -> if (file.attempts < MAX_UPLOAD_ATTEMPTS) FileState.PENDING else FileState.FAILED
            UploadStatus.FAILED -> FileState.FAILED
        }
        val reply = when (status) {
            UploadStatus.SAVED -> HttpReply.empty(200)
            UploadStatus.CHECKSUM_MISMATCH -> HttpReply.error(422, "Checksum mismatch")
            UploadStatus.FAILED -> HttpReply.errorAndClose(500, "Could not save file")
        }
        val settled = current.files!!.values.all { it.state == FileState.SAVED || it.state == FileState.FAILED }
        return UploadEnd(reply, if (settled) close(current, SessionEndReason.FINISHED) else null)
    }

    /**
     * `POST cancel`. Always answered 200, like LocalSend 1.18. A sender may cancel its offer
     * while it still waits for the decision, and cannot know the session id then, so a cancel
     * without id from the offering address is accepted in that state.
     */
    fun cancel(query: Map<String, String>, remoteAddress: String): CancelResult {
        val address = LocalSendAddress.normalize(remoteAddress)
        val sessionId = query["sessionId"]
        val reply = HttpReply.empty(200)
        val current = session
        if (current != null && current.remoteAddress == address) {
            val pending = current.files == null
            if (sessionId == current.id || (pending && sessionId == null)) {
                return CancelResult(reply, close(current, SessionEndReason.CANCELLED_BY_SENDER), null, address)
            }
        }
        val outgoing = sessionId?.takeIf { it != current?.id }
        return CancelResult(reply, null, outgoing, address)
    }

    /**
     * Ends the session from this side: the user cancelled ([SessionEndReason.CANCELLED_BY_RECEIVER]),
     * or the connection of a waiting offer was lost ([SessionEndReason.SENDER_GONE]). Uploads that
     * are still running get 500 from [finishUpload]; close their connections.
     *
     * After a cancel by the user, tell the sender: `POST cancel?sessionId=` to its address and
     * the port and protocol in [SessionEnd.sender] (see [LocalSendSender.cancelNotice]).
     */
    fun end(sessionId: String, reason: SessionEndReason): SessionEnd? {
        val current = session?.takeIf { it.id == sessionId } ?: return null
        return close(current, reason)
    }

    /** Applies the timeouts. Returns the session that timed out, if any. */
    fun tick(nowMillis: Long): SessionEnd? {
        val current = session ?: return null
        val files = current.files
        val limit = if (files == null) decisionTimeoutMillis else idleTimeoutMillis
        val busy = files != null && files.values.any { it.state == FileState.IN_PROGRESS }
        if (limit <= 0 || busy || nowMillis - current.lastActivityMillis <= limit) return null
        return close(current, SessionEndReason.TIMED_OUT)
    }

    private fun close(ended: Session, reason: SessionEndReason): SessionEnd {
        session = null
        val files = ended.files
        return SessionEnd(
            sessionId = ended.id,
            reason = reason,
            sender = ended.sender,
            remoteAddress = ended.remoteAddress,
            senderFingerprint = ended.fingerprint,
            accepted = files != null,
            saved = files?.values?.filter { it.state == FileState.SAVED }?.map { it.dto } ?: emptyList(),
            missing = files?.values?.filter { it.state != FileState.SAVED }?.map { it.dto } ?: emptyList(),
        )
    }

    private fun pendingSession(sessionId: String): Session? = session?.takeIf { it.id == sessionId && it.files == null }

    /** Null if the PIN check passes, otherwise the refusal. */
    private fun checkPin(supplied: String?, address: String, nowMillis: Long): HttpReply? {
        val required = pin ?: return null
        val failures = pinFailures[address]?.takeIf { nowMillis - it.lastMillis < PIN_LOCK_MILLIS }
        if (failures != null && failures.count >= MAX_PIN_ATTEMPTS) return HttpReply.error(429, "Too many requests")
        if (supplied == null) return HttpReply.error(401, "PIN required")
        if (ConstantTime.equal(supplied, required)) {
            pinFailures.remove(address)
            return null
        }
        pinFailures.remove(address)
        if (pinFailures.size >= MAX_TRACKED_ADDRESSES) pinFailures.remove(pinFailures.keys.first())
        pinFailures[address] = PinFailures((failures?.count ?: 0) + 1, nowMillis)
        return HttpReply.error(401, "Invalid PIN")
    }

    private fun selfDiscovered(): HttpReply = HttpReply.error(412, "Self-discovered")

    companion object {
        /** Wrong PINs per address before 429, as in LocalSend 1.18 (`common/pin.rs`). */
        const val MAX_PIN_ATTEMPTS = 3

        /**
         * A locked address may try again after this long without attempts. LocalSend 1.18 locks
         * until the app restarts.
         */
        const val PIN_LOCK_MILLIS = 5 * 60_000L

        /** How often one file may be uploaded, i.e. retried after a checksum mismatch (LocalSend 1.18: 3). */
        const val MAX_UPLOAD_ATTEMPTS = 3

        /** The status of [rejectForSpace]; LocalSend shows the error text of statuses it does not know. */
        const val INSUFFICIENT_STORAGE = 507

        /** Upper bound for the number of files in one offer. LocalSend has none. */
        const val MAX_FILES = 50_000

        /**
         * Longest text taken as a message, in UTF-8 bytes; a longer one is offered as a file (see
         * [LocalSendFiles.messageOf]). A message needs no acceptance and goes straight into the history,
         * so anyone on the network could otherwise fill it with megabytes per request.
         */
        const val MAX_TEXT_BYTES = 256 * 1024

        const val DEFAULT_DECISION_TIMEOUT_MILLIS = 5 * 60_000L
        const val DEFAULT_IDLE_TIMEOUT_MILLIS = 60_000L

        private const val MAX_TRACKED_ADDRESSES = 256

        /**
         * Which handler a request belongs to. A known path with the wrong method is
         * [LocalSendRoute.NOT_FOUND]; answer that with [notFound].
         *
         * The two v1 paths are what LocalSend ≤ 1.17 probes devices with that it does not know yet.
         */
        fun route(method: String, path: String): LocalSendRoute {
            val clean = if (path.length > 1) path.trimEnd('/') else path
            val get = method.equals("GET", ignoreCase = true)
            val post = method.equals("POST", ignoreCase = true)
            return when {
                get && (clean == LocalSend.PATH_INFO || clean == LocalSend.PATH_INFO_V1) -> LocalSendRoute.INFO
                post && (clean == LocalSend.PATH_REGISTER || clean == LocalSend.PATH_REGISTER_V1) -> LocalSendRoute.REGISTER
                post && clean == LocalSend.PATH_PREPARE_UPLOAD -> LocalSendRoute.PREPARE_UPLOAD
                post && clean == LocalSend.PATH_UPLOAD -> LocalSendRoute.UPLOAD
                post && clean == LocalSend.PATH_CANCEL -> LocalSendRoute.CANCEL
                else -> LocalSendRoute.NOT_FOUND
            }
        }

        /** The 404 for [LocalSendRoute.NOT_FOUND]. It closes the connection, as an unknown request's body is not read. */
        fun notFound(): HttpReply = HttpReply(404, ByteArray(0), close = true)

        /** The 400 for a request whose head or body framing could not be parsed. */
        fun badRequest(): HttpReply = HttpReply.errorAndClose(400, "Bad request")

        /**
         * Upper bound for the body of prepare-upload: [MAX_FILES] files of up to 500 bytes. It is
         * buffered and parsed as a whole, so a body above [LARGE_BODY_BYTES] needs the [LargeBodySlot].
         */
        const val MAX_OFFER_BODY_BYTES = 24 * 1024 * 1024

        const val LARGE_BODY_BYTES = 1024 * 1024

        /** Upper bound for every other body, as in LocalSend 1.19: register carries a few hundred bytes. */
        const val MAX_SMALL_BODY_BYTES = 64 * 1024

        /**
         * The largest body a request to [route] may have (uploads aside, they are streamed). Refuse a
         * larger one with [bodyTooLarge] before it is buffered: except for prepare-upload behind a PIN,
         * anyone on the network may call these routes.
         */
        fun maxBodyBytes(route: LocalSendRoute): Int =
            if (route == LocalSendRoute.PREPARE_UPLOAD) MAX_OFFER_BODY_BYTES else MAX_SMALL_BODY_BYTES

        /** The 409 for a large body while another connection has the [LargeBodySlot]. */
        fun bodySlotTaken(): HttpReply = HttpReply.errorAndClose(409, "Blocked by another session")

        /** The 413 for a body beyond [maxBodyBytes]. */
        fun bodyTooLarge(): HttpReply = HttpReply.errorAndClose(413, "Request body too large")

        /** The 431 for a request head beyond [HttpHeadReader]'s limit. */
        fun headTooLarge(): HttpReply = HttpReply.errorAndClose(431, "Request head too large")
    }
}
