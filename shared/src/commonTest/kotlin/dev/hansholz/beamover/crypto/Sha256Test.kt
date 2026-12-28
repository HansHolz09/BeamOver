package dev.hansholz.beamover.crypto

import kotlin.test.*

class Sha256Test {
    @Test fun sha256KnownVectors() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", Hex.lower(Sha256.hash(ByteArray(0))))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", Hex.lower(Sha256.hash("abc".encodeToByteArray())))
        assertEquals(
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
            Hex.lower(Sha256.hash("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".encodeToByteArray())),
        )
        assertEquals(
            "cf5b16a778af8380036ce59e7b0492370b249b11e8f07a51afac45037afee9d1",
            Hex.lower(Sha256.hash("abcdefghbcdefghicdefghijdefghijkefghijklfghijklmghijklmnhijklmnoijklmnopjklmnopqklmnopqrlmnopqrsmnopqrstnopqrstu".encodeToByteArray())),
        )
    }

    @Test fun sha256MillionAs() {
        val digest = Sha256()
        val block = ByteArray(1000) { 'a'.code.toByte() }
        repeat(1000) { digest.update(block) }
        assertEquals("cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0", Hex.lower(digest.digest()))
    }

    @Test fun sha256IsIndependentOfHowInputIsSplit() {
        val data = ByteArray(1000) { (it * 31 + 7).toByte() }
        val expected = Hex.lower(Sha256.hash(data))
        for (step in listOf(1, 3, 55, 56, 63, 64, 65, 119, 128, 999)) {
            val digest = Sha256()
            var position = 0
            while (position < data.size) {
                val n = minOf(step, data.size - position)
                digest.update(data, position, n)
                position += n
            }
            assertEquals(expected, Hex.lower(digest.digest()), "step $step")
        }
        // Lengths around the padding boundary.
        for (length in 54..66) {
            val part = data.copyOf(length)
            val split = Sha256().apply { update(part, 0, 10); update(part, 10, length - 10) }.digest().let(Hex::lower)
            assertEquals(Hex.lower(Sha256.hash(part)), split, "length $length")
        }
    }

    @Test fun sha256RejectsUseAfterDigest() {
        val digest = Sha256()
        digest.digest()
        assertFailsWith<IllegalStateException> { digest.update(ByteArray(1)) }
        assertFailsWith<IllegalStateException> { digest.digest() }
    }

    @Test fun hexCases() {
        val bytes = byteArrayOf(0, 0x0f, 0xa5.toByte(), 0xff.toByte())
        assertEquals("000fa5ff", Hex.lower(bytes))
        assertEquals("000FA5FF", Hex.upper(bytes))
    }
}
