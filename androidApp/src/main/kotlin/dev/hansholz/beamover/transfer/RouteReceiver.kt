package dev.hansholz.beamover.transfer

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.ble.SharedScan
import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.core.Caps
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.core.Format
import dev.hansholz.beamover.core.Ipv4
import dev.hansholz.beamover.core.Platform
import dev.hansholz.beamover.core.Route
import dev.hansholz.beamover.core.RoutePlanner
import dev.hansholz.beamover.core.TcpEndpoint
import dev.hansholz.beamover.crypto.StreamKeys
import dev.hansholz.beamover.net.Capabilities
import dev.hansholz.beamover.net.Net
import dev.hansholz.beamover.net.RouteStore
import dev.hansholz.beamover.net.control.InboundLink
import dev.hansholz.beamover.net.monotonicMillis
import dev.hansholz.beamover.net.stream.Conduit
import dev.hansholz.beamover.net.stream.L2cap
import dev.hansholz.beamover.net.stream.Tcp
import dev.hansholz.beamover.net.wifi.AwarePeer
import dev.hansholz.beamover.net.wifi.Hotspot
import dev.hansholz.beamover.net.wifi.JoinedWifi
import dev.hansholz.beamover.net.wifi.UnavailableException
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

private const val TAG = "BeamOver"
/** The files come over the same Bluetooth connection, so without the link there is no channel either. */
private const val LINK_GRACE_MS = 5_000L
/** Wi-Fi Aware takes 2 to 5 s when it works. */
private const val AWARE_FIND_MS = 12_000L
private const val AWARE_OPEN_MS = 6_000L
private const val AWARE_CONNECT_MS = 3_000L
private const val AWARE_AGAIN_MS = 300L
private const val AWARE_TRIES = 4
private const val AWARE_BUDGET_MS = 20_000L
private const val HOSTED_CONNECT_MS = 120_000L
private const val L2CAP_ACCEPT_MS = 30_000L
/**
 * A peer whose Wi-Fi dozes may miss the first SYN; TCP repeats it after 1 s and 3 s, so a shorter budget gives up on
 * reachable peers.
 */
internal const val LAN_CONNECT_MS = 6_000L
/** Bluetooth needs no radio lock: rather that than waiting for another transfer. */
private const val SHORT_RADIO_WAIT_MS = 5_000L

internal enum class Received {
    FILES,
    /** The sender was asked for another route. */
    NOTHING_YET,
    /** Our own files went to the sender first. Its network or its link is gone, and it will offer the route again. */
    OVERTAKEN,
}

/** Connects to the sender over the route it offers. */
internal class RouteReceiver(
    private val app: Context,
    private val capabilities: Capabilities,
    private val routes: RouteStore,
    private val scan: SharedScan,
    private val radio: RadioLock,
    private val ownCaps: () -> Caps = capabilities::current,
) {
    /**
     * [pull] takes the files from the connection and returns the milliseconds that took; [onHosted] says whether we host
     * a Wi-Fi Direct group.
     */
    suspend fun receive(
        link: InboundLink, offer: BeamOverMessage.Offer,
        show: (TransferState) -> Unit, onHosted: (Boolean) -> Unit, pull: suspend (Conduit, note: String?) -> Long,
    ): Received = RouteReceive(app, capabilities, routes, scan, radio, ownCaps, link, offer, show, onHosted, pull).run()
}

private class RouteReceive(
    private val app: Context,
    private val capabilities: Capabilities,
    private val routes: RouteStore,
    private val scan: SharedScan,
    private val radio: RadioLock,
    private val ownCaps: () -> Caps,
    private val link: InboundLink,
    private val offer: BeamOverMessage.Offer,
    private val show: (TransferState) -> Unit,
    private val onHosted: (Boolean) -> Unit,
    private val pull: suspend (Conduit, note: String?) -> Long,
) {
    /** No file byte moved yet: the sender may have another route. */
    private class TryNext(val unseen: Boolean, cause: IOException, val busy: Boolean = false) : IOException(cause.message, cause)

    private class OvertakenException : IOException()

    private val sender = link.peer
    private val senderName = Format.safeDisplayName(sender.name)
    private val keys = StreamKeys(offer.key)
    /** Bluetooth, which needs no radio lock and no hotspot. The sender may know better: then it offers the same again. */
    private val hasOtherWay get() = sender.caps.l2cap && ownCaps().l2cap && offer.files.sumOf { it.size } <= RoutePlanner.BLUETOOTH_MAX_BYTES

    suspend fun run(): Received {
        show(TransferState(Phase.CONNECTING, Texts.get(R.string.state_connecting)))
        try {
            when (offer.route) {
                Route.LAN -> receiveLan()
                Route.SENDER_HOTSPOT -> withRadio { receiveJoining() }
                Route.RECEIVER_HOTSPOT -> withRadio { receiveHosting() }
                Route.AWARE -> withRadio { receiveAware() }
                Route.BLUETOOTH -> receiveBluetooth()
                // Apple to Apple only; Android never announces it (Caps.peerWifi).
                Route.PEER_WIFI -> throw TryNext(unseen = false, IOException("no peer-to-peer Wi-Fi"))
            }
            return Received.FILES
        } catch (_: OvertakenException) {
            show(TransferState(Phase.WAITING, Texts.get(R.string.state_waiting_for, senderName)))
            return Received.OVERTAKEN
        } catch (e: TryNext) {
            Log.w(TAG, "receive ${offer.sessionId}: ${offer.route} failed (unseen=${e.unseen}, busy=${e.busy}), asking for another route", e.cause)
            show(TransferState(Phase.WAITING, Texts.get(if (offer.route == Route.LAN) R.string.state_switching_direct else R.string.state_trying_another_way)))
            link.send(BeamOverMessage.NeedHotspot(offer.sessionId, offer.route, e.unseen, e.busy))
            return Received.NOTHING_YET
        }
    }

    private suspend fun receiveLan() {
        val endpoint = requireNotNull(offer.endpoint)
        val networks = Net.wifiNetworks(app)
        // The sender must not make us connect anywhere else.
        val addresses = endpoint.addresses.filter { Ipv4.isIn(it, networks) }
        if (addresses.isEmpty()) throw TryNext(unseen = false, IOException("none of ${endpoint.addresses} is in $networks"))
        // Bind to the Wi-Fi that holds the address: cellular may be the default network.
        val factories = addresses.associateWith { Net.wifiNetworkFor(app, it)?.socketFactory }
        val conduit = try {
            Tcp.connect(addresses, endpoint.port, keys, LAN_CONNECT_MS, factoryFor = factories::get)
        } catch (e: IOException) {
            throw TryNext(unseen = false, e) // same subnet, but unreachable (guest Wi-Fi, client isolation)
        }
        conduit.use { pull(it, null) }
    }

    // Not `use {}`: the network is only joined inside the block, so `joined` is still null when it would start.
    @Suppress("ConvertTryFinallyToUseCall")
    private suspend fun receiveJoining() {
        val endpoint = requireNotNull(offer.endpoint)
        val wifi = requireNotNull(offer.wifi)
        val fromAndroid = sender.platform == Platform.ANDROID
        show(TransferState(Phase.JOINING, Texts.get(R.string.state_joining_wifi_of, senderName)))
        Log.d(TAG, "receive ${offer.sessionId}: joining ${wifi.ssid}, sender addresses=${endpoint.addresses}")
        var joined: JoinedWifi? = null
        try {
            // Joining makes Bluetooth flaky; the sender itself waits about this long after a drop.
            val conduit = untilLinkLost(link, HOTSPOT_GRACE_MS - 5_000) {
                try {
                    scan.holdScan() // shared radio: let the Wi-Fi scan find the new network
                    val network = try {
                        setUp { JoinedWifi.join(app, wifi, if (fromAndroid) ANDROID_JOIN_MS else 60_000) }.also { joined = it }
                    } finally { scan.releaseScan() }
                    show(TransferState(Phase.CONNECTING, Texts.get(R.string.state_connecting_to, senderName)))
                    network.connect(wifi, endpoint, keys, JOIN_CONNECT_MS)
                } catch (e: IOException) {
                    // Some hotspots are invisible to other devices (see Capabilities.localOnlyUsable). A dismissed dialog
                    // says no to this network only: other routes ask nothing.
                    if (!fromAndroid) throw e
                    throw TryNext(unseen = e is UnavailableException, e)
                }
            }
            conduit.use { pull(it, null) }
        } finally {
            joined?.close()
        }
    }

    private suspend fun receiveHosting() {
        val fromAndroid = sender.platform == Platform.ANDROID
        show(TransferState(Phase.CONNECTING, Texts.get(R.string.state_starting_hotspot)))
        val directJoin = sender.caps.p2p
        val server = withContext(Dispatchers.IO) { Tcp.listen() }
        try {
            val hotspot = try {
                setUp {
                    Hotspot.start(
                        app, direct = !fromAndroid || capabilities.hostsDirectGroup || (directJoin && capabilities.p2p),
                        localOnlyFallback = capabilities.localOnlyUsable, peer = sender.caps,
                    )
                }
            } catch (e: IOException) {
                // Else the sender would only say that nothing is left, and not why.
                if (fromAndroid || hasOtherWay) throw TryNext(unseen = false, e) else throw e
            }
            hotspot.use {
                onHosted(it.isDirect)
                if (!(it.isDirect && directJoin)) it.awaitSettled()
                Log.d(TAG, "receive ${offer.sessionId}: hotspot ready, addresses=${it.addresses} port=${server.localPort}")
                link.send(BeamOverMessage.HotspotReady(offer.sessionId, it.credentials, TcpEndpoint(it.addresses, server.localPort)))
                show(TransferState(Phase.WAITING, Texts.get(R.string.state_waiting_for, senderName)))
                val until = monotonicMillis() + HOSTED_CONNECT_MS
                // Joining makes Bluetooth flaky, so a drop does not mean that the sender gave up: it says so if it does.
                val conduit = untilLinkLost(link, HOTSPOT_GRACE_MS) { Tcp.accept(server, keys) { until } }
                capabilities.joined(it.isDirect)
                conduit.use { connected -> pull(connected, null) }
            }
        } finally {
            runCatching { server.close() }
        }
    }

    private suspend fun receiveAware() {
        val wifi = requireNotNull(offer.wifi)
        show(TransferState(Phase.CONNECTING, Texts.get(R.string.state_connecting_aware)))
        val until = SystemClock.elapsedRealtime() + AWARE_BUDGET_MS
        val publisher = try {
            setUp { AwarePeer.find(app, wifi, AWARE_FIND_MS) }
        } catch (e: IOException) {
            throw TryNext(unseen = e is UnavailableException, e)
        }
        publisher.use {
            var failed: IOException? = null
            // A data path that one side rejected looks fine on the other, and nothing gets through: only a connection
            // counts. The next try usually works.
            repeat(AWARE_TRIES) { attempt ->
                if (attempt > 0) delay(AWARE_AGAIN_MS.milliseconds)
                val left = until - SystemClock.elapsedRealtime()
                if (failed != null && left < AWARE_CONNECT_MS) return@repeat
                val path = try {
                    setUp { publisher.open(minOf(left, AWARE_OPEN_MS)) }
                } catch (e: IOException) {
                    Log.w(TAG, "receive ${offer.sessionId}: no Wi-Fi Aware data path (try ${attempt + 1})", e)
                    failed = e
                    return@repeat
                }
                path.use {
                    val label = path.peer.hostAddress ?: "aware"
                    Log.d(TAG, "receive ${offer.sessionId}: Wi-Fi Aware data path to $label port ${path.port}")
                    val conduit = try {
                        Tcp.connect(listOf(label), path.port, keys, AWARE_CONNECT_MS, addressFor = { path.peer }) { path.network.socketFactory }
                    } catch (e: IOException) {
                        Log.w(TAG, "receive ${offer.sessionId}: dead Wi-Fi Aware data path (try ${attempt + 1})")
                        failed = e
                        return@repeat
                    }
                    conduit.use { pull(it, null) }
                    return
                }
            }
            throw TryNext(unseen = false, failed ?: IOException(Texts.get(R.string.error_aware_no_connection)))
        }
    }

    private suspend fun receiveBluetooth() {
        show(TransferState(Phase.CONNECTING, Texts.get(R.string.state_connecting_bluetooth)))
        val conduit = try {
            val server = setUp { L2cap.listen(app) }
            try {
                link.send(BeamOverMessage.ChannelReady(offer.sessionId, server.psm))
                untilLinkLost(link, LINK_GRACE_MS) { L2cap.accept(server, keys, L2CAP_ACCEPT_MS) }
            } finally {
                runCatching { server.close() }
            }
        } catch (e: IOException) {
            if (link.isClosed) throw e
            routes.update(sender.id) { known, now -> known.failed(Route.BLUETOOTH, now) }
            throw TryNext(unseen = false, e)
        }
        val total = offer.files.sumOf { it.size }
        val note = Texts.text(
            RoutePlanner.bluetoothNote(first = false, total, RoutePlanner.bluetoothSpeed(routes[sender.id], link = null, System.currentTimeMillis())),
        )
        scan.holdScan()
        try {
            val millis = conduit.use { pull(it, note) }
            Log.d(TAG, "receive ${offer.sessionId}: $total bytes over BLUETOOTH in $millis ms")
            // The link is the same in both directions: this speed also plans our next send to that device.
            routes.update(sender.id) { known, now ->
                val works = known.connected(Route.BLUETOOTH, now, 0)
                // What came over an earlier connection says nothing about the speed of this one.
                if (offer.resume) works else works.transferred(Route.BLUETOOTH, now, total, millis)
            }
        } finally {
            scan.releaseScan()
        }
    }

    private suspend fun withRadio(block: suspend () -> Unit) {
        val hasOtherWay = hasOtherWay
        val needsSenderNetwork = offer.route == Route.SENDER_HOTSPOT || offer.route == Route.AWARE
        val isOvertaken = try {
            radio.lock(
                RadioUser(isSend = false, sender.id), if (hasOtherWay) SHORT_RADIO_WAIT_MS else RADIO_WAIT_MS,
                // An iPhone or Mac does not know that it has to wait for its own receive.
                isPatient = sender.platform == Platform.ANDROID,
                // Only a sender that hosts holds its own radio as well.
                isUrgent = needsSenderNetwork && radio.goesFirst(sender.id),
            ) { show(TransferState(Phase.WAITING, Texts.get(R.string.state_waiting_other_transfer))) }
        } catch (e: CodedException) {
            throw if (e.code == FailureCode.BUSY && hasOtherWay) TryNext(unseen = false, e, busy = true) else e
        }
        try {
            // Without its link the sender would not hear of our network either. It opens a new one.
            if (isOvertaken && (needsSenderNetwork || link.isClosed)) throw OvertakenException()
            block()
        } finally { radio.unlock() }
    }
}
