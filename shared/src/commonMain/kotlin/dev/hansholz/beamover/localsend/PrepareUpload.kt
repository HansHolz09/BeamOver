package dev.hansholz.beamover.localsend

import kotlin.native.HiddenFromObjC
import kotlin.time.Instant
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames

/** Optional timestamps of a file as RFC 3339 strings, e.g. "2021-01-01T12:34:56Z" (protocol 2.1+). */
@Serializable
@HiddenFromObjC
data class FileMetadata(
    val modified: String? = null,
    val accessed: String? = null,
) {
    /**
     * [modified] as milliseconds since 1970, or null if it is missing or unusable: not a timestamp,
     * without time zone (as it would mean another moment here than there), or not after 1970, which
     * is what "unknown" looks like on many systems.
     */
    val modifiedMillis: Long? get() = modified?.let(Instant::parseOrNull)?.toEpochMilliseconds()?.takeIf { it > 0 }

    @HiddenFromObjC companion object {
        /** The metadata to send for a file last changed at [epochMillis]; null if that is unknown (null, 0 or less). */
        fun modified(epochMillis: Long?): FileMetadata? =
            epochMillis?.takeIf { it > 0 }?.let { FileMetadata(Instant.fromEpochMilliseconds(it).toString()) }
    }
}

/** One offered file. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class FileDto(
    /** Chosen by the sender, unique within the request, and also the key of the file in the request's map. */
    val id: String = "",
    /** May contain "/" to describe folders. Never use it as a path directly, see [LocalSendFiles.safeRelativePath]. */
    val fileName: String = "",
    /** Size in bytes. */
    val size: Long = 0,
    /** A MIME type in protocol 2. Protocol 1 style values such as "image" or "text" still occur. */
    val fileType: String = LocalSendFiles.DEFAULT_MIME,
    /** Lowercase hex SHA-256 of the content, if the sender computed it. LocalSend 1.17 calls this field "hash". */
    @JsonNames("hash") val sha256: String? = null,
    /** For a text message the text itself (see [LocalSendFiles.messageOf]), otherwise unused by BeamOver. */
    val preview: String? = null,
    val metadata: FileMetadata? = null,
) {
    /** A file to offer, last changed at [modifiedMillis] (since 1970; null if unknown). */
    constructor(id: String, fileName: String, size: Long, fileType: String, modifiedMillis: Long?) :
        this(id, fileName, size, fileType, null, null, FileMetadata.modified(modifiedMillis))

    val isText: Boolean get() = fileType.startsWith("text/", ignoreCase = true) || fileType.equals("text", ignoreCase = true)

    @HiddenFromObjC companion object
}

/** Body of `POST prepare-upload`. */
@Serializable
@HiddenFromObjC
data class PrepareUploadRequest(
    val info: DeviceInfo = DeviceInfo(),
    @Serializable(with = OfferedFilesSerializer::class) val files: Map<String, FileDto> = emptyMap(),
) { @HiddenFromObjC companion object }

/** Body of a 200 answer to prepare-upload: one upload token for every file the receiver wants. */
@Serializable
@HiddenFromObjC
data class PrepareUploadResponse(
    val sessionId: String = "",
    val files: Map<String, String> = emptyMap(),
) { @HiddenFromObjC companion object }
