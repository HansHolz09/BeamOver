package dev.hansholz.beamover.localsend

import dev.hansholz.beamover.core.Format
import dev.hansholz.beamover.core.PeerDirectory

/** A LocalSend device on the network, as last seen. Immutable; the registry replaces it on every sighting. */
data class LocalSendPeer(
    /** Uppercase certificate fingerprint (HTTPS) or the peer's random id (HTTP). The identity peers are merged by. */
    val fingerprint: String,
    val alias: String,
    val deviceModel: String?,
    val deviceType: DeviceType,
    /** The address the peer was seen at, which is where its server is reachable. */
    val address: String,
    val port: Int,
    val https: Boolean,
    /** Protocol version the peer announced, e.g. "2.1". */
    val version: String,
    /**
     * True if [fingerprint] was read from the peer's certificate in a TLS handshake at [address]
     * and [port], false if anyone on the network may have claimed it. See [PeerRegistry.record].
     */
    val verified: Boolean,
    val lastSeenMillis: Long,
    /** The BeamOver identity key a BeamOver device sends along ([DeviceInfo.beamOverId]); null for LocalSend itself. */
    val beamOverId: String? = null,
) {
    val displayName: String get() = shownName(alias, deviceModel)

    companion object {
        private const val MAX_VERSION = 16

        /** A peer from its self-description, seen at [address]. Missing port and protocol fall back to LocalSend's defaults. */
        fun from(info: DeviceInfo, address: String, fingerprint: String, verified: Boolean, nowMillis: Long): LocalSendPeer =
            LocalSendPeer(
                fingerprint = fingerprint.uppercase(),
                alias = Format.safeDisplayName(info.alias),
                deviceModel = info.deviceModel?.let(Format::safeDisplayName),
                deviceType = info.deviceType,
                address = LocalSendAddress.normalize(address),
                port = info.effectivePort,
                https = info.isHttps,
                version = info.version.take(MAX_VERSION),
                verified = verified,
                lastSeenMillis = nowMillis,
                beamOverId = PeerDirectory.keyOf(info.beamOverId),
            )
    }
}
