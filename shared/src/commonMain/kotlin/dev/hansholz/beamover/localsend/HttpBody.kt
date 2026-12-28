package dev.hansholz.beamover.localsend

import kotlin.native.HiddenFromObjC

enum class HttpBodyKind {
    /** The message has no body. */
    NONE,
    /** Exactly [HttpBody.length] bytes follow (Content-Length). */
    LENGTH,
    /** The body is sent in chunks (Transfer-Encoding: chunked). */
    CHUNKED,
    /** Responses only: the body runs until the peer closes the connection. */
    UNTIL_CLOSE,
    /** The framing headers contradict each other or cannot be parsed. Answer 400 and close. */
    INVALID,
}

/** How the body of an HTTP message is delimited. [length] is only meaningful for [HttpBodyKind.LENGTH]. */
class HttpBody(val kind: HttpBodyKind, val length: Long) {
    companion object {
        /**
         * Framing of a request body (RFC 9112 §6). LocalSend senders use both forms: the Dart
         * client of 1.17 sets Content-Length for uploads, while streamed bodies of other clients
         * arrive chunked.
         */
        fun ofRequest(head: HttpRequestHead): HttpBody = framing(head.headers) ?: HttpBody(HttpBodyKind.NONE, 0)

        /**
         * Framing of a response body. [requestMethod] is the method of the request it answers:
         * answers to HEAD, and 1xx, 204 and 304 answers, never have a body.
         */
        fun ofResponse(head: HttpResponseHead, requestMethod: String): HttpBody {
            if (requestMethod.equals("HEAD", ignoreCase = true) || head.status in 100..199 || head.status == 204 || head.status == 304) {
                return HttpBody(HttpBodyKind.NONE, 0)
            }
            return framing(head.headers) ?: HttpBody(HttpBodyKind.UNTIL_CLOSE, 0)
        }

        /** Null if neither framing header is present. */
        private fun framing(headers: Map<String, String>): HttpBody? {
            val encoding = headers["transfer-encoding"]
            if (encoding != null) {
                // Chunked must be the final coding; anything else cannot be delimited.
                val last = encoding.split(',').last().trim()
                return if (last.equals("chunked", ignoreCase = true)) HttpBody(HttpBodyKind.CHUNKED, 0) else HttpBody(HttpBodyKind.INVALID, 0)
            }
            val lengths = headers["content-length"]?.split(',')?.map { it.trim() }?.distinct() ?: return null
            val length = lengths.singleOrNull()?.takeIf { it.isNotEmpty() && it.length <= 18 && it.all { c -> c in '0'..'9' } }?.toLong()
                ?: return HttpBody(HttpBodyKind.INVALID, 0)
            return if (length == 0L) HttpBody(HttpBodyKind.NONE, 0) else HttpBody(HttpBodyKind.LENGTH, length)
        }
    }
}

/**
 * Reads one message body of any framing from a byte stream.
 *
 * After parsing a head, create a decoder from [HttpBody.ofRequest] or [HttpBody.ofResponse],
 * feed it [HttpHeadReader.remainder] and then every further read until [finished]. Each call
 * returns the payload bytes contained in what was fed, ready to be written to a file or collected.
 */
@HiddenFromObjC
class HttpBodyDecoder(private val body: HttpBody) {
    private val chunked = if (body.kind == HttpBodyKind.CHUNKED) ChunkedDecoder() else null
    private var surplusBytes = 0

    /** Payload bytes returned so far. */
    var received: Long = 0
        private set

    /** True once the whole body was read. Bodies of kind NONE are finished from the start. */
    val finished: Boolean
        get() = when (body.kind) {
            HttpBodyKind.NONE -> true
            HttpBodyKind.LENGTH -> received == body.length
            HttpBodyKind.CHUNKED -> chunked!!.finished
            HttpBodyKind.UNTIL_CLOSE, HttpBodyKind.INVALID -> false
        }

    /** True if the body cannot be decoded. Answer 400 and close the connection. */
    val failed: Boolean get() = body.kind == HttpBodyKind.INVALID || chunked?.failed == true

    /**
     * The number of bytes at the end of the last fed range that lie behind the body. They are
     * the start of the next request on a reused connection.
     */
    val surplus: Int get() = surplusBytes

    fun feed(input: ByteArray): ByteArray = feed(input, 0, input.size)

    fun feed(input: ByteArray, offset: Int, length: Int): ByteArray {
        require(offset >= 0 && length >= 0 && offset + length <= input.size) { "range out of bounds" }
        return when (body.kind) {
            HttpBodyKind.NONE, HttpBodyKind.INVALID -> {
                surplusBytes = length
                EMPTY
            }
            HttpBodyKind.LENGTH -> {
                val take = minOf(body.length - received, length.toLong()).toInt()
                surplusBytes = length - take
                received += take
                input.copyOfRange(offset, offset + take)
            }
            HttpBodyKind.CHUNKED -> {
                val out = chunked!!.feed(input, offset, length)
                surplusBytes = chunked.surplus
                received += out.size
                out
            }
            HttpBodyKind.UNTIL_CLOSE -> {
                surplusBytes = 0
                received += length
                input.copyOfRange(offset, offset + length)
            }
        }
    }

    /**
     * Call when the peer closed the connection. Returns true if the body is complete at that
     * point, false if it was cut off (treat the transfer as failed).
     */
    fun completeAtEnd(): Boolean = !failed && (finished || body.kind == HttpBodyKind.UNTIL_CLOSE)

    private companion object {
        val EMPTY = ByteArray(0)
    }
}
