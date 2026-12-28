package dev.hansholz.beamover.localsend

/**
 * What the server should answer. Produced by [LocalSendReceiver]; turn it into bytes with
 * [HttpCodec.response].
 */
class HttpReply(
    val status: Int,
    /** JSON, or empty for an answer without body. */
    val body: ByteArray,
    /**
     * True if the connection must be closed after this answer, because the request body was not
     * (or not completely) read and what follows on the connection can no longer be interpreted.
     */
    val close: Boolean,
) {
    /** The `message` of an error answer, for logs. */
    val message: String? get() = if (body.isEmpty()) null else LocalSendWire.decodeErrorMessage(body)

    companion object {
        fun empty(status: Int): HttpReply = HttpReply(status, ByteArray(0), close = false)
        fun json(status: Int, body: ByteArray): HttpReply = HttpReply(status, body, close = false)

        /** An error with the `{"message": …}` body LocalSend clients show to the user. */
        fun error(status: Int, message: String): HttpReply = HttpReply(status, LocalSendWire.encodeError(message), close = false)

        /** Like [error], for requests that are refused before their body was read. */
        fun errorAndClose(status: Int, message: String): HttpReply = HttpReply(status, LocalSendWire.encodeError(message), close = true)
    }
}

/**
 * Builds HTTP/1.1 messages and states the connection rules. Parsing lives in [HttpHeadReader]
 * and [HttpBodyDecoder].
 *
 * **When a connection may be reused**
 *
 * Server side, after answering a request, read the next request from the same connection only if
 * all of these hold; otherwise close it:
 * 1. [keepAlive] is true for the request (HTTP/1.1 without `Connection: close`).
 * 2. The request body was read to its end ([HttpBodyDecoder.finished], not failed). A refused
 *    upload whose body was not read can never be reused.
 * 3. The reply does not demand closing ([HttpReply.close]).
 *
 * Bytes that arrived behind the body ([HttpBodyDecoder.surplus]) are the start of the next request.
 *
 * Client side, a connection may carry another request only if the response was HTTP/1.1 without
 * `Connection: close`, its body was not [HttpBodyKind.UNTIL_CLOSE] and was read completely.
 */
object HttpCodec {
    const val JSON = "application/json"
    const val BINARY = "application/octet-stream"

    /** Pass as content length to send the body with chunked transfer encoding. */
    const val CHUNKED_LENGTH = -1L

    private const val CRLF = "\r\n"

    /** Whether the client allows this connection to be reused after the request. */
    fun keepAlive(request: HttpRequestHead): Boolean = keepAlive(request.version, request.headers["connection"])

    /** Whether the server allows this connection to be reused after the response. */
    fun keepAlive(response: HttpResponseHead): Boolean = keepAlive(response.version, response.headers["connection"])

    /** True if the client waits for "100 Continue" before sending the body; answer with [continueResponse] first. */
    fun expectsContinue(request: HttpRequestHead): Boolean = request.headers["expect"].equals("100-continue", ignoreCase = true)

    fun continueResponse(): ByteArray = "HTTP/1.1 100 Continue$CRLF$CRLF".encodeToByteArray()

    /** A complete response for [reply]. [keepAlive] is whether the connection may be reused (see the rules above); [HttpReply.close] overrides it. */
    fun response(reply: HttpReply, keepAlive: Boolean): ByteArray =
        response(reply.status, if (reply.body.isEmpty()) null else JSON, reply.body, keepAlive && !reply.close)

    /** A complete response: head and [body] in one array. */
    fun response(status: Int, contentType: String?, body: ByteArray, keepAlive: Boolean): ByteArray =
        responseHead(status, contentType, body.size.toLong(), keepAlive) + if (hasNoBody(status)) ByteArray(0) else body

    /**
     * Only the head of a response whose body of [contentLength] bytes is written separately.
     * 1xx, 204 and 304 answers get no Content-Length, as they cannot have a body.
     */
    fun responseHead(status: Int, contentType: String?, contentLength: Long, keepAlive: Boolean): ByteArray {
        val head = StringBuilder("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append(CRLF)
        if (!hasNoBody(status)) {
            if (contentType != null && contentLength != 0L) head.append("Content-Type: ").append(contentType).append(CRLF)
            head.appendFraming(contentLength)
        }
        head.append("Connection: ").append(if (keepAlive) "keep-alive" else "close").append(CRLF).append(CRLF)
        return head.toString().encodeToByteArray()
    }

    /** A complete request: head and [body] in one array. For requests without body pass an empty array. */
    fun request(method: String, host: String, port: Int, target: String, contentType: String?, body: ByteArray, keepAlive: Boolean): ByteArray =
        requestHead(method, host, port, target, contentType, body.size.toLong(), keepAlive) + body

    /**
     * Only the head of a request, for bodies that are streamed.
     *
     * @param host the peer's address as text; IPv6 literals are bracketed for the Host header.
     * @param target path and query, e.g. from [target].
     * @param contentLength the exact body size, or [CHUNKED_LENGTH] to stream with [chunk] and [lastChunk].
     *   Prefer the exact size for uploads: every LocalSend server handles it, and it lets the
     *   receiver detect a truncated file.
     */
    fun requestHead(method: String, host: String, port: Int, target: String, contentType: String?, contentLength: Long, keepAlive: Boolean): ByteArray {
        val hostHeader = if (':' in host && !host.startsWith("[")) "[$host]" else host
        val head = StringBuilder(method.uppercase()).append(' ').append(target).append(" HTTP/1.1").append(CRLF)
        head.append("Host: ").append(hostHeader).append(':').append(port).append(CRLF)
        val hasBody = contentLength != 0L
        if (contentType != null && hasBody) head.append("Content-Type: ").append(contentType).append(CRLF)
        // A request without body needs no framing, except POST, where servers expect an explicit zero.
        if (hasBody || method.equals("POST", ignoreCase = true)) head.appendFraming(contentLength)
        head.append("Connection: ").append(if (keepAlive) "keep-alive" else "close").append(CRLF).append(CRLF)
        return head.toString().encodeToByteArray()
    }

    /** "[path]?name=value&…" with percent-encoded parameters, or just [path] if there are none. */
    fun target(path: String, query: Map<String, String>): String =
        if (query.isEmpty()) path else path + "?" + Percent.buildQuery(query)

    /** One chunk of a chunked body: size line, [length] bytes of [data] from [offset], line end. Empty input yields nothing. */
    fun chunk(data: ByteArray, offset: Int, length: Int): ByteArray {
        require(offset >= 0 && length >= 0 && offset + length <= data.size) { "range out of bounds" }
        if (length == 0) return ByteArray(0)
        val header = (length.toString(16) + CRLF).encodeToByteArray()
        val out = ByteArray(header.size + length + 2)
        header.copyInto(out)
        data.copyInto(out, header.size, offset, offset + length)
        out[out.size - 2] = '\r'.code.toByte()
        out[out.size - 1] = '\n'.code.toByte()
        return out
    }

    fun chunk(data: ByteArray): ByteArray = chunk(data, 0, data.size)

    /** The zero-length chunk that ends a chunked body. */
    fun lastChunk(): ByteArray = "0$CRLF$CRLF".encodeToByteArray()

    private fun keepAlive(version: String, connection: String?): Boolean {
        val tokens = connection?.split(',')?.map { it.trim().lowercase() } ?: emptyList()
        return when {
            "close" in tokens -> false
            version == "HTTP/1.0" -> "keep-alive" in tokens
            else -> true
        }
    }

    private fun StringBuilder.appendFraming(contentLength: Long) {
        if (contentLength == CHUNKED_LENGTH) append("Transfer-Encoding: chunked").append(CRLF)
        else append("Content-Length: ").append(contentLength).append(CRLF)
    }

    private fun hasNoBody(status: Int): Boolean = status in 100..199 || status == 204 || status == 304

    private fun reason(status: Int): String = when (status) {
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        409 -> "Conflict"
        412 -> "Precondition Failed"
        413 -> "Content Too Large"
        422 -> "Unprocessable Content"
        429 -> "Too Many Requests"
        431 -> "Request Header Fields Too Large"
        500 -> "Internal Server Error"
        507 -> "Insufficient Storage"
        else -> "Status"
    }
}
