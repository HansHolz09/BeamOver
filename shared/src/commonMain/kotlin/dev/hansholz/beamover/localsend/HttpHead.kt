package dev.hansholz.beamover.localsend

import kotlin.native.HiddenFromObjC

/** The parsed start of an HTTP/1.x request. Header names are lowercase. */
class HttpRequestHead(
    /** Uppercase method, e.g. "POST". */
    val method: String,
    /** The request target exactly as sent, e.g. "/api/localsend/v2/upload?sessionId=a%20b". */
    val target: String,
    /** The percent-decoded path without the query. */
    val path: String,
    /** Percent-decoded query parameters. If a name repeats, the last value wins. */
    val query: Map<String, String>,
    /** "HTTP/1.1" or "HTTP/1.0". */
    val version: String,
    val headers: Map<String, String>,
) {
    /** The value of a header, looked up without regard to case. Repeated headers are joined with ", ". */
    fun header(name: String): String? = headers[name.lowercase()]
}

/** The parsed start of an HTTP/1.x response. Header names are lowercase. */
class HttpResponseHead(
    val status: Int,
    val reason: String,
    val version: String,
    val headers: Map<String, String>,
) {
    fun header(name: String): String? = headers[name.lowercase()]
}

enum class HttpHeadState {
    /** The blank line that ends the head has not arrived yet; feed more bytes. */
    INCOMPLETE,
    /** The head is complete. Parse it with [HttpHeadReader.request] or [HttpHeadReader.response]. */
    COMPLETE,
    /** More bytes than allowed arrived without the head ending. Answer 431 or drop the connection. */
    TOO_LARGE,
}

/**
 * Collects the head of one HTTP message from a byte stream.
 *
 * Feed it whatever the socket delivers. Once [state] is [HttpHeadState.COMPLETE], [headLength]
 * says how many of the fed bytes belong to the head and [remainder] returns everything fed after
 * it, which is the beginning of the body (or of the next message). Use a new reader per message.
 */
@HiddenFromObjC
class HttpHeadReader(private val maxHeadBytes: Int) {
    /** A reader that accepts heads of up to [DEFAULT_MAX_HEAD_BYTES]. */
    constructor() : this(DEFAULT_MAX_HEAD_BYTES)

    private var buffer = ByteArray(1024)
    private var size = 0
    private var scanFrom = 0
    private var started = false

    var state: HttpHeadState = HttpHeadState.INCOMPLETE
        private set

    /** Number of fed bytes that make up the head, including its final blank line. 0 until complete. */
    var headLength: Int = 0
        private set

    fun feed(chunk: ByteArray): HttpHeadState = feed(chunk, 0, chunk.size)

    fun feed(chunk: ByteArray, offset: Int, length: Int): HttpHeadState {
        require(offset >= 0 && length >= 0 && offset + length <= chunk.size) { "range out of bounds" }
        if (size + length > buffer.size) buffer = buffer.copyOf(maxOf(buffer.size * 2, size + length))
        chunk.copyInto(buffer, size, offset, offset + length)
        size += length
        if (state == HttpHeadState.INCOMPLETE) scan()
        return state
    }

    /** The bytes fed after the head. Empty unless the head is complete. */
    fun remainder(): ByteArray =
        if (state == HttpHeadState.COMPLETE) buffer.copyOfRange(headLength, size) else ByteArray(0)

    /** The head as a request, or null if it is incomplete or not a valid request head (answer 400). */
    fun request(): HttpRequestHead? = lines()?.let(HttpHeadParser::request)

    /** The head as a response, or null if it is incomplete or not a valid response head. */
    fun response(): HttpResponseHead? = lines()?.let(HttpHeadParser::response)

    private fun scan() {
        if (!started) {
            // Blank lines before the start line are allowed (RFC 9112 §2.2) and must not end the head.
            while (scanFrom < size && (buffer[scanFrom] == CR || buffer[scanFrom] == LF)) scanFrom++
            started = scanFrom < size
        }
        var i = scanFrom
        while (started && i < size) {
            if (buffer[i] == LF) {
                if (i + 1 < size && buffer[i + 1] == LF) return complete(i + 2)
                if (i + 2 < size && buffer[i + 1] == CR && buffer[i + 2] == LF) return complete(i + 3)
                // This line end may be the start of the terminator; look at it again with more bytes.
                if (i + 2 >= size) break
            }
            i++
        }
        scanFrom = i
        if (size > maxHeadBytes) state = HttpHeadState.TOO_LARGE
    }

    private fun complete(end: Int) {
        if (end > maxHeadBytes) {
            state = HttpHeadState.TOO_LARGE
            return
        }
        headLength = end
        state = HttpHeadState.COMPLETE
    }

    private fun lines(): List<String>? {
        if (state != HttpHeadState.COMPLETE) return null
        return buffer.decodeToString(0, headLength).split('\n').map { it.trimEnd('\r') }.dropWhile { it.isEmpty() }.dropLastWhile { it.isEmpty() }
    }

    companion object {
        const val DEFAULT_MAX_HEAD_BYTES = 16 * 1024
        private const val CR = '\r'.code.toByte()
        private const val LF = '\n'.code.toByte()
    }
}

internal object HttpHeadParser {
    fun request(lines: List<String>): HttpRequestHead? {
        val parts = lines.firstOrNull()?.split(' ')?.filter { it.isNotEmpty() } ?: return null
        if (parts.size != 3) return null
        val (method, target, version) = parts
        if (method.isEmpty() || method.any { it !in 'A'..'Z' && it != '-' }) return null
        if (!isVersion(version)) return null
        val headers = headers(lines) ?: return null
        val origin = originForm(target) ?: return null
        val pathPart = origin.substringBefore('?')
        val queryPart = if ('?' in origin) origin.substringAfter('?') else ""
        return HttpRequestHead(method, target, Percent.decode(pathPart, plusIsSpace = false), Percent.parseQuery(queryPart), version, headers)
    }

    fun response(lines: List<String>): HttpResponseHead? {
        val line = lines.firstOrNull() ?: return null
        val parts = line.split(' ', limit = 3)
        if (parts.size < 2 || !isVersion(parts[0])) return null
        val status = parts[1].toIntOrNull()?.takeIf { parts[1].length == 3 && it in 100..599 } ?: return null
        val headers = headers(lines) ?: return null
        return HttpResponseHead(status, parts.getOrElse(2) { "" }.trim(), parts[0], headers)
    }

    private fun isVersion(text: String): Boolean = text == "HTTP/1.1" || text == "HTTP/1.0"

    /** Reduces a request target to "/path?query". Absolute targets ("http://host/path") lose their authority. */
    private fun originForm(target: String): String? {
        val withoutFragment = target.substringBefore('#')
        if (withoutFragment.startsWith("/")) return withoutFragment
        val schemeEnd = withoutFragment.indexOf("://")
        if (schemeEnd <= 0) return null
        val pathStart = withoutFragment.indexOf('/', schemeEnd + 3)
        return if (pathStart < 0) "/" else withoutFragment.substring(pathStart)
    }

    private fun headers(lines: List<String>): Map<String, String>? {
        val headers = LinkedHashMap<String, String>()
        var last: String? = null
        for (line in lines.drop(1)) {
            if (line.isEmpty()) return null
            if (line[0] == ' ' || line[0] == '\t') {
                // Obsolete line folding: the line continues the previous header's value.
                val name = last ?: return null
                headers[name] = (headers.getValue(name) + " " + line.trim()).trim()
                continue
            }
            val colon = line.indexOf(':')
            if (colon <= 0) return null
            val name = line.substring(0, colon)
            if (name.any { it.isWhitespace() }) return null
            val key = name.lowercase()
            val value = line.substring(colon + 1).trim()
            headers[key] = headers[key]?.let { "$it, $value" } ?: value
            last = key
        }
        return headers
    }
}
