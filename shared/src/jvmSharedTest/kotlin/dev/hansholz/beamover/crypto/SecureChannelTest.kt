package dev.hansholz.beamover.crypto

import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.core.BeamOverProtocol
import dev.hansholz.beamover.core.Caps
import dev.hansholz.beamover.core.Contacts
import dev.hansholz.beamover.core.FileMeta
import dev.hansholz.beamover.core.Frames
import dev.hansholz.beamover.core.KnownDevices
import dev.hansholz.beamover.core.PeerDirectory
import dev.hansholz.beamover.core.PeerInfo
import dev.hansholz.beamover.core.Platform
import dev.hansholz.beamover.core.Route
import kotlin.random.Random
import kotlin.test.*

internal class TestDevice(name: String, val keys: KeyPair = JcaCrypto.generateKeyPair()) {
    val info = PeerInfo(id = DeviceId.of(keys.publicKey), name = name, platform = Platform.IOS, networks = listOf("192.168.1.2/24"), caps = Caps(l2cap = true))
    fun wanted() = WantedPeer.of(PeerDirectory.keyOf(info.id), null, info.id, KnownDevices(), Contacts())
    fun connect(to: TestDevice) = SecureChannel.initiator(keys, info, to.wanted())
    fun listen() = SecureChannel.responder(keys, info)
}

class SecureChannelTest {
    private val anna = TestDevice("Anna")
    private val ben = TestDevice("Ben")

    private class Link(val initiator: SecureChannel, val responder: SecureChannel, val atInitiator: SecureResult.Established, val atResponder: SecureResult.Established)

    private fun SecureChannel.reply(frame: ByteArray) = assertIs<SecureResult.Reply>(receive(frame)).frame

    private fun link(): Link {
        val initiator = anna.connect(ben)
        val responder = ben.listen()
        val atInitiator = assertIs<SecureResult.Established>(initiator.receive(responder.reply(initiator.start()!!)))
        val atResponder = assertIs<SecureResult.Established>(responder.receive(atInitiator.reply!!))
        return Link(initiator, responder, atInitiator, atResponder)
    }

    private fun assertDead(channel: SecureChannel, what: String) {
        assertFalse(channel.established, what)
        assertIs<SecureResult.Failed>(channel.receive(ByteArray(100)), what)
        assertFailsWith<IllegalStateException>(what) { channel.seal(BeamOverMessage.Ack) }
    }

    @Test fun matchesTheFixedVector() {
        val v = CryptoVectors.Handshake
        fun pair(private: String, public: String) = KeyPair(hex(private), hex(public))
        val initiatorInfo = BeamOverProtocol.decodePeer(v.INITIATOR_INFO.encodeToByteArray())!!
        val responderInfo = BeamOverProtocol.decodePeer(v.RESPONDER_INFO.encodeToByteArray())!!
        val initiator = SecureChannel.initiator(
            pair(v.INITIATOR_STATIC, v.INITIATOR_STATIC_PUBLIC), initiatorInfo, WantedPeer.of(null, null, responderInfo.id, KnownDevices(), Contacts()),
            ScriptedCrypto(listOf(pair(v.INITIATOR_EPHEMERAL, v.INITIATOR_EPHEMERAL_PUBLIC)), listOf(hex(v.INITIATOR_NONCE))),
        )
        val responder = SecureChannel.responder(
            pair(v.RESPONDER_STATIC, v.RESPONDER_STATIC_PUBLIC), responderInfo,
            ScriptedCrypto(listOf(pair(v.RESPONDER_EPHEMERAL, v.RESPONDER_EPHEMERAL_PUBLIC)), listOf(hex(v.RESPONDER_NONCE))),
        )
        val first = initiator.start()!!
        assertEquals(v.MESSAGE_1, Hex.lower(first))
        val second = responder.reply(first)
        assertEquals(v.MESSAGE_2, Hex.lower(second))
        val atInitiator = assertIs<SecureResult.Established>(initiator.receive(second))
        assertEquals(v.MESSAGE_3, Hex.lower(atInitiator.reply!!))
        val atResponder = assertIs<SecureResult.Established>(responder.receive(atInitiator.reply))
        assertEquals(v.CODE, atInitiator.code)
        assertEquals(v.CODE, atResponder.code)
        assertEquals(responderInfo, atInitiator.peer)
        assertEquals(initiatorInfo, atResponder.peer)
        assertEquals(v.INITIATOR_ACK, Hex.lower(initiator.seal(BeamOverMessage.Ack)))
        assertEquals(v.RESPONDER_ACK, Hex.lower(responder.seal(BeamOverMessage.Ack)))
    }

    @Test fun bothSidesKnowEachOtherAndShowTheSameCode() {
        repeat(20) {
            val link = link()
            assertEquals(ben.info, link.atInitiator.peer)
            assertEquals(anna.info, link.atResponder.peer)
            assertNull(link.atResponder.reply)
            assertEquals(link.atInitiator.code, link.atResponder.code)
            assertTrue(Regex("[0-9]{6}").matches(link.atInitiator.code), link.atInitiator.code)
        }
    }

    @Test fun messagesTravelBothWays() {
        val link = link()
        repeat(3) { i ->
            val text = BeamOverMessage.Text("Hallo $i", "<b>Hallo $i</b>")
            assertEquals(text, assertIs<SecureResult.Message>(link.responder.receive(link.initiator.seal(text))).message)
            assertEquals(BeamOverMessage.Ack, assertIs<SecureResult.Message>(link.initiator.receive(link.responder.seal(BeamOverMessage.Ack))).message)
        }
    }

    @Test fun bigMessagesTakeSeveralSegments() {
        val link = link()
        val random = Random(1)
        fun noise(length: Int) = buildString { repeat(length) { append(' ' + random.nextInt(1, 90)) } }
        for (length in listOf(10_000, 65_000, 66_000, 200_000, 1_000_000)) {
            val text = BeamOverMessage.Text(noise(length))
            val frame = link.initiator.seal(text)
            assertTrue(frame.size <= SecureChannel.MAX_FRAME)
            assertEquals(text, assertIs<SecureResult.Message>(link.responder.receive(frame)).message, "$length")
        }
        val offer = BeamOverMessage.Offer("5e55", "0f".repeat(32), List(5_000) { FileMeta(noise(200), it.toLong()) }, Route.BLUETOOTH)
        assertEquals(offer, assertIs<SecureResult.Message>(link.responder.receive(link.initiator.seal(offer))).message)
        assertFailsWith<IllegalArgumentException> { link.initiator.seal(BeamOverMessage.Text(noise(3_000_000))) }
        assertIs<SecureResult.Message>(link.responder.receive(link.initiator.seal(BeamOverMessage.Ack)), "a refused message costs nothing")
    }

    @Test fun nothingIsSealedBeforeTheHandshakeIsThrough() {
        val initiator = anna.connect(ben)
        val responder = ben.listen()
        assertNull(responder.start())
        for (channel in listOf(initiator, responder)) assertFailsWith<IllegalStateException> { channel.seal(BeamOverMessage.Ack) }
        assertEquals(SecureChannel.MAX_HANDSHAKE_FRAME, initiator.maxFrame)
        val second = responder.reply(initiator.start()!!)
        assertFailsWith<IllegalStateException> { responder.seal(BeamOverMessage.Ack) }
        assertEquals(SecureChannel.MAX_HANDSHAKE_FRAME, responder.maxFrame)
        assertIs<SecureResult.Established>(initiator.receive(second))
        assertEquals(SecureChannel.MAX_FRAME, initiator.maxFrame)
    }

    /** A changed first message may still get an answer, but never a channel. */
    @Test fun everyByteOfTheHandshakeCounts() {
        val first = link().let { 97 }
        for (i in 0 until first) {
            val initiator = anna.connect(ben)
            val responder = ben.listen()
            when (val result = responder.receive(initiator.start()!!.flipped(i, i % 8))) {
                is SecureResult.Reply -> assertIs<SecureResult.Failed>(initiator.receive(result.frame), "message 1, byte $i")
                else -> assertIs<SecureResult.Failed>(result, "message 1, byte $i")
            }
            assertFalse(initiator.established || responder.established)
        }
        val secondSize = ben.listen().reply(anna.connect(ben).start()!!).size
        for (i in 0 until secondSize) {
            val initiator = anna.connect(ben)
            val second = ben.listen().reply(initiator.start()!!)
            assertIs<SecureResult.Failed>(initiator.receive(second.flipped(i, i % 8)), "message 2, byte $i")
            assertDead(initiator, "message 2, byte $i")
        }
        val thirdSize = link().atInitiator.reply!!.size
        for (i in 0 until thirdSize) {
            val initiator = anna.connect(ben)
            val responder = ben.listen()
            val third = assertIs<SecureResult.Established>(initiator.receive(responder.reply(initiator.start()!!))).reply!!
            assertIs<SecureResult.Failed>(responder.receive(third.flipped(i, i % 8)), "message 3, byte $i")
            assertDead(responder, "message 3, byte $i")
        }
    }

    @Test fun wrongSizesEndTheHandshake() {
        fun sizes(frame: ByteArray) = listOf(0, 1, 64, 65, 96, frame.size - 1, frame.size + 1, 4096, 4097, 100_000).filter { it != frame.size }
        for (size in sizes(anna.connect(ben).start()!!)) {
            val responder = ben.listen()
            assertIs<SecureResult.Failed>(responder.receive(anna.connect(ben).start()!!.copyOf(size)), "message 1, $size")
            assertDead(responder, "message 1, $size")
        }
        for (size in sizes(ben.listen().reply(anna.connect(ben).start()!!))) {
            val initiator = anna.connect(ben)
            val second = ben.listen().reply(initiator.start()!!)
            assertIs<SecureResult.Failed>(initiator.receive(second.copyOf(size)), "message 2, $size")
        }
        for (size in sizes(link().atInitiator.reply!!)) {
            val initiator = anna.connect(ben)
            val responder = ben.listen()
            val third = assertIs<SecureResult.Established>(initiator.receive(responder.reply(initiator.start()!!))).reply!!
            assertIs<SecureResult.Failed>(responder.receive(third.copyOf(size)), "message 3, $size")
        }
    }

    @Test fun messagesOutOfTurnEndTheHandshake() {
        val initiator = anna.connect(ben)
        assertIs<SecureResult.Failed>(initiator.receive(ByteArray(97)), "nothing was sent yet")
        val first = anna.connect(ben).start()!!
        // The first message again instead of the third, and the own message reflected.
        val responder = ben.listen()
        val second = responder.reply(first)
        assertIs<SecureResult.Failed>(responder.receive(first))
        assertIs<SecureResult.Failed>(anna.connect(ben).also { it.start() }.receive(first))
        assertIs<SecureResult.Failed>(ben.listen().receive(second))
        // An answer to another handshake, and a third message of another one.
        assertIs<SecureResult.Failed>(anna.connect(ben).also { it.start() }.receive(second))
        val recorded = link().atInitiator.reply!!
        val next = ben.listen().also { it.reply(first) }
        assertIs<SecureResult.Failed>(next.receive(recorded))
        // The second message twice.
        val twice = anna.connect(ben)
        val answer = ben.listen().reply(twice.start()!!)
        assertIs<SecureResult.Established>(twice.receive(answer))
        assertIs<SecureResult.Failed>(twice.receive(answer))
    }

    @Test fun badPointsEndTheHandshake() {
        for ((what, point) in badPoints(JcaCrypto.generateKeyPair().publicKey)) {
            val responder = ben.listen()
            assertIs<SecureResult.Failed>(responder.receive(point + ByteArray(32)), what)
            assertDead(responder, what)
            val initiator = anna.connect(ben)
            val second = ben.listen().reply(initiator.start()!!)
            assertIs<SecureResult.Failed>(initiator.receive(point + second.copyOfRange(65, second.size)), what)
            assertDead(initiator, what)
        }
        assertIs<SecureResult.Failed>(ben.listen().receive(ByteArray(97)))
        assertIs<SecureResult.Failed>(anna.connect(ben).also { it.start() }.receive(ByteArray(300)))
    }

    /** Plays one side by hand, so that it can lie inside a valid handshake. */
    private class RawPeer(val device: TestDevice, val initiator: Boolean, val nonce: ByteArray = ByteArray(32) { 7 }) {
        val noise = NoiseXX(JcaCrypto, SecureChannel.PROTOCOL, SecureChannel.PROLOGUE.encodeToByteArray(), initiator, device.keys, KeyPair.PUBLIC_SIZE)
        fun payload(info: PeerInfo = device.info) = nonce + BeamOverProtocol.encodePeer(info)

        /** The third message with [payload], after a proper start with [commitment]. */
        fun third(responder: SecureChannel, commitment: ByteArray = Sha256.hash(nonce), payload: ByteArray = payload()): ByteArray {
            val second = assertIs<SecureResult.Reply>(responder.receive(noise.write(commitment)!!)).frame
            assertNotNull(noise.read(second))
            return noise.write(payload)!!
        }

        fun second(first: ByteArray, payload: ByteArray = payload()): ByteArray {
            assertNotNull(noise.read(first))
            return noise.write(payload)!!
        }
    }

    @Test fun theNonceMustFitItsCommitment() {
        val honest = RawPeer(anna, true)
        val listening = ben.listen()
        assertIs<SecureResult.Established>(listening.receive(honest.third(listening)))
        for (commitment in listOf(ByteArray(32), Sha256.hash(ByteArray(32) { 8 }), ByteArray(32) { 7 })) {
            val responder = ben.listen()
            assertIs<SecureResult.Failed>(responder.receive(RawPeer(anna, true).third(responder, commitment)))
            assertDead(responder, "wrong commitment")
        }
    }

    @Test fun theIdMustFitTheKey() {
        val claim = anna.info.copy(id = TestDevice("Eve").info.id)
        for (id in listOf(claim.id, "", anna.info.id.uppercase(), anna.info.id.take(8), anna.info.id.dropLast(1) + "x")) {
            val responder = ben.listen()
            val raw = RawPeer(anna, true)
            assertIs<SecureResult.Failed>(responder.receive(raw.third(responder, payload = raw.payload(anna.info.copy(id = id)))), id)
        }
        // The other direction: Eve says she is Ben.
        val initiator = anna.connect(ben)
        val eve = RawPeer(TestDevice("Ben"), false)
        assertIs<SecureResult.Failed>(initiator.receive(eve.second(initiator.start()!!, eve.payload(ben.info))))
        assertDead(initiator, "wrong id")
    }

    @Test fun unreadableDescriptionsEndTheHandshake() {
        for (body in listOf("", "x", "{}", """{"id":"${anna.info.id}"}""")) {
            val responder = ben.listen()
            val raw = RawPeer(anna, true)
            assertIs<SecureResult.Failed>(responder.receive(raw.third(responder, payload = raw.nonce + body.encodeToByteArray())), body)
        }
        val responder = ben.listen()
        val raw = RawPeer(anna, true)
        assertIs<SecureResult.Failed>(responder.receive(raw.third(responder, payload = raw.nonce.copyOf(31))))
    }

    @Test fun ourOwnKeyIsRefused() {
        val responder = anna.listen()
        val initiator = anna.connect(anna)
        assertIs<SecureResult.Failed>(initiator.receive(responder.reply(initiator.start()!!)))
    }

    @Test fun theWrongDeviceLearnsNothing() {
        val eve = TestDevice("Ben")
        val initiator = anna.connect(ben)
        val result = assertIs<SecureResult.WrongDevice>(initiator.receive(eve.listen().reply(initiator.start()!!)))
        assertEquals(eve.info, result.peer)
        assertDead(initiator, "wrong device")
    }

    @Test fun aManInTheMiddleShowsDifferentCodes() {
        val eve = TestDevice("Eve")
        val toEve = anna.connect(eve)
        val fromAnna = eve.listen()
        val atAnna = assertIs<SecureResult.Established>(toEve.receive(fromAnna.reply(toEve.start()!!)))
        val fromEve = eve.connect(ben)
        val atBen = ben.listen().let { listening ->
            val third = assertIs<SecureResult.Established>(fromEve.receive(listening.reply(fromEve.start()!!))).reply!!
            assertIs<SecureResult.Established>(listening.receive(third))
        }
        assertNotEquals(atAnna.code, atBen.code)
        assertEquals(eve.info.id, atAnna.peer.id)
        // The code is the same for the same transcript only.
        assertTrue(List(10) { link().atInitiator.code }.toSet().size > 5)
    }

    @Test fun everyByteOfAMessageCounts() {
        val size = link().initiator.seal(BeamOverMessage.Text("Hallo")).size
        for (i in 0 until size) {
            val link = link()
            assertIs<SecureResult.Failed>(link.responder.receive(link.initiator.seal(BeamOverMessage.Text("Hallo")).flipped(i, i % 8)), "byte $i")
            assertDead(link.responder, "byte $i")
        }
        for (cut in listOf(0, 1, 2, 18, size - 1, size + 1, size + 40)) {
            val link = link()
            assertIs<SecureResult.Failed>(link.responder.receive(link.initiator.seal(BeamOverMessage.Text("Hallo")).copyOf(cut)), "$cut")
        }
        val link = link()
        assertIs<SecureResult.Failed>(link.responder.receive(ByteArray(SecureChannel.MAX_FRAME + 1)))
    }

    @Test fun messagesKeepTheirOrderAndNumber() {
        link().run {
            val one = initiator.seal(BeamOverMessage.Ack)
            assertIs<SecureResult.Message>(responder.receive(one))
            assertIs<SecureResult.Failed>(responder.receive(one), "replayed")
        }
        link().run {
            initiator.seal(BeamOverMessage.Ack)
            assertIs<SecureResult.Failed>(responder.receive(initiator.seal(BeamOverMessage.Ack)), "one is missing")
        }
        link().run {
            assertIs<SecureResult.Failed>(initiator.receive(initiator.seal(BeamOverMessage.Ack)), "reflected")
        }
        val recorded = link().initiator.seal(BeamOverMessage.Ack)
        assertIs<SecureResult.Failed>(link().responder.receive(recorded), "from another connection")
    }

    @Test fun segmentsCannotBeLostSwappedOrAdded() {
        val text = BeamOverMessage.Text(Random(2).nextBytes(100_000).let(Hex::lower))
        fun segments(frame: ByteArray): List<ByteArray> = buildList {
            var at = 0
            while (at < frame.size) {
                val end = at + 2 + frame.bigEndian(at, 2).toInt()
                add(frame.copyOfRange(at, end))
                at = end
            }
        }
        fun refused(what: String, change: (List<ByteArray>) -> List<ByteArray>) {
            val link = link()
            val parts = segments(link.initiator.seal(text))
            assertTrue(parts.size > 1)
            assertIs<SecureResult.Failed>(link.responder.receive(change(parts).reduce(ByteArray::plus)), what)
        }
        refused("the last one is missing") { it.dropLast(1) }
        refused("the first one is missing") { it.drop(1) }
        refused("swapped") { it.reversed() }
        refused("doubled") { it + it.last() }
        val link = link()
        val two = link.initiator.seal(BeamOverMessage.Ack) + link.initiator.seal(BeamOverMessage.Ack)
        assertIs<SecureResult.Failed>(link.responder.receive(two), "two messages in one frame")
    }

    @Test fun whatAnAuthenticPeerMaySend() {
        fun afterHandshake(plain: ByteArray): Pair<SecureResult, SecureChannel> {
            val responder = ben.listen()
            val raw = RawPeer(anna, true)
            assertIs<SecureResult.Established>(responder.receive(raw.third(responder)))
            val sealed = raw.noise.split().first.seal(ByteArray(0), plain)
            return responder.receive(byteArrayOf((sealed.size ushr 8).toByte(), sealed.size.toByte()) + sealed) to responder
        }
        val newer = Frames.encodePayload("""{"t":"from_the_future"}""".encodeToByteArray())
        val (unknown, channel) = afterHandshake(byteArrayOf(1) + newer)
        assertIs<SecureResult.Unknown>(unknown)
        assertTrue(channel.established)
        assertIs<SecureResult.Failed>(afterHandshake(byteArrayOf(2) + newer).first, "unknown flag")
        assertIs<SecureResult.Failed>(afterHandshake(byteArrayOf(0) + newer).first, "no last segment")
        assertIs<SecureResult.Failed>(afterHandshake(ByteArray(0)).first, "empty segment")
    }

    @Test fun closingEndsEverything() {
        val link = link()
        link.initiator.close()
        link.initiator.close()
        assertDead(link.initiator, "closed")
        val early = ben.listen().also { it.close() }
        assertIs<SecureResult.Failed>(early.receive(anna.connect(ben).start()!!))
    }

    @Test fun aNewHandshakeIsRecognizedInARunningOne() {
        assertTrue(SecureChannel.startsHandshake(anna.connect(ben).start()!!))
        val link = link()
        assertFalse(SecureChannel.startsHandshake(link.atInitiator.reply!!))
        val sameSize = (0..100).map { "x".repeat(it) }.map { link.initiator.seal(BeamOverMessage.Text(it)) }.first { it.size == 97 }
        assertFalse(SecureChannel.startsHandshake(sameSize))
    }
}
