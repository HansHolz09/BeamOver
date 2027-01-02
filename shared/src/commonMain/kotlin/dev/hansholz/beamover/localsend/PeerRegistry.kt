package dev.hansholz.beamover.localsend

/**
 * The list of LocalSend peers, merged by fingerprint.
 *
 * The newest sighting decides where the peer is reached.
 *
 * LocalSend devices send no periodic beacons, so a peer is only seen again when BeamOver announces or
 * scans. Choose [staleAfterMillis] to match how often the app does that; 0 disables expiry.
 *
 * Not thread-safe: call it from one thread or guard it with the lock that guards discovery.
 */
class PeerRegistry(private val staleAfterMillis: Long) {
    /** A registry whose peers expire after [DEFAULT_STALE_MILLIS]. */
    constructor() : this(DEFAULT_STALE_MILLIS)

    private val peers = LinkedHashMap<String, LocalSendPeer>()
    private var localFingerprint = ""
    private var localAddresses: Set<String> = emptySet()

    /** Number of sightings recorded so far, for [LocalSendDiscovery.shouldScan]. */
    var sightings: Int = 0
        private set

    /**
     * Tells the registry who BeamOver is, so it never lists itself: sightings with BeamOver's own
     * fingerprint are dropped, and so are sightings from BeamOver's own addresses, which come from the
     * official LocalSend app installed on the same device.
     */
    fun setLocal(fingerprint: String, addresses: Collection<String>) {
        localFingerprint = fingerprint
        localAddresses = addresses.map(LocalSendAddress::normalize).toSet()
        peers.values.removeAll { isLocal(it) }
    }

    /**
     * Records a sighting. Returns true if anything but the last-seen time of a known peer changed.
     *
     * An unproven sighting (a datagram or a register request, which anyone can send with any
     * fingerprint) cannot move a peer that is verified or speaks HTTPS to another address, port or
     * protocol: someone announcing a victim's fingerprint with "http" and their own address would
     * otherwise receive the next send to the victim in plain text. Such a sighting is ignored
     * altogether (it does not even keep the peer alive); a device that really moved is relocated
     * by the next verified sighting, e.g. the TLS answer to its announcement. Of a verified peer, an
     * unproven sighting only says that it is still there.
     *
     * A full registry ([MAX_PEERS]) ignores new unproven peers; a verified one takes the place of the
     * oldest unproven one.
     */
    fun record(sighting: LocalSendPeer): Boolean {
        if (isLocal(sighting)) return false
        val key = key(sighting)
        val known = peers[key]
        val sameEndpoint = known != null && known.address == sighting.address && known.port == sighting.port && known.https == sighting.https
        if (known != null && !sighting.verified && !sameEndpoint && (known.verified || known.https)) return false
        if (known == null && peers.size >= MAX_PEERS && !(sighting.verified && dropUnproven())) return false
        sightings++
        if (known != null && known.verified && !sighting.verified) {
            peers[key] = known.copy(lastSeenMillis = sighting.lastSeenMillis)
            return false
        }
        val merged = if (known == null) sighting else sighting.copy(
            deviceModel = sighting.deviceModel ?: known.deviceModel,
            beamOverId = if (sighting.verified) sighting.beamOverId else sighting.beamOverId ?: known.beamOverId,
        )
        peers[key] = merged
        return known == null || known.copy(lastSeenMillis = merged.lastSeenMillis) != merged
    }

    /** A snapshot of all peers in the order they were first seen. */
    fun peers(): List<LocalSendPeer> = peers.values.toList()

    fun peer(fingerprint: String): LocalSendPeer? = peers[fingerprint.uppercase()]

    /** Removes peers not seen for [staleAfterMillis]. Returns true if any was removed. */
    fun expire(nowMillis: Long): Boolean {
        return staleAfterMillis > 0 && peers.values.removeAll { nowMillis - it.lastSeenMillis > staleAfterMillis }
    }

    /** Removes one peer, e.g. after a connection to it failed. Returns true if it was listed. */
    fun remove(fingerprint: String): Boolean = peers.remove(fingerprint.uppercase()) != null

    /** Forgets all peers. Call when the network changes. */
    fun clear() {
        peers.clear()
    }

    private fun dropUnproven(): Boolean {
        val spare = peers.entries.firstOrNull { !it.value.verified } ?: return false
        return peers.remove(spare.key) != null
    }

    private fun isLocal(peer: LocalSendPeer): Boolean =
        LocalSendCertificate.sameFingerprint(peer.fingerprint, localFingerprint) || peer.address in localAddresses

    /** Peers without any fingerprint (broken HTTP-mode clients) are told apart by where they are. */
    private fun key(peer: LocalSendPeer): String = peer.fingerprint.ifEmpty { "${peer.address}:${peer.port}" }

    companion object {
        /** Three missed rounds if the app re-announces every 30 seconds while it is in the foreground. */
        const val DEFAULT_STALE_MILLIS = 90_000L

        /** Fingerprints cost nothing: without a bound, somebody who invents them could fill the memory. */
        const val MAX_PEERS = 128
    }
}
