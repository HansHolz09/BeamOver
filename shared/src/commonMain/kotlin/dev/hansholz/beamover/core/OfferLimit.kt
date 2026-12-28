package dev.hansholz.beamover.core

/**
 * How many offers may be open at once. One handshake is enough to send any number of them, and each costs memory and
 * puts a question in front of the user.
 */
object OfferLimit {
    /** Undecided offers of one device. */
    const val PER_PEER = 1

    /** Offers of all devices together. Ids cost nothing, so this is what holds against strangers. */
    const val IN_TOTAL = 8

    /**
     * Whether an offer of a new session may be taken in, else answer [FailureCode.BUSY]. Not for a repeated offer
     * of a session that is open.
     *
     * @param rule the user's decision about the sender, or null
     * @param undecidedOfPeer the sender's other sessions that wait for the user's answer
     * @param open all sessions that wait for the user's answer, and the running ones of devices without a rule:
     *   with [AutoAccept.EVERYONE] a stranger's offers never wait
     */
    fun admits(rule: DeviceRule?, undecidedOfPeer: Int, open: Int): Boolean =
        undecidedOfPeer < PER_PEER && (open < IN_TOTAL || (rule != null && rule != DeviceRule.BLOCK))
}
