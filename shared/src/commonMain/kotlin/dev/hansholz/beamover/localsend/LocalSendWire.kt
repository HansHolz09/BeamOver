package dev.hansholz.beamover.localsend

import dev.hansholz.beamover.core.nfc
import kotlin.native.HiddenFromObjC
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * JSON encoding and decoding of the wire models. Decoders return null instead of throwing, so
 * input from the network can be handled without try/catch on either platform.
 */
@HiddenFromObjC
object LocalSendWire {
    val json: Json = Json {
        ignoreUnknownKeys = true
        // Quoted numbers and booleans, and null where a default exists, are accepted.
        isLenient = true
        coerceInputValues = true
        // Fields LocalSend 1.18 requires must always be written, absent optional ones left out.
        encodeDefaults = true
        explicitNulls = false
    }

    private const val MAX_FINGERPRINT = 128

    private val errorSerializer = MapSerializer(String.serializer(), String.serializer())

    /** Null also for a fingerprint that is none: peers are stored and compared by it, so it must not be just any text. */
    fun decodeDeviceInfo(body: ByteArray): DeviceInfo? = decode(DeviceInfo.serializer(), body)
        ?.takeIf { info -> info.fingerprint.length <= MAX_FINGERPRINT && info.fingerprint.all { it in '!'..'~' } }

    /** Body of a register request and the `info` of prepare-upload: everything except the multicast flags. */
    fun encodeRegister(info: DeviceInfo): ByteArray = encode(DeviceInfo.serializer(), info.copy(announce = null, announcement = null))

    /** Body of a register or info response, which carries neither port nor protocol. */
    fun encodeInfoResponse(info: DeviceInfo): ByteArray =
        encode(DeviceInfo.serializer(), info.copy(port = null, scheme = null, announce = null, announcement = null))

    /**
     * A multicast datagram. [announce] true asks for answers, false is the UDP answer old peers understand.
     * The protocol 1 flag `announcement` is not sent: every 2.x peer reads `announce`.
     */
    fun encodeAnnouncement(info: DeviceInfo, announce: Boolean): ByteArray =
        encode(DeviceInfo.serializer(), info.copy(announce = announce, announcement = null))

    fun encodePrepareUploadRequest(request: PrepareUploadRequest): ByteArray = encode(PrepareUploadRequest.serializer(), request)

    /**
     * Decodes a prepare-upload body. The key of each file in the map is authoritative for its id,
     * since that is what the upload request refers to later.
     */
    fun decodePrepareUploadRequest(body: ByteArray): PrepareUploadRequest? {
        val request = decode(PrepareUploadRequest.serializer(), body) ?: return null
        return request.copy(files = IdMap(request.files.map { (id, file) -> id to file.copy(id = id, fileName = nfc(file.fileName)) }))
    }

    fun encodePrepareUploadResponse(response: PrepareUploadResponse): ByteArray = encode(PrepareUploadResponse.serializer(), response)
    fun decodePrepareUploadResponse(body: ByteArray): PrepareUploadResponse? = decode(PrepareUploadResponse.serializer(), body)

    /** The JSON error body both app generations send with 4xx and 5xx answers: `{"message": "..."}`. */
    fun encodeError(message: String): ByteArray = encode(errorSerializer, mapOf("message" to message))

    /** The `message` of an error body, or null if the body is something else. */
    fun decodeErrorMessage(body: ByteArray): String? =
        runCatching { json.parseToJsonElement(body.decodeToString()) }.getOrNull()
            ?.let { it as? JsonObject }
            ?.get("message")
            ?.let { it as? JsonPrimitive }
            ?.takeIf { it.isString }
            ?.content

    private fun <T> encode(serializer: KSerializer<T>, value: T): ByteArray = json.encodeToString(serializer, value).encodeToByteArray()

    private fun <T> decode(serializer: KSerializer<T>, body: ByteArray): T? =
        runCatching { json.decodeFromString(serializer, body.decodeToString()) }.getOrNull()
}
