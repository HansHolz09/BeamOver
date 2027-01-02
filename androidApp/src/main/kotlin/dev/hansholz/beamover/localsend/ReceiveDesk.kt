package dev.hansholz.beamover.localsend

import dev.hansholz.beamover.net.monotonicMillis
import dev.hansholz.beamover.transfer.ASK_TIMEOUT_MS
import java.io.OutputStream
import java.net.Socket
import java.util.UUID

/** Ends with [commit] or [discard]; what was committed can still be discarded. */
internal interface LsFileTarget {
    val output: OutputStream

    val name: String

    fun commit(): String

    fun discard()
}

/** Called on connection threads. */
internal interface LsReceiverHost {
    fun onPeer(peer: LocalSendPeer)

    /** False turns the text away (403). */
    fun onText(text: ReceivedText): Boolean

    /** Refused for its number of files. */
    fun onOversized(offer: OversizedOffer)

    suspend fun decide(offer: IncomingOffer): HttpReply

    fun openFile(ticket: UploadTicket): LsFileTarget

    fun onProgress(ticket: UploadTicket, bytes: Long)

    fun onFileSaved(ticket: UploadTicket, handle: String, name: String)

    /** Called exactly once per session. */
    fun onSessionEnd(end: SessionEnd)

    fun onOutgoingCancel(sessionId: String, remoteAddress: String)
}

/**
 * Behind one lock. Outlives individual server sockets: a restart on another port or network keeps the session that is
 * waiting for the user.
 */
internal class ReceiveDesk(local: DeviceInfo, private val host: LsReceiverHost) {
    private val receiver = LocalSendReceiver(local) { UUID.randomUUID().toString() }.apply {
        // As long as BeamOver's own offers wait; the shared default (5 min) keeps every other sender at 409.
        decisionTimeoutMillis = ASK_TIMEOUT_MS
    }
    private val uploads = HashMap<String, MutableSet<Socket>>()
    private val largeBody = LargeBodySlot()

    fun <T> locked(block: LocalSendReceiver.() -> T): T = synchronized(this) { block(receiver) }

    var local: DeviceInfo
        get() = locked { local }
        set(value) = locked { local = value }

    var pin: String?
        get() = locked { pin }
        set(value) = locked { pin = value }

    fun accept(sessionId: String): HttpReply = locked { accept(sessionId, monotonicMillis()) }
    fun reject(sessionId: String): HttpReply = locked { reject(sessionId) }
    fun rejectForSpace(sessionId: String): HttpReply = locked { rejectForSpace(sessionId) }

    fun end(sessionId: String, reason: SessionEndReason): SessionEnd? = locked { end(sessionId, reason) }?.also(::ended)

    val isIdle: Boolean get() = locked { activeSessionId == null }

    /** Call about once a second while there is a session. */
    fun tick() {
        locked { tick(monotonicMillis()) }?.let(::ended)
    }

    /** Every session end passes here: running uploads are cut, then the host hears of it. */
    fun ended(end: SessionEnd) {
        val sockets = synchronized(this) { uploads.remove(end.sessionId) }
        sockets?.forEach { runCatching { it.close() } }
        host.onSessionEnd(end)
    }

    /** Asked before [connection] buffers [size] bytes. Throws if another one already holds a large body. */
    fun claimBody(connection: Socket, size: Long) {
        if (size <= LocalSendReceiver.LARGE_BODY_BYTES) return
        if (!synchronized(this) { largeBody.acquire(connection) }) throw BodySlotTakenException()
    }

    fun releaseBody(connection: Socket) = synchronized(this) { largeBody.release(connection) }

    fun track(sessionId: String, socket: Socket) = synchronized(this) { uploads.getOrPut(sessionId) { HashSet() }.add(socket) }

    fun untrack(sessionId: String, socket: Socket) = synchronized(this) {
        uploads[sessionId]?.let { set -> set.remove(socket); if (set.isEmpty()) uploads.remove(sessionId) }
    }
}
