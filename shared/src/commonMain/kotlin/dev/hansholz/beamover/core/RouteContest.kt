package dev.hansholz.beamover.core

/**
 * Whether files that already flow over one route should try another one: between two Apple devices in one LAN
 * neither the LAN nor peer-to-peer Wi-Fi is the faster one for every pair, so the bytes themselves find out.
 */
object RouteContest {
    /** How long a route carries files before its speed says something. */
    const val WARM_UP_MS = 1_500L
    /** How long the other route is measured with real file bytes before the first verdict. */
    const val TRIAL_MS = 1_000L
    /** An iPad's peer-to-peer Wi-Fi was at 6 MB/s after a second and reached over 20: while it gains speed, it gets more time. */
    const val TRIAL_MAX_MS = 3_500L
    /** The speed at the end of a trial counts, over this time, not the average since its start. */
    const val TRIAL_WINDOW_MS = 500L
    /** Between two attempts. */
    const val COOLDOWN_MS = 30_000L

    /** What an unmeasured route may reach: rather one trial too many than never finding out. */
    private const val HOPED_BPS = 80_000_000L
    /** Within this time a measurement counts more than the hope. */
    private const val FRESH_MS = 24L * 60 * 60 * 1000
    private const val MIN_GAIN_MS = 2_000L
    /** Buffers that run dry, and a slower route for the time of a trial. */
    private const val MOVE_MS = 500L
    /** With smaller files, creating them takes the receiver longer than their bytes. */
    private const val MIN_AVERAGE_BYTES = 500_000L

    /** The route that may compete with [route]; null if there is none. */
    fun rival(inputs: RouteInputs, route: Route): Route? {
        val applePair = inputs.me == Platform.IOS && inputs.peer == Platform.IOS
        val both = inputs.self.moves && inputs.peerCaps.moves && inputs.self.peerWifi && inputs.peerCaps.peerWifi
        if (!applePair || !both || !inputs.sharesLan) return null
        return when (route) {
            Route.LAN -> Route.PEER_WIFI
            Route.PEER_WIFI -> Route.LAN
            else -> null
        }
    }

    /**
     * [bytesPerSecond] is what the current route does now, [rival] what is known about the other one. [standing]:
     * its connection is there already.
     */
    fun estimate(bytesPerSecond: Long, bytesLeft: Long, filesLeft: Int, rival: Route, record: RouteRecord, standing: Boolean, now: Long): ContestEstimate {
        val fresh = record.bytesPerSecond > 0 && now - record.lastOkAt <= FRESH_MS
        val hoped = if (fresh) record.bytesPerSecond else HOPED_BPS
        val current = bytesPerSecond.coerceAtLeast(1)
        val stayMs = bytesLeft * 1000 / current
        val setupMs = if (standing) 0 else RouteTiming.setupMs(rival, record, now)
        val leftThen = (bytesLeft - current * setupMs / 1000).coerceAtLeast(0)
        val moveMs = setupMs + MOVE_MS + leftThen * 1000 / hoped
        val gain = stayMs - moveMs
        val worthIt = record.verdict(now) != false && bytesLeft >= filesLeft * MIN_AVERAGE_BYTES &&
            gain >= MIN_GAIN_MS && gain * 5 >= stayMs
        return ContestEstimate(worthIt, stayMs, moveMs, hoped)
    }

    /**
     * What to do after [elapsedMs] of a trial. [latest] is the speed of the last [TRIAL_WINDOW_MS], [before] that of the window before,
     * [former] that of the route the files come from.
     */
    fun verdict(elapsedMs: Long, latest: Long, before: Long, former: Long): TrialVerdict = when {
        elapsedMs < TRIAL_MS -> TrialVerdict.GO_ON
        // Clearly faster, not just by chance.
        latest * 10 > former * 11 -> TrialVerdict.STAY
        elapsedMs < TRIAL_MAX_MS && latest * 20 > before * 23 -> TrialVerdict.GO_ON
        else -> TrialVerdict.BACK
    }
}

enum class TrialVerdict { GO_ON, STAY, BACK }

/** The time until the rest of the files is through, on the current route and after a move. */
data class ContestEstimate(val worthIt: Boolean, val stayMs: Long, val moveMs: Long, val hopedBytesPerSecond: Long)
