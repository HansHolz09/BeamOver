package dev.hansholz.beamover.crypto

/**
 * Limits how often others can try codes: an initiator knows the verification code after message 2, before it
 * says who it is, so a man in the middle could retry until both of its codes are the same. Every message 2
 * therefore counts, in one of two budgets per [WINDOW_MILLIS]: [FREE_ATTEMPTS] for handshakes that came to
 * nothing, [FREE_EXPLAINED] for those of known devices or with something the user saw. Once one is used up,
 * there is an answer every [INTERVAL_MILLIS], and one handshake at a time may wait for it.
 *
 * One instance for all transports of the receiver. Times are from a monotonic clock.
 *
 * Not thread-safe: guard it with a lock.
 */
class HandshakeLimiter {
    /** A handshake to be answered [delayMillis] after the call of [begin], if [startAnswer] agrees then. */
    class Attempt internal constructor(val delayMillis: Long, internal val source: String, internal val answerAt: Long) {
        internal var isAnswered = false
    }

    private val unexplained = ArrayList<Attempt>()
    private val explained = ArrayList<Attempt>()

    /**
     * Call when the first frame is here, before the channel gets it. Null: close the connection, another one is
     * waiting already.
     *
     * @param source the address the connection comes from. One with fewer failed handshakes takes the waiting
     *   place from one with more, so that no single address can keep everybody else out.
     */
    fun begin(nowMillis: Long, source: String): Attempt? {
        unexplained.removeAll { nowMillis - it.answerAt >= WINDOW_MILLIS }
        explained.removeAll { nowMillis - it.answerAt >= WINDOW_MILLIS }
        var answerAt = maxOf(nowMillis, nextAnswer())
        if (answerAt - nowMillis > INTERVAL_MILLIS) {
            val waiting = unexplained.firstOrNull { !it.isAnswered && it.answerAt > nowMillis } ?: return null
            if (!goesBefore(waiting, source)) return null
            unexplained.remove(waiting)
            answerAt = waiting.answerAt
        }
        return Attempt(answerAt - nowMillis, source, answerAt).also(unexplained::add)
    }

    /**
     * Call after the delay (also one of 0), directly before the channel gets the first frame. False: another
     * source took the place, close the connection without an answer.
     */
    fun startAnswer(attempt: Attempt): Boolean {
        if (attempt !in unexplained) return false
        attempt.isAnswered = true
        return true
    }

    /**
     * The peer proved to be a known device, or its offer or text was shown to the user. May be called again for
     * the same attempt.
     */
    fun explained(attempt: Attempt) {
        if (unexplained.remove(attempt)) explained += attempt
    }

    /** No message 2 went out, so nobody learned a code: the first frame was invalid, or the connection ended while it waited. */
    fun refused(attempt: Attempt) { unexplained.remove(attempt) }

    /** The earliest time the budgets allow. As long as only the first one is used up, handshakes of known devices do not delay each other. */
    private fun nextAnswer(): Long {
        val last = when {
            explained.size >= FREE_EXPLAINED -> (unexplained + explained).maxOf { it.answerAt }
            unexplained.size >= FREE_ATTEMPTS -> unexplained.maxOf { it.answerAt }
            else -> return 0
        }
        return last + INTERVAL_MILLIS
    }

    private fun goesBefore(waiting: Attempt, source: String): Boolean {
        fun List<Attempt>.of(source: String) = count { it.source == source && it !== waiting }
        val more = unexplained.of(waiting.source) - unexplained.of(source)
        if (more != 0 || explained.size < FREE_EXPLAINED) return more > 0
        return explained.of(waiting.source) > explained.of(source)
    }

    companion object {
        const val WINDOW_MILLIS = 10 * 60_000L
        const val FREE_ATTEMPTS = 9
        const val FREE_EXPLAINED = 60
        const val INTERVAL_MILLIS = 5_000L
    }
}
