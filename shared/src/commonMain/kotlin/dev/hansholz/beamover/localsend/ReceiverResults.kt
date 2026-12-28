package dev.hansholz.beamover.localsend

enum class LocalSendRoute { INFO, REGISTER, PREPARE_UPLOAD, UPLOAD, CANCEL, NOT_FOUND }

/** Answer to a register request, and the peer it made known (null if it must not be listed). */
class RegisterResult(val reply: HttpReply, val peer: LocalSendPeer?)

/** A sender asks to transfer files and waits for the user's decision. */
class IncomingOffer(
    /** Identifies the offer in [LocalSendReceiver.accept], [LocalSendReceiver.reject] and later events. */
    val sessionId: String,
    val sender: DeviceInfo,
    val remoteAddress: String,
    /**
     * Who is sending: the fingerprint of the client certificate if one was presented, otherwise
     * what the sender claims. Only trust it for auto-accept when [verified] is true.
     */
    val senderFingerprint: String,
    val verified: Boolean,
    val files: List<FileDto>,
) {
    val totalBytes: Long get() = files.sumOf { it.size }
}

/** A text message. It is complete on arrival; nothing has to be accepted or uploaded. */
class ReceivedText(
    val sender: DeviceInfo,
    val remoteAddress: String,
    val senderFingerprint: String,
    val verified: Boolean,
    val text: String,
)

/**
 * Outcome of a prepare-upload request. Exactly one of these applies:
 * - [offer] is set: hold the connection, ask the user, then send what [LocalSendReceiver.accept]
 *   or [LocalSendReceiver.reject] returns.
 * - [reply] is set: send it. If [text] is set as well, a text message arrived; show it. If
 *   [oversized] is, tell the user that something was refused.
 */
class PrepareResult internal constructor(
    val reply: HttpReply? = null,
    val offer: IncomingOffer? = null,
    val text: ReceivedText? = null,
    val oversized: OversizedOffer? = null,
)

/** A well-formed offer that was refused only because it has more than [LocalSendReceiver.MAX_FILES] files. */
class OversizedOffer(
    val sender: DeviceInfo,
    val remoteAddress: String,
    /** See [IncomingOffer.senderFingerprint]. */
    val senderFingerprint: String,
    val verified: Boolean,
    val fileCount: Int,
)

/** What the platform reports about a finished upload request. */
enum class UploadStatus {
    /** The whole body was written and, if a checksum was expected, it matched. */
    SAVED,
    /** Writing failed or the connection ended before the body was complete. */
    FAILED,
    /** The body arrived but its SHA-256 differs from the announced one. The partial file must be deleted. */
    CHECKSUM_MISMATCH,
}

/** Permission to read one upload body. */
class UploadTicket(
    val sessionId: String,
    val fileId: String,
    val file: FileDto,
) {
    /** The size the sender announced. A body of any other length is not the file, see [statusFor]. */
    val expectedSize: Long get() = file.size

    /** Lowercase hex SHA-256 the content must have, or null if the sender announced none. */
    val expectedSha256: String? get() = file.sha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

    /** Where to store the file below the destination folder. */
    val relativePath: String get() = LocalSendFiles.safeRelativePath(file.fileName)

    /** When the sender's file was last changed, in milliseconds since 1970; null if unknown. The saved file should get it. */
    val modifiedMillis: Long? get() = file.metadata?.modifiedMillis

    /**
     * The status of a body that was received completely, given its length and the SHA-256 the
     * platform computed while writing it (hex; null if none was expected). The length counts: a request
     * without a body is complete by its HTTP framing alone, and would leave an empty file.
     */
    fun statusFor(writtenBytes: Long, actualSha256: String?): UploadStatus {
        if (writtenBytes != expectedSize) return UploadStatus.FAILED
        val expected = expectedSha256 ?: return UploadStatus.SAVED
        return if (actualSha256 != null && actualSha256.trim().lowercase() == expected) UploadStatus.SAVED else UploadStatus.CHECKSUM_MISMATCH
    }
}

/** Outcome of the start of an upload request: either a [ticket] to read the body, or a [reply] refusing it. */
class UploadStart(val reply: HttpReply?, val ticket: UploadTicket?)

enum class SessionEndReason {
    /** Every accepted file was saved or has failed for good. */
    FINISHED,
    /** The sender called the cancel route. */
    CANCELLED_BY_SENDER,
    /** The user of this device stopped the transfer ([LocalSendReceiver.end]). */
    CANCELLED_BY_RECEIVER,
    /** The sender's connection went away while the offer was still waiting for a decision. */
    SENDER_GONE,
    /** No decision, or no upload activity, within the configured time. */
    TIMED_OUT,
}

/** A session is over and the receiver is free for the next one. */
class SessionEnd(
    val sessionId: String,
    val reason: SessionEndReason,
    val sender: DeviceInfo,
    val remoteAddress: String,
    /** Who sent, as in [IncomingOffer.senderFingerprint]. */
    val senderFingerprint: String,
    /** False if the offer was still waiting for a decision: dismiss the prompt. */
    val accepted: Boolean,
    val saved: List<FileDto>,
    /** Accepted files that were not saved, whether they failed or were never uploaded. */
    val missing: List<FileDto>,
)

/** Answer to an upload request, and the end of the session if this was its last file. */
class UploadEnd(val reply: HttpReply, val session: SessionEnd?)

/** Answer to a cancel request and what it ended. */
class CancelResult(
    val reply: HttpReply,
    /** The receive session that was cancelled, if the request named one of ours. */
    val session: SessionEnd?,
    /**
     * A session id that is not a receive session here. LocalSend receivers cancel a transfer
     * that BeamOver is *sending* to them by calling BeamOver's cancel route with the id they issued. Stop
     * that outgoing transfer if [remoteAddress] is its target.
     */
    val outgoingSessionId: String?,
    val remoteAddress: String,
)
