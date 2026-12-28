package dev.hansholz.beamover.core

import kotlin.test.*

/** Bluetooth as a route of its own: first for small files, the fallback otherwise, on every platform pair. */
class BluetoothPlanTest {
    private val home = listOf("192.168.178.20/24")
    private val home2 = listOf("192.168.178.31/24")
    private val office = listOf("10.0.0.4/24")
    private val day = 24L * 60 * 60 * 1000
    private val now = 400 * day

    private val phone = Caps(aware = true, staAp = true, band5 = true, p2p = true, l2cap = true)
    /** What an iPhone announces: Bluetooth, 5 GHz, and that it cannot host. */
    private val iPhone = Caps(band5 = true, hotspot = false, l2cap = true)
    /** Android central: MTU 517, 2M PHY, INFO read within two short intervals. */
    private val goodLink = BleLink(mtu = 517, phy2M = true, infoReadMs = 30)

    private fun inputs(
        self: Caps = phone, peer: Caps = iPhone, bytes: Long, me: Platform = Platform.ANDROID, other: Platform = Platform.IOS,
        peerNet: List<String> = office, link: BleLink? = null, memory: PeerRoutes = PeerRoutes(),
    ) = RouteInputs(me, other, home, peerNet, self, peer, bytes, link = link, memory = memory, now = now)

    @Test fun smallFilesGoOverBluetoothFirst() {
        assertEquals(listOf(Route.BLUETOOTH, Route.SENDER_HOTSPOT), RoutePlanner.ladder(inputs(bytes = 300_000)))
        assertEquals(listOf(Route.SENDER_HOTSPOT, Route.BLUETOOTH), RoutePlanner.ladder(inputs(bytes = 5_000_000)))
        // The other direction, and between two Androids, where a group is set up quickly.
        assertEquals(
            listOf(Route.BLUETOOTH, Route.RECEIVER_HOTSPOT),
            RoutePlanner.ladder(inputs(self = iPhone, peer = phone, bytes = 300_000, me = Platform.IOS, other = Platform.ANDROID)),
        )
        assertEquals(Route.BLUETOOTH, RoutePlanner.ladder(inputs(peer = phone, bytes = 100_000, other = Platform.ANDROID)).first())
        assertEquals(Route.SENDER_HOTSPOT, RoutePlanner.ladder(inputs(peer = phone, bytes = 1_000_000, other = Platform.ANDROID)).first())
    }

    @Test fun theLanStaysFirst() {
        assertEquals(
            listOf(Route.LAN, Route.BLUETOOTH, Route.SENDER_HOTSPOT),
            RoutePlanner.ladder(inputs(bytes = 300_000, peerNet = home2)),
        )
    }

    @Test fun bluetoothNeedsBothSidesToAnnounceIt() {
        assertEquals(listOf(Route.SENDER_HOTSPOT), RoutePlanner.ladder(inputs(peer = iPhone.copy(l2cap = false), bytes = 1_000)))
        assertEquals(listOf(Route.SENDER_HOTSPOT), RoutePlanner.ladder(inputs(self = phone.copy(l2cap = false), bytes = 1_000)))
    }

    @Test fun twoIPhonesWithoutACommonWifiHaveBluetoothOnly() {
        fun iPhones(bytes: Long) = inputs(self = iPhone, peer = iPhone, bytes = bytes, me = Platform.IOS)
        assertEquals(listOf(Route.BLUETOOTH), RoutePlanner.ladder(iPhones(20_000_000)))
        assertTrue(RoutePlanner.bluetooth(iPhones(20_000_000)).first, "nothing else is left")
        assertEquals(emptyList(), RoutePlanner.ladder(iPhones(40_000_000)))
        assertEquals(DeadEnd.NOT_SAME_WIFI, RoutePlanner.deadEnd(iPhones(40_000_000)))
    }

    @Test fun aMacThatCannotJoinNeverGetsAnAndroidNetwork() {
        val mac = iPhone.copy(join = false)
        // Android → Mac: the LAN or Bluetooth, never the sender's hotspot.
        assertEquals(listOf(Route.BLUETOOTH), RoutePlanner.ladder(inputs(peer = mac, bytes = 5_000_000)))
        assertEquals(listOf(Route.LAN, Route.BLUETOOTH), RoutePlanner.ladder(inputs(peer = mac, bytes = 5_000_000, peerNet = home2)))
        // Mac → Android: the same, never the receiver's hotspot.
        fun fromMac(bytes: Long) = inputs(self = mac, peer = phone, bytes = bytes, me = Platform.IOS, other = Platform.ANDROID)
        assertEquals(listOf(Route.BLUETOOTH), RoutePlanner.ladder(fromMac(5_000_000)))
        assertEquals(emptyList(), RoutePlanner.ladder(fromMac(RoutePlanner.BLUETOOTH_MAX_BYTES + 1)))
        assertEquals(DeadEnd.FILES_TOO_LARGE, RoutePlanner.deadEnd(fromMac(RoutePlanner.BLUETOOTH_MAX_BYTES + 1)))
        assertEquals(DeadEnd.NOT_SAME_WIFI, RoutePlanner.deadEnd(inputs(self = mac.copy(l2cap = false), peer = phone, bytes = 1_000, me = Platform.IOS, other = Platform.ANDROID)))
    }

    @Test fun aMacThatCanJoinGetsTheAndroidNetworkLikeAnIPhone() {
        val mac = iPhone // join = true: CoreWLAN works on this Mac
        // Android → Mac: the sender's group, after the LAN when there is one.
        assertEquals(listOf(Route.SENDER_HOTSPOT), RoutePlanner.ladder(inputs(peer = mac, bytes = 50_000_000)))
        assertEquals(listOf(Route.LAN, Route.SENDER_HOTSPOT), RoutePlanner.ladder(inputs(peer = mac, bytes = 50_000_000, peerNet = home2)))
        // Mac → Android: the receiver's group.
        val fromMac = inputs(self = mac, peer = phone, bytes = 50_000_000, me = Platform.IOS, other = Platform.ANDROID)
        assertEquals(listOf(Route.RECEIVER_HOTSPOT), RoutePlanner.ladder(fromMac))
    }

    @Test fun aFasterLinkCarriesMore() {
        val size = 1_500_000L
        assertEquals(Route.SENDER_HOTSPOT, RoutePlanner.ladder(inputs(bytes = size)).first())
        assertEquals(Route.BLUETOOTH, RoutePlanner.ladder(inputs(bytes = size, link = goodLink)).first())
        // A measured transfer beats every guess from the connection, in both directions.
        val fast = PeerRoutes().transferred(Route.BLUETOOTH, now, 2_000_000, 10_000)
        assertEquals(Route.BLUETOOTH, RoutePlanner.ladder(inputs(bytes = 3_000_000, memory = fast)).first())
        val slow = PeerRoutes().transferred(Route.BLUETOOTH, now, 200_000, 10_000)
        assertEquals(Route.SENDER_HOTSPOT, RoutePlanner.ladder(inputs(bytes = 600_000, link = goodLink, memory = slow)).first())
    }

    @Test fun aQuickHotspotLeavesLessToBluetooth() {
        val size = 900_000L
        assertEquals(Route.BLUETOOTH, RoutePlanner.ladder(inputs(bytes = size)).first())
        val quick = PeerRoutes().connected(Route.SENDER_HOTSPOT, now, 4_000)
        assertEquals(Route.SENDER_HOTSPOT, RoutePlanner.ladder(inputs(bytes = size, memory = quick)).first())
    }

    @Test fun aFailingHotspotGivesWayToBluetooth() {
        val size = 1_500_000L
        assertEquals(listOf(Route.SENDER_HOTSPOT, Route.BLUETOOTH), RoutePlanner.ladder(inputs(bytes = size)))
        // One failure: the hotspot's expected time grows by its timeout, so Bluetooth is worth more.
        val shaky = PeerRoutes().failed(Route.SENDER_HOTSPOT, now)
        assertEquals(listOf(Route.BLUETOOTH, Route.SENDER_HOTSPOT), RoutePlanner.ladder(inputs(bytes = size, memory = shaky)))
        // Two in a row: broken for this peer. Bluetooth goes first, the hotspot last.
        val broken = shaky.failed(Route.SENDER_HOTSPOT, now)
        assertEquals(listOf(Route.BLUETOOTH, Route.SENDER_HOTSPOT), RoutePlanner.ladder(inputs(bytes = 9_000_000, memory = broken)))
        // Minutes over Bluetooth, or too large for it: trying the hotspot again costs less.
        assertEquals(Route.SENDER_HOTSPOT, RoutePlanner.ladder(inputs(bytes = 45_000_000, memory = broken)).first())
        // A success, or ten minutes, and it is trusted again.
        val healed = broken.connected(Route.SENDER_HOTSPOT, now, 0)
        assertEquals(Route.SENDER_HOTSPOT, RoutePlanner.ladder(inputs(bytes = 30_000_000, memory = healed)).first())
        val later = inputs(bytes = 30_000_000, memory = broken).copy(now = now + HotspotRecord.pause(2) + 1)
        assertEquals(Route.SENDER_HOTSPOT, RoutePlanner.ladder(later).first())
    }

    @Test fun aFailingChannelStaysTheFallback() {
        val broken = PeerRoutes().failed(Route.BLUETOOTH, now).failed(Route.BLUETOOTH, now)
        assertEquals(listOf(Route.SENDER_HOTSPOT, Route.BLUETOOTH), RoutePlanner.ladder(inputs(bytes = 10_000, memory = broken)))
    }

    @Test fun theSizeLimitFollowsTheEstimate() {
        fun limit(link: BleLink?, memory: PeerRoutes = PeerRoutes()) = RoutePlanner.bluetooth(inputs(bytes = 1, link = link, memory = memory)).maxBytes
        assertEquals(36_000_000, limit(null), "ten minutes at the default 60 KB/s")
        assertEquals(7_200_000, limit(BleLink(mtu = 23)), "no long packets")
        // However fast the link was measured, the hard bound holds.
        val fast = PeerRoutes().transferred(Route.BLUETOOTH, now, 4_000_000, 10_000)
        assertEquals(RoutePlanner.BLUETOOTH_MAX_BYTES, limit(null, fast))
        val plan = RoutePlanner.bluetooth(inputs(bytes = RoutePlanner.BLUETOOTH_MAX_BYTES + 1, memory = fast))
        assertFalse(plan.usable)
        assertEquals(
            DeadEnd.FILES_TOO_LARGE,
            RoutePlanner.deadEnd(inputs(bytes = RoutePlanner.BLUETOOTH_MAX_BYTES + 1, memory = fast)),
        )
    }

    @Test fun onlyASlowFallbackIsCalledSlow() {
        val quick = RoutePlanner.bluetooth(inputs(bytes = 300_000))
        assertTrue(quick.first)
        assertEquals(RouteNote.BLUETOOTH, quick.note(300_000))
        val fallback = RoutePlanner.bluetooth(inputs(bytes = 5_000_000))
        assertFalse(fallback.first)
        assertEquals(RouteNote.BLUETOOTH_SLOW, fallback.note(5_000_000))
        // A fallback that is through in a few seconds is not worth the remark; a receiver always asks like this.
        assertEquals(RouteNote.BLUETOOTH, RoutePlanner.bluetoothNote(first = false, totalBytes = 300_000, bytesPerSecond = 60_000))
        // Chosen first because the hotspot is broken: the user gets the route, not an excuse.
        val broken = PeerRoutes().failed(Route.SENDER_HOTSPOT, now).failed(Route.SENDER_HOTSPOT, now)
        assertEquals(RouteNote.BLUETOOTH, RoutePlanner.bluetooth(inputs(bytes = 9_000_000, memory = broken)).note(9_000_000))
    }
}

class BleEstimateTest {
    @Test fun unknownLinksGetTheDefault() {
        assertEquals(BleEstimate.BASE_BPS, BleEstimate.prior(null))
        assertEquals(BleEstimate.BASE_BPS, BleEstimate.prior(BleLink()))
    }

    @Test fun mtuPhyAndIntervalShapeTheGuess() {
        assertEquals(BleEstimate.LEGACY_BPS, BleEstimate.prior(BleLink(mtu = 23, phy2M = true, infoReadMs = 20)))
        assertEquals(BleEstimate.BASE_BPS, BleEstimate.prior(BleLink(mtu = 185)))
        assertEquals(96_000, BleEstimate.prior(BleLink(mtu = 517, phy2M = true, infoReadMs = 30)))
        // iOS central at its 30 ms interval: half the packets per second.
        assertEquals(30_000, BleEstimate.prior(BleLink(mtu = 185, infoReadMs = 60)))
        // One slow read (a busy radio) never pushes the guess below a quarter.
        assertEquals(15_000, BleEstimate.prior(BleLink(mtu = 185, infoReadMs = 5_000)))
        // A read faster than two intervals does not raise it either.
        assertEquals(BleEstimate.BASE_BPS, BleEstimate.prior(BleLink(mtu = 185, infoReadMs = 8)))
    }
}
