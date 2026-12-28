package dev.hansholz.beamover.core

import kotlin.test.*

/** Apple's peer-to-peer Wi-Fi: only between two Apple devices that both announce it, before the LAN only where it is faster. */
class PeerWifiRouteTest {
    private val home = listOf("192.168.178.20/24")
    private val home2 = listOf("192.168.178.31/24")
    private val office = listOf("10.0.0.4/24")
    private val now = 400L * 24 * 60 * 60 * 1000

    private val apple = Caps(band5 = true, hotspot = false, l2cap = true, peerWifi = true)
    private val without = apple.copy(peerWifi = false)
    private val phone = Caps(aware = true, staAp = true, band5 = true, p2p = true, l2cap = true)

    private fun inputs(
        bytes: Long, self: Caps = apple, peer: Caps = apple, me: Platform = Platform.IOS, other: Platform = Platform.IOS,
        peerNet: List<String> = office, memory: PeerRoutes = PeerRoutes(), lanBlocked: Boolean = false,
    ) = RouteInputs(me, other, home, peerNet, self, peer, bytes, lanBlocked, memory = memory, now = now)

    @Test fun carriesWhatIsTooMuchForBluetooth() {
        assertEquals(listOf(Route.PEER_WIFI, Route.BLUETOOTH), RoutePlanner.ladder(inputs(5_000_000)))
        assertEquals(listOf(Route.PEER_WIFI), RoutePlanner.ladder(inputs(5_000_000_000)))
        assertEquals(DeadEnd.NOT_SAME_WIFI, RoutePlanner.deadEnd(inputs(5_000_000_000)))
    }

    @Test fun smallFilesStillGoOverBluetoothAtOnce() {
        assertEquals(listOf(Route.BLUETOOTH, Route.PEER_WIFI), RoutePlanner.ladder(inputs(100_000)))
        assertEquals(Route.PEER_WIFI, RoutePlanner.ladder(inputs(1_000_000)).first())
    }

    private fun PeerRoutes.measured(route: Route, setupMs: Long, bytesPerSecond: Long) =
        connected(route, now, setupMs).transferred(route, now, bytesPerSecond * 10, 10_000)

    @Test fun theLanComesFirstUntilTheLinkProvedFaster() {
        assertEquals(listOf(Route.LAN, Route.PEER_WIFI, Route.BLUETOOTH), RoutePlanner.ladder(inputs(5_000_000, peerNet = home2)))
        assertEquals(listOf(Route.LAN, Route.BLUETOOTH, Route.PEER_WIFI), RoutePlanner.ladder(inputs(100_000, peerNet = home2)))
        assertEquals(Route.LAN, RoutePlanner.ladder(inputs(50_000_000_000, peerNet = home2)).first(), "not measured")
        assertEquals(Route.PEER_WIFI, RoutePlanner.ladder(inputs(5_000_000, peerNet = home2, lanBlocked = true)).first())
    }

    @Test fun aLinkMeasuredClearlyFasterGoesBeforeTheLan() {
        // Mac mini and MacBook Air.
        val macs = PeerRoutes().measured(Route.LAN, 300, 31_000_000).measured(Route.PEER_WIFI, 900, 80_000_000)
        assertEquals(listOf(Route.PEER_WIFI, Route.LAN), RoutePlanner.ladder(inputs(500_000_000, peerNet = home2, memory = macs)))
        assertEquals(Route.LAN, RoutePlanner.ladder(inputs(50_000_000, peerNet = home2, memory = macs)).first(), "saves too little")
        // Mac and iPad: the LAN is faster.
        val iPad = PeerRoutes().measured(Route.LAN, 300, 50_000_000).measured(Route.PEER_WIFI, 1_500, 28_000_000)
        assertEquals(Route.LAN, RoutePlanner.ladder(inputs(5_000_000_000, peerNet = home2, memory = iPad)).first())
        val close = PeerRoutes().measured(Route.LAN, 300, 70_000_000).measured(Route.PEER_WIFI, 900, 80_000_000)
        assertEquals(Route.LAN, RoutePlanner.ladder(inputs(50_000_000_000, peerNet = home2, memory = close)).first(), "less than a fifth")
    }

    @Test fun brokenRoutesStayBehind() {
        val broken = PeerRoutes().measured(Route.PEER_WIFI, 900, 80_000_000).failed(Route.PEER_WIFI, now).failed(Route.PEER_WIFI, now)
        assertEquals(listOf(Route.LAN, Route.PEER_WIFI), RoutePlanner.ladder(inputs(500_000_000, peerNet = home2, memory = broken)))
        // A guest network that keeps its devices apart.
        val isolated = PeerRoutes().failed(Route.LAN, now).failed(Route.LAN, now)
        assertEquals(listOf(Route.PEER_WIFI, Route.LAN, Route.BLUETOOTH), RoutePlanner.ladder(inputs(5_000_000, peerNet = home2, memory = isolated)))
    }

    @Test fun onlyBetweenTwoThatAnnounceIt() {
        for ((self, peer) in listOf(apple to without, without to apple, without to without)) {
            assertEquals(listOf(Route.BLUETOOTH), RoutePlanner.ladder(inputs(5_000_000, self, peer)))
            assertEquals(emptyList(), RoutePlanner.ladder(inputs(100_000_000, self, peer)))
        }
        // Never with an Android device, not even if one claimed to have it.
        val claims = phone.copy(peerWifi = true)
        assertFalse(Route.PEER_WIFI in RoutePlanner.ladder(inputs(5_000_000, peer = claims, other = Platform.ANDROID)))
        assertFalse(Route.PEER_WIFI in RoutePlanner.ladder(inputs(5_000_000, self = claims, me = Platform.ANDROID)))
        assertFalse(Route.PEER_WIFI in RoutePlanner.ladder(inputs(5_000_000, self = claims, peer = claims, me = Platform.ANDROID, other = Platform.ANDROID)))
    }

    @Test fun givesWayToBluetoothWhereItKeepsFailing() {
        val broken = PeerRoutes().failed(Route.PEER_WIFI, now).failed(Route.PEER_WIFI, now)
        assertEquals(listOf(Route.BLUETOOTH, Route.PEER_WIFI), RoutePlanner.ladder(inputs(5_000_000, memory = broken)))
        assertEquals(listOf(Route.PEER_WIFI), RoutePlanner.ladder(inputs(100_000_000, memory = broken)), "trying again beats giving up")
        val healed = broken.connected(Route.PEER_WIFI, now, 2_000)
        assertEquals(Route.PEER_WIFI, RoutePlanner.ladder(inputs(5_000_000, memory = healed)).first())
        assertEquals(healed, PeerRoutes.decode(healed.encode()))
    }
}
