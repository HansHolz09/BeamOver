package dev.hansholz.beamover.core

import kotlin.test.*

class LanControlTest {
    private val mac = PeerInfo(id = "0123456789abcdef0123456789abcdef", name = "MacBook", platform = Platform.IOS, kind = DeviceKind.COMPUTER)
    private val own = listOf("192.168.1.5/24")

    @Test fun txtRoundTrip() {
        val txt = LanControl.txt(mac, listOf("192.168.1.20"), 50123)
        val advert = LanControl.parse(txt, own)!!
        assertEquals("01234567", advert.key)
        assertEquals(mac.id, advert.id)
        assertEquals("MacBook", advert.name)
        assertEquals(Platform.IOS, advert.platform)
        assertEquals(DeviceKind.COMPUTER, advert.kind)
        assertEquals(listOf("192.168.1.20"), advert.addresses)
        assertEquals(50123, advert.port)
        assertEquals("BeamOver 01234567", LanControl.instanceName(mac.id))
    }

    @Test fun txtRejectsForeignAndBrokenRecords() {
        val good = LanControl.txt(mac, listOf("192.168.1.20"), 50123)
        assertNull(LanControl.parse(good - "v", own))
        assertNull(LanControl.parse(good + ("v" to "2"), own), "a newer major version is ignored")
        for (id in listOf("zz", "01234567", mac.id + "0", mac.id.uppercase())) assertNull(LanControl.parse(good + ("id" to id), own), id)
        assertNull(LanControl.parse(good - "p", own))
        assertNull(LanControl.parse(good + ("p" to "70000"), own))
        // A resolved port and address fill in for missing ones; nonsense addresses are dropped.
        val resolved = LanControl.parse(good - "p" + ("a" to "fe80::1,999.1.1.1"), own, listOf("192.168.1.21"), 4000)!!
        assertEquals(listOf("192.168.1.21"), resolved.addresses)
        assertEquals(4000, resolved.port)
        // Nor does a record make us connect to other networks.
        assertEquals(listOf("192.168.1.20"), LanControl.parse(good + ("a" to "8.8.8.8,192.168.1.20,192.168.2.20"), own)!!.addresses)
        assertNull(LanControl.parse(good + ("a" to "8.8.8.8"), own))
        // Unknown kind and platform: listed with the defaults.
        val odd = LanControl.parse(good + ("k" to "toaster") + ("os" to "beos"), own)!!
        assertNull(odd.kind); assertNull(odd.platform)
    }

    @Test fun txtNameIsCutOnCharacterBoundaries() {
        val long = mac.copy(name = "Ü".repeat(40) + "😀")
        val name = LanControl.txt(long, emptyList(), 1)["n"]!!
        assertTrue(name.encodeToByteArray().size <= LanControl.MAX_NAME_BYTES)
        assertTrue(name.all { it == 'Ü' })
    }

    @Test fun framesHaveTheirLengthInFront() {
        val frame = LanControl.frame(byteArrayOf(1, 2, 3))
        assertContentEquals(byteArrayOf(0, 0, 0, 3, 1, 2, 3), frame)
        assertEquals(3, LanControl.frameLength(frame.copyOf(LanControl.HEADER), maxFrame = 3))
        assertEquals(-1, LanControl.frameLength(frame.copyOf(LanControl.HEADER), maxFrame = 2))
        for (bad in listOf(byteArrayOf(0, 0, 0, 0), byteArrayOf(0x7F, 0, 0, 0), byteArrayOf(-1, -1, -1, -1), byteArrayOf(0, 0)))
            assertEquals(-1, LanControl.frameLength(bad, Frames.MAX_MESSAGE))
        assertTrue(LanControl.isPreamble("BOVR".encodeToByteArray()))
        assertFalse(LanControl.isPreamble("GET ".encodeToByteArray()))
    }
}
