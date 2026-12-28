package dev.hansholz.beamover.core

/**
 * How many texts of strangers may call for attention (notification, sheet, sound, vibration): texts come without a
 * question, so anyone in range could keep the device busy. A text over the limit still goes to the history, silently.
 *
 * One instance for all transports. Times are from a monotonic clock. Not thread-safe: guard it with a lock.
 */
class TextAlerts {
    private class Alert(val stranger: String, val atMillis: Long)

    private val alerts = ArrayList<Alert>()

    /** @param stranger what the history counts the sender's texts by, or null for a device that is none */
    fun admits(nowMillis: Long, stranger: String?): Boolean {
        if (stranger == null) return true
        alerts.removeAll { nowMillis - it.atMillis >= WINDOW_MILLIS }
        if (alerts.size >= IN_TOTAL || alerts.count { it.stranger == stranger } >= PER_STRANGER) return false
        alerts += Alert(stranger, nowMillis)
        return true
    }

    companion object {
        const val WINDOW_MILLIS = 10 * 60_000L
        const val PER_STRANGER = 20

        /** Ids cost nothing, so this is what holds against somebody who takes a new one for every text. */
        const val IN_TOTAL = 60
    }
}
