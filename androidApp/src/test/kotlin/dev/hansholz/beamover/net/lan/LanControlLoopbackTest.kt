package dev.hansholz.beamover.net.lan

import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.core.Contacts
import dev.hansholz.beamover.core.DeviceKind
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.core.FileMeta
import dev.hansholz.beamover.core.Ids
import dev.hansholz.beamover.core.KnownDevices
import dev.hansholz.beamover.core.LanAdvert
import dev.hansholz.beamover.core.LanControl
import dev.hansholz.beamover.core.OfferValidator
import dev.hansholz.beamover.core.PeerDirectory
import dev.hansholz.beamover.core.PeerInfo
import dev.hansholz.beamover.core.Platform
import dev.hansholz.beamover.core.Route
import dev.hansholz.beamover.core.TcpEndpoint
import dev.hansholz.beamover.crypto.Crypto
import dev.hansholz.beamover.crypto.DeviceId
import dev.hansholz.beamover.crypto.WantedPeer
import dev.hansholz.beamover.net.control.Channels
import dev.hansholz.beamover.net.control.ControlLink
import dev.hansholz.beamover.net.control.InboundLink
import dev.hansholz.beamover.net.control.await
import dev.hansholz.beamover.net.control.lanFirst
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class LanControlLoopbackTest {
    private class Device(name: String, platform: Platform, isKnown: Boolean = true) {
        private val keys = Crypto.provider.generateKeyPair()
        val info = PeerInfo(id = DeviceId.of(keys.publicKey), name = name, platform = platform, kind = DeviceKind.COMPUTER)
        val key = checkNotNull(PeerDirectory.keyOf(info.id))
        val channels = Channels(keys = { keys }, me = { info }, isKnown = { isKnown })
    }

    private val tablet = Device("Tablet", Platform.ANDROID)
    private val mac = Device("Mac", Platform.IOS)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val received = Channel<Pair<InboundLink, BeamOverMessage>>(Channel.UNLIMITED)

    @AfterTest fun stop() = scope.cancel()

    private val inUse = AtomicBoolean(false)

    private suspend fun serving(device: Device, limits: LanServer.Limits = LanServer.Limits(), block: suspend (port: Int) -> Unit) {
        val lan = Lan(null, "lo", InetAddress.getByName("127.0.0.1") as Inet4Address, 8)
        val server = checkNotNull(LanServer(scope, device.channels, { link, message -> received.trySend(link to message) }, onFailed = {}, isInUse = { inUse.get() }, limits).open(lan))
        server.use { withTimeout(20.seconds) { block(it.localPort) } }
    }

    private fun link(from: Device, to: Device, port: Int): LanClientLink {
        val advert = LanAdvert(to.info.id, to.key, to.info.name, to.info.platform, to.info.kind, listOf("127.0.0.1"), port, LanControl.VERSION)
        return LanClientLink(advert, from.channels.to(WantedPeer.of(to.key, to.info.id, null, KnownDevices(), Contacts())), SocketFactory.getDefault())
    }

    private fun offer(files: List<FileMeta>) = BeamOverMessage.Offer(Ids.session(), Ids.streamKey(), files, Route.LAN, TcpEndpoint(listOf("192.168.1.2"), 40_000))

    @Test fun offerAndAnswerWithTheSameCodeOnBothSides() = runBlocking {
        serving(mac) { port ->
            link(tablet, mac, port).use { link ->
                link.open()
                assertEquals(mac.info, link.peer)
                val offer = offer(listOf(FileMeta("a", 1)))
                link.send(offer)
                val (inbound, message) = received.receive()
                assertEquals(offer, message)
                assertEquals(tablet.info, inbound.peer)
                assertEquals(link.code, inbound.code)
                inbound.send(BeamOverMessage.Ack)
                link.await<BeamOverMessage.Ack>(5.seconds)
                assertFalse(inbound.isClosed)
            }
        }
    }

    @Test fun nothingReadableTravels() = runBlocking {
        val wire = ByteArrayOutputStream()
        serving(mac) { port ->
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { tap ->
                thread {
                    runCatching {
                        val (client, server) = tap.accept() to Socket("127.0.0.1", port)
                        val back = thread { runCatching { server.getInputStream().copyTo(client.getOutputStream()) } }
                        val buffer = ByteArray(4096)
                        while (true) {
                            val n = client.getInputStream().read(buffer)
                            if (n < 0) break
                            synchronized(wire) { wire.write(buffer, 0, n) }
                            server.getOutputStream().write(buffer, 0, n)
                        }
                        server.close()
                        back.join()
                    }
                }
                link(tablet, mac, tap.localPort).use { link ->
                    link.open()
                    link.send(offer(listOf(FileMeta("holiday.jpg", 1))))
                    received.receive()
                }
            }
        }
        val seen = synchronized(wire) { wire.toByteArray() }.toString(Charsets.ISO_8859_1)
        for (secret in listOf("holiday.jpg", tablet.info.name, tablet.info.id)) assertFalse(secret in seen, secret)
    }

    @Test fun anotherDeviceAtTheAddressFallsBackToBluetooth() = runBlocking {
        val other = Device("Other Mac", Platform.IOS)
        serving(other) { port ->
            val link = link(tablet, mac, port)
            assertEquals(FailureCode.WRONG_DEVICE, assertFailsWith<CodedException> { link.open() }.code)
            link.close()
            suspend fun overLan(): ControlLink = link(tablet, mac, port).also { it.open() }
            assertEquals<Any>("bluetooth", lanFirst(::overLan) { "bluetooth" })
            // Nothing else worked: then this is the reason worth telling.
            val unreachable: suspend () -> ControlLink = { throw IOException("out of range") }
            assertEquals(FailureCode.WRONG_DEVICE, assertFailsWith<CodedException> { lanFirst(::overLan, unreachable) }.code)
            assertEquals(FailureCode.WRONG_DEVICE, assertFailsWith<CodedException> { lanFirst(::overLan, null) }.code)
        }
        assertEquals(null, received.tryReceive().getOrNull())
    }

    @Test fun nothingListeningFailsQuicklyAndLeavesItToBluetooth() = runBlocking {
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val tries = AtomicInteger()
        val used = withTimeout(3.seconds) {
            lanFirst<Any>({ tries.incrementAndGet(); link(tablet, mac, port).also { it.open() } }) { "bluetooth" }
        }
        assertEquals("bluetooth", used)
        assertEquals(1, tries.get())
    }

    @Test fun theLargestOfferPasses() = runBlocking {
        val files = List(OfferValidator.MAX_FILES) { FileMeta("Summer in the mountains with everybody ${it.toString().padStart(80, '-')}.jpg", 4_000_000L + it, "image/jpeg") }
        serving(mac) { port ->
            link(tablet, mac, port).use { link ->
                link.open()
                val offer = offer(files)
                link.send(offer)
                val (_, message) = received.receive()
                assertEquals(offer, message)
                assertEquals(null, OfferValidator.check(message as BeamOverMessage.Offer))
            }
        }
    }

    @Test fun twoDevicesAtOnceKeepApart() = runBlocking {
        val phone = Device("Phone", Platform.ANDROID)
        serving(mac) { port ->
            val links = listOf(tablet, phone).map { from -> scope.async { link(from, mac, port).also { it.open() } } }.awaitAll()
            assertNotEquals(links[0].code, links[1].code)
            links.map { link -> scope.async { repeat(50) { link.send(BeamOverMessage.Text("$it from ${link.code}")) } } }.awaitAll()
            val texts = List(100) { received.receive() }.groupBy({ (link, _) -> link.peer.id }) { (_, message) -> (message as BeamOverMessage.Text).plain }
            assertEquals(List(50) { "$it from ${links[0].code}" }, texts[tablet.info.id])
            assertEquals(List(50) { "$it from ${links[1].code}" }, texts[phone.info.id])
            links.forEach { it.close() }
        }
    }

    @Test fun strangersThatSayNothingOrRubbishDoNotStopTheServer() = runBlocking {
        serving(mac) { port ->
            val silent = Socket("127.0.0.1", port)
            val rubbish = Socket("127.0.0.1", port).apply { getOutputStream().write("GET / HTTP/1.1\r\n\r\n".encodeToByteArray()) }
            assertEquals(-1, runCatching { rubbish.getInputStream().read() }.getOrDefault(-1), "closed without a word")
            link(tablet, mac, port).use { it.open() }
            silent.close()
            rubbish.close()
        }
    }

    private fun Socket.isEnded(withinMs: Int): Boolean {
        soTimeout = withinMs
        return try { getInputStream().read() < 0 } catch (_: SocketTimeoutException) { false } catch (_: IOException) { true }
    }

    @Test fun silentConnectionsEndAtTheDeadlineEvenIfTheyTakeAllPlaces() = runBlocking {
        serving(mac, LanServer.Limits(perAddress = 8, handshakeMs = 500)) { port ->
            val silent = List(8) { Socket("127.0.0.1", port) }
            assertTrue(silent.all { it.isEnded(3_000) })
        }
    }

    @Test fun strangersMakeRoomForSomebodyNew() = runBlocking {
        val shy = Device("Mac", Platform.IOS, isKnown = false)
        serving(shy, LanServer.Limits(perAddress = 9)) { port ->
            val stranger = link(tablet, shy, port).also { it.open() }
            val silent = List(7) { Socket("127.0.0.1", port) }
            link(tablet, shy, port).use { it.open() }
            assertEquals("", assertIs<BeamOverMessage.Failure>(stranger.incoming.receive()).sessionId, "the oldest one goes")
            assertFalse(silent.last().isEnded(100))
            silent.forEach { it.close() }
        }
    }

    @Test fun anOpenOfferKeepsItsPlace() = runBlocking {
        val shy = Device("Mac", Platform.IOS, isKnown = false)
        inUse.set(true)
        serving(shy, LanServer.Limits(perAddress = 2)) { port ->
            val links = List(2) { link(tablet, shy, port).also { it.open() } }
            assertTrue(Socket("127.0.0.1", port).isEnded(3_000))
            assertTrue(links.all { it.incoming.isEmpty })
            links.forEach { it.close() }
        }
    }

    @Test fun anIdleConnectionIsClosedUnlessAnOfferIsOpen() = runBlocking {
        serving(mac, LanServer.Limits(idleMs = 400)) { port ->
            inUse.set(true)
            link(tablet, mac, port).use { link ->
                link.open()
                delay(1_200)
                assertTrue(link.incoming.isEmpty)
                inUse.set(false)
                assertEquals("", assertIs<BeamOverMessage.Failure>(withTimeout(3.seconds) { link.incoming.receive() }).sessionId)
            }
        }
    }
}
