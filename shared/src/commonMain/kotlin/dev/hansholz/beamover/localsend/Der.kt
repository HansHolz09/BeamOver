package dev.hansholz.beamover.localsend

/**
 * The few DER (X.690) building blocks an X.509 certificate needs. Every function returns one
 * complete TLV, so values nest by concatenation.
 */
internal object Der {
    const val TAG_INTEGER = 0x02
    const val TAG_BIT_STRING = 0x03
    const val TAG_NULL = 0x05
    const val TAG_OID = 0x06
    const val TAG_UTF8_STRING = 0x0C
    const val TAG_UTC_TIME = 0x17
    const val TAG_GENERALIZED_TIME = 0x18
    const val TAG_SEQUENCE = 0x30
    const val TAG_SET = 0x31

    fun tlv(tag: Int, content: ByteArray): ByteArray {
        val length = lengthOctets(content.size)
        val out = ByteArray(1 + length.size + content.size)
        out[0] = tag.toByte()
        length.copyInto(out, 1)
        content.copyInto(out, 1 + length.size)
        return out
    }

    fun sequence(vararg parts: ByteArray): ByteArray = tlv(TAG_SEQUENCE, concat(*parts))
    fun set(vararg parts: ByteArray): ByteArray = tlv(TAG_SET, concat(*parts))
    fun nullValue(): ByteArray = byteArrayOf(TAG_NULL.toByte(), 0)

    /** Context-specific constructed tag `[number]` wrapping [content] (EXPLICIT tagging). */
    fun explicit(number: Int, content: ByteArray): ByteArray = tlv(0xA0 or number, content)

    /** A non-negative INTEGER from its big-endian magnitude. Leading zeros are dropped, a sign octet added if needed. */
    fun unsignedInteger(magnitude: ByteArray): ByteArray {
        var start = 0
        while (start < magnitude.size - 1 && magnitude[start].toInt() == 0) start++
        val trimmed = if (magnitude.isEmpty()) byteArrayOf(0) else magnitude.copyOfRange(start, magnitude.size)
        val content = if (trimmed[0] < 0) byteArrayOf(0) + trimmed else trimmed
        return tlv(TAG_INTEGER, content)
    }

    /** BIT STRING with no unused bits, the only form certificates use for keys and signatures. */
    fun bitString(bytes: ByteArray): ByteArray = tlv(TAG_BIT_STRING, byteArrayOf(0) + bytes)

    fun utf8String(text: String): ByteArray = tlv(TAG_UTF8_STRING, text.encodeToByteArray())

    /** OBJECT IDENTIFIER from dotted notation, e.g. "2.5.4.3". */
    fun oid(dotted: String): ByteArray {
        val arcs = dotted.split('.').map { it.toLong() }
        require(arcs.size >= 2) { "OID needs at least two arcs" }
        val out = ArrayList<Byte>()
        base128(arcs[0] * 40 + arcs[1], out)
        for (i in 2 until arcs.size) base128(arcs[i], out)
        return tlv(TAG_OID, out.toByteArray())
    }

    /**
     * A certificate date. RFC 5280 requires UTCTime (two-digit year) for 1950–2049 and
     * GeneralizedTime (four-digit year) outside that range.
     */
    fun time(epochSeconds: Long): ByteArray {
        val date = CivilTime.fromEpochSeconds(epochSeconds)
        require(date.year in 0..9999) { "year out of range" }
        val utc = date.year in 1950..2049
        val year = if (utc) (date.year % 100).pad(2) else date.year.pad(4)
        val text = year + date.month.pad(2) + date.day.pad(2) + date.hour.pad(2) + date.minute.pad(2) + date.second.pad(2) + "Z"
        return tlv(if (utc) TAG_UTC_TIME else TAG_GENERALIZED_TIME, text.encodeToByteArray())
    }

    /**
     * Reads the header of the TLV at [offset]: returns the tag, where its content starts and how
     * long the content is, or null if the bytes are not a well-formed definite-length header that
     * fits into [bytes].
     */
    fun header(bytes: ByteArray, offset: Int): Header? {
        if (offset < 0 || offset + 2 > bytes.size) return null
        val tag = bytes[offset].toInt() and 0xFF
        val first = bytes[offset + 1].toInt() and 0xFF
        var position = offset + 2
        val length: Int
        if (first < 0x80) {
            length = first
        } else {
            val count = first and 0x7F
            if (count == 0 || count > 3 || position + count > bytes.size) return null
            var value = 0
            repeat(count) { value = (value shl 8) or (bytes[position++].toInt() and 0xFF) }
            length = value
        }
        if (position + length > bytes.size) return null
        return Header(tag, position, length)
    }

    class Header(val tag: Int, val contentStart: Int, val contentLength: Int) {
        val end: Int get() = contentStart + contentLength
    }

    private fun lengthOctets(length: Int): ByteArray = when {
        length < 0x80 -> byteArrayOf(length.toByte())
        length < 0x100 -> byteArrayOf(0x81.toByte(), length.toByte())
        length < 0x10000 -> byteArrayOf(0x82.toByte(), (length ushr 8).toByte(), length.toByte())
        else -> byteArrayOf(0x83.toByte(), (length ushr 16).toByte(), (length ushr 8).toByte(), length.toByte())
    }

    private fun base128(value: Long, out: MutableList<Byte>) {
        require(value >= 0) { "negative OID arc" }
        var shift = 0
        while (value ushr (shift + 7) != 0L) shift += 7
        while (shift > 0) {
            out += ((value ushr shift) and 0x7F or 0x80).toByte()
            shift -= 7
        }
        out += (value and 0x7F).toByte()
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        var position = 0
        for (part in parts) {
            part.copyInto(out, position)
            position += part.size
        }
        return out
    }

    private fun Int.pad(width: Int): String = toString().padStart(width, '0')
}

/** A UTC calendar date and time, converted from Unix time without any platform date API. */
internal class CivilTime(val year: Int, val month: Int, val day: Int, val hour: Int, val minute: Int, val second: Int) {
    companion object {
        fun fromEpochSeconds(epochSeconds: Long): CivilTime {
            val days = epochSeconds.floorDiv(86_400L)
            val secondOfDay = epochSeconds.mod(86_400L).toInt()
            // Days-to-civil for the proleptic Gregorian calendar, counted in 400-year eras that start on 1 March.
            val shifted = days + 719_468
            val era = shifted.floorDiv(146_097L)
            val dayOfEra = shifted.mod(146_097L).toInt()
            val yearOfEra = (dayOfEra - dayOfEra / 1_460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365
            val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
            val monthIndex = (5 * dayOfYear + 2) / 153
            val day = dayOfYear - (153 * monthIndex + 2) / 5 + 1
            val month = if (monthIndex < 10) monthIndex + 3 else monthIndex - 9
            val year = (yearOfEra + era * 400).toInt() + if (month <= 2) 1 else 0
            return CivilTime(year, month, day, secondOfDay / 3_600, secondOfDay % 3_600 / 60, secondOfDay % 60)
        }
    }
}
