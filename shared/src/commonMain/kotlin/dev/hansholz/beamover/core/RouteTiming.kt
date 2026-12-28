package dev.hansholz.beamover.core

/**
 * How long a route is expected to take: its setup, plus the bytes at its throughput, plus the time a failed
 * attempt wastes, weighted by how likely it fails. All of it comes from earlier transfers with the peer
 * ([RouteInputs.memory]) where there are any, otherwise from the guesses here.
 */
object RouteTiming {
    // From the offer until bytes can flow.
    private const val LAN_SETUP_MS = 500L
    /** The receiver's time to reach the sender ([Route.LAN] between two Apple devices). */
    private const val LAN_FAIL_MS = 6_000L
    private const val AWARE_SETUP_MS = 6_000L
    /** Starting the network, the joiner's system dialog, association and DHCP. */
    private const val HOTSPOT_SETUP_MS = 12_000L
    /** A Wi-Fi Direct group between two Androids, joined without a dialog. */
    private const val GROUP_SETUP_MS = 3_000L
    private const val BLUETOOTH_SETUP_MS = 1_500L
    /** Measured: 1–3.5 s, rarely more. */
    private const val PEER_WIFI_SETUP_MS = 3_000L

    // What a failed attempt costs before the next route starts: the timeouts the engines use.
    const val AWARE_FAIL_MS = 15_000L
    const val HOTSPOT_FAIL_MS = 25_000L
    const val GROUP_FAIL_MS = 15_000L
    const val BLUETOOTH_FAIL_MS = 15_000L
    const val PEER_WIFI_FAIL_MS = 15_000L

    private const val MB = 1_000_000L
    /** A hotspot or an Aware link until measured, well below what they reach. */
    private const val WIFI_BPS = 10 * MB
    /**
     * Rather less than measured (Mac and iPad, 16–31 MB/s): peer-to-peer Wi-Fi shares the radio with the
     * network the device is in and so depends on that network's channel.
     */
    private const val PEER_WIFI_BPS = 15 * MB
    /** Two Apple devices behind one router; measured 31–50 MB/s. */
    private const val APPLE_LAN_BPS = 30 * MB

    /** Longest Bluetooth transfer that is started, by estimate. */
    const val BLUETOOTH_MAX_MS = 10L * 60 * 1000
    /** From this estimate on, a Bluetooth transfer that was not the fastest choice is called slow. */
    const val BLUETOOTH_SLOW_MS = 20_000L

    private const val BAND_5_MHZ = 4_900

    private class Guess(val setupMs: Long, val failMs: Long, val bytesPerSecond: Long, val successRate: Double = RouteRecord.UNKNOWN_RATE)

    internal fun expectedMs(route: Route, inputs: RouteInputs): Long =
        expectedMs(inputs.memory[route], inputs.totalBytes, guess(route, inputs), inputs.now)

    /** From the start of the setup until bytes can flow. */
    internal fun setupMs(route: Route, record: RouteRecord, now: Long): Long =
        record.setup(now, if (route == Route.LAN) LAN_SETUP_MS else PEER_WIFI_SETUP_MS)

    internal fun expectedBluetoothMs(record: RouteRecord, bytes: Long, bytesPerSecond: Long, now: Long): Long =
        expectedMs(record, bytes, Guess(BLUETOOTH_SETUP_MS, BLUETOOTH_FAIL_MS, bytesPerSecond), now)

    private fun expectedMs(record: RouteRecord, bytes: Long, guess: Guess, now: Long): Long {
        val wasted = ((1 - record.successRate(now, guess.successRate)) * guess.failMs).toLong()
        return record.setup(now, guess.setupMs) + bytes * 1000 / record.speed(now, guess.bytesPerSecond).coerceAtLeast(1) + wasted
    }

    private fun guess(route: Route, inputs: RouteInputs): Guess =
        if (inputs.directPair) directGuess(route, inputs) else when (route) {
            Route.AWARE -> Guess(AWARE_SETUP_MS, AWARE_FAIL_MS, WIFI_BPS)
            Route.LAN -> Guess(LAN_SETUP_MS, LAN_FAIL_MS, APPLE_LAN_BPS, RouteRecord.PROVEN_RATE)
            Route.PEER_WIFI -> Guess(PEER_WIFI_SETUP_MS, PEER_WIFI_FAIL_MS, PEER_WIFI_BPS)
            else -> Guess(HOTSPOT_SETUP_MS, HOTSPOT_FAIL_MS, WIFI_BPS)
        }

    /** Rather less than a Pixel 9 Pro and a Pixel Tablet reach. */
    private fun directGuess(route: Route, inputs: RouteInputs): Guess {
        val self = inputs.self.channel
        val peer = inputs.peerCaps.channel
        val both5 = inputs.self.band5 && inputs.peerCaps.band5
        return when (route) {
            Route.AWARE -> {
                val switches = leaves(self, RoutePlanner.UPPER_CHANNEL) || leaves(peer, RoutePlanner.UPPER_CHANNEL)
                Guess(AWARE_SETUP_MS, AWARE_FAIL_MS, if (both5 && !switches) 25 * MB else 15 * MB, RouteRecord.UNSURE_RATE)
            }
            Route.SENDER_HOTSPOT -> groupGuess(host = self, joiner = peer, both5)
            Route.RECEIVER_HOTSPOT -> groupGuess(host = peer, joiner = self, both5)
            Route.LAN -> {
                // Through the router every byte is on the air twice, and 2.4 GHz is slow and crowded.
                val on24 = self in 1..<BAND_5_MHZ || peer in 1..<BAND_5_MHZ
                Guess(LAN_SETUP_MS, AWARE_FAIL_MS, if (on24) 6 * MB else 25 * MB, RouteRecord.PROVEN_RATE)
            }
            else -> Guess(HOTSPOT_SETUP_MS, HOTSPOT_FAIL_MS, WIFI_BPS)
        }
    }

    private fun groupGuess(host: Int, joiner: Int, both5: Boolean): Guess {
        val group = RoutePlanner.groupChannel(host, joiner)
        val speed = when {
            !both5 -> 5 * MB
            leaves(host, group) || leaves(joiner, group) -> 8 * MB
            else -> 40 * MB
        }
        // A host that is away on its own Wi-Fi half of the time is easily missed.
        val rate = if (both5 && leaves(host, group)) RouteRecord.SHAKY_RATE else RouteRecord.UNKNOWN_RATE
        return Guess(GROUP_SETUP_MS, GROUP_FAIL_MS, speed, rate)
    }

    /** A device whose own Wi-Fi is on [own] has to switch channels for one on [other]. Next to 2.4 GHz a second radio helps. */
    private fun leaves(own: Int, other: Int) = own >= BAND_5_MHZ && own != other
}
