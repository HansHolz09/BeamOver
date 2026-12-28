package dev.hansholz.beamover.crypto

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** [CryptoProvider] over the JCA, for Android and the JVM. */
object JcaCrypto : CryptoProvider {
    private const val COORDINATE = 32
    private val secureRandom = SecureRandom()

    private val curve: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC").run {
            init(ECGenParameterSpec("secp256r1"))
            getParameterSpec(ECParameterSpec::class.java)
        }
    }

    override fun generateKeyPair(): KeyPair {
        val pair = KeyPairGenerator.getInstance("EC").run {
            initialize(ECGenParameterSpec("secp256r1"), secureRandom)
            generateKeyPair()
        }
        val point = (pair.public as ECPublicKey).w
        val encoded = byteArrayOf(KeyPair.POINT_PREFIX) + point.affineX.fixed() + point.affineY.fixed()
        return KeyPair((pair.private as ECPrivateKey).s.fixed(), encoded)
    }

    override fun dh(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray? {
        val point = decodePoint(peerPublicKey) ?: return null
        return try {
            val keys = KeyFactory.getInstance("EC")
            KeyAgreement.getInstance("ECDH").run {
                init(keys.generatePrivate(ECPrivateKeySpec(BigInteger(1, privateKey), curve)))
                doPhase(keys.generatePublic(ECPublicKeySpec(point, curve)), true)
                generateSecret()
            }
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    override fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plain: ByteArray): ByteArray =
        cipher(Cipher.ENCRYPT_MODE, key, nonce, aad).doFinal(plain)

    override fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray? = try {
        cipher(Cipher.DECRYPT_MODE, key, nonce, aad).doFinal(sealed)
    } catch (_: AEADBadTagException) {
        null
    }

    override fun random(size: Int): ByteArray = ByteArray(size).also(secureRandom::nextBytes)

    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray, aad: ByteArray): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(8 * Crypto.TAG_SIZE, nonce))
            updateAAD(aad)
        }

    /** Checked here, because not every provider refuses a point beside the curve, which would leak the private key. */
    private fun decodePoint(encoded: ByteArray): ECPoint? {
        if (encoded.size != KeyPair.PUBLIC_SIZE || encoded[0] != KeyPair.POINT_PREFIX) return null
        val x = BigInteger(1, encoded.copyOfRange(1, 1 + COORDINATE))
        val y = BigInteger(1, encoded.copyOfRange(1 + COORDINATE, encoded.size))
        val p = (curve.curve.field as ECFieldFp).p
        if (x >= p || y >= p) return null
        val right = x.pow(3).add(curve.curve.a.multiply(x)).add(curve.curve.b).mod(p)
        return if (y.multiply(y).mod(p) == right) ECPoint(x, y) else null
    }

    private fun BigInteger.fixed(): ByteArray {
        val bytes = toByteArray() // may have a sign byte in front, or be shorter
        val out = ByteArray(COORDINATE)
        val size = minOf(bytes.size, COORDINATE)
        bytes.copyInto(out, COORDINATE - size, bytes.size - size)
        return out
    }
}
