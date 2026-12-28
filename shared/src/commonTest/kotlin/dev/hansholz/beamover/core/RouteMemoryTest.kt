package dev.hansholz.beamover.core

import kotlin.test.*

class RouteMemoryTest {
    private val day = 24L * 60 * 60 * 1000
    private val now = 400 * day

    @Test fun measurementsAreSmoothed() {
        var record = RouteRecord().connected(now, 10_000).transferred(now, 1_000_000, 10_000)
        assertEquals(10_000, record.setupMs)
        assertEquals(100_000, record.bytesPerSecond)
        record = record.connected(now, 20_000).transferred(now, 1_000_000, 5_000)
        assertEquals(15_000, record.setupMs)
        assertEquals(150_000, record.bytesPerSecond)
    }

    @Test fun untimedAndTinySamplesAreIgnored() {
        val record = RouteRecord().connected(now, 8_000).transferred(now, 500_000, 5_000)
        // The receiver asked its user: that says nothing about the route.
        assertEquals(8_000, record.connected(now, 0).setupMs)
        assertEquals(record, record.transferred(now, RouteRecord.MIN_SAMPLE_BYTES - 1, 100))
        assertEquals(record, record.transferred(now, 1_000_000, 0))
    }

    @Test fun oldMeasurementsFadeTowardsTheDefault() {
        val record = RouteRecord().connected(now, 4_000).transferred(now, 2_000_000, 10_000)
        assertEquals(4_000, record.setup(now, 12_000))
        assertEquals(200_000, record.speed(now, 60_000))
        assertEquals(8_000, record.setup(now + RouteRecord.HALF_LIFE_MS, 12_000))
        assertEquals(130_000, record.speed(now + RouteRecord.HALF_LIFE_MS, 60_000))
        assertTrue(record.setup(now + 10 * RouteRecord.HALF_LIFE_MS, 12_000) > 11_900)
        // Nothing measured: the default as it is.
        assertEquals(12_000, RouteRecord().setup(now, 12_000))
        assertEquals(60_000, RouteRecord().failed(now).speed(now, 60_000))
    }

    @Test fun reliabilityFollowsSuccessAndFailure() {
        val fresh = RouteRecord()
        assertNull(fresh.verdict(now))
        assertEquals(RouteRecord.UNKNOWN_RATE, fresh.successRate(now))
        val once = fresh.failed(now)
        assertNull(once.verdict(now), "one failure may be a peer that walked away")
        assertEquals(RouteRecord.SHAKY_RATE, once.successRate(now))
        val twice = once.failed(now + 1)
        assertEquals(false, twice.verdict(now + 2))
        assertEquals(RouteRecord.BROKEN_RATE, twice.successRate(now + 2))
        val healed = twice.connected(now + 3, 5_000)
        assertEquals(true, healed.verdict(now + 4))
        assertEquals(RouteRecord.PROVEN_RATE, healed.successRate(now + 4))
        // Two failures count for ten minutes, like a host's verdict about its hotspot; more count longer.
        assertNull(twice.verdict(now + HotspotRecord.pause(2) + 2))
        assertEquals(RouteRecord.UNKNOWN_RATE, twice.successRate(now + HotspotRecord.pause(2) + 2))
        assertEquals(false, twice.failed(now + 2).verdict(now + HotspotRecord.pause(2) + 3))
    }

    @Test fun peerRoutesRoundTrip() {
        val routes = PeerRoutes()
            .connected(Route.SENDER_HOTSPOT, now, 11_000)
            .transferred(Route.SENDER_HOTSPOT, now, 50_000_000, 4_000)
            .failed(Route.AWARE, now)
            .transferred(Route.BLUETOOTH, now, 400_000, 4_000)
        assertEquals(routes, PeerRoutes.decode(routes.encode()))
        assertEquals(100_000, routes[Route.BLUETOOTH].bytesPerSecond)
        assertEquals(RouteRecord(), routes[Route.LAN])
    }

    @Test fun brokenTextDecodesToWhatIsValid() {
        assertEquals(expected = PeerRoutes(), actual = PeerRoutes.decode(null))
        assertEquals(expected = PeerRoutes(), actual = PeerRoutes.decode(""))
        assertEquals(expected = PeerRoutes(), actual = PeerRoutes.decode("garbage"))
        // A route of a newer version, a short entry and a negative number are skipped; the rest stays.
        val decoded = PeerRoutes.decode("zz=1,2,3,4,5;sh=1,2;aw=-1,0,0,0,0;bt=1500,80000,0,0,$now;lan=x,0,0,0,0")
        assertEquals(PeerRoutes(mapOf(Route.BLUETOOTH to RouteRecord(1_500, 80_000, 0, 0, now))), decoded)
    }

    @Test fun entriesGoStaleWithoutContact() {
        val routes = PeerRoutes().failed(Route.AWARE, now).connected(Route.BLUETOOTH, now + day, 1_000)
        assertFalse(routes.isStale(now + day + PeerRoutes.STALE_MS))
        assertTrue(routes.isStale(now + day + PeerRoutes.STALE_MS + 1))
    }
}

class HotspotRecordTest {
    private val day = 24L * 60 * 60 * 1000

    @Test fun unknownUntilSomethingHappens() {
        assertNull(HotspotRecord().verdict(1_000))
        assertNull(HotspotRecord().missed(1_000).verdict(2_000), "one miss may be a peer that was far away")
    }

    @Test fun twoMissesInARowMeanBroken() {
        val broken = HotspotRecord().missed(1_000).missed(2_000)
        assertEquals(false, broken.verdict(3_000))
        assertEquals(true, broken.joined(4_000).verdict(5_000))
    }

    @Test fun successSurvivesASingleMiss() {
        assertEquals(true, HotspotRecord().joined(1_000).missed(2_000).verdict(3_000))
    }

    @Test fun missesAreForgottenAfterAWhile() {
        val twice = HotspotRecord().missed(0).missed(day)
        assertEquals(false, twice.verdict(day + HotspotRecord.pause(2)))
        assertNull(twice.verdict(day + HotspotRecord.pause(2) + 1))
        // However often it failed: a day later it gets another chance.
        val often = (1..20).fold(HotspotRecord()) { record, _ -> record.missed(day) }
        assertEquals(false, often.verdict(day + HotspotRecord.MAX_PAUSE_MS))
        assertNull(often.verdict(day + HotspotRecord.MAX_PAUSE_MS + 1))
    }
}
