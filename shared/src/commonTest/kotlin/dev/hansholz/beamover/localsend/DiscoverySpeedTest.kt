package dev.hansholz.beamover.localsend

import kotlin.test.*

/** Discovery timing decisions, peer relocation rules and the text cap. */
class DiscoverySpeedTest {
    @Test fun firstAnnouncementGoesOutAtOnce() {
        assertEquals(0L, LocalSendDiscovery.announceDelayMillis(0))
    }

    @Test fun firstRoundScansAtOnce() {
        assertEquals(ScanPlan.NOW, LocalSendDiscovery.scanPlan(0, multicastHeard = true))
        assertEquals(ScanPlan.NOW, LocalSendDiscovery.scanPlan(0, multicastHeard = true, scanEvery = 10))
    }

    @Test fun silentMulticastScansEveryRound() {
        // iOS reports a group as ready without the entitlement and drops everything: only heard datagrams count.
        for (round in 0..12) assertEquals(ScanPlan.NOW, LocalSendDiscovery.scanPlan(round, multicastHeard = false, scanEvery = 10))
    }

    @Test fun workingMulticastScansOnlyWhenSilent() {
        assertEquals(ScanPlan.IF_SILENT, LocalSendDiscovery.scanPlan(1, multicastHeard = true))
        assertEquals(ScanPlan.IF_SILENT, LocalSendDiscovery.scanPlan(7, multicastHeard = true))
        assertEquals(ScanPlan.NONE, LocalSendDiscovery.scanPlan(1, multicastHeard = true, scanEvery = 10))
        assertEquals(ScanPlan.IF_SILENT, LocalSendDiscovery.scanPlan(10, multicastHeard = true, scanEvery = 10))
    }

    @Test fun knownAddressesAreProbedFirst() {
        val candidates = LocalSendDiscovery.scanCandidates("192.168.1.10", 24)
        val order = LocalSendDiscovery.scanOrder(candidates, listOf("192.168.1.200", "10.0.0.5", "::ffff:192.168.1.77", "192.168.1.200"))
        assertEquals(listOf("192.168.1.200", "192.168.1.77"), order.take(2), "known first, other networks left out, normalized, once")
        assertEquals(candidates.size, order.size)
        assertEquals(candidates.toSet(), order.toSet())
        assertEquals("192.168.1.1", order[2], "the rest in scan order")
        assertEquals(candidates, LocalSendDiscovery.scanOrder(candidates, emptyList()))
    }

    private fun sighting(address: String, https: Boolean = true, verified: Boolean = false, port: Int = 53317, now: Long = 0) =
        LocalSendPeer.from(DeviceInfo.local("Victim", "Linux", DeviceType.DESKTOP, "BBBB", port, https), address, "BBBB", verified, now)

    @Test fun unprovenSightingCannotMoveAVerifiedPeer() {
        val registry = PeerRegistry()
        registry.record(sighting("192.168.1.20", verified = true))
        assertFalse(registry.record(sighting("192.168.1.66", https = false, now = 5)), "http claim from elsewhere")
        assertFalse(registry.record(sighting("192.168.1.66", now = 5)), "https claim from elsewhere")
        assertFalse(registry.record(sighting("192.168.1.20", port = 9999, now = 5)), "other port")
        val peer = registry.peer("BBBB")!!
        assertEquals("192.168.1.20", peer.address)
        assertTrue(peer.https)
        assertTrue(peer.verified)
        assertEquals(0, peer.lastSeenMillis, "an ignored sighting does not keep the peer alive")
    }

    @Test fun unprovenSightingCannotDowngradeAnHttpsPeer() {
        val registry = PeerRegistry()
        registry.record(sighting("192.168.1.20"))
        assertFalse(registry.record(sighting("192.168.1.20", https = false)))
        assertTrue(registry.peer("BBBB")!!.https)
        assertFalse(registry.record(sighting("192.168.1.66")), "an unverified https peer is not moved either")
        assertEquals("192.168.1.20", registry.peer("BBBB")!!.address)
    }

    @Test fun verifiedSightingMovesAndProofStaysWithTheEndpoint() {
        val registry = PeerRegistry()
        registry.record(sighting("192.168.1.20", verified = true))
        assertTrue(registry.record(sighting("192.168.1.30", verified = true, now = 1)))
        assertEquals("192.168.1.30", registry.peer("BBBB")!!.address)
        registry.record(sighting("192.168.1.30", now = 2))
        assertTrue(registry.peer("BBBB")!!.verified, "unproven at the same endpoint keeps the proof")
        assertEquals(2, registry.peer("BBBB")!!.lastSeenMillis)
    }

    @Test fun httpPeersMayMove() {
        val registry = PeerRegistry()
        registry.record(sighting("192.168.1.20", https = false))
        assertTrue(registry.record(sighting("192.168.1.21", https = false)))
        assertEquals("192.168.1.21", registry.peer("BBBB")!!.address)
        assertTrue(registry.record(sighting("192.168.1.21", https = true)), "upgrade to https is fine")
        assertTrue(registry.peer("BBBB")!!.https)
    }

    @Test fun unprovenRegisterIsAskedBackOnce() {
        val dialBacks = DialBacks(cooldownMillis = 1_000)
        val seen = sighting("192.168.1.20")
        assertTrue(dialBacks.shouldAsk(seen, null, 0))
        assertFalse(dialBacks.shouldAsk(seen, seen, 999), "also if nobody answered")
        assertTrue(dialBacks.shouldAsk(seen, seen, 1_000))
        assertTrue(dialBacks.shouldAsk(sighting("192.168.1.20", port = 9999), null, 1_000), "another endpoint")
        dialBacks.clear()
        assertTrue(dialBacks.shouldAsk(seen, null, 1_001))
    }

    @Test fun onlyWhatAnAnswerCouldProveIsAskedBack() {
        val dialBacks = DialBacks()
        val proven = sighting("192.168.1.20", verified = true)
        assertFalse(dialBacks.shouldAsk(proven, null, 0), "the certificate already proved it")
        assertFalse(dialBacks.shouldAsk(sighting("192.168.1.20", https = false), null, 0), "nothing to pin")
        assertFalse(dialBacks.shouldAsk(sighting("192.168.1.20").copy(fingerprint = ""), null, 0))
        assertFalse(dialBacks.shouldAsk(sighting("192.168.1.20"), proven, 0), "known and proven right there")
        assertTrue(dialBacks.shouldAsk(sighting("192.168.1.30"), proven, 0), "it moved, or someone claims it did")
    }

    @Test fun inventedFingerprintsAreNotAskedWithoutEnd() {
        val dialBacks = DialBacks()
        val asked = (0 until 1_000).count { dialBacks.shouldAsk(sighting("192.168.1.66").copy(fingerprint = "F$it"), null, 0) }
        assertTrue(asked <= 64, "asked $asked")
        assertTrue(dialBacks.shouldAsk(sighting("192.168.1.20"), null, DialBacks.DEFAULT_COOLDOWN_MILLIS))
    }

    @Test fun answerToTheDialBackMovesTheDevice() {
        val self = DeviceInfo.local("BeamOver", "iPhone", DeviceType.MOBILE, "AAAA", 53317, https = true)
        val laptop = DeviceInfo.local("Laptop", "Linux", DeviceType.DESKTOP, "BBBB", 53317, https = true)
        val registry = PeerRegistry()
        registry.record(sighting("192.168.1.20", verified = true))
        val seen = LocalSendReceiver(self) { "id" }.register(LocalSendWire.encodeRegister(laptop), "192.168.1.30", null, 0).peer!!
        assertFalse(registry.record(seen), "a claim does not move it")
        assertTrue(DialBacks().shouldAsk(seen, registry.peer("BBBB"), 0))
        val call = LocalSendDiscovery.dialBack(self, seen)
        assertEquals("192.168.1.30", call.address)
        assertEquals("BBBB", call.expectedFingerprint)
        val answer = LocalSendDiscovery.onRegisterResponse(self, call, 200, LocalSendWire.encodeInfoResponse(laptop), "BBBB", 1)!!
        assertTrue(registry.record(answer))
        assertEquals("192.168.1.30", registry.peer("BBBB")!!.address)
    }
}
