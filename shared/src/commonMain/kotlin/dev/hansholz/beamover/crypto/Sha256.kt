package dev.hansholz.beamover.crypto

import kotlin.native.HiddenFromObjC

/** Incremental SHA-256 (FIPS 180-4) for small inputs; the platforms' own digests are several times faster on files. */
@HiddenFromObjC
class Sha256 {
    private val state = INITIAL.copyOf()
    private val block = ByteArray(64)
    private val words = IntArray(64)
    private var blockFill = 0
    private var totalBytes = 0L
    private var finished = false

    fun update(bytes: ByteArray) = update(bytes, 0, bytes.size)

    fun update(bytes: ByteArray, offset: Int, length: Int) {
        check(!finished) { "digest() was already called" }
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) { "range out of bounds" }
        var position = offset
        var remaining = length
        totalBytes += length
        if (blockFill > 0) {
            val take = minOf(64 - blockFill, remaining)
            bytes.copyInto(block, blockFill, position, position + take)
            blockFill += take; position += take; remaining -= take
            if (blockFill < 64) return
            compress(block, 0)
            blockFill = 0
        }
        while (remaining >= 64) {
            compress(bytes, position)
            position += 64; remaining -= 64
        }
        if (remaining > 0) {
            bytes.copyInto(block, 0, position, position + remaining)
            blockFill = remaining
        }
    }

    /** Finishes the hash and returns its 32 bytes. The instance cannot be used afterwards. */
    fun digest(): ByteArray {
        check(!finished) { "digest() was already called" }
        finished = true
        val bitLength = totalBytes * 8
        block[blockFill++] = 0x80.toByte()
        if (blockFill > 56) {
            block.fill(0, blockFill, 64)
            compress(block, 0)
            blockFill = 0
        }
        block.fill(0, blockFill, 56)
        for (i in 0 until 8) block[56 + i] = (bitLength ushr (56 - 8 * i)).toByte()
        compress(block, 0)
        val out = ByteArray(32)
        for (i in 0 until 8) {
            out[4 * i] = (state[i] ushr 24).toByte()
            out[4 * i + 1] = (state[i] ushr 16).toByte()
            out[4 * i + 2] = (state[i] ushr 8).toByte()
            out[4 * i + 3] = state[i].toByte()
        }
        return out
    }

    private fun compress(source: ByteArray, offset: Int) {
        val w = words
        for (i in 0 until 16) {
            val p = offset + 4 * i
            w[i] = (source[p].toInt() and 0xFF shl 24) or (source[p + 1].toInt() and 0xFF shl 16) or
                (source[p + 2].toInt() and 0xFF shl 8) or (source[p + 3].toInt() and 0xFF)
        }
        for (i in 16 until 64) {
            val s0 = w[i - 15].rotateRight(7) xor w[i - 15].rotateRight(18) xor (w[i - 15] ushr 3)
            val s1 = w[i - 2].rotateRight(17) xor w[i - 2].rotateRight(19) xor (w[i - 2] ushr 10)
            w[i] = w[i - 16] + s0 + w[i - 7] + s1
        }
        var a = state[0]; var b = state[1]; var c = state[2]; var d = state[3]
        var e = state[4]; var f = state[5]; var g = state[6]; var h = state[7]
        for (i in 0 until 64) {
            val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
            val choose = (e and f) xor (e.inv() and g)
            val t1 = h + s1 + choose + ROUND[i] + w[i]
            val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
            val majority = (a and b) xor (a and c) xor (b and c)
            val t2 = s0 + majority
            h = g; g = f; f = e; e = d + t1
            d = c; c = b; b = a; a = t1 + t2
        }
        state[0] += a; state[1] += b; state[2] += c; state[3] += d
        state[4] += e; state[5] += f; state[6] += g; state[7] += h
    }

    companion object {
        fun hash(bytes: ByteArray): ByteArray = Sha256().apply { update(bytes) }.digest()

        private val INITIAL = intArrayOf(
            0x6a09e667, 0xbb67ae85.toInt(), 0x3c6ef372, 0xa54ff53a.toInt(),
            0x510e527f, 0x9b05688c.toInt(), 0x1f83d9ab, 0x5be0cd19,
        )

        private val ROUND = longArrayOf(
            0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
            0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
            0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
            0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
            0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
            0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
            0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
            0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
        ).map { it.toInt() }.toIntArray()
    }
}
