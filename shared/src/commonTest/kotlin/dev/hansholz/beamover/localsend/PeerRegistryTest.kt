package dev.hansholz.beamover.localsend

import kotlin.test.*

class PeerRegistryTest {
    private val other = DeviceInfo.local("Laptop", "Linux", DeviceType.DESKTOP, "BBBB", 53317, https = true)
    private val peer = LocalSendPeer.from(other, "192.168.1.20", "BBBB", verified = true, nowMillis = 0)

    private fun sighting(fingerprint: String, address: String, alias: String = "Peer", now: Long = 0, verified: Boolean = false, model: String? = "Linux") =
        LocalSendPeer.from(DeviceInfo.local(alias, model, DeviceType.DESKTOP, fingerprint, 53317, https = true), address, fingerprint, verified, now)

    @Test fun registryMergesSightingsByFingerprint() {
        val registry = PeerRegistry()
        assertTrue(registry.record(sighting("bbbb", "192.168.1.20", now = 1)))
        assertFalse(registry.record(sighting("BBBB", "192.168.1.20", now = 2)), "only the time moved")
        assertEquals(1, registry.peers().size)
        assertEquals(2, registry.peers().single().lastSeenMillis)

        // The same device at a new address, with a new name, proven by its certificate.
        assertTrue(registry.record(sighting("BBBB", "10.0.0.9", alias = "Renamed", now = 3, verified = true, model = null)))
        val merged = registry.peer("bbbb")!!
        assertEquals("10.0.0.9", merged.address)
        assertEquals("Renamed", merged.alias)
        assertEquals("Linux", merged.deviceModel, "a sighting without model keeps the known one")
        assertTrue(merged.verified)
        registry.record(sighting("BBBB", "10.0.0.9", alias = "Renamed", now = 4, verified = false))
        assertTrue(registry.peer("BBBB")!!.verified, "an unproven sighting does not undo the proof")

        assertTrue(registry.record(sighting("CCCC", "192.168.1.21", now = 5)))
        assertEquals(listOf("BBBB", "CCCC"), registry.peers().map { it.fingerprint }, "first-seen order")
        assertEquals(5, registry.sightings)
    }

    @Test fun anUnprovenSightingOnlyKeepsAProvenPeerAlive() {
        val registry = PeerRegistry()
        registry.record(sighting("BBBB", "192.168.1.20", alias = "Laptop", verified = true))
        assertFalse(registry.record(sighting("BBBB", "192.168.1.20", alias = "Forged", now = 2).copy(beamOverId = "01234567")))
        val peer = registry.peers().single()
        assertEquals("Laptop", peer.alias)
        assertNull(peer.beamOverId)
        assertEquals(2, peer.lastSeenMillis)
    }

    @Test fun inventedPeersHaveABound() {
        val registry = PeerRegistry()
        for (i in 0..PeerRegistry.MAX_PEERS) registry.record(sighting("A$i", "192.168.1.20"))
        assertEquals(PeerRegistry.MAX_PEERS, registry.peers().size)
        assertTrue(registry.record(sighting("BBBB", "192.168.1.21", verified = true)), "a proven one still gets in")
        assertEquals(PeerRegistry.MAX_PEERS, registry.peers().size)
        assertNull(registry.peer("A0"))
    }

    @Test fun registrySnapshotIsIndependent() {
        val registry = PeerRegistry()
        registry.record(sighting("BBBB", "192.168.1.20"))
        val snapshot = registry.peers()
        registry.clear()
        assertEquals(1, snapshot.size)
        assertTrue(registry.peers().isEmpty())
    }

    @Test fun registryExpiresStalePeers() {
        val registry = PeerRegistry(1_000)
        registry.record(sighting("BBBB", "192.168.1.20", now = 0))
        registry.record(sighting("CCCC", "192.168.1.21", now = 600))
        assertFalse(registry.expire(1_000))
        assertTrue(registry.expire(1_001))
        assertEquals(listOf("CCCC"), registry.peers().map { it.fingerprint })
        assertFalse(registry.expire(1_500))
        assertTrue(registry.remove("cccc"))
        assertFalse(registry.remove("cccc"))

        val forever = PeerRegistry(0)
        forever.record(sighting("BBBB", "192.168.1.20", now = 0))
        assertFalse(forever.expire(Long.MAX_VALUE))
        assertEquals(PeerRegistry.DEFAULT_STALE_MILLIS, 90_000)
    }

    @Test fun registryNeverListsBeamOverItself() {
        val registry = PeerRegistry()
        registry.record(sighting("DDDD", "192.168.1.5"))
        registry.setLocal("aaaa", listOf("/192.168.1.5", "fe80::1%en0"))
        assertTrue(registry.peers().isEmpty(), "the LocalSend app on this very device is not a peer")
        assertFalse(registry.record(sighting("AAAA", "192.168.1.77")), "own fingerprint")
        assertFalse(registry.record(sighting("DDDD", "192.168.1.5")), "own address")
        assertFalse(registry.record(sighting("EEEE", "FE80::1")))
        assertEquals(1, registry.sightings, "ignored sightings do not count")
        assertTrue(registry.record(sighting("EEEE", "192.168.1.6")))
    }

    @Test fun peersWithoutFingerprintAreKeptApartByAddress() {
        val registry = PeerRegistry()
        registry.record(sighting("", "192.168.1.20"))
        registry.record(sighting("", "192.168.1.21"))
        registry.record(sighting("", "192.168.1.20"))
        assertEquals(2, registry.peers().size)
    }

    @Test fun addressNormalisation() {
        assertEquals("192.168.1.5", LocalSendAddress.normalize("/192.168.1.5"))
        assertEquals("192.168.1.5", LocalSendAddress.normalize("::ffff:192.168.1.5"))
        assertEquals("192.168.1.5", LocalSendAddress.normalize(" 192.168.1.5 "))
        assertEquals("fe80::1", LocalSendAddress.normalize("[FE80::1%en0]"))
        assertEquals("fe80::1", LocalSendAddress.normalize("host/fe80::1%12"))
        assertEquals("::ffff:1", LocalSendAddress.normalize("::ffff:1"))
    }

    @Test fun peerDisplayName() {
        assertEquals("Laptop", peer.displayName)
        assertEquals("Linux", peer.copy(alias = "").displayName)
        assertEquals("LocalSend", peer.copy(alias = "", deviceModel = null).displayName)
    }
}
