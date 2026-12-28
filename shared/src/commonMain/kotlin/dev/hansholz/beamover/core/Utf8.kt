package dev.hansholz.beamover.core

internal object Utf8 {
    fun length(text: String): Int {
        var bytes = 0
        forEachCharacter(text) { _, size -> bytes += size; true }
        return bytes
    }

    /** [text] cut to at most [maxBytes] UTF-8 bytes, never inside a character. */
    fun cut(text: String, maxBytes: Int): String {
        var bytes = 0
        var end = 0
        forEachCharacter(text) { next, size ->
            val fits = bytes + size <= maxBytes
            if (fits) { bytes += size; end = next }
            fits
        }
        return text.substring(0, end)
    }

    /** Calls [visit] with the end index and UTF-8 size of each code point until it returns false. */
    private inline fun forEachCharacter(text: String, visit: (end: Int, bytes: Int) -> Boolean) {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val pair = c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()
            i += if (pair) 2 else 1
            val bytes = when {
                c.code < 0x80 -> 1
                c.code < 0x800 -> 2
                pair -> 4
                else -> 3
            }
            if (!visit(i, bytes)) return
        }
    }
}
