package dev.hansholz.beamover.core

/** Everything a sender knows before its first offer. */
data class RouteInputs(
    val me: Platform,
    val peer: Platform,
    val selfNetworks: List<String>,
    val peerNetworks: List<String>,
    /** This device's abilities, as it announces them itself. */
    val self: Caps,
    /** The receiver's abilities from its [PeerInfo]. */
    val peerCaps: Caps,
    /** Sum of all file sizes: decides whether Bluetooth is worth it, first or as the fallback. */
    val totalBytes: Long,
    /** Skip the LAN shortcut (diagnostics: force a hotspot). */
    val lanBlocked: Boolean = false,
    /** The Bluetooth connection the offer travels over, as far as the platform shows it. */
    val link: BleLink? = null,
    /** What earlier transfers with this peer taught us. */
    val memory: PeerRoutes = PeerRoutes(),
    /** Epoch millis, to age [memory]. */
    val now: Long = 0,
) {
    /** Both are in the same network, and it may be used. */
    internal val sharesLan: Boolean
        get() = !lanBlocked && Ipv4.sharesSubnet(selfNetworks, peerNetworks)

    /** Both hold Wi-Fi Direct groups the other one joins without a dialog, and have Wi-Fi on. */
    internal val directPair: Boolean
        get() = me == Platform.ANDROID && peer == Platform.ANDROID && self.p2p && peerCaps.p2p && self.wifiOn && peerCaps.wifiOn
}

/** How Bluetooth compares to Wi-Fi for one transfer; see [RoutePlanner.bluetooth]. */
data class BluetoothPlan(
    /** Both sides can do it and the files are within [maxBytes]. */
    val usable: Boolean,
    /** Bluetooth goes before the Wi-Fi routes that need a setup. */
    val first: Boolean,
    /** Expected throughput. */
    val bytesPerSecond: Long,
    /** Largest total size Bluetooth is used for at that throughput. */
    val maxBytes: Long,
    /** Expected time until the files are through over Bluetooth. */
    val bluetoothMs: Long,
    /** The same for the best Wi-Fi route that is not the LAN; null if there is none. */
    val wifiMs: Long?,
) {
    /** The transfer detail in the UI. */
    fun note(totalBytes: Long): RouteNote = RoutePlanner.bluetoothNote(first, totalBytes, bytesPerSecond)
}

/** The route shown under a running transfer instead of the percentage; each platform words it. */
enum class RouteNote {
    BLUETOOTH,
    /** The user would wonder: Bluetooth was not the fastest choice, and it takes longer than [RouteTiming.BLUETOOTH_SLOW_MS]. */
    BLUETOOTH_SLOW,
}

/** Why [RoutePlanner.ladder] has nothing (left) to offer; each platform words it, naming the peer where it fits. */
enum class DeadEnd {
    /** Two Apple devices outside a shared Wi-Fi network (and peer-to-peer Wi-Fi did not work), or a Mac and a device it cannot join. */
    NOT_SAME_WIFI,
    /** This device's Wi-Fi is off. */
    WIFI_OFF,
    PEER_WIFI_OFF,
    /** No Wi-Fi route works, and the files are too large for Bluetooth. */
    FILES_TOO_LARGE,
    /** Nothing worked. */
    NO_CONNECTION,
}
