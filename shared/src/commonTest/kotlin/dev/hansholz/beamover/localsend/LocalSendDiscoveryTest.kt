package dev.hansholz.beamover.localsend

import kotlin.test.*

class LocalSendDiscoveryTest {
    private fun bytes(text: String) = text.encodeToByteArray()
    private val self = DeviceInfo.local("BeamOver", "iPhone", DeviceType.MOBILE, "AAAA", 53317, https = true)
    private val other = DeviceInfo.local("Laptop", "Linux", DeviceType.DESKTOP, "BBBB", 53317, https = true)
    private val peer = LocalSendPeer.from(other, "192.168.1.20", "BBBB", verified = true, nowMillis = 0)

    private fun parseRequest(request: ByteArray): Pair<HttpRequestHead, ByteArray> {
        val reader = HttpHeadReader()
        assertEquals(HttpHeadState.COMPLETE, reader.feed(request))
        val head = reader.request()!!
        val decoder = HttpBodyDecoder(HttpBody.ofRequest(head))
        val body = decoder.feed(reader.remainder())
        assertTrue(decoder.finished)
        return head to body
    }

    @Test fun constantsOfTheProtocol() {
        assertEquals("224.0.0.167", LocalSendDiscovery.MULTICAST_GROUP)
        assertEquals(53317, LocalSendDiscovery.MULTICAST_PORT)
        assertEquals(53317, LocalSend.DEFAULT_PORT)
        assertEquals(listOf(0L, 500L, 2000L), (0 until LocalSendDiscovery.ANNOUNCE_COUNT).map(LocalSendDiscovery::announceDelayMillis))
        assertEquals(500, LocalSendDiscovery.REGISTER_TIMEOUT_MILLIS)
        assertEquals("2.2", LocalSend.PROTOCOL_VERSION)
    }

    @Test fun announcementRoundTrip() {
        val datagram = LocalSendDiscovery.announcement(self)
        val info = LocalSendDiscovery.parseDatagram(datagram, datagram.size)!!
        assertTrue(info.wantsAnswer)
        assertEquals(self.copy(announce = true), info)
        // A receive buffer is larger than the datagram.
        val buffer = datagram + ByteArray(100) { '}'.code.toByte() }
        assertEquals(info, LocalSendDiscovery.parseDatagram(buffer, datagram.size))
        assertNull(LocalSendDiscovery.parseDatagram(buffer, 5))
    }

    private fun datagram(json: String, from: String = "192.168.1.20", serverRunning: Boolean = true): DatagramAction {
        val data = bytes(json)
        return LocalSendDiscovery.onDatagram(self, data, data.size, from, listOf("192.168.1.5/24"), serverRunning, 5)
    }

    @Test fun announcementIsAnsweredWithPinnedRegisterAndUdpFallback() {
        val action = datagram("""{"alias":"Laptop","version":"2.2","deviceModel":"Linux","deviceType":"desktop","fingerprint":"bbbb","port":53400,"protocol":"https","download":false,"announce":true}""")
        val seen = assertNotNull(action.peer)
        assertEquals("BBBB", seen.fingerprint)
        assertEquals("192.168.1.20", seen.address)
        assertEquals(53400, seen.port)
        assertFalse(seen.verified)
        assertEquals(5, seen.lastSeenMillis)

        val answer = assertNotNull(action.answer)
        assertEquals("192.168.1.20", answer.address)
        assertEquals(53400, answer.port, "the announced port, not the default")
        assertTrue(answer.https)
        assertEquals("BBBB", answer.expectedFingerprint)
        assertEquals(500, answer.timeoutMillis)
        val (head, body) = parseRequest(answer.request)
        assertEquals("POST", head.method)
        assertEquals(LocalSend.PATH_REGISTER, head.path)
        assertEquals("192.168.1.20:53400", head.header("host"))
        assertFalse(HttpCodec.keepAlive(head))
        assertEquals(self, LocalSendWire.decodeDeviceInfo(body))

        val fallback = LocalSendWire.decodeDeviceInfo(assertNotNull(answer.udpFallback))!!
        assertEquals(false, fallback.announce)
        assertFalse(fallback.wantsAnswer, "the fallback must not trigger answers itself")
        assertEquals("AAAA", fallback.fingerprint)
    }

    @Test fun announcementOf117IsAnsweredToo() {
        val action = datagram("""{"alias":"Dart","version":"2.1","deviceModel":"Windows","deviceType":"desktop","fingerprint":"CCCC","port":53317,"protocol":"http","download":false,"announcement":true,"announce":true}""")
        val answer = assertNotNull(action.answer)
        assertFalse(answer.https)
        assertNull(answer.expectedFingerprint, "nothing to pin without TLS")
        assertNotNull(answer.udpFallback)
    }

    @Test fun datagramsThatNeedNoAnswer() {
        val reply = datagram("""{"alias":"Dart","version":"2.1","fingerprint":"CCCC","port":53317,"protocol":"https","announcement":false,"announce":false}""")
        assertNotNull(reply.peer, "a UDP answer still tells us about the peer")
        assertNull(reply.answer)

        val noServer = datagram("""{"alias":"L","version":"2.2","fingerprint":"CCCC","port":53317,"protocol":"https","announce":true}""", serverRunning = false)
        assertNotNull(noServer.peer)
        assertNull(noServer.answer, "without a server the answer would advertise a dead port")
    }

    @Test fun ignoredDatagrams() {
        fun ignored(action: DatagramAction) = action.peer == null && action.answer == null
        assertTrue(ignored(datagram("""{"alias":"BeamOver","version":"2.2","fingerprint":"aaaa","port":53317,"protocol":"https","announce":true}""")), "our own announcement")
        assertTrue(ignored(datagram("""{"alias":"Old","deviceModel":"Windows","deviceType":"desktop","fingerprint":"DDDD","announcement":true}""")), "protocol 1")
        assertTrue(ignored(datagram("hello")))
        assertTrue(ignored(datagram("")))
        val peer = """{"alias":"L","version":"2.2","fingerprint":"CCCC","port":53317,"protocol":"https","announce":true}"""
        for (source in listOf("8.8.8.8", "192.168.2.20", "fe80::1")) assertTrue(ignored(datagram(peer, from = source)), "a forged source")
        for (fingerprint in listOf("C\\nC", "C\\tC", "C C", "C".repeat(129))) assertTrue(ignored(datagram(peer.replace("CCCC", fingerprint))), fingerprint)
    }

    @Test fun registerResponseBecomesAPeer() {
        val call = LocalSendDiscovery.probe(self, "192.168.1.30", 53317, https = true)
        assertNull(call.expectedFingerprint)
        assertNull(call.udpFallback)
        val body = bytes("""{"alias":"Mac","version":"2.2","deviceModel":"macOS","deviceType":"desktop","fingerprint":"ignored","download":false}""")
        val found = assertNotNull(LocalSendDiscovery.onRegisterResponse(self, call, 200, body, "EEEE", 9))
        assertEquals("EEEE", found.fingerprint, "over HTTPS the certificate is the identity")
        assertTrue(found.verified)
        assertEquals("192.168.1.30", found.address)
        assertEquals(53317, found.port)
        assertTrue(found.https)
        assertEquals("Mac", found.alias)
        assertEquals(9, found.lastSeenMillis)

        assertNull(LocalSendDiscovery.onRegisterResponse(self, call, 200, body, "aaaa", 9), "found ourselves")
        assertNull(LocalSendDiscovery.onRegisterResponse(self, call, 412, bytes("""{"message":"Self-discovered"}"""), "EEEE", 9))
        assertNull(LocalSendDiscovery.onRegisterResponse(self, call, 200, bytes("<html>"), "EEEE", 9))
        assertNull(LocalSendDiscovery.onRegisterResponse(self, call, 404, ByteArray(0), null, 9))

        val plain = LocalSendDiscovery.probe(self, "192.168.1.31", 8080, https = false)
        val http = assertNotNull(LocalSendDiscovery.onRegisterResponse(self, plain, 200, bytes("""{"alias":"P","version":"2.0","fingerprint":"rnd"}"""), null, 9))
        assertEquals("RND", http.fingerprint)
        assertFalse(http.verified)
        assertFalse(http.https)
        assertEquals(8080, http.port)
        assertNull(LocalSendDiscovery.onRegisterResponse(self, plain, 200, bytes("""{"alias":"BeamOver","version":"2.2","fingerprint":"AAAA"}"""), null, 9))
    }

    @Test fun infoProbeLeavesNoTrace() {
        val call = LocalSendDiscovery.infoProbe(self, "192.168.1.30", 53317, https = true)
        val request = call.request.decodeToString()
        assertTrue(request.startsWith("GET /api/localsend/v2/info?fingerprint=${self.fingerprint} HTTP/1.1\r\n"), request)
        assertFalse("Content-Length" in request, "a GET without body")
        assertNull(call.udpFallback)
        val body = bytes("""{"alias":"Mac","version":"2.2","deviceModel":"macOS","deviceType":"desktop","fingerprint":"ignored","download":false}""")
        val found = assertNotNull(LocalSendDiscovery.onRegisterResponse(self, call, 200, body, "EEEE", 9))
        assertEquals("EEEE", found.fingerprint)
        assertEquals("Mac", found.alias)
    }

    @Test fun pinnedAnswerKeepsAnnouncedFingerprint() {
        val action = datagram("""{"alias":"L","version":"2.2","fingerprint":"BBBB","port":53317,"protocol":"https","announce":true}""")
        val confirmed = LocalSendDiscovery.onRegisterResponse(self, action.answer!!, 200, bytes("""{"alias":"L2","version":"2.2"}"""), null, 6)!!
        assertEquals("BBBB", confirmed.fingerprint)
        assertTrue(confirmed.verified, "the handshake was pinned to it")
        assertEquals("L2", confirmed.alias)
    }

    @Test fun subnetScanCandidates() {
        val home = LocalSendDiscovery.scanCandidates("192.168.178.23", 24)
        assertEquals(253, home.size)
        assertEquals("192.168.178.1", home.first())
        assertEquals("192.168.178.254", home.last())
        assertFalse("192.168.178.23" in home)
        assertFalse("192.168.178.0" in home)
        assertFalse("192.168.178.255" in home)
        assertEquals(home.size, home.toSet().size)
    }

    @Test fun largeNetworksAreCappedToTheOwn24() {
        val big = LocalSendDiscovery.scanCandidates("10.1.2.3", 8)
        assertEquals(255, big.size, "inside a /8, .0 and .255 are ordinary hosts")
        assertEquals("10.1.2.0", big.first())
        assertEquals("10.1.2.255", big.last())
        assertFalse("10.1.2.3" in big)

        val firstBlock = LocalSendDiscovery.scanCandidates("10.0.0.7", 8)
        assertFalse("10.0.0.0" in firstBlock, "the real network address")
        assertEquals(254, firstBlock.size)
        val lastBlock = LocalSendDiscovery.scanCandidates("172.16.3.200", 22)
        assertFalse("172.16.3.255" in lastBlock, "the real broadcast address")
        assertTrue("172.16.3.0" in lastBlock)
        assertEquals(254, lastBlock.size)
    }

    @Test fun smallNetworksAreScannedCompletely() {
        assertEquals(listOf("192.168.49.2", "192.168.49.3", "192.168.49.4", "192.168.49.5", "192.168.49.6"), LocalSendDiscovery.scanCandidates("192.168.49.1", 29))
        assertEquals(expected = (129..190).filter { it != 130 }.map { "10.0.0.$it" }, actual = LocalSendDiscovery.scanCandidates("10.0.0.130", 26))
        assertEquals(listOf("10.0.0.5"), LocalSendDiscovery.scanCandidates("10.0.0.4", 31))
        assertEquals(expected = emptyList(), actual = LocalSendDiscovery.scanCandidates("10.0.0.4", 32))
        assertEquals(expected = emptyList(), actual = LocalSendDiscovery.scanCandidates("10.0.0.4", 99), message = "a nonsensical prefix is treated as /32")
    }

    @Test fun scanNeedsIpv4() {
        assertEquals(expected = emptyList(), actual = LocalSendDiscovery.scanCandidates("fe80::1", 64))
        assertEquals(expected = emptyList(), actual = LocalSendDiscovery.scanCandidates("300.1.1.1", 24))
        assertEquals(expected = emptyList(), actual = LocalSendDiscovery.scanCandidates("1.2.3", 24))
        assertEquals(expected = emptyList(), actual = LocalSendDiscovery.scanCandidates("", 24))
        assertTrue(LocalSendDiscovery.shouldScan(3, 3))
        assertFalse(LocalSendDiscovery.shouldScan(3, 4))
    }
}
