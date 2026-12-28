package dev.hansholz.beamover.crypto

import kotlin.test.*

class HkdfTest {
    private fun hex(text: String) = Hex.decode(text)!!

    @Test fun hmacMatchesRfc4231() {
        val short = Hmac.sha256("Jefe".encodeToByteArray(), "what do ya want for nothing?".encodeToByteArray())
        assertEquals("5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843", Hex.lower(short))
        val longKey = Hmac.sha256(ByteArray(131) { 0xaa.toByte() }, "Test Using Larger Than Block-Size Key - Hash Key First".encodeToByteArray())
        assertEquals("60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54", Hex.lower(longKey))
    }

    @Test fun matchesRfc5869() {
        val prk = Hkdf.extract(salt = hex("000102030405060708090a0b0c"), ikm = ByteArray(22) { 0x0b })
        assertEquals("077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5", Hex.lower(prk))
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            Hex.lower(Hkdf.expand(prk, hex("f0f1f2f3f4f5f6f7f8f9"), 42)),
        )
        assertEquals(
            "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8",
            Hex.lower(Hkdf.derive(ByteArray(0), ByteArray(22) { 0x0b }, "", 42)),
        )
    }

    @Test fun hexRoundTrips() {
        val bytes = ByteArray(256) { it.toByte() }
        assertContentEquals(bytes, Hex.decode(Hex.lower(bytes)))
        assertContentEquals(bytes, Hex.decode(Hex.upper(bytes)))
        for (bad in listOf("0", "0g", "0x", " 00")) assertNull(Hex.decode(bad), bad)
    }

    @Test fun constantTimeComparesEverything() {
        assertTrue(ConstantTime.equal("abc", "abc"))
        for (other in listOf("", "ab", "abcd", "abd", "xbc")) assertFalse(ConstantTime.equal("abc", other), other)
        assertTrue(ConstantTime.equal(byteArrayOf(1, 2), byteArrayOf(1, 2)))
        assertFalse(ConstantTime.equal(byteArrayOf(1, 2), byteArrayOf(1, -2)))
        assertFalse(ConstantTime.equal(byteArrayOf(1, 2), byteArrayOf(1)))
    }

    @Test fun theDeviceIdIsAHashOfTheKey() {
        val vector = CryptoVectors.Handshake
        val id = DeviceId.of(hex(vector.INITIATOR_STATIC_PUBLIC))
        assertEquals("07acb0425cdb3c76de259688dd5f00a7", id)
        assertTrue(DeviceId.isValid(id))
        for (bad in listOf("", id.take(31), id + "0", id.uppercase(), "g" + id.drop(1))) assertFalse(DeviceId.isValid(bad), bad)
    }

    @Test fun keyPairsAreStoredAsOneBlob() {
        val pair = KeyPair(ByteArray(32) { 1 }, byteArrayOf(4) + ByteArray(64) { 2 })
        val decoded = assertNotNull(KeyPair.decode(pair.encode()))
        assertContentEquals(pair.privateKey, decoded.privateKey)
        assertContentEquals(pair.publicKey, decoded.publicKey)
        assertNull(KeyPair.decode(pair.encode().copyOf(96)))
        assertNull(KeyPair.decode(ByteArray(97)))
    }
}
