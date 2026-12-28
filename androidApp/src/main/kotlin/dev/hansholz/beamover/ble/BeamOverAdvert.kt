package dev.hansholz.beamover.ble

/** 0xFFFF is reserved for testing and internal use: fine for an app-to-app hint. */
internal const val MANUFACTURER_ID = 0xFFFF
/** Layout: `[0x02][first 4 bytes of the device id][name]`. */
internal const val ADVERT_LAYOUT: Byte = 0x02
internal const val ADVERT_NAME_BYTES = 20

internal class BeamOverAdvert(val name: String?, val idPrefix: String)

internal fun parseAdvert(data: ByteArray?): BeamOverAdvert? {
    if (data == null || data.size < 5 || data[0] != ADVERT_LAYOUT) return null
    return BeamOverAdvert(
        data.copyOfRange(5, data.size).decodeToString().ifBlank { null },
        data.copyOfRange(1, 5).joinToString("") { "%02x".format(it.toInt() and 0xFF) },
    )
}

internal fun idKey(id: String): String? = id.take(8).lowercase().takeIf { it.length == 8 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }

internal fun idBytes(id: String): ByteArray? = idKey(id)?.chunked(2)?.map { it.toInt(16).toByte() }?.toByteArray()

internal fun truncateUtf8(text: String, maxBytes: Int): ByteArray {
    val out = StringBuilder()
    var size = 0
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        val chars = Character.charCount(cp)
        val bytes = String(Character.toChars(cp)).encodeToByteArray().size
        if (size + bytes > maxBytes) break
        out.appendCodePoint(cp); size += bytes; i += chars
    }
    return out.toString().encodeToByteArray()
}
