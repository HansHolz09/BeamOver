package dev.hansholz.beamover.localsend

import dev.hansholz.beamover.core.Format
import kotlin.native.HiddenFromObjC
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/** Only used to pick an icon. Unknown values read as [DESKTOP], like the official app does. */
@Serializable(with = DeviceTypeSerializer::class)
enum class DeviceType(val wire: String) {
    MOBILE("mobile"), DESKTOP("desktop"), WEB("web"), HEADLESS("headless"), SERVER("server");

    @HiddenFromObjC companion object {
        fun fromWire(value: String?): DeviceType {
            val wanted = value?.trim()?.lowercase()
            return entries.firstOrNull { it.wire == wanted } ?: DESKTOP
        }
    }
}

internal object DeviceTypeSerializer : KSerializer<DeviceType> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("LocalSendDeviceType", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: DeviceType) = encoder.encodeString(value.wire)
    override fun deserialize(decoder: Decoder): DeviceType = DeviceType.fromWire(decoder.decodeString())
}

/**
 * A device's description of itself, in datagrams, requests and responses. They only differ in which
 * optional fields are present (see the encoders in [LocalSendWire]). Parsing is lenient, because
 * LocalSend 1.17 and 1.18 disagree on what is required.
 */
@Serializable
data class DeviceInfo(
    val alias: String = "",
    val version: String = LocalSend.LEGACY_VERSION,
    val deviceModel: String? = null,
    val deviceType: DeviceType = DeviceType.DESKTOP,
    /**
     * With HTTPS the SHA-256 of the device's certificate ([LocalSendCertificate.fingerprint]),
     * with plain HTTP a random string. Over HTTPS the certificate seen in the handshake is the
     * real identity and this value is only a claim.
     */
    val fingerprint: String = "",
    /** Port of the device's HTTP(S) server. Absent in register and info responses. */
    val port: Int? = null,
    /** "http" or "https". Absent in register and info responses. */
    @SerialName("protocol") val scheme: String? = null,
    /** Whether the device currently offers files for download in a browser. BeamOver never does. */
    val download: Boolean = false,
    /** Multicast only: true asks every listener to answer, false marks the datagram as such an answer. */
    val announce: Boolean? = null,
    /** The protocol 1 name of [announce]; LocalSend 1.17 still sends both. */
    val announcement: Boolean? = null,
    /**
     * Not part of LocalSend, which ignores unknown keys: the [dev.hansholz.beamover.core.PeerDirectory.keyOf]
     * of the BeamOver device behind this description. Other BeamOver devices then list it only once.
     */
    val beamOverId: String? = null,
) {
    /** [port] if it is a usable port number, otherwise the default port. */
    val effectivePort: Int get() = port?.takeIf { it in 1..65535 } ?: LocalSend.DEFAULT_PORT

    /** HTTPS is LocalSend's default, so only an explicit "http" means plain HTTP. */
    val isHttps: Boolean get() = !scheme.equals(LocalSend.SCHEME_HTTP, ignoreCase = true)

    /** True if this multicast datagram wants an answer. */
    val wantsAnswer: Boolean get() = announce == true || announcement == true

    val displayName: String get() = shownName(alias, deviceModel)

    @HiddenFromObjC companion object {
        /** BeamOver's own description. */
        fun local(alias: String, deviceModel: String?, deviceType: DeviceType, fingerprint: String, port: Int, https: Boolean, beamOverId: String? = null): DeviceInfo =
            DeviceInfo(
                alias = alias,
                version = LocalSend.PROTOCOL_VERSION,
                deviceModel = deviceModel,
                deviceType = deviceType,
                fingerprint = fingerprint,
                port = port,
                scheme = if (https) LocalSend.SCHEME_HTTPS else LocalSend.SCHEME_HTTP,
                beamOverId = beamOverId,
            )
    }
}

/** What to show for a device: its alias, or its model if the alias is blank. */
internal fun shownName(alias: String, deviceModel: String?): String =
    Format.safeDisplayName(alias).ifEmpty { Format.safeDisplayName(deviceModel.orEmpty()) }.ifEmpty { "LocalSend" }
