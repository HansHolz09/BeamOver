package dev.hansholz.beamover.core

import kotlin.native.HiddenFromObjC
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.nullable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

enum class Platform { @SerialName("android") ANDROID, @SerialName("ios") IOS }

/**
 * A device's description of itself, exchanged inside the handshake: whoever sent it proved to be [id].
 * That holds only for the one a [dev.hansholz.beamover.crypto.SecureChannel] returned.
 */
@Serializable
data class PeerInfo(
    @SerialName("v") val version: Int = BeamOverProtocol.VERSION,
    /** [dev.hansholz.beamover.crypto.DeviceId] of the device's static key. */
    @SerialName("id") val id: String,
    @SerialName("n") val name: String,
    @SerialName("os") val platform: Platform,
    /** IPv4 networks of the device's LAN interfaces, e.g. "192.168.178.23/24". */
    @SerialName("net") val networks: List<String> = emptyList(),
    @SerialName("c") val caps: Caps = Caps(),
    /** For the icon; null for a kind this version does not know. */
    @Serializable(with = DeviceKindSerializer::class)
    @SerialName("k") val kind: DeviceKind? = null,
) {
    /** What the INFO characteristic shows of it to everyone. */
    fun publicInfo(): PublicInfo = PublicInfo(version, id, name, platform, kind)

    @HiddenFromObjC companion object
}

/**
 * Content of the INFO characteristic, which names devices whose advert carries no name. Anyone can
 * claim anything in it, so it is only good for the device list.
 */
@Serializable
data class PublicInfo(
    @SerialName("v") val version: Int = BeamOverProtocol.VERSION,
    @SerialName("id") val id: String,
    @SerialName("n") val name: String,
    @SerialName("os") val platform: Platform,
    @Serializable(with = DeviceKindSerializer::class)
    @SerialName("k") val kind: DeviceKind? = null,
) { @HiddenFromObjC companion object }

/** What kind of device a peer is, for its icon. */
enum class DeviceKind(val wire: String) {
    PHONE("phone"),
    TABLET("tablet"),
    COMPUTER("computer"),
    ;

    companion object {
        fun fromWire(wire: String?): DeviceKind? = wire?.trim()?.lowercase()?.let { w -> entries.firstOrNull { it.wire == w } }

        /** Android's own limit between the layouts of phones and tablets. */
        fun ofAndroid(smallestScreenWidthDp: Int): DeviceKind = if (smallestScreenWidthDp >= 600) TABLET else PHONE
    }
}

/** An enum's own serializer would fail the whole object for an unknown value; this one reads it as null. */
internal object DeviceKindSerializer : KSerializer<DeviceKind?> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("BeamOverDeviceKind", PrimitiveKind.STRING).nullable

    @OptIn(ExperimentalSerializationApi::class)
    override fun serialize(encoder: Encoder, value: DeviceKind?) {
        if (value == null) encoder.encodeNull() else encoder.encodeString(value.wire)
    }

    @OptIn(ExperimentalSerializationApi::class)
    override fun deserialize(decoder: Decoder): DeviceKind? =
        if (decoder.decodeNotNullMark()) DeviceKind.fromWire(decoder.decodeString()) else decoder.decodeNull()
}
