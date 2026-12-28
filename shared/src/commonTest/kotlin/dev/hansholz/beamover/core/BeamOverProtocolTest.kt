package dev.hansholz.beamover.core

import kotlin.test.*

class BeamOverProtocolTest {
    @Test fun messagesRoundTrip() {
        val wifi = WifiCredentials("DIRECT-ab-BeamOver", "0123456789abcdef", null, 5_745, "aa:bb:cc:00:11:22", "fe80::1c2b:3aff:fe4d:5e6f")
        val endpoint = TcpEndpoint(listOf("192.168.49.1"), 40_000)
        val messages = listOf(
            BeamOverMessage.Text("Hallo ".repeat(500), "<b>Hallo</b> ".repeat(300)),
            BeamOverMessage.Ack,
            BeamOverMessage.Offer("5e55", "0f".repeat(32), listOf(FileMeta("a.jpg", 10, "image/jpeg")), Route.SENDER_HOTSPOT, endpoint, wifi, resume = true),
            BeamOverMessage.HotspotReady("5e55", wifi, endpoint),
            BeamOverMessage.NeedHotspot("5e55", Route.RECEIVER_HOTSPOT, unseen = true),
            BeamOverMessage.NeedHotspot("5e55", Route.LAN, busy = true),
            BeamOverMessage.ChannelReady("5e55", 0x81),
            BeamOverMessage.PeerWifiReady("5e55", "08b83ef6-f6d6-4bc2-91ac-d126c81ac090"),
            BeamOverMessage.Failure("5e55", "Declined", FailureCode.DECLINED.wire),
        )
        for (message in messages) assertEquals(message, BeamOverProtocol.decodeMessage(BeamOverProtocol.encodeMessage(message)))
    }

    @Test fun unusableMessagesAreNull() {
        for (json in listOf("", "{}", """{"t":"from_the_future"}""", """{"t":"text"}""", """{"t":"offer","sid":"s","files":[],"route":"lan"}"""))
            assertNull(BeamOverProtocol.decodeMessage(Frames.encodePayload(json.encodeToByteArray())), json)
        assertNull(BeamOverProtocol.decodeMessage(ByteArray(0)))
    }

    @Test fun theKeyIsNotInTheTextOfAnOffer() {
        val offer = BeamOverMessage.Offer("5e55", "0f".repeat(32), listOf(FileMeta("a", 1)), Route.LAN)
        assertFalse(offer.key in offer.toString())
    }

    @Test fun failureCodesTravelNextToTheText() {
        fun decode(json: String) = BeamOverProtocol.decodeMessage(Frames.encodePayload(json.encodeToByteArray())) as BeamOverMessage.Failure
        assertEquals(FailureCode.DECLINED, decode("""{"t":"fail","sid":"s","why":"Abgelehnt","c":"declined"}""").failureCode)
        // A code this version does not know: the text is all there is.
        val newer = decode("""{"t":"fail","sid":"s","why":"Busy","c":"from_the_future"}""")
        assertNull(newer.failureCode)
        assertEquals("Busy", newer.reason)
        assertNull(decode("""{"t":"fail","sid":"s","why":"x"}""").failureCode)
        assertEquals(FailureCode.entries.size, FailureCode.entries.map { it.wire }.toSet().size)
    }

    @Test fun infoShowsOnlyThePublicPart() {
        val info = PeerInfo(id = "0123456789abcdef0123456789abcdef", name = "MacBook", platform = Platform.IOS, networks = listOf("192.168.1.20/24"), caps = Caps(l2cap = true), kind = DeviceKind.COMPUTER)
        val json = BeamOverProtocol.encodeInfo(info.publicInfo())
        assertEquals(setOf("id", "n", "os", "k"), Regex("\"([a-z0-9]+)\":").findAll(json).map { it.groupValues[1] }.toSet())
        assertEquals(info.publicInfo(), BeamOverProtocol.decodeInfo(json))
        assertNull(BeamOverProtocol.decodeInfo("nonsense"))
    }

    @Test fun peerInfoRoundTrips() {
        val info = PeerInfo(id = "ab", name = "Tablet", platform = Platform.ANDROID, networks = listOf("10.0.0.2/24"), caps = Caps(aware = true, hotspot = false, join = false, channel = 5_745), kind = DeviceKind.TABLET)
        assertEquals(info, BeamOverProtocol.decodePeer(BeamOverProtocol.encodePeer(info)))
        val newer = BeamOverProtocol.decodePeer("""{"id":"x","n":"Neu","os":"android","c":{"aw":true,"zz":1},"k":"watch","yy":[]}""".encodeToByteArray())
        assertEquals(true, newer?.caps?.aware)
        assertNull(newer?.kind, "an unknown kind must not break the whole object")
        assertTrue(Caps().join)
    }

    @Test fun peerInfoFitsIntoAHandshakeMessage() {
        val info = PeerInfo(id = "ab", name = "\"😀".repeat(500), platform = Platform.IOS, networks = List(50) { "192.168.100.$it/24" })
        val decoded = assertNotNull(BeamOverProtocol.decodePeer(BeamOverProtocol.encodePeer(info)))
        assertTrue(decoded.name.encodeToByteArray().size <= 60)
        assertTrue(info.name.startsWith(decoded.name))
        assertEquals(info.networks.take(4), decoded.networks)
    }

    @Test fun kindsAreTold() {
        for (kind in DeviceKind.entries) assertEquals(kind, DeviceKind.fromWire(kind.wire))
        assertEquals(DeviceKind.TABLET, DeviceKind.ofAndroid(600))
        assertEquals(DeviceKind.PHONE, DeviceKind.ofAndroid(411))
    }
}
