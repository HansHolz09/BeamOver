package dev.hansholz.beamover.core

/** Decides how file bytes travel. */
object RoutePlanner {
    /** However fast the link was measured: a wrong estimate must not turn into an endless transfer. */
    const val BLUETOOTH_MAX_BYTES = 50L * 1000 * 1000

    /** Where Wi-Fi failed lately, Bluetooth is tried first up to this size. */
    const val BLUETOOTH_RATHER_BYTES = 10L * 1000 * 1000

    /**
     * Bluetooth goes first while its expected time is at most this multiple of the best Wi-Fi route's:
     * it needs no system dialog, leaves both devices in their Wi-Fi and has fewer ways to fail.
     */
    private const val BLUETOOTH_HEADROOM = 1.25

    /** A group between two Androids has to save at least this much against the LAN, on top of 15 % of its own time. */
    private const val GROUP_GAIN_MS = 2_000L

    /** What peer-to-peer Wi-Fi has to save, and at least a fifth of the LAN's time. */
    private const val PEER_WIFI_GAIN_MS = 1_500L

    /**
     * Every route worth trying, best first. The sender offers the first one; whenever a route fails, it moves
     * on to the next. Empty: nothing can work, see [deadEnd].
     *
     *  1. LAN, if both are in the same subnet. Between two Androids or two Apple devices a direct connection
     *     goes before it where that is clearly faster for these files ([directBeforeLan]).
     *  2. Bluetooth, if [bluetooth] expects it to be about as fast as the best Wi-Fi route below, or if no
     *     such route is left.
     *  3. The Wi-Fi routes that need a setup, see [wifiRoutes].
     *  4. Bluetooth as the fallback, unless the files are too large for it.
     *  5. Wi-Fi routes that are known to fail: a learned verdict may be outdated, and trying beats giving up.
     */
    fun ladder(inputs: RouteInputs): List<Route> = buildList {
        val lan = inputs.sharesLan
        val wifi = wifiRoutes(inputs)
        val bluetooth = bluetooth(inputs, wifi)
        if (lan && directBeforeLan(inputs, wifi.healthy)) {
            if (bluetooth.first) add(Route.BLUETOOTH)
            add(wifi.healthy.first())
            add(Route.LAN)
            addAll(wifi.healthy.drop(1))
        } else {
            if (lan) add(Route.LAN)
            if (bluetooth.first) add(Route.BLUETOOTH)
            addAll(wifi.healthy)
        }
        if (bluetooth.usable && !bluetooth.first) add(Route.BLUETOOTH)
        addAll(wifi.failing)
    }

    /** Whether and where Bluetooth is in the [ladder], with the estimates behind it. */
    fun bluetooth(inputs: RouteInputs): BluetoothPlan = bluetooth(inputs, wifiRoutes(inputs))

    private fun bluetooth(inputs: RouteInputs, wifi: WifiRoutes): BluetoothPlan {
        val record = inputs.memory[Route.BLUETOOTH]
        val bytesPerSecond = bluetoothSpeed(inputs.memory, inputs.link, inputs.now)
        val maxBytes = minOf(BLUETOOTH_MAX_BYTES, bytesPerSecond * RouteTiming.BLUETOOTH_MAX_MS / 1000)
        val bluetoothMs = RouteTiming.expectedBluetoothMs(record, inputs.totalBytes, bytesPerSecond, inputs.now)
        val wifiMs = wifi.healthy.firstOrNull()?.let { RouteTiming.expectedMs(it, inputs) }
        val usable = inputs.self.l2cap && inputs.peerCaps.l2cap && inputs.totalBytes <= maxBytes
        // A channel that keeps failing with this peer stays the fallback: there it costs nothing.
        val first = usable && record.verdict(inputs.now) != false && when {
            wifiMs != null -> bluetoothMs <= wifiMs * BLUETOOTH_HEADROOM
            // Beyond this size another try over Wi-Fi costs seconds and may save minutes.
            else -> wifi.failing.isEmpty() || inputs.totalBytes <= BLUETOOTH_RATHER_BYTES
        }
        return BluetoothPlan(usable, first, bytesPerSecond, maxBytes, bluetoothMs, wifiMs)
    }

    /** Expected Bluetooth throughput to a peer: measured with it before, else guessed from [link]. */
    fun bluetoothSpeed(memory: PeerRoutes, link: BleLink?, now: Long): Long =
        memory[Route.BLUETOOTH].speed(now, BleEstimate.prior(link)).coerceAtLeast(1)

    /** See [BluetoothPlan.note]; a receiver passes first = false, it does not know the sender's reasons. */
    fun bluetoothNote(first: Boolean, totalBytes: Long, bytesPerSecond: Long): RouteNote {
        val slow = !first && totalBytes * 1000 / bytesPerSecond.coerceAtLeast(1) > RouteTiming.BLUETOOTH_SLOW_MS
        return if (slow) RouteNote.BLUETOOTH_SLOW else RouteNote.BLUETOOTH
    }

    /**
     * Two Androids: the group is expected to be faster even by careful guesses, and trying it teaches the
     * real figures. Two Apple devices: only a measured link goes first, [RouteContest] measures it.
     */
    private fun directBeforeLan(inputs: RouteInputs, healthyWifi: List<Route>): Boolean {
        val direct = healthyWifi.firstOrNull() ?: return false
        val lanMs = RouteTiming.expectedMs(Route.LAN, inputs)
        val directMs = RouteTiming.expectedMs(direct, inputs)
        return when {
            inputs.directPair -> lanMs > directMs * 23 / 20 + GROUP_GAIN_MS
            direct != Route.PEER_WIFI -> false
            inputs.memory[Route.LAN].verdict(inputs.now) == false -> true
            else -> inputs.memory[direct].bytesPerSecond > 0 && lanMs - directMs >= PEER_WIFI_GAIN_MS && (lanMs - directMs) * 5 >= lanMs
        }
    }

    /**
     * The channel (MHz) for a Wi-Fi Direct group on 5 GHz between a host and a joiner that are on the
     * given channels (0 = none): the host's own, else the joiner's, so that no radio has to switch
     * between two. Not one that radar may claim, groups are not allowed there. Otherwise one of the
     * upper channels, which joiners find in half a second; the lower ones took them over four.
     */
    fun groupChannel(host: Int, joiner: Int): Int =
        listOf(host, joiner).firstOrNull { it in 5_180..5_240 || it in 5_745..5_825 } ?: UPPER_CHANNEL

    internal const val UPPER_CHANNEL = 5_745

    /** The Wi-Fi routes that need a setup, best first, and apart from them those known to fail. */
    private class WifiRoutes(val healthy: List<Route>, val failing: List<Route>)

    private fun wifiRoutes(inputs: RouteInputs): WifiRoutes {
        val broken = ArrayList<Route>()
        val candidates = when {
            inputs.directPair -> directPair(inputs)
            inputs.me == Platform.ANDROID && inputs.peer == Platform.ANDROID -> {
                val (working, notFound) = hosts(inputs).partition { it.works != false }
                broken += notFound.map { it.route }
                awareRoute(inputs) + working.map { it.route }
            }
            inputs.me == Platform.ANDROID -> listOf(Route.SENDER_HOTSPOT).filter { inputs.peerCaps.join }
            inputs.peer == Platform.ANDROID -> listOf(Route.RECEIVER_HOTSPOT).filter { inputs.self.join }
            else -> listOf(Route.PEER_WIFI).filter { inputs.self.peerWifi && inputs.peerCaps.peerWifi }
        }
        val (healthy, failing) = candidates.partition { inputs.memory[it].verdict(inputs.now) != false }
        return WifiRoutes(healthy, failing + broken)
    }

    /** Wi-Fi Aware and a group on either side, none of which needs a dialog, by the time they are expected to take. */
    private fun directPair(inputs: RouteInputs): List<Route> =
        (listOf(Route.SENDER_HOTSPOT, Route.RECEIVER_HOTSPOT) + awareRoute(inputs)).sortedBy { RouteTiming.expectedMs(it, inputs) }

    private fun awareRoute(inputs: RouteInputs): List<Route> =
        listOf(Route.AWARE).filter { inputs.self.aware && inputs.peerCaps.aware }

    /** An Android that can host a local-only hotspot. */
    private class Host(val route: Route, val works: Boolean?, val keepsWifi: Boolean)

    /**
     * The hosts for two Androids of which one has no Wi-Fi Direct or its Wi-Fi off: a local-only hotspot
     * starts with Wi-Fi off, too, but the joiner needs it on. One that peers are known to join goes
     * first, then one that keeps its own Wi-Fi, then the sender.
     */
    private fun hosts(inputs: RouteInputs): List<Host> {
        val self = inputs.self
        val peer = inputs.peerCaps
        return listOfNotNull(
            Host(Route.SENDER_HOTSPOT, self.hotspot, self.staAp || inputs.selfNetworks.isEmpty()).takeIf { peer.wifiOn && !self.directHost },
            Host(Route.RECEIVER_HOTSPOT, peer.hotspot, peer.staAp || inputs.peerNetworks.isEmpty()).takeIf { self.wifiOn && !peer.directHost },
        ).sortedWith(compareByDescending<Host> { it.works == true }.thenByDescending { it.keepsWifi })
    }

    /** Why [ladder] has nothing (left) to offer. */
    fun deadEnd(inputs: RouteInputs): DeadEnd {
        val peer = inputs.peerCaps
        val tooLarge = inputs.self.l2cap && peer.l2cap && !bluetooth(inputs).usable
        return when {
            inputs.me == Platform.IOS && inputs.peer == Platform.IOS -> DeadEnd.NOT_SAME_WIFI
            !inputs.self.wifiOn -> DeadEnd.WIFI_OFF
            !peer.wifiOn -> DeadEnd.PEER_WIFI_OFF
            tooLarge -> DeadEnd.FILES_TOO_LARGE
            !inputs.self.join || !peer.join -> DeadEnd.NOT_SAME_WIFI
            else -> DeadEnd.NO_CONNECTION
        }
    }
}
