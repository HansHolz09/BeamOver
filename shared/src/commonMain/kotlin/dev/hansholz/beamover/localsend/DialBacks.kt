package dev.hansholz.beamover.localsend

/**
 * Decides which devices that registered with BeamOver are asked back, as LocalSend 1.19 does
 * (`observe_inbound`). A register request only claims who it comes from, so the [PeerRegistry] ignores
 * it when it would move a known device. Asking back at once, pinned to the claimed fingerprint,
 * settles it.
 *
 * Every endpoint is asked at most once per [cooldownMillis], whatever came of it, so two devices
 * that do this cannot keep answering each other.
 *
 * Not thread-safe: guard it with the lock that guards the registry.
 */
class DialBacks(private val cooldownMillis: Long) {
    constructor() : this(DEFAULT_COOLDOWN_MILLIS)

    private val asked = LinkedHashMap<String, Long>()

    /**
     * True if [seen], the sender of a register request, should be asked back now with
     * [LocalSendDiscovery.dialBack]. [known] is the registry's entry for it from before the request
     * was recorded, if any. Over plain HTTP there is no proof to get.
     */
    fun shouldAsk(seen: LocalSendPeer, known: LocalSendPeer?, nowMillis: Long): Boolean {
        if (seen.verified || !seen.https || seen.fingerprint.isEmpty()) return false
        val settled = known != null && known.verified && known.https && known.address == seen.address && known.port == seen.port
        if (settled) return false
        asked.values.removeAll { nowMillis - it >= cooldownMillis }
        val endpoint = "${seen.fingerprint}|${seen.address}|${seen.port}"
        // The bound keeps someone who invents fingerprints from filling the memory, or from making BeamOver connect without end.
        if (endpoint in asked || asked.size >= MAX_ASKED) return false
        asked[endpoint] = nowMillis
        return true
    }

    /** Forgets what was asked. Call when the network changes. */
    fun clear() = asked.clear()

    companion object {
        const val DEFAULT_COOLDOWN_MILLIS = 60_000L
        private const val MAX_ASKED = 64
    }
}
