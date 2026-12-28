package dev.hansholz.beamover.core

import kotlin.test.*

class RouteContestTest {
    private val now = 400L * 24 * 60 * 60 * 1000
    private val day = 24L * 60 * 60 * 1000
    private val mb = 1_000_000L
    private val gb = 1_000 * mb

    private fun worthIt(
        speed: Long, left: Long, files: Int = 1, rival: Route = Route.PEER_WIFI, record: RouteRecord = RouteRecord(), standing: Boolean = false,
    ) = RouteContest.estimate(speed, left, files, rival, record, standing, now).worthIt

    private fun measured(speed: Long, at: Long = now) = RouteRecord(setupMs = 1_000, bytesPerSecond = speed, lastOkAt = at)

    @Test fun anUnknownRouteIsTriedForLargeFilesOnly() {
        assertTrue(worthIt(31 * mb, 500 * mb))
        assertTrue(worthIt(50 * mb, gb))
        assertFalse(worthIt(31 * mb, 100 * mb), "over before it pays")
        assertFalse(worthIt(75 * mb, 10 * gb), "hardly faster at best")
        assertFalse(worthIt(110 * mb, 100 * gb), "a cable")
        assertFalse(worthIt(31 * mb, 0))
    }

    @Test fun aFreshMeasurementCountsMoreThanTheHope() {
        assertFalse(worthIt(50 * mb, 10 * gb, record = measured(28 * mb)))
        assertTrue(worthIt(50 * mb, 10 * gb, record = measured(28 * mb, at = now - 2 * day)), "too old")
        assertTrue(worthIt(31 * mb, 500 * mb, record = measured(85 * mb)))
        assertFalse(worthIt(50 * mb, 10 * gb, record = measured(58 * mb)), "less than a fifth")
    }

    @Test fun aRouteThatTurnsBadIsLeft() {
        assertTrue(worthIt(5 * mb, 100 * mb, rival = Route.LAN, record = measured(31 * mb), standing = true))
        assertTrue(worthIt(0, 100 * mb, rival = Route.LAN, record = measured(31 * mb), standing = true))
        assertFalse(worthIt(5 * mb, 10 * mb, rival = Route.LAN, record = measured(31 * mb), standing = true))
    }

    @Test fun aStandingConnectionNeedsNoSetup() {
        assertFalse(worthIt(31 * mb, 150 * mb, record = measured(85 * mb).copy(setupMs = 4_000)))
        assertTrue(worthIt(31 * mb, 150 * mb, record = measured(85 * mb).copy(setupMs = 4_000), standing = true))
    }

    @Test fun neverForPilesOfSmallFilesOrABrokenRoute() {
        assertFalse(worthIt(5 * mb, gb, files = 4_000))
        assertTrue(worthIt(31 * mb, gb, files = 300))
        assertFalse(worthIt(31 * mb, 10 * gb, record = measured(85 * mb).failed(now).failed(now)))
        assertTrue(worthIt(31 * mb, 10 * gb, record = measured(85 * mb).failed(now)))
    }

    @Test fun hugeSizesDoNotOverflow() {
        assertTrue(worthIt(31 * mb, OfferValidator.MAX_FILE_BYTES))
    }

    @Test fun onlyAClearWinnerKeepsTheFiles() {
        assertEquals(TrialVerdict.STAY, RouteContest.verdict(1_000, latest = 35 * mb, before = 35 * mb, former = 31 * mb))
        assertEquals(TrialVerdict.BACK, RouteContest.verdict(1_000, latest = 34 * mb, before = 34 * mb, former = 31 * mb))
        assertEquals(TrialVerdict.BACK, RouteContest.verdict(1_000, latest = 28 * mb, before = 30 * mb, former = 50 * mb))
        assertEquals(TrialVerdict.BACK, RouteContest.verdict(1_000, latest = 0, before = 0, former = 50 * mb))
    }

    @Test fun aRouteThatStillGainsSpeedGetsMoreTime() {
        assertEquals(TrialVerdict.GO_ON, RouteContest.verdict(900, latest = 90 * mb, before = 80 * mb, former = 16 * mb))
        assertEquals(TrialVerdict.GO_ON, RouteContest.verdict(1_000, latest = 8 * mb, before = 3 * mb, former = 16 * mb))
        assertEquals(TrialVerdict.STAY, RouteContest.verdict(2_000, latest = 20 * mb, before = 14 * mb, former = 16 * mb))
        assertEquals(TrialVerdict.BACK, RouteContest.verdict(3_500, latest = 30 * mb, before = 20 * mb, former = 50 * mb))
    }

    @Test fun theRivalIsTheOtherWayBetweenTwoAppleDevicesInOneLan() {
        val caps = Caps(peerWifi = true, moves = true)
        val inputs = RouteInputs(Platform.IOS, Platform.IOS, listOf("10.0.0.4/24"), listOf("10.0.0.5/24"), caps, caps, gb)
        assertEquals(Route.PEER_WIFI, RouteContest.rival(inputs, Route.LAN))
        assertEquals(Route.LAN, RouteContest.rival(inputs, Route.PEER_WIFI))
        assertNull(RouteContest.rival(inputs, Route.BLUETOOTH))
        for (none in listOf(
            inputs.copy(peer = Platform.ANDROID), inputs.copy(lanBlocked = true), inputs.copy(peerNetworks = listOf("10.0.1.5/24")),
            inputs.copy(self = caps.copy(moves = false)), inputs.copy(peerCaps = caps.copy(moves = false)), inputs.copy(peerCaps = caps.copy(peerWifi = false)),
        )) assertNull(RouteContest.rival(none, Route.LAN))
    }
}
