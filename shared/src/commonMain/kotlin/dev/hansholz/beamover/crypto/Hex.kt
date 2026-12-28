package dev.hansholz.beamover.crypto

import kotlin.native.HiddenFromObjC

@HiddenFromObjC
object Hex {
    private const val LOWER = "0123456789abcdef"
    private const val UPPER = "0123456789ABCDEF"

    fun lower(bytes: ByteArray): String = encode(bytes, LOWER)
    fun upper(bytes: ByteArray): String = encode(bytes, UPPER)

    /** Null unless [text] is an even number of hex digits. */
    fun decode(text: String): ByteArray? {
        if (text.length % 2 != 0 || !text.all { it in LOWER || it in UPPER }) return null
        return ByteArray(text.length / 2) { text.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    }

    private fun encode(bytes: ByteArray, digits: String): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[2 * i] = digits[v ushr 4]
            out[2 * i + 1] = digits[v and 0x0F]
        }
        return out.concatToString()
    }
}
