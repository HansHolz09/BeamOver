// Called from the Swift apps through the Kotlin framework, which the IDE cannot see.
@file:Suppress("unused")

package dev.hansholz.beamover.crypto

import dev.hansholz.beamover.core.toByteArray
import dev.hansholz.beamover.core.toNSData
import platform.Foundation.NSData

internal actual fun platformCrypto(): CryptoProvider? = null

/** [KeyPair] with NSData. */
class AppleKeyPair(val privateKey: NSData, val publicKey: NSData)

/** [CryptoProvider] with NSData, implemented in Swift with CryptoKit. Has to be thread-safe. */
interface AppleCrypto {
    /** Scalar (32 bytes) and X9.63 point (65 bytes) of a new P-256 key. */
    fun generateKeyPair(): AppleKeyPair

    /** The 32-byte shared secret; nil if [peerPublicKey] is not a point on the curve. */
    fun dh(privateKey: NSData, peerPublicKey: NSData): NSData?

    /** AES-256-GCM: ciphertext and tag, without the nonce. */
    fun seal(key: NSData, nonce: NSData, aad: NSData, plain: NSData): NSData

    /** Nil if the tag is wrong. */
    fun open(key: NSData, nonce: NSData, aad: NSData, sealed: NSData): NSData?

    fun random(size: Int): NSData
}

object CryptoBridge {
    /** First thing at start-up, in the app and in the share extension. */
    fun install(crypto: AppleCrypto) = Crypto.install(AppleProvider(crypto))

    /** See [KeyPair.encode]: what the Keychain stores. */
    fun encode(pair: AppleKeyPair): NSData = pair.keyPair().encode().toNSData()
    /** See [KeyPair.decode]. */
    fun decodeKeyPair(stored: NSData): AppleKeyPair? = KeyPair.decode(stored.toByteArray())?.let { AppleKeyPair(it.privateKey.toNSData(), it.publicKey.toNSData()) }

    /** See [DeviceId.of]. */
    fun deviceId(publicKey: NSData): String = DeviceId.of(publicKey.toByteArray())

    /** See [RecordFormat.length]. */
    fun recordLength(header: NSData): Int = if (header.length.toInt() == RecordFormat.HEADER_SIZE) RecordFormat.length(header.toByteArray()) else -1

    /** See [RecordFormat.kind]. */
    fun recordKind(header: NSData): RecordKind? = RecordFormat.kind(header.toByteArray())

    /** See [RecordFormat.header]. */
    fun recordHeader(plainSize: Int, kind: RecordKind): NSData = RecordFormat.header(plainSize, kind).toNSData()
}

internal fun AppleKeyPair.keyPair() = KeyPair(privateKey.toByteArray(), publicKey.toByteArray())

private class AppleProvider(private val crypto: AppleCrypto) : CryptoProvider {
    override fun generateKeyPair(): KeyPair = crypto.generateKeyPair().keyPair()

    override fun dh(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray? =
        crypto.dh(privateKey.toNSData(), peerPublicKey.toNSData())?.toByteArray()

    override fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plain: ByteArray): ByteArray =
        crypto.seal(key.toNSData(), nonce.toNSData(), aad.toNSData(), plain.toNSData()).toByteArray()

    override fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray? =
        crypto.open(key.toNSData(), nonce.toNSData(), aad.toNSData(), sealed.toNSData())?.toByteArray()

    override fun random(size: Int): ByteArray = crypto.random(size).toByteArray()
}
