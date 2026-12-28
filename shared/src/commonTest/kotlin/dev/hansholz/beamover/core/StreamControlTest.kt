package dev.hansholz.beamover.core

import kotlin.test.*

class StreamControlTest {
    private val service = "0f0e0d0c-0b0a-4000-8000-000000000001"

    private fun parse(json: String) = StreamControl.parse(json.encodeToByteArray())

    @Test fun roundTrip() {
        for (control in listOf(
            StreamControl.Try(Route.PEER_WIFI, service = service),
            StreamControl.Try(Route.LAN, endpoint = TcpEndpoint(listOf("192.168.178.20"), 50_000)),
            StreamControl.Move, StreamControl.Drop, StreamControl.Rewind(5_000_000_000), StreamControl.Resume(0),
        )) assertEquals(control, StreamControl.parse(control.encode()))
    }

    @Test fun theLargestInvitationFitsIntoARecord() {
        val largest = StreamControl.Try(Route.LAN, endpoint = TcpEndpoint(List(16) { "255.255.255.255" }, 65_535))
        assertTrue(largest.encode().size <= 1024)
    }

    @Test fun whatIsUnknownOrMalformedIsRefused() {
        for (bad in listOf("", "{}", "[]", "\"move\"", "{\"t\":\"later\"}", "{\"t\":\"rewind\"}", "{\"t\":\"rewind\",\"at\":-1}",
            "{\"t\":\"resume\",\"at\":-5}", "{\"t\":\"resume\",\"at\":99999999999999999999}", "{\"t\":\"try\"}", "{\"t\":\"try\",\"r\":\"nope\"}"))
            assertNull(parse(bad), bad)
        assertNull(StreamControl.parse(byteArrayOf(-1, 0, 7)))
    }

    @Test fun anInvitationIsCheckedLikeAnOffer() {
        fun refused(control: StreamControl.Try) = assertNull(StreamControl.parse(control.encode()), "$control")
        refused(StreamControl.Try(Route.PEER_WIFI))
        for (name in listOf("", "short", "x".repeat(64), "with space here", "$service.local", "$service\n")) refused(StreamControl.Try(Route.PEER_WIFI, service = name))
        refused(StreamControl.Try(Route.LAN))
        refused(StreamControl.Try(Route.LAN, service = service))
        refused(StreamControl.Try(Route.LAN, endpoint = TcpEndpoint(emptyList(), 50_000)))
        refused(StreamControl.Try(Route.LAN, endpoint = TcpEndpoint(listOf("example.com"), 50_000)))
        refused(StreamControl.Try(Route.LAN, endpoint = TcpEndpoint(listOf("10.0.0.1"), 80)))
        refused(StreamControl.Try(Route.LAN, endpoint = TcpEndpoint(List(17) { "10.0.0.1" }, 50_000)))
        for (route in Route.entries - Route.LAN - Route.PEER_WIFI)
            refused(StreamControl.Try(route, service, TcpEndpoint(listOf("10.0.0.1"), 50_000)))
    }
}
