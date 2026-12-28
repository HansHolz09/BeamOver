package dev.hansholz.beamover.core

import dev.hansholz.beamover.crypto.Crypto
import dev.hansholz.beamover.crypto.Hex

/** Unguessable random values as lowercase hex. */
object Ids {
    /** 128 bits, e.g. for the passphrase of a network that is hosted for one session. */
    fun token(): String = random(16)
    fun session(): String = random(6)

    /** 256 bits: [BeamOverMessage.Offer.key]. */
    fun streamKey(): String = random(Crypto.KEY_SIZE)

    private fun random(bytes: Int) = Hex.lower(Crypto.provider.random(bytes))
}
