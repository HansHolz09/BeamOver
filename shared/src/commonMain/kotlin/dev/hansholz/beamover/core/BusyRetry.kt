package dev.hansholz.beamover.core

/**
 * What a sender does when the receiver's radio serves another transfer ([BeamOverMessage.NeedHotspot.busy]) and no
 * other route is left: only the sender knows that, the receiver answers early for the sake of a sender that has one.
 * One per send, used from one thread.
 */
class BusyRetry {
    private var firstBusyAt: Long? = null

    /** Call for each such answer. True: offer the same route again; false: end the send with [FailureCode.BUSY]. */
    fun again(nowMillis: Long): Boolean {
        val since = firstBusyAt ?: nowMillis.also { firstBusyAt = it }
        return nowMillis - since < LIMIT_MILLIS
    }

    companion object {
        /** As long as a receiver waits for its radio when it knows of no other route. */
        const val LIMIT_MILLIS = 45_000L
    }
}
