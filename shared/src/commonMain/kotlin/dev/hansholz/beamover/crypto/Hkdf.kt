package dev.hansholz.beamover.crypto

import kotlin.native.HiddenFromObjC

/** HMAC-SHA256 (RFC 2104), for short messages. */
@HiddenFromObjC
object Hmac {
    const val SIZE = 32
    private const val BLOCK = 64

    fun sha256(key: ByteArray, message: ByteArray): ByteArray {
        val padded = (if (key.size > BLOCK) Sha256.hash(key) else key).copyOf(BLOCK)
        val inner = Sha256().apply {
            update(padded.masked(0x36))
            update(message)
        }.digest()
        return Sha256().apply {
            update(padded.masked(0x5c))
            update(inner)
        }.digest()
    }

    private fun ByteArray.masked(mask: Int) = ByteArray(size) { (this[it].toInt() xor mask).toByte() }
}

/** HKDF-SHA256 (RFC 5869). */
@HiddenFromObjC
object Hkdf {
    fun extract(salt: ByteArray, ikm: ByteArray): ByteArray = Hmac.sha256(salt, ikm)

    fun expand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 1..255 * Hmac.SIZE) { "bad output length" }
        val out = ByteArray(length)
        var block = ByteArray(0)
        var filled = 0
        var counter = 1
        while (filled < length) {
            block = Hmac.sha256(prk, block + info + counter++.toByte())
            val take = minOf(block.size, length - filled)
            block.copyInto(out, filled, 0, take)
            filled += take
        }
        return out
    }

    fun derive(salt: ByteArray, ikm: ByteArray, info: String, length: Int): ByteArray =
        expand(extract(salt, ikm), info.encodeToByteArray(), length)
}
