package dev.hansholz.beamover.core

import kotlin.math.pow

/**
 * What this device learned as a sender about one [Route] to one peer: how long it takes to set up, how
 * fast it is and whether it works. [HotspotRecord] in contrast is what a host learns about its own
 * network from all peers.
 */
data class RouteRecord(
    /** Smoothed time from the offer until the byte stream was connected, 0 = never measured. */
    val setupMs: Long = 0,
    /** Smoothed throughput of the file bytes, 0 = never measured. */
    val bytesPerSecond: Long = 0,
    /** Failures since the last success. */
    val fails: Int = 0,
    /** Epoch millis of the last failure, 0 = never. */
    val lastFailAt: Long = 0,
    /** Epoch millis of the last success (and so of the last measurement), 0 = never. */
    val lastOkAt: Long = 0,
) {
    /** The route connected. [setupMs] <= 0: not timed (the receiver asked its user meanwhile). */
    fun connected(now: Long, setupMs: Long) =
        copy(setupMs = if (setupMs > 0) smooth(this.setupMs, setupMs) else this.setupMs, fails = 0, lastOkAt = now)

    /** [bytes] went through in [millis]. Too small a sample says more about latency than speed and is ignored. */
    fun transferred(now: Long, bytes: Long, millis: Long): RouteRecord {
        if (bytes < MIN_SAMPLE_BYTES || millis <= 0) return this
        return copy(bytesPerSecond = smooth(bytesPerSecond, bytes * 1000 / millis), lastOkAt = now)
    }

    fun failed(now: Long) = copy(fails = fails + 1, lastFailAt = now)

    /** true = works with this peer, false = keeps failing, null = not known. Same rule as [HotspotRecord.verdict]. */
    fun verdict(now: Long): Boolean? = HotspotRecord(fails, lastFailAt, lastOkAt).verdict(now)

    /** How likely the next attempt works, [unknown] if nothing is known. Failures count for [HotspotRecord.pause]. */
    fun successRate(now: Long, unknown: Double = UNKNOWN_RATE): Double {
        val recentFails = if (now - lastFailAt <= HotspotRecord.pause(fails)) fails else 0
        return when {
            recentFails >= HotspotRecord.BROKEN_AFTER -> BROKEN_RATE
            recentFails > 0 -> SHAKY_RATE
            lastOkAt > 0 -> PROVEN_RATE
            else -> unknown
        }
    }

    /** Expected setup time: the measurement, fading towards [fallback] as it gets old. */
    fun setup(now: Long, fallback: Long): Long = faded(setupMs, fallback, now)

    /** Expected throughput: the measurement, fading towards [fallback] as it gets old. */
    fun speed(now: Long, fallback: Long): Long = faded(bytesPerSecond, fallback, now)

    private fun faded(measured: Long, fallback: Long, now: Long): Long {
        if (measured <= 0) return fallback
        val age = (now - lastOkAt).coerceAtLeast(0)
        val weight = 0.5.pow(age.toDouble() / HALF_LIFE_MS)
        return (measured * weight + fallback * (1 - weight)).toLong()
    }

    companion object {
        /** A measurement counts half after this: radios, cases and rooms change. */
        const val HALF_LIFE_MS = 14L * 24 * 60 * 60 * 1000

        /** Below this, connection latency dominates the measured speed. */
        const val MIN_SAMPLE_BYTES = 32L * 1024

        /** Success rates the planner works with, coarse because there are only ever a few samples. */
        const val PROVEN_RATE = 0.95
        const val UNKNOWN_RATE = 0.8
        /** Wi-Fi Aware: the firmware of some devices refuses the data path now and then. */
        const val UNSURE_RATE = 0.65
        const val SHAKY_RATE = 0.5
        const val BROKEN_RATE = 0.2

        /** A new sample counts as much as everything before it: the last transfers matter most. */
        private fun smooth(old: Long, sample: Long) = if (old <= 0) sample else (old + sample) / 2
    }
}

/** The [RouteRecord]s for one peer. Immutable; the apps store [encode] per peer id. */
data class PeerRoutes(val records: Map<Route, RouteRecord> = emptyMap()) {
    operator fun get(route: Route): RouteRecord = records[route] ?: RouteRecord()

    fun connected(route: Route, now: Long, setupMs: Long) = with(route, this[route].connected(now, setupMs))
    fun transferred(route: Route, now: Long, bytes: Long, millis: Long) = with(route, this[route].transferred(now, bytes, millis))
    fun failed(route: Route, now: Long) = with(route, this[route].failed(now))

    private fun with(route: Route, record: RouteRecord) = PeerRoutes(records + (route to record))

    /** Nothing was learned or confirmed for [STALE_MS]: the apps drop such an entry. */
    fun isStale(now: Long): Boolean = records.values.all { now - maxOf(it.lastOkAt, it.lastFailAt) > STALE_MS }

    /** "sh=12000,0,1,1700000000000,0;bt=…": unknown routes of a newer version are skipped on [decode]. */
    fun encode(): String = records.entries.joinToString(";") { (route, r) ->
        "${code(route)}=${r.setupMs},${r.bytesPerSecond},${r.fails},${r.lastFailAt},${r.lastOkAt}"
    }

    companion object {
        /** After a quarter without contact a peer's figures are worthless (see [RouteRecord.HALF_LIFE_MS]). */
        const val STALE_MS = 90L * 24 * 60 * 60 * 1000

        fun decode(text: String?): PeerRoutes {
            if (text.isNullOrEmpty()) return PeerRoutes()
            val records = text.split(';').mapNotNull { entry ->
                val route = Route.entries.firstOrNull { code(it) == entry.substringBefore('=') } ?: return@mapNotNull null
                val values = entry.substringAfter('=', "").split(',').map { it.toLongOrNull() ?: return@mapNotNull null }
                if (values.size < 5 || values.any { it < 0 }) return@mapNotNull null
                route to RouteRecord(values[0], values[1], values[2].coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), values[3], values[4])
            }
            return PeerRoutes(records.toMap())
        }

        /** These are stored and must never change. */
        private fun code(route: Route) = when (route) {
            Route.LAN -> "lan"
            Route.SENDER_HOTSPOT -> "sh"
            Route.RECEIVER_HOTSPOT -> "rh"
            Route.AWARE -> "aw"
            Route.BLUETOOTH -> "bt"
            Route.PEER_WIFI -> "pw"
        }
    }
}
