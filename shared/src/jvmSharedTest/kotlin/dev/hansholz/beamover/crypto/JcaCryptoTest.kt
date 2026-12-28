package dev.hansholz.beamover.crypto

import dev.hansholz.beamover.core.Ids
import kotlin.test.*

class JcaCryptoTest {
    /** NIST CAVP, ECC CDH primitive, P-256, count 0. */
    @Test fun dhMatchesNist() {
        val peer = "04700c48f77f56584c5cc632ca65640db91b6bacce3a4df6b42ce7cc838833d287db71e509e3fd9b060ddb20ba5c51dcc5948d46fbf640dfe0441782cab85fa4ac"
        val secret = JcaCrypto.dh(hex("7d7dc5f71eb29ddaf80d6214632eeae03d9058af1fb6d22ed80badb62bc1a534"), hex(peer))
        assertEquals("46fc62106420ff012e54a434fbdd2d25ccc5852060561e68040dd7778997bd7b", Hex.lower(secret!!))
    }

    @Test fun bothSidesGetTheSameSecret() {
        repeat(300) { // enough for coordinates and scalars with leading zeros
            val a = JcaCrypto.generateKeyPair()
            val b = JcaCrypto.generateKeyPair()
            assertEquals(KeyPair.PRIVATE_SIZE, a.privateKey.size)
            assertEquals(KeyPair.PUBLIC_SIZE, a.publicKey.size)
            val secret = assertNotNull(JcaCrypto.dh(a.privateKey, b.publicKey))
            assertEquals(32, secret.size)
            assertContentEquals(secret, JcaCrypto.dh(b.privateKey, a.publicKey))
        }
    }

    @Test fun badPointsAreRefused() {
        val own = JcaCrypto.generateKeyPair()
        for ((what, point) in badPoints(JcaCrypto.generateKeyPair().publicKey)) assertNull(JcaCrypto.dh(own.privateKey, point), what)
    }

    @Test fun aWrongTagOpensNothing() {
        val key = ByteArray(32) { 1 }
        val nonce = Crypto.nonce(3)
        val aad = byteArrayOf(9)
        val sealed = JcaCrypto.seal(key, nonce, aad, "Hallo".encodeToByteArray())
        assertEquals("Hallo", JcaCrypto.open(key, nonce, aad, sealed)!!.decodeToString())
        for (i in sealed.indices) assertNull(JcaCrypto.open(key, nonce, aad, sealed.flipped(i)))
        assertNull(JcaCrypto.open(key, Crypto.nonce(4), aad, sealed))
        assertNull(JcaCrypto.open(key, nonce, ByteArray(0), sealed))
        assertNull(JcaCrypto.open(key, nonce, aad, sealed.copyOf(15)))
    }

    @Test fun idsAreRandomHex() {
        assertTrue(Regex("[0-9a-f]{32}").matches(Ids.token()))
        assertTrue(Regex("[0-9a-f]{12}").matches(Ids.session()))
        assertTrue(Regex("[0-9a-f]{64}").matches(Ids.streamKey()))
        assertNotEquals(Ids.streamKey(), Ids.streamKey())
    }
}

/** What a peer might send instead of a public key. */
internal fun badPoints(good: ByteArray): Map<String, ByteArray> {
    val field = "ffffffff00000001000000000000000000000000ffffffffffffffffffffffff"
    return mapOf(
        "off the curve" to good.flipped(64),
        "all zero" to ByteArray(65),
        "zero coordinates" to byteArrayOf(4) + ByteArray(64),
        "coordinates beyond the field" to hex("04$field$field"),
        "all ones" to byteArrayOf(4) + ByteArray(64) { -1 },
        "compressed marker" to good.copyOf().also { it[0] = 2 },
        "hybrid marker" to good.copyOf().also { it[0] = 6 },
    )
}
