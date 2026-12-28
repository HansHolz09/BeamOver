package dev.hansholz.beamover.core

/**
 * What a sender observed about the Bluetooth LE connection to a peer during its setup, before any
 * file byte moved. Every field may be unknown: iOS tells less than Android.
 */
data class BleLink(
    /** Negotiated ATT MTU, 0 = unknown. */
    val mtu: Int = 0,
    /** true = LE 2M PHY, false = 1M or coded, null = the platform does not tell (iOS). */
    val phy2M: Boolean? = null,
    /** Round trip of the INFO read in milliseconds, 0 = unknown. */
    val infoReadMs: Long = 0,
)

/**
 * A first guess at the L2CAP throughput of a Bluetooth LE link, until a transfer with the peer was
 * measured ([RouteRecord.speed]). Deliberately careful, so that an unmeasured link is not preferred over
 * Wi-Fi for more than small files.
 */
object BleEstimate {
    /**
     * Bytes per second with data length extension on the 1M PHY at a short connection interval.
     * Measured: 50–200 KB/s between Androids, iPhones at the lower end.
     */
    const val BASE_BPS = 60_000L

    /** Without data length extension every packet carries 27 bytes. */
    const val LEGACY_BPS = 12_000L

    /** From this ATT MTU on both stacks use long packets: iOS negotiates 185 or more, Android 517, the legacy default is 23. */
    private const val LONG_PACKET_MTU = 100

    /** The 2M PHY doubles the air rate; headers and gaps leave about this much of it. */
    private const val PHY_2M_FACTOR = 1.6

    /** Connection interval [BASE_BPS] assumes (Android's high priority is 11.25–15 ms). An ATT read takes about two. */
    private const val FAST_INTERVAL_MS = 15.0

    /** The timing of a single read is noisy: it never scales the estimate below this. */
    private const val SLOWEST_INTERVAL_FACTOR = 0.25

    fun prior(link: BleLink?): Long {
        if (link == null || link.mtu == 0) return BASE_BPS
        if (link.mtu < LONG_PACKET_MTU) return LEGACY_BPS
        var bps = BASE_BPS.toDouble()
        if (link.phy2M == true) bps *= PHY_2M_FACTOR
        if (link.infoReadMs > 0) {
            val interval = link.infoReadMs / 2.0
            bps *= (FAST_INTERVAL_MS / interval).coerceIn(SLOWEST_INTERVAL_FACTOR, 1.0)
        }
        return bps.toLong()
    }
}
