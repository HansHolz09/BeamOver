package dev.hansholz.beamover.core

import dev.hansholz.beamover.crypto.ConstantTime

/** Checks what peers send before anything uses it: a valid channel only says who they are, not that they mean well. */
object OfferValidator {
    private val keyRegex = Regex("^[0-9a-f]{64}$")
    private val serviceRegex = Regex("^[0-9A-Za-z-]{8,63}$")
    /** Peers choose session ids, and here they become keys and history ids. */
    private val sessionRegex = Regex("^[0-9a-fA-F-]{1,64}$")
    private val macRegex = Regex("^[0-9a-fA-F]{2}(:[0-9a-fA-F]{2}){5}$")
    private val linkLocalRegex = Regex("fe80:[0-9a-fA-F:]{2,34}")
    private const val MAX_ADDRESSES = 16
    const val MAX_FILES = 5_000

    /**
     * Largest size of a single offered file (128 TiB). It keeps the total of any allowed number of files
     * inside a Long: an overflow would turn negative and slip past the free-space check.
     */
    const val MAX_FILE_BYTES = 1L shl 47

    fun isFileSize(size: Long): Boolean = size in 0..MAX_FILE_BYTES

    /**
     * Longest text kept from a [BeamOverMessage.Text], plain and HTML together, in characters. Texts
     * arrive without a question, and each one lands in the history.
     */
    const val MAX_TEXT_CHARS = 256 * 1024

    /** [text] within [MAX_TEXT_CHARS]: the formatting goes first, then the plain text is cut. */
    fun clamp(text: BeamOverMessage.Text): BeamOverMessage.Text {
        if (text.plain.length + (text.html?.length ?: 0) <= MAX_TEXT_CHARS) return text
        return text.copy(plain = clamp(text.plain), html = null)
    }

    /** The first [MAX_TEXT_CHARS] of [plain], never cut inside a surrogate pair. */
    fun clamp(plain: String): String {
        if (plain.length <= MAX_TEXT_CHARS) return plain
        return plain.substring(0, if (plain[MAX_TEXT_CHARS - 1].isHighSurrogate()) MAX_TEXT_CHARS - 1 else MAX_TEXT_CHARS)
    }

    /** Null if the offer is well-formed. */
    fun check(offer: BeamOverMessage.Offer): ValidationError? {
        if (!keyRegex.matches(offer.key) || !sessionRegex.matches(offer.sessionId)) return ValidationError.INVALID_OFFER
        if (offer.files.isEmpty() || offer.files.size > MAX_FILES) return ValidationError.INVALID_FILE_LIST
        if (offer.files.any { !isFileSize(it.size) || it.name.isBlank() }) return ValidationError.INVALID_FILE_LIST
        return when (offer.route) {
            Route.LAN -> endpointError(offer.endpoint)
            Route.SENDER_HOTSPOT -> endpointError(offer.endpoint) ?: wifiError(offer.wifi)
            Route.AWARE -> wifiError(offer.wifi)
            Route.RECEIVER_HOTSPOT, Route.BLUETOOTH, Route.PEER_WIFI -> null
        }
    }

    /** Whether [offer] repeats the session of [earlier] (from the same peer, which the caller checks). */
    fun sameSession(offer: BeamOverMessage.Offer, earlier: BeamOverMessage.Offer): Boolean =
        offer.sessionId == earlier.sessionId && ConstantTime.equal(offer.key, earlier.key)

    fun check(ready: BeamOverMessage.HotspotReady): ValidationError? = endpointError(ready.endpoint) ?: wifiError(ready.wifi)

    fun check(ready: BeamOverMessage.ChannelReady): ValidationError? = if (ready.psm in 1..0xFFFF) null else ValidationError.INVALID_CHANNEL

    fun check(peerWifi: BeamOverMessage.PeerWifiReady): ValidationError? = if (serviceRegex.matches(peerWifi.service)) null else ValidationError.INVALID_CHANNEL

    internal fun check(other: StreamControl.Try): ValidationError? = when (other.route) {
        Route.LAN -> endpointError(other.endpoint)
        Route.PEER_WIFI -> if (other.service != null && serviceRegex.matches(other.service)) null else ValidationError.INVALID_CHANNEL
        else -> ValidationError.INVALID_OFFER
    }

    private fun endpointError(endpoint: TcpEndpoint?): ValidationError? = when {
        endpoint == null -> ValidationError.MISSING_ADDRESS
        endpoint.port !in 1024..65535 -> ValidationError.INVALID_PORT
        endpoint.addresses.isEmpty() || endpoint.addresses.size > MAX_ADDRESSES -> ValidationError.INVALID_ADDRESS
        endpoint.addresses.any { !Ipv4.isAddress(it) } -> ValidationError.INVALID_ADDRESS
        else -> null
    }

    private fun wifiError(wifi: WifiCredentials?): ValidationError? = when {
        wifi == null -> ValidationError.MISSING_WIFI
        wifi.ssid.isEmpty() || wifi.ssid.length > 64 -> ValidationError.INVALID_WIFI
        wifi.passphrase.length !in 8..63 -> ValidationError.INVALID_WIFI_PASSWORD
        wifi.owner != null && !macRegex.matches(wifi.owner) -> ValidationError.INVALID_WIFI
        wifi.linkLocal != null && !linkLocalRegex.matches(wifi.linkLocal) -> ValidationError.INVALID_WIFI
        wifi.frequency != null && wifi.frequency !in 2_400..7_200 -> ValidationError.INVALID_WIFI
        else -> null
    }
}
