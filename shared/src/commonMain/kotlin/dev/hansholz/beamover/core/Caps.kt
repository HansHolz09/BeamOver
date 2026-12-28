package dev.hansholz.beamover.core

import kotlin.native.HiddenFromObjC
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * What a device can do for file routes, part of its [PeerInfo]. The sender plans all routes with it
 * before the first offer ([RoutePlanner.ladder]), so that none is tried that cannot work.
 */
@Serializable
data class Caps(
    /** Wi-Fi Aware is supported and available right now (Wi-Fi on, permission granted). */
    @SerialName("aw") val aware: Boolean = false,
    /** Hosting a local-only hotspot keeps the normal Wi-Fi connection (STA + AP concurrency). */
    @SerialName("sa") val staAp: Boolean = false,
    @SerialName("g5") val band5: Boolean = false,
    /** Whether peers find and join the network this device hosts; null if not known yet. See [HotspotRecord]. */
    @SerialName("hs") val hotspot: Boolean? = null,
    /**
     * Hosts a Wi-Fi Direct group instead of a local-only hotspot, which on this device does not radiate
     * (Pixel Tablet: without telephony the driver falls back to the world regulatory domain).
     */
    @SerialName("dg") val directHost: Boolean = false,
    /** Hosts Wi-Fi Direct groups and joins them by name and channel, quickly and without a dialog. Android only. */
    @SerialName("p2") val p2p: Boolean = false,
    /** Can receive files over a Bluetooth LE L2CAP channel ([Route.BLUETOOTH]). */
    @SerialName("l2") val l2cap: Boolean = false,
    @SerialName("wf") val wifiOn: Boolean = true,
    /** Can join a network the peer hosts. False on a Mac where switching networks needs an administrator. */
    @SerialName("jn") val join: Boolean = true,
    /** Channel of this device's Wi-Fi connection in MHz; 0 = not connected or unknown. See [RoutePlanner.groupChannel]. */
    @SerialName("ch") val channel: Int = 0,
    /** Can receive files over Apple's peer-to-peer Wi-Fi ([Route.PEER_WIFI]). */
    @SerialName("pw") val peerWifi: Boolean = false,
    /** Goes on with a transfer whose connection broke ([BeamOverMessage.Offer.resume]). */
    @SerialName("rs") val resume: Boolean = false,
    /** Can move a running transfer to a second connection ([StreamControl], [RouteContest]). */
    @SerialName("mv") val moves: Boolean = false,
) { @HiddenFromObjC companion object }
