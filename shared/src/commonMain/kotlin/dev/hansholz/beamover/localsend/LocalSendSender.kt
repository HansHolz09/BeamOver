package dev.hansholz.beamover.localsend

import dev.hansholz.beamover.core.nfc

/**
 * The sending side: request bodies, complete requests for a raw connection, URLs for an HTTP
 * client, and the meaning of each answer.
 *
 * A transfer to [LocalSendPeer] `peer`:
 * 1. `POST` [prepareUploadRequest] with [fileOffer] or [textOffer]. The answer arrives only after
 *    the other user decided, so do not apply a short read timeout. Interpret it with [prepareOutcome].
 * 2. For every file in [PrepareOutcome.tokens]: `POST` [uploadRequestHead] followed by the bytes.
 *    Uploads may run in parallel. Interpret each answer with [uploadOutcome].
 * 3. To abort, `POST` [cancelRequest], or [cancelOfferRequest] while the offer is unanswered. Also
 *    after a failure: the receiver would keep waiting and answer everyone else 409.
 *
 * Every connection must come from the same local address (the receiver compares it), must pin
 * [LocalSendPeer.fingerprint] when [LocalSendPeer.https] is set, and must present BeamOver's
 * certificate as client certificate: LocalSend 1.18 refuses the TLS handshake without one.
 */
object LocalSendSender {
    private const val RESPONSE_BYTES_PER_FILE = 256L
    private const val MIN_RESPONSE_BYTES = 1L shl 20
    private const val MAX_RESPONSE_BYTES = 64L shl 20

    /**
     * Body of prepare-upload for [files]. Their ids must be unique; they come back as keys of the tokens.
     * Names go out composed ([nfc]): macOS hands out decomposed ones, which only LocalSend 1.19 and newer repairs.
     */
    fun fileOffer(local: DeviceInfo, files: List<FileDto>): ByteArray =
        LocalSendWire.encodePrepareUploadRequest(PrepareUploadRequest(local.copy(announce = null, announcement = null), files.associate { it.id to it.copy(fileName = nfc(it.fileName)) }))

    /**
     * Body of prepare-upload for a text: one `text/plain` file that carries the text in `preview`
     * (see [LocalSendFiles.messageOf]). The receiver answers 204 once its user has seen the message.
     *
     * A text that is too long for that ([LocalSendFiles.isInlineText]) goes without preview. In both
     * cases the receiver may answer 200 with a token, and then the text has to be uploaded; a 204 only
     * means that it arrived if it was inline.
     *
     * @param fileId any unique id, e.g. a random UUID.
     */
    fun textOffer(local: DeviceInfo, text: String, fileId: String): ByteArray {
        val preview = text.takeIf(LocalSendFiles::isInlineText)
        val file = FileDto(fileId, "$fileId.txt", text.encodeToByteArray().size.toLong(), LocalSendFiles.TEXT_MIME, null, preview, null)
        return fileOffer(local, listOf(file))
    }

    /** The complete prepare-upload request for a raw connection. [pin] is null unless the receiver asked for one. */
    fun prepareUploadRequest(peer: LocalSendPeer, body: ByteArray, pin: String?): ByteArray =
        HttpCodec.request("POST", peer.address, peer.port, prepareUploadTarget(pin), HttpCodec.JSON, body, keepAlive = false)

    /**
     * Upper bound for the body of the answer to an offer of [files] files: a token for each, with room
     * for ids and tokens longer than the UUIDs LocalSend uses.
     */
    fun maxPrepareResponseBytes(files: Int): Int =
        (RESPONSE_BYTES_PER_FILE * files).coerceIn(MIN_RESPONSE_BYTES, MAX_RESPONSE_BYTES).toInt()

    /** Interprets the answer to prepare-upload. [body] may be empty. */
    fun prepareOutcome(status: Int, body: ByteArray): PrepareOutcome {
        val message = if (status >= 400) LocalSendWire.decodeErrorMessage(body) else null
        fun outcome(kind: PrepareOutcomeKind) = PrepareOutcome(kind, "", emptyMap(), status, message)
        return when (status) {
            200 -> {
                val response = LocalSendWire.decodePrepareUploadResponse(body)
                when {
                    response == null || response.sessionId.isEmpty() -> outcome(PrepareOutcomeKind.FAILED)
                    response.files.isEmpty() -> outcome(PrepareOutcomeKind.NO_UPLOAD_NEEDED)
                    else -> PrepareOutcome(PrepareOutcomeKind.ACCEPTED, response.sessionId, response.files, status, null)
                }
            }
            204 -> outcome(PrepareOutcomeKind.NO_UPLOAD_NEEDED)
            401 -> outcome(PrepareOutcomeKind.PIN_REQUIRED)
            403 -> outcome(PrepareOutcomeKind.REJECTED)
            409 -> outcome(PrepareOutcomeKind.BUSY)
            429 -> outcome(PrepareOutcomeKind.TOO_MANY_ATTEMPTS)
            LocalSendReceiver.INSUFFICIENT_STORAGE -> outcome(PrepareOutcomeKind.NO_SPACE)
            else -> outcome(PrepareOutcomeKind.FAILED)
        }
    }

    /**
     * The head of an upload request; the file's bytes follow.
     *
     * @param contentLength the exact number of bytes that will follow, or [HttpCodec.CHUNKED_LENGTH]
     *   to send them with [HttpCodec.chunk] and [HttpCodec.lastChunk].
     */
    fun uploadRequestHead(peer: LocalSendPeer, sessionId: String, fileId: String, token: String, contentType: String, contentLength: Long): ByteArray =
        HttpCodec.requestHead("POST", peer.address, peer.port, uploadTarget(sessionId, fileId, token), contentType, contentLength, keepAlive = false)

    fun uploadOutcome(status: Int): UploadOutcome = when (status) {
        200 -> UploadOutcome.SAVED
        422 -> UploadOutcome.CHECKSUM_MISMATCH
        403 -> UploadOutcome.REFUSED
        else -> UploadOutcome.FAILED
    }

    /** The complete request that cancels the session the receiver issued. Its answer does not matter. */
    fun cancelRequest(peer: LocalSendPeer, sessionId: String): ByteArray =
        HttpCodec.request("POST", peer.address, peer.port, cancelTarget(sessionId), null, ByteArray(0), keepAlive = false)

    /**
     * Withdraws an offer the receiver has not answered yet, so there is no session id to name.
     * LocalSend 1.18 and newer also notice the closed connection; 1.17 and older keep asking their
     * user until they get this.
     */
    fun cancelOfferRequest(peer: LocalSendPeer): ByteArray =
        HttpCodec.request("POST", peer.address, peer.port, LocalSend.PATH_CANCEL, null, ByteArray(0), keepAlive = false)

    /**
     * How BeamOver, as receiver, tells a sender that its user stopped the transfer: a cancel request
     * to the sender's own server, which LocalSend runs on the port and protocol it stated in
     * prepare-upload. The session id is the one BeamOver issued.
     */
    fun cancelNotice(ended: SessionEnd): CancelCall {
        val port = ended.sender.effectivePort
        val request = HttpCodec.request("POST", ended.remoteAddress, port, cancelTarget(ended.sessionId), null, ByteArray(0), keepAlive = false)
        val pinned = ended.senderFingerprint.takeIf { ended.sender.isHttps && it.isNotEmpty() }
        return CancelCall(ended.remoteAddress, port, ended.sender.isHttps, pinned, request)
    }

    /** Path and query of prepare-upload. */
    fun prepareUploadTarget(pin: String?): String =
        HttpCodec.target(LocalSend.PATH_PREPARE_UPLOAD, if (pin.isNullOrEmpty()) emptyMap() else mapOf("pin" to pin))

    /** Path and query of an upload. */
    fun uploadTarget(sessionId: String, fileId: String, token: String): String =
        HttpCodec.target(LocalSend.PATH_UPLOAD, mapOf("sessionId" to sessionId, "fileId" to fileId, "token" to token))

    /** Path and query of cancel. */
    fun cancelTarget(sessionId: String): String = HttpCodec.target(LocalSend.PATH_CANCEL, mapOf("sessionId" to sessionId))

    /** "https://address:port" + [target], for platforms that send with an HTTP client instead of a raw connection. */
    fun url(peer: LocalSendPeer, target: String): String {
        val host = if (':' in peer.address) "[${peer.address}]" else peer.address
        return (if (peer.https) LocalSend.SCHEME_HTTPS else LocalSend.SCHEME_HTTP) + "://" + host + ":" + peer.port + target
    }
}
