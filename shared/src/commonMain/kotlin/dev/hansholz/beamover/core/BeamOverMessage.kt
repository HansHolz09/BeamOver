package dev.hansholz.beamover.core

import kotlin.native.HiddenFromObjC
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * What two devices say to each other inside a [dev.hansholz.beamover.crypto.SecureChannel]. Who said it is
 * the channel's authenticated peer, never something in the message. A message about a session is valid
 * from every channel with that session's peer, and ignored from others.
 */
@Serializable
sealed class BeamOverMessage {
    @Serializable
    @SerialName("text")
    data class Text(
        @SerialName("plain") val plain: String,
        /** The HTML subset of [RichText], or null for plain text. */
        @SerialName("html") val html: String? = null,
    ) : BeamOverMessage() { @HiddenFromObjC companion object }

    /** Receiver to sender: the text arrived. */
    @Serializable
    @SerialName("ack")
    data object Ack : BeamOverMessage()

    /**
     * Sender to receiver: "I want to send these files". By [route]:
     *  - [Route.LAN]: the sender listens on [endpoint] in the shared network.
     *  - [Route.SENDER_HOTSPOT]: the sender hosts [wifi]; join it and connect to [endpoint].
     *  - [Route.RECEIVER_HOTSPOT]: please host a network and answer with [HotspotReady].
     *  - [Route.AWARE]: [wifi] carries the service name (as SSID) and data-path passphrase of the sender's
     *    Wi-Fi Aware service, which announces the port itself.
     *  - [Route.BLUETOOTH]: please open an L2CAP channel and answer with [ChannelReady].
     *  - [Route.PEER_WIFI]: please listen on peer-to-peer Wi-Fi and answer with [PeerWifiReady].
     */
    @Serializable
    @SerialName("offer")
    data class Offer(
        @SerialName("sid") val sessionId: String,
        /** Secret of this session ([Ids.streamKey]) for [dev.hansholz.beamover.crypto.StreamKeys]. Never log or store it. */
        @SerialName("key") val key: String,
        @SerialName("files") val files: List<FileMeta>,
        @SerialName("route") val route: Route,
        @SerialName("ep") val endpoint: TcpEndpoint? = null,
        @SerialName("wifi") val wifi: WifiCredentials? = null,
        /**
         * The connection of this session broke while the files were on their way: the same session, key
         * and files again, over any route. The receiver does not ask its user a second time, and the
         * stream begins with where to go on ([StreamWire.resumeAt]). Only for receivers with [Caps.resume].
         */
        @SerialName("rs") val resume: Boolean = false,
    ) : BeamOverMessage() {
        /** Without the key, so that no log gets it. */
        override fun toString(): String = "Offer(sessionId=$sessionId, files=${files.size}, route=$route, resume=$resume)"

        @HiddenFromObjC companion object
    }

    /** Receiver to sender: I host this network and listen on [endpoint]. */
    @Serializable
    @SerialName("hotspot")
    data class HotspotReady(
        @SerialName("sid") val sessionId: String,
        @SerialName("wifi") val wifi: WifiCredentials,
        @SerialName("ep") val endpoint: TcpEndpoint,
    ) : BeamOverMessage() { @HiddenFromObjC companion object }

    /**
     * The route [failed] did not work for me.
     *  - Receiver to sender: offer the session again on another route.
     *  - Sender to receiver, before the next offer: I could not join the network you host. The receiver
     *    learns about its hotspot from it ([HotspotRecord]).
     */
    @Serializable
    @SerialName("fallback")
    data class NeedHotspot(
        @SerialName("sid") val sessionId: String,
        @SerialName("r") val failed: Route,
        /** The network was not found at all, as opposed to other errors. */
        @SerialName("u") val unseen: Boolean = false,
        /** The receiver's radio serves another transfer. That says nothing about the route: do not record a failure. */
        @SerialName("b") val busy: Boolean = false,
    ) : BeamOverMessage() { @HiddenFromObjC companion object }

    /** Receiver to sender for [Route.BLUETOOTH]: I listen on this L2CAP channel. */
    @Serializable
    @SerialName("l2cap")
    data class ChannelReady(
        @SerialName("sid") val sessionId: String,
        @SerialName("psm") val psm: Int,
    ) : BeamOverMessage() { @HiddenFromObjC companion object }

    /** Receiver to sender for [Route.PEER_WIFI]: I listen as the Bonjour service [service], a random name for this session. */
    @Serializable
    @SerialName("peerwifi")
    data class PeerWifiReady(
        @SerialName("sid") val sessionId: String,
        @SerialName("svc") val service: String,
    ) : BeamOverMessage() { @HiddenFromObjC companion object }

    /** Either side: give up. The other one words a known [code] itself and shows [reason] otherwise. */
    @Serializable
    @SerialName("fail")
    data class Failure(
        @SerialName("sid") val sessionId: String,
        /** In the language of who sends it. */
        @SerialName("why") val reason: String,
        /** [FailureCode.wire], if there is one for it. */
        @SerialName("c") val code: String? = null,
    ) : BeamOverMessage() {
        val failureCode: FailureCode? get() = FailureCode.fromWire(code)

        @HiddenFromObjC companion object
    }

    @HiddenFromObjC companion object
}

@Serializable
data class FileMeta(
    @SerialName("n") val name: String,
    @SerialName("s") val size: Long,
    @SerialName("m") val mime: String? = null,
) { @HiddenFromObjC companion object }

@Serializable
data class WifiCredentials(
    @SerialName("ssid") val ssid: String,
    @SerialName("pw") val passphrase: String,
    /** null = WPA2 (or WPA2/WPA3 transition), "wpa3" = WPA3 only. */
    @SerialName("sec") val security: String? = null,
    /** Channel in MHz if the host knows it (Wi-Fi Direct groups). */
    @SerialName("f") val frequency: Int? = null,
    /** P2P device address of a Wi-Fi Direct group owner ("aa:bb:cc:dd:ee:ff"). */
    @SerialName("go") val owner: String? = null,
    /**
     * IPv6 link-local address of a Wi-Fi Direct group owner, without a zone: reachable as soon as the
     * joiner is in the group, IPv4 only once DHCP is through.
     */
    @SerialName("l6") val linkLocal: String? = null,
) {
    override fun toString(): String = "WifiCredentials(ssid=$ssid)"

    @HiddenFromObjC companion object
}

/** Where the data channel can be reached. */
@Serializable
data class TcpEndpoint(
    @SerialName("ip") val addresses: List<String>,
    @SerialName("port") val port: Int,
) { @HiddenFromObjC companion object }

/** How file bytes travel. */
@Serializable
enum class Route {
    @SerialName("lan") LAN,
    @SerialName("sh") SENDER_HOTSPOT,
    @SerialName("rh") RECEIVER_HOTSPOT,
    /** Between Androids over Wi-Fi Aware (NAN): no hotspot, no dialog, the Wi-Fi connection stays up. */
    @SerialName("aw") AWARE,
    /** A Bluetooth LE L2CAP channel, on every platform pair: slow, but nothing to set up and no Wi-Fi needed. */
    @SerialName("bt") BLUETOOTH,
    /** Between Apple devices over their peer-to-peer Wi-Fi (AWDL, what AirDrop uses). */
    @SerialName("pw") PEER_WIFI;

    @HiddenFromObjC companion object
}
