package dev.hansholz.beamover.localsend

import kotlin.native.HiddenFromObjC

/**
 * Incremental decoder for `Transfer-Encoding: chunked`.
 *
 * Feed it the raw bytes of the body as they arrive; each call returns the payload bytes they
 * contained. When [finished] turns true, [surplus] tells how many bytes at the end of the last
 * fed range were not part of the body. Chunk extensions and trailers are skipped.
 */
@HiddenFromObjC
class ChunkedDecoder {
    private enum class Step { SIZE, EXTENSION, DATA, DATA_END, TRAILER_START, TRAILER, DONE, FAILED }

    private var step = Step.SIZE
    private var chunkRemaining = 0L
    private var sizeDigits = 0
    private var lineBytes = 0

    /** True once the terminating zero-length chunk and its trailers were read. */
    val finished: Boolean get() = step == Step.DONE

    /** True if the input is not valid chunked encoding. The connection must be closed. */
    val failed: Boolean get() = step == Step.FAILED

    /** After [finished]: the number of bytes at the end of the last fed range that follow the body. */
    var surplus: Int = 0
        private set

    /** Payload bytes decoded so far. */
    var received: Long = 0
        private set

    fun feed(input: ByteArray): ByteArray = feed(input, 0, input.size)

    fun feed(input: ByteArray, offset: Int, length: Int): ByteArray {
        require(offset >= 0 && length >= 0 && offset + length <= input.size) { "range out of bounds" }
        val end = offset + length
        var position = offset
        var out = EMPTY
        var outLength = 0
        while (position < end && step != Step.DONE && step != Step.FAILED) {
            if (step == Step.DATA) {
                val take = minOf(chunkRemaining, (end - position).toLong()).toInt()
                if (out.isEmpty()) out = ByteArray(end - position)
                input.copyInto(out, outLength, position, position + take)
                outLength += take
                position += take
                chunkRemaining -= take
                if (chunkRemaining == 0L) step = Step.DATA_END
                continue
            }
            control(input[position++].toInt().toChar())
        }
        surplus = if (step == Step.DONE) end - position else 0
        received += outLength
        return if (outLength == out.size) out else out.copyOf(outLength)
    }

    private fun control(c: Char) {
        when (step) {
            Step.SIZE -> when {
                digit(c) >= 0 && sizeDigits < MAX_SIZE_DIGITS -> {
                    chunkRemaining = chunkRemaining * 16 + digit(c)
                    sizeDigits++
                }
                c == ';' && sizeDigits > 0 -> step = Step.EXTENSION
                c == '\n' && sizeDigits > 0 -> endOfSizeLine()
                // Tolerated around the size: the CR of the line end and padding some encoders add.
                c == '\r' || c == ' ' || c == '\t' -> Unit
                else -> step = Step.FAILED
            }
            Step.EXTENSION -> when {
                c == '\n' -> endOfSizeLine()
                ++lineBytes > MAX_LINE_BYTES -> step = Step.FAILED
            }
            Step.DATA_END -> when (c) {
                '\r' -> Unit
                '\n' -> {
                    step = Step.SIZE
                    sizeDigits = 0
                    lineBytes = 0
                }
                else -> step = Step.FAILED
            }
            Step.TRAILER_START -> when (c) {
                '\r' -> Unit
                '\n' -> step = Step.DONE
                else -> step = Step.TRAILER
            }
            Step.TRAILER -> when {
                c == '\n' -> step = Step.TRAILER_START
                ++lineBytes > MAX_LINE_BYTES -> step = Step.FAILED
            }
            Step.DATA, Step.DONE, Step.FAILED -> Unit
        }
    }

    private fun endOfSizeLine() {
        step = if (chunkRemaining == 0L) Step.TRAILER_START else Step.DATA
        lineBytes = 0
    }

    private fun digit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private companion object {
        val EMPTY = ByteArray(0)
        /** 15 hex digits stay below Long.MAX_VALUE. */
        const val MAX_SIZE_DIGITS = 15
        /** Bound for chunk extensions and all trailers together, so a peer cannot feed them forever. */
        const val MAX_LINE_BYTES = 8 * 1024
    }
}
