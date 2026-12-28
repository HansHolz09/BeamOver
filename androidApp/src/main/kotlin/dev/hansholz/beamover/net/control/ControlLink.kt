package dev.hansholz.beamover.net.control

import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.core.BleLink
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.core.PeerInfo
import java.io.Closeable
import java.io.IOException
import kotlin.time.Duration
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/** An encrypted link to a device we connected to. */
interface ControlLink : Closeable {
    /** A dropped connection arrives as a [BeamOverMessage.Failure] with an empty session id. */
    val incoming: Channel<BeamOverMessage>

    /** The device at the other end, authenticated and the wanted one. Valid once [open] returned, like [code]. */
    val peer: PeerInfo

    /** The same on both devices unless somebody is in between. */
    val code: String

    val quality: BleLink?

    /** Does not survive a network switch, so only [dev.hansholz.beamover.core.Route.LAN] may be offered over it. */
    val viaLan: Boolean

    /** Fails with [FailureCode.WRONG_DEVICE] if another device answers. */
    suspend fun open()

    /** Closes the link if the message did not go out completely. */
    suspend fun send(message: BeamOverMessage)

    /** Long connection interval while the peer joins a network. */
    fun relax() {}

    /** Shortest connection interval, for file bytes over Bluetooth. */
    fun hurry() {}
}

/** A [BeamOverMessage.Failure] or a drop throws. */
internal suspend inline fun <reified T : BeamOverMessage> ControlLink.await(timeout: Duration): T = withTimeoutOrNull(timeout) {
    var result: T? = null
    while (result == null) {
        when (val next = incoming.receive()) {
            is T -> result = next
            is BeamOverMessage.Failure -> throw IOException(Texts.text(next))
            else -> Unit
        }
    }
    result
} ?: throw CodedException(FailureCode.TIMED_OUT)

/** An encrypted link from a device that connected to us. */
interface InboundLink {
    /** Authenticated. */
    val peer: PeerInfo
    val code: String
    val isClosed: Boolean

    /** Closes the link if the message did not go out completely. */
    suspend fun send(message: BeamOverMessage)

    /** What came over it is in front of the user, so its handshake was no attempt to guess a code unseen. */
    fun shown()
}
