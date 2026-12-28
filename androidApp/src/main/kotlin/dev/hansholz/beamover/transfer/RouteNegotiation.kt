package dev.hansholz.beamover.transfer

import android.os.SystemClock
import android.util.Log
import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.ble.NearbyPeer
import dev.hansholz.beamover.ble.SharedScan
import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.core.FileMeta
import dev.hansholz.beamover.core.Ipv4
import dev.hansholz.beamover.core.OfferValidator
import dev.hansholz.beamover.core.Platform
import dev.hansholz.beamover.core.Route
import dev.hansholz.beamover.core.RoutePlanner
import dev.hansholz.beamover.core.TcpEndpoint
import dev.hansholz.beamover.failureFor
import dev.hansholz.beamover.failureOf
import dev.hansholz.beamover.identity.ReceivePolicy
import dev.hansholz.beamover.net.Capabilities
import dev.hansholz.beamover.net.Net
import dev.hansholz.beamover.net.RouteStore
import dev.hansholz.beamover.net.control.ControlLink
import dev.hansholz.beamover.net.monotonicMillis
import dev.hansholz.beamover.net.stream.Conduit
import dev.hansholz.beamover.net.stream.L2cap
import dev.hansholz.beamover.net.stream.Tcp
import dev.hansholz.beamover.net.wifi.DeclinedException
import dev.hansholz.beamover.net.wifi.UnavailableException
import java.io.Closeable
import java.io.IOException
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private const val TAG = "BeamOver"
/** After a Bluetooth drop on the LAN route, a TCP connect may still be on its way. */
private const val LAN_GRACE_MS = 10_000L
private const val L2CAP_CONNECT_MS = 15_000L
private const val CONNECT_BUDGET_MS = 120_000L
/** The receiver may first ask its user. */
private const val ASK_BUDGET_MS = ASK_TIMEOUT_MS + 5_000L
private const val LOOK_MS = 250L
/** A receiver that accepts by itself answers sooner: its sender need not see a code flash by. */
private const val CODE_AFTER_MS = 700L

/** Offers one route after the other until the receiver is connected for the files. */
internal class RouteNegotiation(
    private val policy: ReceivePolicy,
    private val capabilities: Capabilities,
    private val routes: RouteStore,
    private val scan: SharedScan,
    private val peer: () -> NearbyPeer,
    private val session: SendSession,
    private val card: SendCard,
    private val server: ServerSocket,
    private val networks: SendNetworks,
    first: ControlLink,
    private val files: List<FileMeta>,
    private val planFor: (ControlLink, lanFailed: Boolean) -> SendPlan,
    private val openBluetooth: suspend () -> ControlLink,
) : Closeable {
    private val sid = session.id
    @Volatile var link = first
        private set
    /**
     * For the receiver a link that closes is our end, so this one stays until the next one has carried an offer. Bluetooth
     * does not tell when that has arrived, so it stays for the rest of the negotiation.
     */
    private var former: ControlLink? = null
    @Volatile var plan = planFor(first, false)
        private set
    private val ladder = ArrayDeque(plan.ladder)
    private val info = first.peer
    /** Null while this send gives way. */
    @Volatile var route: Route? = null
        private set
    // The time says nothing about the route if the receiver's user may have been asked meanwhile.
    private var routeBegunAt = 0L
    private var routeTimed = false
    private val directForPeer = plan.inputs.self.let { info.platform != Platform.ANDROID || it.directHost || (it.p2p && info.caps.p2p) }
    /** Extended on every re-offer. */
    private val deadline = AtomicLong()
    private val joined = CompletableDeferred<Conduit>()
    private var showCode: Job? = null
    /** The link dropped, and until then something may still come of the route. */
    private var graceUntil: Long? = null
    /** What came during a [stoppable] step. */
    private val later = ArrayDeque<BeamOverMessage>()

    init { networks.talksTo(info.id) }

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun connect(): Conduit {
        networks.keepEarlyFor(ladder.firstOrNull(), directForPeer, info.caps)
        offer(advance(), first = true)
        deadline.set(monotonicMillis() + CONNECT_BUDGET_MS + ASK_BUDGET_MS)
        try {
            return coroutineScope {
                showCode = launch {
                    delay(CODE_AFTER_MS.milliseconds)
                    card.waiting()
                }
                val accepting = async {
                    Tcp.accept(server, session.streamKeys, ::acceptUntil).also {
                        if (route == Route.SENDER_HOTSPOT) networks.hotspot?.let { h -> capabilities.joined(h.isDirect) }
                    }
                }
                val control = launch {
                    try {
                        listen(this)
                    } catch (e: TimeoutCancellationException) {
                        throw CodedException(FailureCode.TIMED_OUT, e)
                    }
                }
                select {
                    accepting.onAwait { it }
                    joined.onAwait { it }
                }.also { won ->
                    answered()
                    control.cancel(); accepting.cancel()
                    // Both sides connected at the same moment: drop the one that lost.
                    listOf(accepting, joined).forEach { d ->
                        if (d.isCompleted && !d.isCancelled) runCatching { d.getCompleted().takeIf { it !== won }?.close() }
                    }
                }
            }.also {
                val setupMs = SystemClock.elapsedRealtime() - routeBegunAt
                // Only here: had the receiver's user stopped the transfer, it would have said so instead.
                session.brokenOn?.let { broken -> routes.update(info.id) { known, now -> known.failed(broken, now) } }
                session.brokenOn = null
                route?.let { used ->
                    Log.d(TAG, "send $sid: $used connected after $setupMs ms (timed=$routeTimed)")
                    routes.update(info.id) { known, now -> known.connected(used, now, if (routeTimed) setupMs else 0) }
                }
            }
        } catch (e: Throwable) {
            if (!joined.completeExceptionally(e)) runCatching { joined.getCompleted().close() }
            answered()
            if (e is PeerFailure) {
                session.isReceiverOpen = false
                throw e
            }
            // The receiver waits for our next attempt, with what it has: a Failure would end that.
            if (session.resumed && !session.last && e is IOException && mayPass(e)) throw e
            val failure = when (e) {
                is TimeoutCancellationException -> failureOf(sid, FailureCode.TIMED_OUT)
                is CancellationException -> failureOf(sid, FailureCode.CANCELLED_BY_SENDER)
                else -> failureFor(sid, e, Texts.error(e, Texts.message(e, Texts.get(R.string.error_generic))))
            }
            withContext(NonCancellable) {
                runCatching { withTimeout(1_500.milliseconds) { link.send(failure) } }.onSuccess { session.isReceiverOpen = false }
            }
            throw e
        }
    }

    override fun close() {
        session.link = null
        link.close()
        former?.close()
    }

    /** While the receiver's own files have our radio, it cannot come for ours. */
    private fun acceptUntil(): Long =
        if (networks.isPeerSending) deadline.accumulateAndGet(monotonicMillis() + CONNECT_BUDGET_MS, ::maxOf) else deadline.get()

    private fun answered() {
        showCode?.cancel()
        card.answered()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun listen(scope: CoroutineScope): Nothing {
        val givesWay = Channel<Unit>(Channel.CONFLATED)
        scope.launch { networks.givesWay.collect { givesWay.send(Unit) } }
        while (true) {
            val waiting = later.removeFirstOrNull()
            if (waiting != null) handle(waiting) else select {
                // Read anew each time: handling a message may have moved us to another link.
                link.incoming.onReceive(::handle)
                givesWay.onReceive { giveWay() }
                graceUntil?.let { until ->
                    onTimeout((until - monotonicMillis()).coerceAtLeast(0).milliseconds) {
                        if (isPeersTurn) offerAfterPeer() else throw CodedException(FailureCode.CONNECTION_LOST)
                    }
                }
            }
        }
    }

    /**
     * Runs [step], and ends it if the receiver ends the session. Its other messages wait until the step is through: one of
     * them could begin the next route.
     */
    private suspend fun stoppable(step: suspend () -> Unit) {
        val listened = link
        val came = ArrayList<BeamOverMessage>()
        try {
            coroutineScope {
                val running = launch { step() }
                while (!running.isCompleted) select {
                    running.onJoin {}
                    listened.incoming.onReceive { if (it is BeamOverMessage.Failure && it.sessionId == sid) throw PeerFailure(it) else came += it }
                }
            }
        } finally {
            if (link === listened) later += came
        }
    }

    /** The receiver's own files are on their way to us. It opens its hotspot for ours when they are through. */
    private val isPeersTurn: Boolean get() = route == Route.RECEIVER_HOTSPOT && !networks.hasRadio && networks.isPeerSending

    /** Its Bluetooth link was lost meanwhile. If it cancels, it does so over one of its own. */
    private suspend fun offerAfterPeer() {
        Log.d(TAG, "send $sid: offering again after the files of the receiver")
        while (networks.isPeerSending) delay(LOOK_MS.milliseconds)
        link.close()
        switchTo(openBluetooth())
        repeat(Route.RECEIVER_HOTSPOT)
    }

    /**
     * The receiver sends to us as well, and its radio is taken by that send as ours is by this one. It goes first; then the
     * same route is offered again.
     */
    private suspend fun giveWay() {
        val again = route?.takeIf { networks.hasRadio } ?: return
        Log.d(TAG, "send $sid: giving way to the files of the receiver")
        route = null
        networks.leave(again)
        val busy = try {
            coroutineScope {
                val turn = async { networks.giveWay() }
                // The receiver may end the transfer meanwhile.
                while (!turn.isCompleted) select {
                    turn.onAwait {}
                    link.incoming.onReceive(::handle)
                }
            }
            null
        } catch (e: CodedException) {
            if (e.code == FailureCode.BUSY) e else throw e
        }
        if (graceUntil != null) {
            link.close()
            switchTo(openBluetooth())
        }
        if (busy == null) repeat(again) else next(busy)
    }

    private suspend fun repeat(again: Route) {
        ladder.addFirst(again)
        next()
    }

    private fun switchTo(next: ControlLink) {
        former?.close()
        former = link
        link = next
        graceUntil = null
    }

    /** Over the LAN only the LAN was on offer. Bluetooth can carry the offers of the other routes. */
    private suspend fun moveToBluetooth(): Boolean {
        if (!link.viaLan) return false
        Log.d(TAG, "send $sid: the LAN did not work, going on over Bluetooth")
        card.update(TransferState(Phase.CONNECTING, Texts.get(R.string.state_connecting)))
        try {
            stoppable { switchTo(openBluetooth()) }
        } catch (e: PeerFailure) {
            throw e
        } catch (e: IOException) {
            Log.w(TAG, "send $sid: no Bluetooth link either", e)
            return false
        }
        plan = planFor(link, true)
        ladder += plan.ladder
        Log.d(TAG, "send $sid: routes=$ladder link=${link.quality}")
        return true
    }

    /** The receiver's radio serves another transfer. Only we know whether there is a route without it. */
    private suspend fun afterBusy(busy: Route) {
        if (ladder.isEmpty()) moveToBluetooth()
        if (ladder.isEmpty() && session.busyRetry.again(monotonicMillis())) repeat(busy) else next(CodedException(FailureCode.BUSY))
    }

    private suspend fun handle(message: BeamOverMessage) {
        when (message) {
            is BeamOverMessage.NeedHotspot -> if (message.sessionId == sid && message.failed == route) {
                if (message.failed == Route.SENDER_HOTSPOT && message.unseen) networks.hotspot?.let { capabilities.missed(it.isDirect) }
                Log.d(TAG, "send $sid: $route did not work for the receiver (unseen=${message.unseen}, busy=${message.busy}), left: $ladder")
                answered()
                if (message.busy) return afterBusy(message.failed)
                routeFailed()
                next()
            }
            is BeamOverMessage.HotspotReady -> if (message.sessionId == sid && route == Route.RECEIVER_HOTSPOT) {
                OfferValidator.check(message)?.let { throw CodedException(it.failure) }
                answered()
                // Each hosts for the other, and neither can join. The receiver stops hosting for a repeated offer.
                if (networks.isPeerSending && networks.peerGoesFirst) return repeat(Route.RECEIVER_HOTSPOT)
                try {
                    stoppable { networks.holdRadio() }
                } catch (e: CodedException) {
                    if (e.code != FailureCode.BUSY || ladder.isEmpty()) throw e
                    Log.w(TAG, "send $sid: the radio is taken by another transfer, left: $ladder")
                    runCatching { link.send(BeamOverMessage.NeedHotspot(sid, Route.RECEIVER_HOTSPOT, busy = true)) }
                    return next(e)
                }
                deadline.set(monotonicMillis() + CONNECT_BUDGET_MS)
                card.update(TransferState(Phase.JOINING, Texts.get(R.string.state_joining_wifi_of, info.name)))
                try {
                    stoppable {
                        scan.holdScan()
                        val network = try {
                            networks.join(message.wifi)
                        } finally { scan.releaseScan() }
                        card.update(TransferState(Phase.CONNECTING, Texts.get(R.string.state_connecting_to, info.name)))
                        joined.complete(network.connect(message.wifi, message.endpoint, session.streamKeys, JOIN_CONNECT_MS))
                    }
                } catch (e: PeerFailure) {
                    throw e
                } catch (e: IOException) {
                    Log.w(TAG, "send $sid: could not join ${message.wifi.ssid}", e)
                    // Tell the receiver first, so it learns about its network and tears it down.
                    runCatching { link.send(BeamOverMessage.NeedHotspot(sid, Route.RECEIVER_HOTSPOT, unseen = e is UnavailableException)) }
                    // A dismissed dialog says no to this network only: other routes ask nothing.
                    if (e !is DeclinedException) routeFailed()
                    if (ladder.isEmpty()) throw e
                    next()
                }
            }
            is BeamOverMessage.ChannelReady -> if (message.sessionId == sid && route == Route.BLUETOOTH) {
                OfferValidator.check(message)?.let { throw CodedException(it.failure) }
                answered()
                card.update(TransferState(Phase.CONNECTING, Texts.get(R.string.state_connecting_bluetooth)))
                try {
                    val device = peer().device ?: throw IOException(Texts.get(R.string.error_device_unreachable))
                    stoppable { joined.complete(setUp { L2cap.connect(device, message.psm, session.streamKeys, L2CAP_CONNECT_MS) }) }
                } catch (e: PeerFailure) {
                    throw e
                } catch (e: IOException) {
                    // The next offer makes the receiver stop listening; nothing but time is lost.
                    Log.w(TAG, "send $sid: no L2CAP channel to psm ${message.psm}, left: $ladder", e)
                    routeFailed()
                    if (ladder.isEmpty()) throw e
                    next()
                }
            }
            is BeamOverMessage.Failure -> when {
                message.sessionId == sid -> throw PeerFailure(message)
                message.sessionId.isEmpty() -> {
                    if (isPeersTurn) return offerAfterPeer()
                    // A connect may still be on its way: joining a hotspot needs no Bluetooth.
                    Log.w(TAG, "send $sid: control link dropped while waiting (route=$route)")
                    if (!link.viaLan && route != null) card.update(TransferState(Phase.WAITING, Texts.get(R.string.state_bluetooth_dropped)))
                    val hosted = route == Route.SENDER_HOTSPOT || route == Route.RECEIVER_HOTSPOT
                    graceUntil = monotonicMillis() + if (hosted) HOTSPOT_GRACE_MS else LAN_GRACE_MS
                }
            }
            else -> Unit
        }
    }

    /** [reason]: why the last route is not to blame. */
    private suspend fun next(reason: IOException? = null) {
        offer(advance(reason), first = false)
        deadline.set(monotonicMillis() + CONNECT_BUDGET_MS)
    }

    private suspend fun advance(reason: IOException? = null): BeamOverMessage.Offer {
        networks.leave(route)
        var lastError = reason
        while (ladder.isNotEmpty() || moveToBluetooth()) {
            val next = ladder.removeFirstOrNull() ?: break
            routeBegunAt = SystemClock.elapsedRealtime()
            try {
                return offerFor(next).also { route = next }
            } catch (e: IOException) {
                Log.w(TAG, "send $sid: cannot set up $next", e)
                networks.leave(next)
                lastError = e
            }
        }
        route = null
        val deadEnd = Texts.text(RoutePlanner.deadEnd(plan.inputs), info.name)
        throw IOException(lastError?.let { Texts.message(it, deadEnd) } ?: deadEnd, lastError)
    }

    private suspend fun offerFor(next: Route): BeamOverMessage.Offer {
        when (next) {
            Route.SENDER_HOTSPOT -> networks.host(directForPeer, info.caps)
            Route.AWARE -> networks.startAware(sid, server.localPort)
            // A receiver that hosts needs its radio first, and may be waiting for ours to do so.
            Route.LAN, Route.RECEIVER_HOTSPOT, Route.BLUETOOTH -> networks.releaseRadio()
            // Apple to Apple only: never in an Android sender's ladder.
            Route.PEER_WIFI -> Unit
        }
        val addresses = when (next) {
            Route.LAN -> Ipv4.addressesOf(plan.inputs.selfNetworks)
            else -> (networks.hotspot?.addresses.orEmpty() + Net.localAddresses()).distinct()
        }
        return BeamOverMessage.Offer(
            sessionId = sid, key = session.key, files = files, route = next,
            // Aware announces the port itself; Bluetooth needs no address.
            endpoint = if (next == Route.AWARE || next == Route.BLUETOOTH) null else TcpEndpoint(addresses, server.localPort),
            wifi = when (next) {
                Route.SENDER_HOTSPOT -> networks.hotspot?.credentials
                Route.AWARE -> networks.aware?.credentials
                else -> null
            },
            resume = session.resumed,
        )
    }

    private suspend fun offer(offer: BeamOverMessage.Offer, first: Boolean) {
        Log.d(TAG, "send $sid: offering ${offer.route}, addresses=${offer.endpoint?.addresses} port=${server.localPort}")
        card.offering(link)
        session.link = link
        session.isReceiverOpen = true
        link.send(offer)
        // A device we already sent to mostly accepts by itself.
        routeTimed = !first || policy.contacts.value.find(info.id) != null
        when {
            // File bytes will share this Bluetooth connection.
            offer.route == Route.BLUETOOTH -> link.hurry()
            offer.wifi != null -> link.relax()
        }
        card.update(TransferState(Phase.WAITING, when (offer.route) {
            Route.LAN, Route.PEER_WIFI -> Texts.get(R.string.state_waiting_for, info.name)
            Route.SENDER_HOTSPOT -> Texts.get(if (first) R.string.state_waiting_for else R.string.state_waiting_for_join, info.name)
            Route.RECEIVER_HOTSPOT -> Texts.get(R.string.state_peer_opens_hotspot, info.name)
            Route.AWARE -> Texts.get(R.string.state_connecting_aware)
            Route.BLUETOOTH -> Texts.get(R.string.state_connecting_bluetooth)
        }))
    }

    private fun routeFailed() {
        route?.let { failed -> routes.update(info.id) { known, now -> known.failed(failed, now) } }
    }
}
