package dev.hansholz.beamover.localsend

/** Percent-encoding of URL parts (RFC 3986). */
object Percent {
    private const val UNRESERVED = "-._~"
    private const val HEX = "0123456789ABCDEF"

    /** Encodes everything except unreserved characters, so the result is safe as a query name or value. */
    fun encode(text: String): String {
        val out = StringBuilder()
        for (byte in text.encodeToByteArray()) {
            val c = (byte.toInt() and 0xFF).toChar()
            if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in UNRESERVED) out.append(c)
            else out.append('%').append(HEX[c.code ushr 4]).append(HEX[c.code and 0x0F])
        }
        return out.toString()
    }

    /** Decodes %XX sequences as UTF-8. Sequences that are not valid hex stay as they are. */
    fun decode(text: String, plusIsSpace: Boolean): String {
        if ('%' !in text && !(plusIsSpace && '+' in text)) return text
        val source = text.encodeToByteArray()
        val out = ByteArray(source.size)
        var length = 0
        var i = 0
        while (i < source.size) {
            val byte = source[i]
            if (byte == '%'.code.toByte() && i + 2 < source.size && hex(source[i + 1]) >= 0 && hex(source[i + 2]) >= 0) {
                out[length++] = (hex(source[i + 1]) * 16 + hex(source[i + 2])).toByte()
                i += 3
            } else {
                out[length++] = if (plusIsSpace && byte == '+'.code.toByte()) ' '.code.toByte() else byte
                i++
            }
        }
        return out.decodeToString(0, length)
    }

    /** Parses "a=1&b=two%20words". Names without "=" get an empty value. */
    fun parseQuery(query: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val name = decode(pair.substringBefore('='), plusIsSpace = true)
            val value = if ('=' in pair) decode(pair.substringAfter('='), plusIsSpace = true) else ""
            out[name] = value
        }
        return out
    }

    /** Builds "a=1&b=two%20words" from [parameters], in their iteration order. */
    fun buildQuery(parameters: Map<String, String>): String =
        parameters.entries.joinToString("&") { (name, value) -> encode(name) + "=" + encode(value) }

    private fun hex(byte: Byte): Int = when (val c = byte.toInt().toChar()) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }
}
