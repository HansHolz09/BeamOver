package dev.hansholz.beamover.core

/** Names and progress as both apps show them. Sizes, speeds and percentages are formatted by the platforms. */
object Format {
    /** Share of [total] that [done] covers, clamped to 0…1; an empty transfer counts as complete. */
    fun fraction(done: Long, total: Long): Double =
        if (total <= 0) 1.0 else (done.toDouble() / total).coerceIn(0.0, 1.0)

    /**
     * Longest file name BeamOver writes, in UTF-8 bytes. File systems allow 255; the rest is for a number
     * (" (12)") and the temporary names of a receive.
     */
    const val MAX_NAME_BYTES = 200

    /** Makes a received file name safe to write; [fallback] (the platform's word for "file") replaces one with nothing left. */
    fun safeFileName(name: String, fallback: String): String {
        val cleaned = nfc(name).substringAfterLast('/').substringAfterLast('\\')
            .filter(::isNameChar)
            .trim().trimStart('.')
        return capName(cleaned).ifEmpty { fallback }
    }

    private const val RESERVED = "<>:\"|?*"

    /**
     * False for what must not be in a file name a sender chose: control characters, characters file
     * systems reserve, and invisible ones. A right-to-left override turns "invoice\u202Efdp.apk" into what
     * reads as "invoicekpa.pdf". Zero-width (non-)joiners stay: emoji, Persian and Indic scripts need them.
     */
    fun isNameChar(c: Char): Boolean = when {
        c in RESERVED -> false
        c == '\u200C' || c == '\u200D' -> true
        else -> c.category !in INVISIBLE
    }

    private val INVISIBLE = setOf(CharCategory.CONTROL, CharCategory.FORMAT, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR)

    const val MAX_DISPLAY_NAME = 100

    /**
     * A name a device chose for itself, fit to show inside a sentence: without invisible characters, or an
     * override in it could turn around the file name that follows. May be empty.
     */
    fun safeDisplayName(name: String): String {
        val cleaned = name.filter { isNameChar(it) || it in RESERVED }.trim()
        if (cleaned.length <= MAX_DISPLAY_NAME) return cleaned
        val end = if (cleaned[MAX_DISPLAY_NAME - 1].isHighSurrogate()) MAX_DISPLAY_NAME - 1 else MAX_DISPLAY_NAME
        return cleaned.substring(0, end).trimEnd()
    }

    /** [name] cut to [maxBytes] UTF-8 bytes. An extension of up to 16 characters stays, the part before it is shortened. */
    fun capName(name: String, maxBytes: Int = MAX_NAME_BYTES): String {
        if (utf8Length(name) <= maxBytes) return name
        val dot = name.lastIndexOf('.')
        val extension = if (dot > 0 && name.length - dot <= 16) name.substring(dot) else ""
        val base = name.substring(0, name.length - extension.length)
        val room = (maxBytes - utf8Length(extension)).coerceAtLeast(0)
        return (Utf8.cut(base, room).trimEnd() + extension).take(maxBytes)
    }

    fun utf8Length(text: String): Int = Utf8.length(text)

    /** "foo.txt" → "foo (2).txt" */
    fun numbered(name: String, n: Int): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) "${name.substring(0, dot)} ($n)${name.substring(dot)}" else "$name ($n)"
    }
}
