package dev.hansholz.beamover.localsend

import dev.hansholz.beamover.core.Ipv4

/**
 * A register request the platform should send: the answer to an announcement, or one probe of
 * a subnet scan. Hand the response to [LocalSendDiscovery.onRegisterResponse].
 */
class RegisterCall(
    val address: String,
    val port: Int,
    val https: Boolean,
    /**
     * With HTTPS: the fingerprint the server certificate must have, or null to accept any
     * (trust on first use, for scans). LocalSend 1.18 pins the announced fingerprint the same
     * way, so nothing is sent to a device that merely claims someone else's identity.
     */
    val expectedFingerprint: String?,
    /** The complete HTTP request, ready to be written to the connection. It asks for `Connection: close`. */
    val request: ByteArray,
    /**
     * The datagram to send to the multicast group if the request fails, or null if there is none
     * (scan probes). It is the UDP answer of the protocol: LocalSend ≤ 1.17 adds the sender of
     * any datagram to its list, and 1.18 reacts to it with a register request of its own.
     */
    val udpFallback: ByteArray?,
    /** Give up after this long, connection and TLS handshake included. */
    val timeoutMillis: Long,
)

/** When a discovery round scans the subnet, see [LocalSendDiscovery.scanPlan]. */
enum class ScanPlan {
    /** Scan right away, while the announcement goes out. */
    NOW,
    /** Announce, wait [LocalSendDiscovery.SCAN_GRACE_MILLIS], and scan only if nobody was seen meanwhile. */
    IF_SILENT,
    /** Only announce. */
    NONE,
}

/** What to do with a received multicast datagram. Both fields are null if it is to be ignored. */
class DatagramAction(
    /** The device that sent it, to be recorded in the [PeerRegistry]. */
    val peer: LocalSendPeer?,
    /** The answer to send, only for datagrams that ask for one and only while BeamOver's server is running. */
    val answer: RegisterCall?,
)

/**
 * Discovery without sockets: what to send, how to read what arrives, and what to do next.
 *
 * How LocalSend devices find each other:
 * 1. A device sends its [announcement] to the multicast group, three times ([announceDelayMillis]),
 *    at start and on every refresh. There is no periodic beacon.
 * 2. Every device that hears it answers with `POST /api/localsend/v2/register` to the sender's
 *    address and announced port ([onDatagram]). Both sides now know each other: the announcer
 *    from the request body, the answerer from the response.
 * 3. If nobody was found that way, a device probes every address of its /24 with the same
 *    register request ([scanCandidates], [probe]).
 *
 * LocalSend 1.18 and 1.19 only list a device after an HTTPS register exchange with it succeeded within
 * [REGISTER_TIMEOUT_MILLIS]. Scans go to the scanner's own port, so a server on a port other than
 * [LocalSend.DEFAULT_PORT] is only found through multicast.
 */
object LocalSendDiscovery {
    /** The IPv4 group. It lies in 224.0.0.0/24 because some Android devices receive nothing else. */
    const val MULTICAST_GROUP = "224.0.0.167"
    const val MULTICAST_PORT = LocalSend.DEFAULT_PORT

    /** Datagrams must not leave the local network. */
    const val MULTICAST_TTL = 1

    /** How many datagrams one announcement consists of. */
    const val ANNOUNCE_COUNT = 3

    /**
     * Both app generations give a register request 500 ms in discovery. A server that takes longer
     * to accept, finish the TLS handshake and answer is not found.
     */
    const val REGISTER_TIMEOUT_MILLIS = 500L

    /** How long LocalSend 1.18 waits for answers to its announcement before it starts scanning. */
    const val SCAN_GRACE_MILLIS = 1_000L

    /** How many scan probes both app generations run at the same time. */
    const val SCAN_CONCURRENCY = 50

    private val ANNOUNCE_DELAYS = longArrayOf(0, 500, 2_000)

    /**
     * How long to wait before sending datagram [index] (0 until [ANNOUNCE_COUNT]) of an
     * announcement, counted from the previous one. A single datagram is easily lost, and devices that
     * just joined the network may not be listening yet.
     */
    fun announceDelayMillis(index: Int): Long = ANNOUNCE_DELAYS[index.coerceIn(0, ANNOUNCE_COUNT - 1)]

    /** The datagram that asks every LocalSend device on the network to register with BeamOver. */
    fun announcement(local: DeviceInfo): ByteArray = LocalSendWire.encodeAnnouncement(local, announce = true)

    /** Parses a datagram, or returns null if it is not a LocalSend message. */
    fun parseDatagram(datagram: ByteArray, length: Int): DeviceInfo? =
        LocalSendWire.decodeDeviceInfo(if (length == datagram.size) datagram else datagram.copyOf(length.coerceIn(0, datagram.size)))

    /**
     * Decides what a received datagram means.
     *
     * Ignored are: anything unparsable, BeamOver's own datagrams (multicast loops back; they are
     * recognised by fingerprint), and protocol 1 devices (LocalSend ≤ 1.8), which announce
     * neither port nor protocol and cannot be talked to. So is anything from outside [networks]: a
     * forged source must not make BeamOver connect to other hosts.
     *
     * @param sourceAddress the address the datagram came from; the peer's server is reachable there.
     * @param networks the networks of this device ("192.168.178.23/24")
     * @param serverRunning whether BeamOver's own server accepts connections right now. Without it no
     *   answer is produced: the answer would advertise a port nobody listens on.
     */
    fun onDatagram(local: DeviceInfo, datagram: ByteArray, length: Int, sourceAddress: String, networks: List<String>, serverRunning: Boolean, nowMillis: Long): DatagramAction {
        val info = if (Ipv4.isIn(sourceAddress, networks)) parseDatagram(datagram, length) else null
        if (info == null || !LocalSend.speaksV2(info.version) || LocalSendCertificate.sameFingerprint(info.fingerprint, local.fingerprint)) {
            return DatagramAction(null, null)
        }
        val peer = LocalSendPeer.from(info, sourceAddress, info.fingerprint, verified = false, nowMillis = nowMillis)
        if (!info.wantsAnswer || !serverRunning) return DatagramAction(peer, null)
        val answer = RegisterCall(
            address = peer.address,
            port = peer.port,
            https = peer.https,
            expectedFingerprint = peer.fingerprint.takeIf { peer.https && it.isNotEmpty() },
            request = registerRequest(local, peer.address, peer.port),
            udpFallback = LocalSendWire.encodeAnnouncement(local, announce = false),
            timeoutMillis = REGISTER_TIMEOUT_MILLIS,
        )
        return DatagramAction(peer, answer)
    }

    /**
     * The addresses a subnet scan should probe for a device at [address] with [prefixLength].
     *
     * Like LocalSend, at most the 256 addresses that share the first three octets with the own
     * address are scanned, however large the network is; smaller networks are scanned completely.
     * The own address is left out, and so are the network's own network and broadcast addresses.
     * Returns an empty list if [address] is not IPv4.
     */
    fun scanCandidates(address: String, prefixLength: Int): List<String> {
        val own = Ipv4.parse(address) ?: return emptyList()
        val prefix = prefixLength.coerceIn(0, 32)
        val networkMask = Ipv4.mask(prefix)
        val network = own and networkMask
        val broadcast = network or (networkMask xor 0xFFFFFFFFL)
        val windowMask = Ipv4.mask(maxOf(prefix, 24))
        val first = own and windowMask
        val last = first or (windowMask xor 0xFFFFFFFFL)
        // /31 and /32 have no network or broadcast address to leave out.
        val hasReserved = prefix <= 30
        return (first..last)
            .filter { it != own && !(hasReserved && (it == network || it == broadcast)) }
            .map(Ipv4::format)
    }

    /**
     * One probe of a subnet scan, or of a known address such as a remembered device. Scan
     * [LocalSend.DEFAULT_PORT] with HTTPS, which is where LocalSend listens unless the user changed it.
     * The peer's certificate is not known yet, so none is pinned.
     */
    fun probe(local: DeviceInfo, address: String, port: Int, https: Boolean): RegisterCall =
        RegisterCall(address, port, https, null, registerRequest(local, address, port), null, REGISTER_TIMEOUT_MILLIS)

    /**
     * A probe that only asks who is there (`GET info`) and leaves no trace on the other side: for a Mac
     * where the official LocalSend app already receives, so that this computer is not listed twice.
     * [onRegisterResponse] reads the response.
     */
    fun infoProbe(local: DeviceInfo, address: String, port: Int, https: Boolean): RegisterCall =
        RegisterCall(address, port, https, null, infoRequest(local, address, port), null, REGISTER_TIMEOUT_MILLIS)

    /**
     * The register request that checks a device which registered with BeamOver without proof, see
     * [DialBacks]. Pinned to the fingerprint it claims: whoever answers with it is that device, and
     * the response, a verified sighting, may then also move it to this address in the [PeerRegistry].
     */
    fun dialBack(local: DeviceInfo, peer: LocalSendPeer): RegisterCall =
        RegisterCall(peer.address, peer.port, peer.https, peer.fingerprint, registerRequest(local, peer.address, peer.port), null, REGISTER_TIMEOUT_MILLIS)

    /**
     * Reads the response to a [RegisterCall].
     *
     * @param certificateFingerprint the fingerprint of the certificate the server presented
     *   ([LocalSendCertificate.fingerprint]), or null without TLS. Over HTTPS it is the peer's
     *   identity; the fingerprint in the body then counts for nothing.
     * @return the peer to record, or null if the answer is not a LocalSend device or is BeamOver itself
     *   (LocalSend ≤ 1.17 answers 412 to its own fingerprint, 1.18 answers 200 with it).
     */
    fun onRegisterResponse(local: DeviceInfo, call: RegisterCall, status: Int, body: ByteArray, certificateFingerprint: String?, nowMillis: Long): LocalSendPeer? {
        if (status != 200) return null
        val info = LocalSendWire.decodeDeviceInfo(body) ?: return null
        val fingerprint = if (call.https) certificateFingerprint ?: call.expectedFingerprint ?: info.fingerprint else info.fingerprint
        if (LocalSendCertificate.sameFingerprint(fingerprint, local.fingerprint)) return null
        // The response names neither port nor protocol; they are the ones the request went to.
        val reached = info.copy(port = call.port, scheme = if (call.https) LocalSend.SCHEME_HTTPS else LocalSend.SCHEME_HTTP)
        return LocalSendPeer.from(reached, call.address, fingerprint, verified = call.https && (certificateFingerprint != null || call.expectedFingerprint != null), nowMillis = nowMillis)
    }

    /**
     * Whether to start the subnet scan: only if no peer was seen since the announcement began.
     * Compare [PeerRegistry.sightings] from before the announcement with its value
     * [SCAN_GRACE_MILLIS] later. Any sighting proves that multicast works on this network.
     */
    fun shouldScan(sightingsBefore: Int, sightingsNow: Int): Boolean = sightingsNow == sightingsBefore

    /**
     * When a discovery round scans the subnet.
     *
     * The first round scans at once: some devices never hear BeamOver's multicast (no entitlement on
     * iOS, networks that filter it). So does every round until a datagram arrived on the group
     * ([multicastHeard], own looped-back ones count); an open group is no proof, iOS reports one without
     * the entitlement as ready. Otherwise every [scanEvery]th round scans if nobody was seen ([shouldScan]).
     *
     * @param round 0 when discovery started, the network changed or the user asked to refresh.
     */
    fun scanPlan(round: Int, multicastHeard: Boolean, scanEvery: Int = 1): ScanPlan = when {
        round == 0 || !multicastHeard -> ScanPlan.NOW
        scanEvery <= 1 || round % scanEvery == 0 -> ScanPlan.IF_SILENT
        else -> ScanPlan.NONE
    }

    /**
     * The order in which a scan probes [candidates]: addresses where LocalSend devices were seen
     * before ([preferred]) first, so that they are in the first wave of [SCAN_CONCURRENCY] probes.
     * Preferred addresses outside [candidates] are left out (another network).
     */
    fun scanOrder(candidates: List<String>, preferred: List<String>): List<String> {
        val window = candidates.toSet()
        val first = LinkedHashSet<String>()
        for (address in preferred) {
            val normalized = LocalSendAddress.normalize(address)
            if (normalized in window) first += normalized
        }
        return first.toList() + candidates.filter { it !in first }
    }

    /** The register request for [local] as complete HTTP bytes. */
    fun registerRequest(local: DeviceInfo, address: String, port: Int): ByteArray =
        HttpCodec.request("POST", address, port, LocalSend.PATH_REGISTER, HttpCodec.JSON, LocalSendWire.encodeRegister(local), keepAlive = false)

    /** `GET info` for [local] as complete HTTP bytes. */
    fun infoRequest(local: DeviceInfo, address: String, port: Int): ByteArray =
        HttpCodec.request("GET", address, port, HttpCodec.target(LocalSend.PATH_INFO, mapOf("fingerprint" to local.fingerprint)), null, ByteArray(0), keepAlive = false)
}
