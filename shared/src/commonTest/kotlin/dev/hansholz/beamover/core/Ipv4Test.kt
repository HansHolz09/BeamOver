package dev.hansholz.beamover.core

import kotlin.test.*

class Ipv4Test {
    @Test fun addresses() {
        for (good in listOf("0.0.0.0", "192.168.1.20", "255.255.255.255")) assertEquals(good, Ipv4.format(Ipv4.parse(good)!!))
        for (bad in listOf("", "1.2.3", "1.2.3.4.5", "256.1.1.1", "+1.2.3.4", "1..2.3", "0001.2.3.4", "fe80::1", "a.b.c.d", " 1.2.3.4")) assertFalse(Ipv4.isAddress(bad), bad)
        assertEquals(listOf("10.0.0.5", "10.0.0.6"), Ipv4.addressesOf(listOf("10.0.0.5/24", "10.0.0.6", "nonsense/24")))
    }

    @Test fun subnets() {
        val home = listOf("192.168.178.20/24")
        assertTrue(Ipv4.sharesSubnet(home, listOf("192.168.178.31/24")))
        assertTrue(Ipv4.sharesSubnet(home, listOf("10.0.0.1/8", "192.168.0.1/16")))
        assertFalse(Ipv4.sharesSubnet(home, listOf("192.168.179.31/24")))
        assertFalse(Ipv4.sharesSubnet(home, home), "the same address on both sides")
        assertFalse(Ipv4.sharesSubnet(home, listOf("192.168.178.31/4", "nonsense")))
        assertFalse(Ipv4.sharesSubnet(home, emptyList()))
    }
}
