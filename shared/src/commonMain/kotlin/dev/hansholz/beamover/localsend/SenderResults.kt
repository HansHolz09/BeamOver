package dev.hansholz.beamover.localsend

enum class PrepareOutcomeKind {
    /** 200: upload the files listed in [PrepareOutcome.tokens]. */
    ACCEPTED,
    /**
     * 204: nothing has to be uploaded. For a text message this means it was delivered; for
     * files it means the receiver wanted none of them.
     */
    NO_UPLOAD_NEEDED,
    /** 401: the receiver wants a PIN. If one was sent, it was wrong. Ask the user and repeat the request. */
    PIN_REQUIRED,
    /** 403: the user of the other device declined. */
    REJECTED,
    /** 409: the receiver is occupied by another transfer. */
    BUSY,
    /** 429: too many wrong PINs from this device. */
    TOO_MANY_ATTEMPTS,
    /** 507: the files do not fit into the receiver's storage (BeamOver; LocalSend itself does not check). */
    NO_SPACE,
    /** Anything else, including a 200 whose body cannot be used. */
    FAILED,
}

/** The receiver's answer to prepare-upload, interpreted. */
class PrepareOutcome(
    val kind: PrepareOutcomeKind,
    /** The receiver's session id. Empty unless [kind] is ACCEPTED. */
    val sessionId: String,
    /** File id to upload token, only for the files the receiver accepted. */
    val tokens: Map<String, String>,
    val status: Int,
    /** The receiver's error text, if it sent one. */
    val message: String?,
)

enum class UploadOutcome {
    /** 200: the receiver saved the file. */
    SAVED,
    /**
     * 422 (protocol 2.2): the receiver computed a different SHA-256. The file may be sent again
     * with the same token, up to [LocalSendReceiver.MAX_UPLOAD_ATTEMPTS] uploads in total.
     */
    CHECKSUM_MISMATCH,
    /** 403: wrong token or address, or the session is gone (cancelled by the receiver). Stop the transfer. */
    REFUSED,
    /** Anything else. LocalSend answers 500 when it could not save the file. */
    FAILED,
}

/** A cancel request to send, see [LocalSendSender.cancelNotice]. */
class CancelCall(
    val address: String,
    val port: Int,
    val https: Boolean,
    /** With HTTPS: the fingerprint the server certificate must have, so that the session id reaches nobody but the sender. Null if unknown. */
    val expectedFingerprint: String?,
    val request: ByteArray,
)
