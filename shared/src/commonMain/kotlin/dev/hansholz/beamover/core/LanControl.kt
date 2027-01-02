package dev.hansholz.beamover.core

import dev.hansholz.beamover.crypto.DeviceId
import dev.hansholz.beamover.crypto.SecureChannel
import dev.hansholz.beamover.crypto.bigEndianInt
import dev.hansholz.beamover.crypto.toBigEndian

/**
 * BeamOver on the local network, next to Bluetooth.
 *
 * **Discovery**: every reachable device registers the DNS-SD service [TYPE] with a TXT record that is enough
 * to list it and to connect without resolving ([txt], [parse]). Anyone can announce such a record.
 *
 * **Control channel**: the port in it is a TCP listener for a [SecureChannel]. Each side sends [PREAMBLE]
 * once, in front of its first frame; every frame is `[u32 BE length][frame]`.
 */
object LanControl {
    const val TYPE = "_beamover._tcp"

    /** Version of the TXT record and the channel. Records of newer ones are ignored. */
    const val VERSION = 1

    /** "BOVR": a connection that begins with anything else is dropped at once. */
    val PREAMBLE: ByteArray = byteArrayOf(0x42, 0x4F, 0x56, 0x52)

    const val HEADER = 4

    /** A TXT entry holds 255 bytes in all. */
    const val MAX_NAME_BYTES = 60
    private const val MAX_ADDRESSES = 4

    /** The DNS-SD instance name; mDNS renames it if there is another one. */
    fun instanceName(id: String): String = "BeamOver " + (PeerDirectory.keyOf(id) ?: id.take(8))

    fun txt(info: PeerInfo, addresses: List<String>, port: Int): Map<String, String> = buildMap {
        put("v", VERSION.toString())
        put("id", info.id)
        put("n", Utf8.cut(info.name, MAX_NAME_BYTES))
        info.kind?.let { put("k", it.wire) }
        put("os", if (info.platform == Platform.ANDROID) "android" else "ios")
        if (addresses.isNotEmpty()) put("a", addresses.take(MAX_ADDRESSES).joinToString(","))
        put("p", port.toString())
    }

    /**
     * A record read back, with what the resolver found for what it lacks; null if it is not a usable one of BeamOver.
     * Only addresses in [networks], those of this device, count: a record must not make it connect anywhere else.
     */
    fun parse(txt: Map<String, String>, networks: List<String>, fallbackAddresses: List<String> = emptyList(), fallbackPort: Int = 0): LanAdvert? {
        val version = txt["v"]?.toIntOrNull()?.takeIf { it in 1..VERSION } ?: return null
        val id = txt["id"]?.takeIf(DeviceId::isValid) ?: return null
        val key = PeerDirectory.keyOf(id) ?: return null
        val name = txt["n"]?.trim().orEmpty().ifEmpty { return null }
        val platform = when (txt["os"]) {
            "android" -> Platform.ANDROID
            "ios" -> Platform.IOS
            else -> null
        }
        val listed = txt["a"].orEmpty().split(',').map { it.trim() }
        val addresses = (listed + fallbackAddresses).filter { Ipv4.isIn(it, networks) }.distinct().ifEmpty { return null }
        val port = txt["p"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: fallbackPort.takeIf { it in 1..65535 } ?: return null
        return LanAdvert(id, key, name, platform, DeviceKind.fromWire(txt["k"]), addresses, port, version)
    }

    fun isPreamble(bytes: ByteArray): Boolean = bytes.contentEquals(PREAMBLE)

    /** A frame of the channel with its length in front. */
    fun frame(payload: ByteArray): ByteArray = ByteArray(HEADER + payload.size).also {
        payload.size.toBigEndian(it, 0)
        payload.copyInto(it, HEADER)
    }

    /** Length of the frame behind [header]; -1 if it is none or longer than [maxFrame] ([SecureChannel.maxFrame]): then close. */
    fun frameLength(header: ByteArray, maxFrame: Int): Int {
        if (header.size < HEADER) return -1
        val length = header.bigEndianInt(0)
        return if (length in 1..maxFrame) length else -1
    }
}

/** A device as its DNS-SD record describes it: claims, good for the list and for where to connect. */
data class LanAdvert(
    val id: String,
    /** [PeerDirectory.keyOf] the [id]: what Bluetooth adverts carry, and what sightings are merged by. */
    val key: String,
    val name: String,
    val platform: Platform?,
    val kind: DeviceKind?,
    /** IPv4 addresses of the device's LAN interfaces, best first. */
    val addresses: List<String>,
    val port: Int,
    val version: Int,
)
