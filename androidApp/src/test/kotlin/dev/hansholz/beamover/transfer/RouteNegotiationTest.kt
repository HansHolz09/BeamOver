package dev.hansholz.beamover.transfer

import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.ble.NearbyPeer
import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.core.BleLink
import dev.hansholz.beamover.core.BusyRetry
import dev.hansholz.beamover.core.Caps
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.core.FileMeta
import dev.hansholz.beamover.core.PeerInfo
import dev.hansholz.beamover.core.Platform
import dev.hansholz.beamover.core.Route
import dev.hansholz.beamover.core.RouteInputs
import dev.hansholz.beamover.core.TcpEndpoint
import dev.hansholz.beamover.core.WifiCredentials
import dev.hansholz.beamover.failureOf
import dev.hansholz.beamover.identity.MemoryPrefs
import dev.hansholz.beamover.identity.ReceivePolicy
import dev.hansholz.beamover.net.Capabilities
import dev.hansholz.beamover.net.RouteStore
import dev.hansholz.beamover.net.control.ControlLink
import dev.hansholz.beamover.net.monotonicMillis
import dev.hansholz.beamover.net.stream.Tcp
import dev.hansholz.beamover.net.wifi.Hotspot
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class RouteNegotiationTest {
    private val receiver = PeerInfo(id = "cc", name = "Tablet", platform = Platform.ANDROID, networks = listOf("192.168.1.7/24"), caps = Caps(l2cap = true))

    private inner class Link(override val viaLan: Boolean, override val code: String) : ControlLink {
        override val incoming = Channel<BeamOverMessage>(Channel.UNLIMITED)
        override val peer = receiver
        override val quality: BleLink? = null
        val sent = Channel<BeamOverMessage>(Channel.UNLIMITED)
        @Volatile var isClosed = false
        override suspend fun open() = Unit
        override suspend fun send(message: BeamOverMessage) { sent.send(message) }
        override fun close() { isClosed = true }

        suspend fun offer(): BeamOverMessage.Offer = assertIs(sent.receive())
    }

    private val app = FakeApp()
    private val capabilities = Capabilities(app)
    private val routes = RouteStore(app)
    private val radio = RadioLock(ownId = { "bb" })
    private val session = SendSession()
    private val policy = ReceivePolicy(MemoryPrefs()) { 1_800_000_000_000L }
    private val hotspotsUp = AtomicInteger()
    private val hotspotsStarted = AtomicInteger()
    private val files = listOf(FileMeta("film.mov", 5_000_000))

    private fun networks(scope: CoroutineScope) = SendNetworks(app, scope, capabilities, radio, startHotspot = { _, _ ->
        val number = hotspotsStarted.incrementAndGet()
        hotspotsUp.incrementAndGet()
        Hotspot({ hotspotsUp.decrementAndGet() }, WifiCredentials("DIRECT-$number", "password"), listOf("192.168.49.1"), upAt = -10_000, isDirect = false)
    }) {}

    private fun plan(vararg ladder: Route) = SendPlan(
        RouteInputs(
            Platform.ANDROID, Platform.ANDROID, listOf("192.168.1.5/24"), receiver.networks, Caps(l2cap = true), receiver.caps, files.sumOf { it.size },
        ),
        ladder.toList(),
    )

    /** [block] plays the receiver, until it has seen enough. */
    private fun negotiating(
        first: Link, over: Link = first, planFor: (ControlLink, Boolean) -> SendPlan, openBluetooth: suspend () -> ControlLink = { over },
        block: suspend CoroutineScope.() -> Unit,
    ) = runBlocking {
        withTimeout(20_000.milliseconds) {
            Tcp.listen().use { server ->
                val networks = networks(this)
                val negotiation = RouteNegotiation(
                    policy, capabilities, routes, NoScan, { NearbyPeer("cc", "Tablet", Platform.ANDROID, device = null) },
                    session, SendCard(policy) {}, server, networks, first, files, planFor, openBluetooth,
                )
                try {
                    coroutineScope {
                        val connecting = async { runCatching { negotiation.connect() } }
                        block()
                        connecting.cancelAndJoin()
                    }
                } finally {
                    negotiation.close()
                    networks.close()
                }
            }
        }
        assertEquals(0, hotspotsUp.get())
        assertFalse(radio.busy.value)
    }

    private fun missed(offer: BeamOverMessage.Offer, busy: Boolean = false) = BeamOverMessage.NeedHotspot(offer.sessionId, offer.route, busy = busy)
    private fun fails(route: Route) = routes["cc"][route].fails

    @Test fun ifTheLanDoesNotWorkBluetoothCarriesTheOtherRoutes() {
        val lan = Link(viaLan = true, "111111")
        val bluetooth = Link(viaLan = false, "222222")
        val plans = mutableListOf<Boolean>()
        negotiating(lan, bluetooth, { _, lanFailed -> plans += lanFailed; if (lanFailed) plan(Route.SENDER_HOTSPOT, Route.BLUETOOTH) else plan(Route.LAN) }) {
            val first = lan.offer()
            assertEquals(Route.LAN, first.route)
            lan.incoming.send(missed(first))
            val second = bluetooth.offer()
            assertEquals(Route.SENDER_HOTSPOT, second.route)
            assertEquals(first.sessionId to first.key, second.sessionId to second.key)
            assertEquals(listOf(false, true), plans)
            assertFalse(lan.isClosed, "the receiver would take it for our end")
            // From here on the new link is listened to.
            bluetooth.incoming.send(missed(second))
            assertEquals(Route.BLUETOOTH, bluetooth.offer().route)
        }
        assertTrue(lan.isClosed)
        assertEquals(1, fails(Route.LAN))
        assertEquals(FailureCode.CANCELLED_BY_SENDER.wire, assertIs<BeamOverMessage.Failure>(bluetooth.sent.tryReceive().getOrNull()).code)
        assertFalse(session.isReceiverOpen)
    }

    @Test fun aBusyReceiverIsNotTheRoutesFault() {
        val link = Link(viaLan = false, "111111")
        negotiating(link, planFor = { _, _ -> plan(Route.SENDER_HOTSPOT, Route.BLUETOOTH) }) {
            link.incoming.send(missed(link.offer(), busy = true))
            assertEquals(Route.BLUETOOTH, link.offer().route)
            // Bluetooth needs no radio lock, so others can have it.
            assertFalse(radio.busy.value)
        }
        assertEquals(0, fails(Route.SENDER_HOTSPOT))
    }

    @Test fun withoutAnotherRouteABusyReceiverIsAskedAgainForAWhile() {
        val link = Link(viaLan = false, "111111")
        negotiating(link, planFor = { _, _ -> plan(Route.SENDER_HOTSPOT) }) {
            val first = link.offer()
            link.incoming.send(missed(first, busy = true))
            val second = link.offer()
            assertEquals(Triple(first.sessionId, first.key, first.route), Triple(second.sessionId, second.key, second.route))
        }
        assertEquals(0, fails(Route.SENDER_HOTSPOT))
    }

    @Test fun ifNothingIsLeftTheUserHearsThatItWasBusy() {
        val link = Link(viaLan = false, "111111")
        session.busyRetry.again(monotonicMillis() - BusyRetry.LIMIT_MILLIS)
        negotiating(link, planFor = { _, _ -> plan(Route.SENDER_HOTSPOT) }) {
            link.incoming.send(missed(link.offer(), busy = true))
            assertEquals(CodedException(FailureCode.BUSY).message, assertIs<BeamOverMessage.Failure>(link.sent.receive()).reason)
        }
    }

    @Test fun aLinkLostWhileTheReceiversFilesComeIsReplacedAfterThem() {
        val link = Link(viaLan = false, "111111")
        val next = Link(viaLan = false, "222222")
        negotiating(link, next, planFor = { _, _ -> plan(Route.RECEIVER_HOTSPOT) }) {
            val first = link.offer()
            radio.lock(RadioUser(isSend = false, "cc")) {}
            link.incoming.send(BeamOverMessage.Failure("", "gone"))
            delay(500.milliseconds)
            assertTrue(next.sent.isEmpty)
            radio.unlock()
            val second = next.offer()
            assertEquals(Triple(first.sessionId, first.key, Route.RECEIVER_HOTSPOT), Triple(second.sessionId, second.key, second.route))
            assertTrue(link.isClosed)
        }
    }

    private fun ready(offer: BeamOverMessage.Offer) =
        BeamOverMessage.HotspotReady(offer.sessionId, WifiCredentials("DIRECT-x", "password"), TcpEndpoint(listOf("192.168.49.1"), 40_000))

    @Test fun aCancelIsHeardWhileWeWaitForTheRadio() {
        val link = Link(viaLan = false, "111111")
        val other = RadioUser(isSend = false, "dd")
        radio.tryLock(other)
        try {
            negotiating(link, planFor = { _, _ -> plan(Route.RECEIVER_HOTSPOT, Route.BLUETOOTH) }) {
                val offer = link.offer()
                link.incoming.send(ready(offer))
                delay(200.milliseconds)
                // A drop alone changes nothing yet.
                link.incoming.send(BeamOverMessage.Failure("", "gone"))
                link.incoming.send(failureOf(offer.sessionId, FailureCode.CANCELLED_BY_RECEIVER))
                withTimeout(2_000.milliseconds) { while (session.isReceiverOpen) delay(10.milliseconds) }
                radio.unlock()
            }
        } finally { if (radio.busy.value) radio.unlock() }
        assertTrue(link.sent.isEmpty, "the receiver knows")
        assertEquals(0, fails(Route.RECEIVER_HOTSPOT))
    }

    @Test fun aNetworkThatCannotBeJoinedLeadsToTheNextRoute() {
        val link = Link(viaLan = false, "111111")
        negotiating(link, planFor = { _, _ -> plan(Route.RECEIVER_HOTSPOT, Route.BLUETOOTH) }) {
            // There is no Wi-Fi here.
            link.incoming.send(ready(link.offer()))
            assertEquals(Route.RECEIVER_HOTSPOT, assertIs<BeamOverMessage.NeedHotspot>(link.sent.receive()).failed)
            assertEquals(Route.BLUETOOTH, link.offer().route)
            assertFalse(radio.busy.value)
        }
        assertEquals(1, fails(Route.RECEIVER_HOTSPOT))
    }

    @Test fun aCancelIsHeardWhileBluetoothConnects() {
        val lan = Link(viaLan = true, "111111")
        val connecting = CompletableDeferred<Unit>()
        negotiating(lan, planFor = { _, _ -> plan(Route.LAN) }, openBluetooth = { connecting.complete(Unit); awaitCancellation() }) {
            val offer = lan.offer()
            lan.incoming.send(missed(offer))
            connecting.await()
            lan.incoming.send(failureOf(offer.sessionId, FailureCode.CANCELLED_BY_RECEIVER))
            withTimeout(2_000.milliseconds) { while (session.isReceiverOpen) delay(10.milliseconds) }
        }
    }

    @Test fun aHotspotThatIsReadyJustAsItIsDroppedIsClosed() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val starting = CompletableDeferred<Unit>()
        val networks = SendNetworks(app, scope, capabilities, radio, startHotspot = { _, _ ->
            hotspotsUp.incrementAndGet()
            starting.complete(Unit)
            // Past the last point where a cancel is noticed.
            Thread.sleep(200)
            Hotspot({ hotspotsUp.decrementAndGet() }, WifiCredentials("DIRECT-1", "password"), listOf("192.168.49.1"), upAt = 0, isDirect = false)
        }) {}
        networks.startEarly(direct = false)
        starting.await()
        networks.close()
        withTimeout(5_000.milliseconds) { while (radio.busy.value) delay(10.milliseconds) }
        assertEquals(0, hotspotsUp.get())
        scope.cancel()
    }

    @Test fun ourSendGivesWayToTheReceiversAndOffersAgain() {
        val link = Link(viaLan = false, "111111")
        negotiating(link, planFor = { _, _ -> plan(Route.SENDER_HOTSPOT, Route.BLUETOOTH) }) {
            val first = link.offer()
            assertEquals(1, hotspotsUp.get())
            radio.lock(RadioUser(isSend = false, "cc"), isUrgent = true) {}
            assertEquals(0, hotspotsUp.get())
            // An answer to the offer that is off the table changes nothing.
            link.incoming.send(missed(first))
            delay(500.milliseconds)
            assertTrue(link.sent.isEmpty)
            radio.unlock()
            val second = link.offer()
            assertEquals(Route.SENDER_HOTSPOT, second.route)
            assertEquals(first.sessionId to first.key, second.sessionId to second.key)
            assertNotSame(first.wifi, second.wifi)
            assertEquals(1, hotspotsUp.get())
        }
        assertEquals(0, fails(Route.SENDER_HOTSPOT))
    }

    @Test fun aLinkThatIsLostMeanwhileIsReplaced() {
        val link = Link(viaLan = false, "111111")
        val next = Link(viaLan = false, "222222")
        negotiating(link, next, planFor = { _, _ -> plan(Route.SENDER_HOTSPOT) }) {
            link.offer()
            radio.lock(RadioUser(isSend = false, "cc"), isUrgent = true) {}
            link.incoming.send(BeamOverMessage.Failure("", "gone"))
            delay(300.milliseconds)
            radio.unlock()
            assertEquals(Route.SENDER_HOTSPOT, next.offer().route)
            assertTrue(link.isClosed)
        }
    }

    @Test fun whoHostsForEachOtherIsSortedOut() {
        val link = Link(viaLan = false, "111111")
        negotiating(link, planFor = { _, _ -> plan(Route.RECEIVER_HOTSPOT) }) {
            val offer = link.offer()
            assertFalse(radio.busy.value)
            // We host for the receiver's own send, as it does for ours.
            radio.lock(RadioUser(isSend = false, "cc")) {}
            link.incoming.send(BeamOverMessage.HotspotReady(offer.sessionId, WifiCredentials("DIRECT-x", "password"), TcpEndpoint(listOf("192.168.49.1"), 40_000)))
            assertEquals(Route.RECEIVER_HOTSPOT, link.offer().route)
            radio.unlock()
        }
        assertEquals(0, fails(Route.RECEIVER_HOTSPOT))
    }

    private fun receiving(receive: suspend CoroutineScope.(RouteReceiver, BeamOverMessage.Offer) -> Unit) = runBlocking {
        val byRoute = RouteReceiver(app, capabilities, routes, NoScan, radio, ownCaps = { Caps(l2cap = true) })
        receive(byRoute, BeamOverMessage.Offer(
            "s1", session.key, listOf(FileMeta("a.jpg", 3_000_000)), Route.SENDER_HOTSPOT,
            TcpEndpoint(listOf("192.168.49.1"), 40_000), WifiCredentials("DIRECT-x", "password"),
        ))
    }

    private suspend fun RouteReceiver.take(link: Inbound, offer: BeamOverMessage.Offer) = receive(link, offer, {}, {}) { _, _ -> error("no files") }

    @Test fun aReceiverWithABusyRadioAsksForBluetooth() {
        val link = Inbound(receiver)
        receiving { byRoute, offer ->
            radio.tryLock(RadioUser(isSend = false, "dd"))
            assertEquals(Received.NOTHING_YET, withTimeout(10_000.milliseconds) { byRoute.take(link, offer) })
            val need = assertIs<BeamOverMessage.NeedHotspot>(link.sent.receive())
            assertTrue(need.busy)
            assertEquals(Route.SENDER_HOTSPOT, need.failed)
        }
    }

    @Test fun anOfferOurOwnFilesOvertookIsWaitedForAnew() {
        val link = Inbound(receiver)
        receiving { byRoute, offer ->
            val sending = RadioUser(isSend = true, "cc")
            radio.tryLock(sending)
            val taking = async { byRoute.take(link, offer) }
            // It wants the sender's network, and our send is the one with the smaller id.
            withTimeout(5_000.milliseconds) { radio.givesWay("cc").first { it } }
            sending.isConnected = true
            radio.unlock()
            assertEquals(Received.OVERTAKEN, taking.await())
            assertTrue(link.sent.isEmpty)
            assertFalse(radio.busy.value)
        }
    }

    @Test fun aHostWhoseSenderLostItsLinkMeanwhileWaitsForANewOffer() {
        val link = Inbound(receiver)
        receiving { byRoute, offer ->
            val sending = RadioUser(isSend = true, "cc")
            radio.tryLock(sending)
            val taking = async { byRoute.take(link, offer.copy(route = Route.RECEIVER_HOTSPOT, wifi = null)) }
            delay(300.milliseconds)
            sending.isConnected = true
            link.isClosed = true
            radio.unlock()
            assertEquals(Received.OVERTAKEN, withTimeout(5_000.milliseconds) { taking.await() })
        }
    }

    @Test fun withoutAHotspotAnIPhoneIsAskedForBluetooth() {
        val link = Inbound(receiver.copy(platform = Platform.IOS))
        receiving { byRoute, offer ->
            assertEquals(Received.NOTHING_YET, withTimeout(10_000.milliseconds) { byRoute.take(link, offer.copy(route = Route.RECEIVER_HOTSPOT, wifi = null)) })
            val need = assertIs<BeamOverMessage.NeedHotspot>(link.sent.receive())
            assertEquals(Route.RECEIVER_HOTSPOT to false, need.failed to need.busy)
        }
    }
}
