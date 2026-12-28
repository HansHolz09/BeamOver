package dev.hansholz.beamover.core

import dev.hansholz.beamover.crypto.SecureChannel
import kotlin.native.HiddenFromObjC
import kotlinx.serialization.json.Json

/**
 * BeamOver's own protocol, version 1. Every device is a Bluetooth LE peripheral (advertising
 * [SERVICE_UUID]) and a central (scanning for it) at once. The sender connects, over Bluetooth or the LAN
 * ([LanControl]), and both sides set up a [SecureChannel]; no [BeamOverMessage] travels outside of one.
 * Texts go through it completely; for files it agrees on a [Route], see [StreamWire].
 */
object BeamOverProtocol {
    const val VERSION = 1
    const val SERVICE_UUID = "F64D6120-3A1E-4E69-B03B-69B27A406750"
    /** Read: [PublicInfo] as JSON. */
    const val INFO_UUID = "F64D6121-3A1E-4E69-B03B-69B27A406750"
    /** Write without response: central to peripheral, chunks of [Frames]. */
    const val INBOX_UUID = "F64D6122-3A1E-4E69-B03B-69B27A406750"
    /** Notify: peripheral to central, chunks of [Frames]. */
    const val OUTBOX_UUID = "F64D6123-3A1E-4E69-B03B-69B27A406750"
    const val CCCD_UUID = "00002902-0000-1000-8000-00805F9B34FB"

    /** The ATT MTU Android asks for; iOS negotiates on its own. */
    const val PREFERRED_MTU = 517

    /** Limits of the [PeerInfo] in the handshake, whose messages must fit into [SecureChannel.MAX_HANDSHAKE_FRAME]. */
    private const val MAX_PEER_NAME_BYTES = 60
    private const val MAX_PEER_NETWORKS = 4

    @HiddenFromObjC val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        explicitNulls = false
        classDiscriminator = "t"
    }

    fun encodeInfo(info: PublicInfo): String = json.encodeToString(PublicInfo.serializer(), info)
    fun decodeInfo(text: String): PublicInfo? = runCatching { json.decodeFromString(PublicInfo.serializer(), text) }.getOrNull()

    internal fun encodePeer(info: PeerInfo): ByteArray {
        val bounded = info.copy(name = Utf8.cut(info.name, MAX_PEER_NAME_BYTES), networks = info.networks.take(MAX_PEER_NETWORKS))
        return json.encodeToString(PeerInfo.serializer(), bounded).encodeToByteArray()
    }

    internal fun decodePeer(body: ByteArray): PeerInfo? =
        runCatching { json.decodeFromString(PeerInfo.serializer(), body.decodeToString()) }.getOrNull()

    /** Internal, so that no platform can send a message that is not encrypted. */
    internal fun encodeMessage(message: BeamOverMessage): ByteArray =
        Frames.encodePayload(json.encodeToString(BeamOverMessage.serializer(), message).encodeToByteArray())

    internal fun decodeMessage(payload: ByteArray): BeamOverMessage? = runCatching {
        json.decodeFromString(BeamOverMessage.serializer(), Frames.decodePayload(payload).decodeToString())
    }.getOrNull()
}
