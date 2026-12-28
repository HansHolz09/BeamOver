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
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.core.FileMeta
import dev.hansholz.beamover.core.Format
import dev.hansholz.beamover.core.PeerInfo
import dev.hansholz.beamover.core.Platform
import dev.hansholz.beamover.core.Route
import dev.hansholz.beamover.core.RouteInputs
import dev.hansholz.beamover.core.RoutePlanner
import dev.hansholz.beamover.diagnostics.Diagnostics
import dev.hansholz.beamover.files.FileChangedException
import dev.hansholz.beamover.files.FileLostException
import dev.hansholz.beamover.files.OutgoingFiles
import dev.hansholz.beamover.identity.ReceivePolicy
import dev.hansholz.beamover.net.Capabilities
import dev.hansholz.beamover.net.Net
import dev.hansholz.beamover.net.RouteStore
import dev.hansholz.beamover.net.control.ControlLink
import dev.hansholz.beamover.net.control.Controls
import dev.hansholz.beamover.net.stream.Conduit
import dev.hansholz.beamover.net.stream.OutgoingFile
import dev.hansholz.beamover.net.stream.Tcp
import dev.hansholz.beamover.net.stream.UnconfirmedException
import dev.hansholz.beamover.net.stream.pushFiles
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

private const val TAG = "BeamOver"

/** What a send can try over its control link, best first. */
internal class SendPlan(val inputs: RouteInputs, val ladder: List<Route>)

/** One control link and one connection for the files, with the network it takes. */
internal class SendAttempt(
    private val app: Context,
    scope: CoroutineScope,
    private val policy: ReceivePolicy,
    private val capabilities: Capabilities,
    private val routes: RouteStore,
    private val ble: BleHub,
    private val controls: Controls,
    radio: RadioLock,
    private val latest: () -> NearbyPeer,
    private val session: SendSession,
    private val card: SendCard,
) {
    private val peer = latest()
    private val sid = session.id
    private val myNetworks = Net.wifiNetworks(app)
    private val myCaps = capabilities.current()
    private val networks = SendNetworks(app, scope, capabilities, radio, update = card::update)

    suspend fun run(outgoing: OutgoingFiles) {
        val server = withContext(Dispatchers.IO) { Tcp.listen() }
        // Without any Wi-Fi the LAN is impossible, so start the hotspot in parallel with the Bluetooth connection. Not
        // when Wi-Fi Aware will most likely go first: it does not run next to a hotspot.
        if (myNetworks.isEmpty() && (peer.platform == Platform.IOS || !myCaps.aware)) {
            networks.startEarly(direct = peer.platform == Platform.IOS || myCaps.directHost)
        }
        try {
            card.update(TransferState(Phase.CONNECTING, Texts.get(R.string.state_connecting)))
            val forceHotspot = Diagnostics.forceHotspot(app)
            val (opened, files) = connectAndCheck(outgoing)
            val totalBytes = files.sumOf { it.meta.size }
            RouteNegotiation(
                policy, capabilities, routes, ble,
                latest, session, card, server, networks, preferred(opened, totalBytes, forceHotspot), files.map { it.meta },
                planFor = { link, lanFailed -> planFor(link, totalBytes, lanBlocked = forceHotspot || lanFailed) },
                openBluetooth = { controls.bluetooth(latest(), sid, session.peerId) },
            ).use { negotiation ->
                Log.d(TAG, "send $sid: routes=${negotiation.plan.ladder} self=$myCaps peer=${opened.peer.caps}")
                val conduit = negotiation.connect()
                networks.connected()
                val used = negotiation.route
                val bluetooth = used == Route.BLUETOOTH
                val bluetoothPlan = RoutePlanner.bluetooth(negotiation.plan.inputs)
                Log.d(TAG, "send $sid: $bluetoothPlan link=${negotiation.link.quality} learned=[${negotiation.plan.inputs.memory.encode()}]")
                // Bluetooth is no longer needed: frees the radio for Wi-Fi.
                if (!bluetooth) negotiation.close() else ble.holdScan()
                try {
                    val note = if (bluetooth) Texts.text(bluetoothPlan.note(totalBytes)) else null
                    push(conduit, used, opened.peer, files, totalBytes, note)
                } finally {
                    if (bluetooth) ble.releaseScan()
                }
            }
            session.peer?.let { policy.reached(it.id, it.name) }
            card.update(TransferState(Phase.DONE, if (files.size == 1) Texts.get(R.string.state_sent) else Texts.plural(R.plurals.files_sent, files.size, files.size)))
        } finally {
            runCatching { server.close() }
            networks.close()
        }
    }

    /**
     * Nothing is offered that cannot be read, and the offer carries the real sizes. Whichever fails first ends the other.
     */
    private suspend fun connectAndCheck(outgoing: OutgoingFiles): Pair<ControlLink, List<OutgoingFile>> =
        coroutineScope {
            val checking = async(Dispatchers.IO) { outgoing.check().also { sameAsBefore(it) } }
            var opened = controls.open(peer, sid, session.peerId)
            session.peer = opened.peer
            try {
                val files = checking.await().map { OutgoingFile(FileMeta(it.name, it.size, it.mime), it.open) }
                // The receiver closes a connection that stays silent for a minute, and some files take longer to open. All
                // that can come before an offer is its end.
                if (opened.incoming.tryReceive().isSuccess) {
                    opened.close()
                    opened = controls.open(latest(), sid, session.peerId)
                }
                opened to files
            } catch (e: Throwable) {
                opened.close()
                throw e
            }
        }

    /** The receiver has the beginning of these files: a file replaced meanwhile must not be put behind it. */
    private fun sameAsBefore(files: List<OutgoingFiles.Checked>) {
        val before = session.files
        if (before == null) session.files = files.map { it.size to it.modified.takeIf { _ -> it.dated } }
        else files.zip(before).firstOrNull { (now, then) ->
            now.size != then.first || (now.dated && then.second != null && now.modified != then.second)
        }?.let { throw FileChangedException(it.first.name) }
    }

    private fun inputsFor(link: ControlLink, totalBytes: Long, lanBlocked: Boolean) = RouteInputs(
        me = Platform.ANDROID, peer = link.peer.platform,
        selfNetworks = myNetworks, peerNetworks = link.peer.networks,
        self = myCaps, peerCaps = link.peer.caps,
        totalBytes = totalBytes, lanBlocked = lanBlocked,
        link = link.quality, memory = routes[link.peer.id], now = System.currentTimeMillis(),
    )

    private fun ladderFor(inputs: RouteInputs): List<Route> = RoutePlanner.ladder(inputs).sortedBy { it == session.brokenOn }

    /** The LAN control connection breaks when either side switches networks, so over it only the LAN route is offered. */
    private fun planFor(link: ControlLink, totalBytes: Long, lanBlocked: Boolean): SendPlan {
        val inputs = inputsFor(link, totalBytes, lanBlocked)
        val ladder = Diagnostics.forceRoute?.let { forced -> listOf(forced).filter { it != Route.LAN || !lanBlocked } }
            ?: ladderFor(inputs).filter { !link.viaLan || it == Route.LAN }
        return SendPlan(inputs, ladder)
    }

    /** If another route than the LAN goes first, the control link moves to Bluetooth. */
    private suspend fun preferred(opened: ControlLink, totalBytes: Long, forceHotspot: Boolean): ControlLink {
        if (!opened.viaLan || peer.device == null) return opened
        val forced = Diagnostics.forceRoute.let { it != null && it != Route.LAN }
        val ladder = ladderFor(inputsFor(opened, totalBytes, forceHotspot))
        if (!forced && ladder.firstOrNull() == Route.LAN) return opened
        Log.d(TAG, "send $sid: LAN is not the first route, control over Bluetooth instead")
        return try {
            controls.bluetooth(peer, sid, session.peerId).also { opened.close() }
        } catch (e: IOException) {
            // A slow LAN is still better than nothing.
            if (forced || Route.LAN !in ladder) { opened.close(); throw e }
            Log.w(TAG, "send $sid: no Bluetooth link, staying on the LAN", e)
            opened
        } catch (e: Throwable) {
            opened.close()
            throw e
        }
    }

    private suspend fun push(conduit: Conduit, used: Route?, info: PeerInfo, files: List<OutgoingFile>, totalBytes: Long, note: String?) {
        Log.d(TAG, "send $sid: connected over $used, pushing")
        try {
            conduit.use {
                card.update(TransferState(Phase.TRANSFERRING, note ?: Texts.get(R.string.state_sending), 0f, note))
                val startedAt = SystemClock.elapsedRealtime()
                pushFiles(it, files, session.resumed) { done, total ->
                    session.sent = maxOf(session.sent, done)
                    val fraction = Format.fraction(done, total)
                    card.update(TransferState(Phase.TRANSFERRING, note ?: Texts.percent(fraction), fraction.toFloat(), note))
                }
                val millis = SystemClock.elapsedRealtime() - startedAt
                Log.d(TAG, "send $sid: $totalBytes bytes over $used in $millis ms")
                // What came over an earlier connection says nothing about the speed of this one.
                if (used != null && !session.resumed) routes.update(info.id) { known, now -> known.transferred(used, now, totalBytes, millis) }
            }
        } catch (e: IOException) {
            if (!isConnection(e)) throw e
            if (!info.caps.resume) {
                // The receiver sees the break as well, and does not wait for us.
                session.isReceiverOpen = false
                throw e
            }
            session.brokenOn = used
            throw Interrupted(e)
        } finally {
            if (conduit.isPeerTold) session.isReceiverOpen = false
        }
    }

    private fun isConnection(e: IOException) = when (e) {
        is CodedException -> e.code == FailureCode.CONNECTION_LOST
        is UnconfirmedException -> true
        else -> e !is UserFacing && e !is FileLostException
    }
}
