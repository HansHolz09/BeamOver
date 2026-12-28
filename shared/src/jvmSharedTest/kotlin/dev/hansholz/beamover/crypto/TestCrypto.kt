package dev.hansholz.beamover.crypto

import java.math.BigInteger
import java.security.KeyFactory
import java.security.interfaces.XECPublicKey
import java.security.spec.NamedParameterSpec
import java.security.spec.XECPrivateKeySpec
import java.security.spec.XECPublicKeySpec
import javax.crypto.KeyAgreement

/** The real cryptography, but with given ephemeral keys and random bytes. */
internal class ScriptedCrypto(ephemerals: List<KeyPair>, randoms: List<ByteArray> = emptyList(), private val base: CryptoProvider = JcaCrypto) : CryptoProvider by base {
    // Copies, because the handshake wipes its ephemeral key.
    private val pairs = ArrayDeque(ephemerals.map { KeyPair(it.privateKey.copyOf(), it.publicKey) })
    private val randoms = ArrayDeque(randoms.map { it.copyOf() })
    override fun generateKeyPair(): KeyPair = pairs.removeFirst()
    override fun random(size: Int): ByteArray = randoms.removeFirst().also { check(it.size == size) }
}

/** X25519 for the public Noise vector; everything else as in the app. */
internal object X25519Crypto : CryptoProvider by JcaCrypto {
    private val basePoint = ByteArray(32).also { it[0] = 9 }

    fun pair(privateKey: ByteArray) = KeyPair(privateKey, dh(privateKey, basePoint)!!)

    override fun dh(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray? {
        val keys = KeyFactory.getInstance("X25519")
        val u = BigInteger(1, peerPublicKey.reversedArray().also { it[0] = (it[0].toInt() and 0x7F).toByte() })
        val public = keys.generatePublic(XECPublicKeySpec(NamedParameterSpec.X25519, u)) as XECPublicKey
        return KeyAgreement.getInstance("X25519").run {
            init(keys.generatePrivate(XECPrivateKeySpec(NamedParameterSpec.X25519, privateKey)))
            doPhase(public, true)
            generateSecret()
        }
    }
}

internal fun hex(text: String): ByteArray = Hex.decode(text)!!
