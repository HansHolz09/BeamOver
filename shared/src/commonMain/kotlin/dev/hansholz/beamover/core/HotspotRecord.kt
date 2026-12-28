package dev.hansholz.beamover.core

import kotlin.native.HiddenFromObjC

/**
 * What a device learned about a network it hosts: do peers find and join it? Some devices start a hotspot
 * without an error, yet nobody ever sees it (Pixel Tablet), and no public Android API reveals that. So the
 * host learns it from its peers and announces the verdict in [Caps.hotspot]; they then pick another
 * host up front. Only misses where the joiner did not find the network count: a dismissed dialog says
 * nothing about the hotspot.
 */
@HiddenFromObjC
data class HotspotRecord(
    /** Missed joins since the last successful one. */
    val misses: Int = 0,
    /** Epoch millis of the last missed join, 0 = never. */
    val lastMissAt: Long = 0,
    /** Epoch millis of the last successful join, 0 = never. */
    val lastOkAt: Long = 0,
) {
    /**
     * true = peers join it, false = they do not find it, null = not known.
     *  - Broken after [BROKEN_AFTER] misses in a row: one miss may just be a peer that was far away.
     *  - It gets another chance after [pause]: a short problem must not decide about the next days.
     */
    fun verdict(now: Long): Boolean? = when {
        misses >= BROKEN_AFTER && now - lastMissAt <= pause(misses) -> false
        lastOkAt > 0 -> true
        else -> null
    }

    fun missed(now: Long) = copy(misses = misses + 1, lastMissAt = now)
    fun joined(now: Long) = copy(misses = 0, lastOkAt = now)

    companion object {
        const val BROKEN_AFTER = 2
        private const val MINUTE_MS = 60_000L

        /** How long [misses] failures in a row count: longer the more there were, a day at most. */
        fun pause(misses: Int): Long = when {
            misses <= BROKEN_AFTER -> 10 * MINUTE_MS
            misses == BROKEN_AFTER + 1 -> 60 * MINUTE_MS
            else -> MAX_PAUSE_MS
        }

        const val MAX_PAUSE_MS = 24 * 60 * MINUTE_MS
    }
}
