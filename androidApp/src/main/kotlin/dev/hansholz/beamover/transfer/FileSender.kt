package dev.hansholz.beamover.transfer

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.UserFacing
import dev.hansholz.beamover.ble.BleHub
import dev.hansholz.beamover.ble.NearbyPeer
import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.core.BusyRetry
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.core.Ids
import dev.hansholz.beamover.core.PeerInfo
import dev.hansholz.beamover.core.Route
import dev.hansholz.beamover.crypto.StreamKeys
import dev.hansholz.beamover.failureFor
import dev.hansholz.beamover.failureOf
import dev.hansholz.beamover.files.FileLostException
import dev.hansholz.beamover.files.OutgoingFiles
import dev.hansholz.beamover.files.PickedFile
import dev.hansholz.beamover.files.PickedFiles
import dev.hansholz.beamover.identity.ReceivePolicy
import dev.hansholz.beamover.net.Capabilities
import dev.hansholz.beamover.net.RouteStore
import dev.hansholz.beamover.net.control.ControlLink
import dev.hansholz.beamover.net.control.Controls
import dev.hansholz.beamover.net.wifi.DeclinedException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private const val TAG = "BeamOver"
/** A bit less than the receiver waits. */
private const val RESUME_FOR_MS = 75_000L
/** Without Wi-Fi the attempts fail at once. */
private const val RESUME_PAUSE_MS = 1_000L
private const val RESUME_PAUSE_MAX_MS = 5_000L
private const val GIVE_UP_MS = 15_000L

/** The receiver already knows of the failure, so it is not echoed back. */
internal class PeerFailure(failure: BeamOverMessage.Failure) : IOException(Texts.text(failure)), UserFacing

/** The connection broke, and the receiver keeps what it has: the next attempt goes on from there. */
internal class Interrupted(override val cause: IOException) : IOException(cause)

/** False for a no, which another attempt would not change. */
internal fun mayPass(e: IOException) = when (e) {
    is UserFacing, is FileLostException, is DeclinedException -> false
    is CodedException -> e.code == FailureCode.CONNECTION_LOST || e.code == FailureCode.TIMED_OUT
    else -> true
}

/** The same session and key for every connection the send takes. */
internal class SendSession {
    val id = Ids.session()
    val key = Ids.streamKey()
    val streamKeys = StreamKeys(key)
    /** The device that answered first; the rest of the send goes to no other. */
    @Volatile var peer: PeerInfo? = null
    val peerId: String? get() = peer?.id
    var resumed = false
    var brokenOn: Route? = null
    var sent = 0L
    /** The receiver has an offer and nobody has ended the session yet: if we do, it has to hear so. */
    @Volatile var isReceiverOpen = false
    /** While routes are negotiated. */
    @Volatile var link: ControlLink? = null
    var last = false
    var files: List<Pair<Long, Long?>>? = null
    /** The receiver ended the transfer over a link of its own. */
    val refused = CompletableDeferred<BeamOverMessage.Failure>()
    val busyRetry = BusyRetry()
}

/** Sends files, with a new [SendAttempt] whenever the connection breaks. */
internal class FileSender(
    private val app: Context,
    private val scope: CoroutineScope,
    private val policy: ReceivePolicy,
    private val capabilities: Capabilities,
    private val routes: RouteStore,
    private val ble: BleHub,
    private val controls: Controls,
    private val radio: RadioLock,
    /** Runs what is left to do with a device, before the next send to it. */
    private val afterwards: (peerKey: String, suspend () -> Unit) -> Unit,
) {
    private val running = ConcurrentHashMap.newKeySet<SendSession>()

    /** [latest]: the peer's Bluetooth address rotates, and in another network it has another address there. */
    suspend fun send(latest: () -> NearbyPeer, picked: List<PickedFile>, show: (TransferState) -> Unit) = PickedFiles.outgoing(picked).use { outgoing ->
        val session = SendSession()
        running += session
        try {
            coroutineScope {
                val refusal = launch { throw PeerFailure(session.refused.await()) }
                send(session, latest, outgoing, SendCard(policy, show))
                refusal.cancel()
            }
        } finally {
            running -= session
        }
    }

    /** Whoever sends it, only the receiver itself can end its session. */
    fun onFailure(peerId: String, failure: BeamOverMessage.Failure) {
        running.firstOrNull { it.id == failure.sessionId && it.peerId == peerId }?.refused?.complete(failure)
    }

    /** Over the link of a send to that device, if there is one: a second one over Bluetooth would take its channel. */
    suspend fun tell(peerId: String, failure: BeamOverMessage.Failure): Boolean {
        val link = running.firstNotNullOfOrNull { session -> session.link.takeIf { session.peerId == peerId } } ?: return false
        return try {
            link.send(failure)
            true
        } catch (_: IOException) {
            false
        }
    }

    private suspend fun send(session: SendSession, latest: () -> NearbyPeer, outgoing: OutgoingFiles, card: SendCard) {
        var broken: IOException? = null
        var brokenAt = 0L
        var tries = 0
        try {
            while (true) {
                val before = session.sent
                session.last = broken != null && SystemClock.elapsedRealtime() - brokenAt >= RESUME_FOR_MS
                try {
                    return attempt(latest, session, card).run(outgoing)
                } catch (e: Interrupted) {
                    if (broken == null || session.sent > before) {
                        brokenAt = SystemClock.elapsedRealtime()
                        tries = 0
                        session.last = false
                    }
                    broken = e.cause
                    session.resumed = true
                } catch (e: IOException) {
                    // Not reached again: that may still change. But a no is a no.
                    if (broken == null || !mayPass(e)) throw e
                    Log.w(TAG, "send ${session.id}: no new connection", e)
                }
                if (session.last) throw checkNotNull(broken)
                tries++
                Log.w(TAG, "send ${session.id}: interrupted at ${session.sent} bytes, try $tries to go on")
                card.update(TransferState(Phase.WAITING, Texts.get(R.string.state_reconnecting)))
                delay((RESUME_PAUSE_MS * tries).coerceAtMost(RESUME_PAUSE_MAX_MS).milliseconds)
            }
        } catch (e: Throwable) {
            if (session.isReceiverOpen && !session.refused.isCompleted) {
                val peer = latest()
                // A cancelled send is over for the user already; a failed one shows its reason as soon as it ends.
                if (e is CancellationException && e !is TimeoutCancellationException) withContext(NonCancellable) { giveUp(peer, session, e) }
                else afterwards(peer.key) { giveUp(peer, session, e) }
            }
            throw e
        }
    }

    /** Between two connections, or if the last word did not get through: to the receiver our end looks like a break. */
    private suspend fun giveUp(peer: NearbyPeer, session: SendSession, e: Throwable) {
        val sid = session.id
        val failure = when (e) {
            is TimeoutCancellationException -> failureOf(sid, FailureCode.TIMED_OUT)
            is CancellationException -> failureOf(sid, FailureCode.CANCELLED_BY_SENDER)
            else -> failureFor(sid, e, Texts.message(e))
        }
        runCatching { withTimeout(GIVE_UP_MS.milliseconds) { controls.open(peer, sid, session.peerId).use { it.send(failure) } } }
            .onFailure { Log.w(TAG, "send $sid: could not tell the receiver", it) }
    }

    private fun attempt(latest: () -> NearbyPeer, session: SendSession, card: SendCard) =
        SendAttempt(app, scope, policy, capabilities, routes, ble, controls, radio, latest, session, card)
}
