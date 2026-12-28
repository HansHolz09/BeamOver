package dev.hansholz.beamover.core

import kotlin.test.*

class RouteLadderTest {
    private val home = listOf("192.168.178.20/24")
    private val home2 = listOf("192.168.178.31/24")
    private val office = listOf("10.0.0.4/24")

    /** Two Androids without Wi-Fi Direct; the phone keeps its Wi-Fi while it hosts a hotspot. */
    private val phone = Caps(aware = true, staAp = true, band5 = true, l2cap = true)
    private val tablet = phone.copy(staAp = false)
    /** Hosts groups only, like the Pixel Tablet. */
    private val directTablet = tablet.copy(directHost = true, p2p = true)
    private val apple = Caps(band5 = true, hotspot = false, l2cap = true)

    /** 5 MB: too much for Bluetooth to go first, so it stays the fallback in these ladders. */
    private fun ladder(
        self: Caps, peer: Caps, peerNet: List<String> = office, bytes: Long = 5_000_000,
        me: Platform = Platform.ANDROID, other: Platform = Platform.ANDROID, lanBlocked: Boolean = false,
    ) = RoutePlanner.ladder(RouteInputs(me, other, home, peerNet, self, peer, bytes, lanBlocked))

    @Test fun lanComesFirstUnlessBlocked() {
        assertEquals(Route.LAN, ladder(phone, tablet, peerNet = home2).first())
        assertFalse(Route.LAN in ladder(phone, tablet, peerNet = home2, lanBlocked = true))
    }

    @Test fun theHostThatKeepsItsWifiGoesFirst() {
        assertEquals(listOf(Route.AWARE, Route.RECEIVER_HOTSPOT, Route.SENDER_HOTSPOT, Route.BLUETOOTH), ladder(tablet, phone))
        assertEquals(listOf(Route.AWARE, Route.SENDER_HOTSPOT, Route.RECEIVER_HOTSPOT, Route.BLUETOOTH), ladder(phone, tablet))
        assertEquals(listOf(Route.RECEIVER_HOTSPOT, Route.SENDER_HOTSPOT, Route.BLUETOOTH), ladder(tablet.copy(aware = false), phone))
        assertEquals(Route.SENDER_HOTSPOT, ladder(phone.copy(aware = false), phone).first(), "the sender on a tie")
    }

    @Test fun aKnownGoodHostWins() {
        assertEquals(Route.SENDER_HOTSPOT, ladder(tablet.copy(aware = false, hotspot = true), phone).first())
    }

    @Test fun brokenHostsComeAfterBluetooth() {
        val broken = phone.copy(hotspot = false)
        assertEquals(listOf(Route.AWARE, Route.SENDER_HOTSPOT, Route.BLUETOOTH, Route.RECEIVER_HOTSPOT), ladder(tablet, broken))
        // Too large for Bluetooth: the broken host is still tried last.
        assertEquals(
            listOf(Route.AWARE, Route.SENDER_HOTSPOT, Route.RECEIVER_HOTSPOT),
            ladder(tablet, broken, bytes = RoutePlanner.BLUETOOTH_MAX_BYTES + 1),
        )
    }

    @Test fun aDirectGroupNeedsAJoinerThatCanJoinIt() {
        assertEquals(listOf(Route.AWARE, Route.RECEIVER_HOTSPOT, Route.BLUETOOTH), ladder(directTablet, phone))
        assertEquals(listOf(Route.AWARE, Route.SENDER_HOTSPOT, Route.BLUETOOTH), ladder(phone, directTablet))
    }

    @Test fun wifiOffLimitsTheHosts() {
        // The phone's local-only hotspot starts with Wi-Fi off, but it cannot join anything.
        val off = phone.copy(aware = false, wifiOn = false, p2p = true)
        assertEquals(listOf(Route.RECEIVER_HOTSPOT, Route.BLUETOOTH), ladder(directTablet, off))
        assertEquals(listOf(Route.RECEIVER_HOTSPOT, Route.BLUETOOTH), ladder(tablet, off))
        val offline = directTablet.copy(aware = false, wifiOn = false)
        assertEquals(listOf(Route.BLUETOOTH), ladder(offline, off))
        val big = RouteInputs(Platform.ANDROID, Platform.ANDROID, home, office, offline, off, RoutePlanner.BLUETOOTH_MAX_BYTES + 1)
        assertEquals(emptyList(), RoutePlanner.ladder(big))
        assertEquals(DeadEnd.WIFI_OFF, RoutePlanner.deadEnd(big))
        assertEquals(DeadEnd.PEER_WIFI_OFF, RoutePlanner.deadEnd(big.copy(self = directTablet)))
    }

    @Test fun theAndroidHostsForAnAppleDevice() {
        assertEquals(listOf(Route.SENDER_HOTSPOT, Route.BLUETOOTH), ladder(phone, apple, other = Platform.IOS))
        assertEquals(listOf(Route.LAN, Route.SENDER_HOTSPOT, Route.BLUETOOTH), ladder(phone, apple, peerNet = home2, other = Platform.IOS))
        assertEquals(listOf(Route.RECEIVER_HOTSPOT, Route.BLUETOOTH), ladder(apple, phone, me = Platform.IOS))
    }
}

/** Two Androids with Wi-Fi Direct ([Caps.p2p]). */
class DirectPairTest {
    private val now = 1_800_000_000_000L
    private val phone = Caps(aware = true, staAp = true, band5 = true, p2p = true, l2cap = true)
    private val tablet = phone.copy(staAp = false, directHost = true)
    private val a = listOf("192.168.178.20/24")
    private val b = listOf("192.168.178.31/24")

    private fun ladder(self: Caps, peer: Caps, bytes: Long = 100_000_000, memory: PeerRoutes = PeerRoutes(), lan: Boolean = false) =
        RoutePlanner.ladder(RouteInputs(Platform.ANDROID, Platform.ANDROID, if (lan) a else emptyList(), if (lan) b else emptyList(), self, peer, bytes, memory = memory, now = now))

    @Test fun offlineAGroupComesFirstAndNothingIsLeftOut() {
        assertEquals(listOf(Route.SENDER_HOTSPOT, Route.RECEIVER_HOTSPOT, Route.AWARE), ladder(phone, tablet))
        assertEquals(Route.AWARE, ladder(phone, tablet.copy(p2p = false, directHost = false)).first())
    }

    @Test fun theSideWithoutASecondChannelHosts() {
        // The tablet's Wi-Fi is on a radar channel: as the host it would be away half of the time.
        val busy = tablet.copy(channel = 5_280)
        val near = phone.copy(channel = 2_462)
        fun hosts(ladder: List<Route>) = ladder.filter { it == Route.SENDER_HOTSPOT || it == Route.RECEIVER_HOTSPOT }
        assertEquals(listOf(Route.RECEIVER_HOTSPOT, Route.SENDER_HOTSPOT), hosts(ladder(busy, near)))
        assertEquals(listOf(Route.SENDER_HOTSPOT, Route.RECEIVER_HOTSPOT), hosts(ladder(near, busy)))
    }

    @Test fun aLanThatFailedLeavesAllOtherRoutesInPlace() {
        // Guest Wi-Fi that keeps its devices apart; the group worked before, but may not today.
        val known = PeerRoutes().failed(Route.LAN, now).failed(Route.LAN, now).transferred(Route.SENDER_HOTSPOT, now, 500_000_000, 10_000)
            .connected(Route.SENDER_HOTSPOT, now, 1_500)
        val ladder = ladder(phone, tablet, bytes = 5_000_000, memory = known, lan = true)
        assertEquals(Route.SENDER_HOTSPOT, ladder.first())
        assertEquals(setOf(Route.LAN, Route.SENDER_HOTSPOT, Route.RECEIVER_HOTSPOT, Route.AWARE, Route.BLUETOOTH), ladder.toSet())
        assertEquals(ladder.size, ladder.toSet().size)
        // Small enough for Bluetooth: still not after another try on the LAN.
        val tiny = ladder(phone, tablet, bytes = 80_000, memory = known.connected(Route.BLUETOOTH, now, 500), lan = true)
        assertEquals(listOf(Route.BLUETOOTH, Route.SENDER_HOTSPOT, Route.LAN), tiny.take(3))
    }

    @Test fun theGroupChannelAvoidsSwitching() {
        assertEquals(5_220, RoutePlanner.groupChannel(host = 5_220, joiner = 5_765))
        assertEquals(5_765, RoutePlanner.groupChannel(host = 2_462, joiner = 5_765))
        assertEquals(5_745, RoutePlanner.groupChannel(host = 5_280, joiner = 5_500))
        assertEquals(5_745, RoutePlanner.groupChannel(host = 0, joiner = 0))
    }

    @Test fun whatWorkedWithThisPeerGoesFirst() {
        val aware = PeerRoutes().connected(Route.AWARE, now, 1_500).transferred(Route.AWARE, now, 100_000_000, 1_800)
            .failed(Route.SENDER_HOTSPOT, now).failed(Route.SENDER_HOTSPOT, now)
        assertEquals(listOf(Route.AWARE, Route.RECEIVER_HOTSPOT, Route.SENDER_HOTSPOT), ladder(phone, tablet, memory = aware))
    }

    @Test fun aSlowLanGivesWayOnlyWhereItPays() {
        val near = phone.copy(channel = 2_462)
        assertEquals(Route.LAN, ladder(near, tablet, bytes = 5_000_000, lan = true).first())
        assertEquals(listOf(Route.SENDER_HOTSPOT, Route.LAN), ladder(near, tablet, bytes = 1_000_000_000, lan = true).take(2))
        // On 5 GHz, too, for large files, and sooner once the group was measured.
        assertEquals(Route.SENDER_HOTSPOT, ladder(phone, tablet, bytes = 1_000_000_000, lan = true).first())
        assertEquals(Route.LAN, ladder(phone, tablet, bytes = 300_000_000, lan = true).first())
        val known = PeerRoutes().connected(Route.SENDER_HOTSPOT, now, 1_500).transferred(Route.SENDER_HOTSPOT, now, 680_000_000, 10_000)
        assertEquals(Route.SENDER_HOTSPOT, ladder(phone, tablet, bytes = 300_000_000, memory = known, lan = true).first())
        assertEquals(Route.LAN, ladder(phone, tablet, bytes = 100_000_000, memory = known, lan = true).first())
        // The home network is on a radar channel: the group would make a radio switch between two.
        val radar = phone.copy(channel = 5_280) to tablet.copy(channel = 5_280)
        assertEquals(Route.LAN, ladder(radar.first, radar.second, bytes = 50_000_000_000, lan = true).first())
        // A LAN that proved fast stays first.
        val fast = PeerRoutes().connected(Route.LAN, now, 300).transferred(Route.LAN, now, 100_000_000, 1_500)
        assertEquals(Route.LAN, ladder(near, tablet, bytes = 1_000_000_000, memory = fast, lan = true).first())
        // Without Wi-Fi Direct on both sides: the LAN, however slow.
        assertEquals(Route.LAN, ladder(near, tablet.copy(p2p = false), bytes = 1_000_000_000, lan = true).first())
    }
}
