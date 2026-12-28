package dev.hansholz.beamover.core

import dev.hansholz.beamover.crypto.bigEndian
import dev.hansholz.beamover.crypto.bigEndianInt
import dev.hansholz.beamover.crypto.toBigEndian
import kotlinx.serialization.builtins.ListSerializer

/**
 * The bytes of a file transfer, inside the encrypted records of the data channel
 * ([dev.hansholz.beamover.crypto.StreamKeys], [dev.hansholz.beamover.crypto.RecordFormat]). Whoever hosts the
 * network path listens and the other side connects; independent of that:
 * ```
 * receiver → sender  [resumeAt], only in a resumed session          12 bytes
 * sender → receiver  manifest: length (u32 BE) + JSON [FileMeta] list
 * sender → receiver  file bytes, back to back, sizes from the manifest
 * receiver → sender  [DONE], or [FAILED] + length (u8) + [FailureCode.wire]
 * ```
 * Between two Apple devices the same bytes may move to a second connection on the way ([StreamControl]).
 * A stream that ends before [DONE] is a lost connection.
 */
object StreamWire {
    /** The receiver saved everything. */
    const val DONE: Byte = 0x06
    const val FAILED: Byte = 0x15

    /** Copy buffer for socket I/O. Large buffers keep the Wi-Fi link saturated. */
    const val BUFFER_SIZE = 1024 * 1024

    private const val MAX_MANIFEST = 4 * 1024 * 1024

    /** What a receiver sends instead of [DONE] when it failed with [code]. */
    fun failed(code: FailureCode): ByteArray {
        val wire = code.wire.encodeToByteArray()
        return byteArrayOf(FAILED, wire.size.toByte()) + wire
    }

    /** The code after [FAILED] and its length byte; null if this side does not know it. */
    fun parseFailed(wire: ByteArray): FailureCode? = FailureCode.fromWire(wire.decodeToString())

    fun manifest(files: List<FileMeta>): ByteArray {
        val body = BeamOverProtocol.json.encodeToString(ListSerializer(FileMeta.serializer()), files).encodeToByteArray()
        return ByteArray(4 + body.size).also {
            body.size.toBigEndian(it, 0)
            body.copyInto(it, 4)
        }
    }

    /** @throws IllegalArgumentException if no manifest has that length */
    fun manifestLength(header: ByteArray): Int {
        require(header.size == 4) { "bad manifest header" }
        return header.bigEndianInt(0).also { require(it in 2..MAX_MANIFEST) { "bad manifest length" } }
    }

    fun parseManifest(body: ByteArray): List<FileMeta> =
        BeamOverProtocol.json.decodeFromString(ListSerializer(FileMeta.serializer()), body.decodeToString())

    /** Where byte [offset] of all [files] together is; null if they have fewer. At the very end [FilePosition.index] is the number of files. */
    fun positionOf(offset: Long, files: List<FileMeta>): FilePosition? {
        if (offset < 0) return null
        var left = offset
        for ((index, file) in files.withIndex()) {
            if (left < file.size) return FilePosition(index, left)
            left -= file.size
        }
        return if (left == 0L) FilePosition(files.size, 0) else null
    }

    const val RESUME_SIZE = 12

    /** The files before [index] are there, and [offset] bytes of that one. */
    fun resumeAt(index: Int, offset: Long): ByteArray = ByteArray(RESUME_SIZE).also {
        index.toBigEndian(it, 0)
        offset.toBigEndian(it, 4)
    }

    /** The file and offset of [resumeAt]; null if they are not inside files of these [sizes]. [sizes].size means nothing is missing. */
    fun parseResumeAt(bytes: ByteArray, sizes: List<Long>): Pair<Int, Long>? {
        require(bytes.size == RESUME_SIZE) { "bad resume point" }
        val index = bytes.bigEndian(0, 4)
        val offset = bytes.bigEndian(4, 8)
        return when {
            index == sizes.size.toLong() && offset == 0L -> sizes.size to 0L
            index < sizes.size && (offset == 0L || offset in 1..<sizes[index.toInt()]) -> index.toInt() to offset
            else -> null
        }
    }
}

/** Byte [offset] of the file at [index]. */
data class FilePosition(val index: Int, val offset: Long)
