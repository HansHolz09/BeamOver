package dev.hansholz.beamover.crypto

import kotlin.concurrent.Volatile
import kotlin.native.HiddenFromObjC

/**
 * A P-256 key pair: the 32-byte scalar and the X9.63 uncompressed point (0x04 | x | y, 65 bytes).
 * Always kept together, because JCA cannot derive the point from the scalar.
 */
@HiddenFromObjC
class KeyPair(val privateKey: ByteArray, val publicKey: ByteArray) {
    /** scalar | point, the form in which an identity is stored (wrapped by the platform). */
    fun encode(): ByteArray = privateKey + publicKey

    companion object {
        const val PRIVATE_SIZE = 32
        const val PUBLIC_SIZE = 65
        const val POINT_PREFIX: Byte = 0x04

        /** Null if [bytes] is not what [encode] gives. */
        fun decode(bytes: ByteArray): KeyPair? {
            if (bytes.size != PRIVATE_SIZE + PUBLIC_SIZE || bytes[PRIVATE_SIZE] != POINT_PREFIX) return null
            return KeyPair(bytes.copyOfRange(0, PRIVATE_SIZE), bytes.copyOfRange(PRIVATE_SIZE, bytes.size))
        }
    }
}

/** The platform's cryptography. Thread-safe; never throws for what a peer sent, but returns null. */
@HiddenFromObjC
interface CryptoProvider {
    fun generateKeyPair(): KeyPair

    /** The x coordinate (32 bytes) of the ECDH point; null if [peerPublicKey] is not a point on the curve. */
    fun dh(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray?

    /** AES-256-GCM with a 12-byte nonce: ciphertext | 16-byte tag. */
    fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plain: ByteArray): ByteArray

    /** Null if the tag is wrong. */
    fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray?

    fun random(size: Int): ByteArray
}

@HiddenFromObjC
object Crypto {
    const val TAG_SIZE = 16
    const val KEY_SIZE = 32
    const val NONCE_SIZE = 12

    @Volatile private var installed: CryptoProvider? = platformCrypto()

    val provider: CryptoProvider get() = checkNotNull(installed) { "no CryptoProvider installed" }

    /** Apple platforms, first thing at start-up: Kotlin cannot call CryptoKit. */
    fun install(provider: CryptoProvider) { installed = provider }

    /** 4 zero bytes | big-endian counter: the nonce of Noise's AESGCM and of the data records. */
    fun nonce(counter: Long): ByteArray = ByteArray(NONCE_SIZE).also { counter.toBigEndian(it, 4) }
}

/** Null where the app has to [Crypto.install] one. */
internal expect fun platformCrypto(): CryptoProvider?
