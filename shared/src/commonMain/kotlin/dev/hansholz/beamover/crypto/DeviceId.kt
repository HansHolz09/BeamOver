package dev.hansholz.beamover.crypto

import kotlin.native.HiddenFromObjC

/** A device's id is a hash of its static public key, so whoever completes a handshake with that key proved the id. */
@HiddenFromObjC
object DeviceId {
    const val LENGTH = 32

    /** The first 128 bits of SHA-256("beamover-id" | [publicKey]) in lowercase hex. */
    fun of(publicKey: ByteArray): String =
        Hex.lower(Sha256.hash("beamover-id".encodeToByteArray() + publicKey)).take(LENGTH)

    fun isValid(id: String): Boolean = id.length == LENGTH && id.all { it in '0'..'9' || it in 'a'..'f' }
}
