package dev.hansholz.beamover.core

import dev.hansholz.beamover.crypto.SecureChannel
import dev.hansholz.beamover.crypto.bigEndianInt
import dev.hansholz.beamover.crypto.toBigEndian
import kotlin.native.HiddenFromObjC

/**
 * Splits the frames of a [SecureChannel] into Bluetooth-sized chunks: `0xB7 | length (u32 BE) | frame`, cut
 * at the ATT payload size. ATT keeps the writes and notifications of a connection in order, so the chunks
 * need no header of their own.
 *
 * Also packs what is inside a frame: one flag byte (0 = raw, 1 = raw DEFLATE) and the message.
 */
object Frames {
    const val MAGIC: Byte = 0xB7.toByte()
    const val HEADER = 5

    /**
     * Largest message, packed or unpacked. An offer with [OfferValidator.MAX_FILES] long names stays below
     * 1.5 MB. Anyone in range can send, so this bounds the memory.
     */
    const val MAX_MESSAGE = 2 * 1024 * 1024
    private const val RAW: Byte = 0
    private const val DEFLATE: Byte = 1
    private const val COMPRESS_THRESHOLD = 200

    internal fun encodePayload(body: ByteArray): ByteArray {
        if (body.size >= COMPRESS_THRESHOLD) {
            val packed = Compression.deflate(body)
            if (packed != null && packed.size < body.size) return byteArrayOf(DEFLATE) + packed
        }
        return byteArrayOf(RAW) + body
    }

    internal fun decodePayload(payload: ByteArray): ByteArray {
        require(payload.isNotEmpty()) { "empty payload" }
        val body = payload.copyOfRange(1, payload.size)
        return when (payload[0]) {
            RAW -> body
            DEFLATE -> Compression.inflate(body, MAX_MESSAGE) ?: error("corrupt payload")
            else -> error("unknown payload flag ${payload[0]}")
        }
    }

    /** [frame] with its header, in chunks of at most [maxChunk] bytes. */
    @HiddenFromObjC
    fun chunk(frame: ByteArray, maxChunk: Int): List<ByteArray> {
        require(maxChunk > HEADER) { "chunk size too small" }
        val framed = ByteArray(HEADER + frame.size)
        framed[0] = MAGIC
        frame.size.toBigEndian(framed, 1)
        frame.copyInto(framed, HEADER)
        return (framed.indices step maxChunk).map { framed.copyOfRange(it, minOf(framed.size, it + maxChunk)) }
    }
}

/** Reassembles the chunks of one direction of one Bluetooth connection. Not thread-safe. */
@HiddenFromObjC
class FrameAssembler {
    private var buffer: ByteArray? = null
    private var expected = 0
    private var filled = 0

    /** A frame longer than allowed was announced: close the link. */
    var refused = false
        private set

    /**
     * Feeds one chunk and returns the frame it completes, if any. A chunk that belongs to no frame is
     * dropped. [maxFrame] is the channel's [SecureChannel.maxFrame], so the frames before this chunk
     * must have gone through the channel already.
     */
    fun feed(chunk: ByteArray, maxFrame: Int): ByteArray? {
        var from = 0
        if (buffer == null) {
            if (refused || chunk.size < Frames.HEADER || chunk[0] != Frames.MAGIC) return null
            val length = chunk.bigEndianInt(1)
            if (length !in 0..maxFrame) {
                refused = true
                return null
            }
            expected = length
            buffer = ByteArray(minOf(length, FIRST_ALLOCATION))
            from = Frames.HEADER
        }
        val take = minOf(chunk.size - from, expected - filled)
        var target = checkNotNull(buffer)
        if (filled + take > target.size) {
            // Grown with what really arrives, not with what the header claims.
            target = target.copyOf(minOf(expected, maxOf(2 * target.size, filled + take)))
            buffer = target
        }
        chunk.copyInto(target, filled, from, from + take)
        filled += take
        if (filled < expected) return null
        val frame = if (target.size == expected) target else target.copyOf(expected)
        clear()
        return frame
    }

    /** Progress of the frame being received, 0..1, or null between two. */
    val progress: Float? get() = buffer?.let { if (expected == 0) 1f else filled.toFloat() / expected }

    fun reset() {
        clear()
        refused = false
    }

    private fun clear() { buffer = null; expected = 0; filled = 0 }

    private companion object {
        const val FIRST_ALLOCATION = 16 * 1024
    }
}
