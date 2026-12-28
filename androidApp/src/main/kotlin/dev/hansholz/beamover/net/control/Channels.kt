package dev.hansholz.beamover.net.control

import dev.hansholz.beamover.core.PeerInfo
import dev.hansholz.beamover.crypto.KeyPair
import dev.hansholz.beamover.crypto.SecureChannel
import dev.hansholz.beamover.crypto.WantedPeer

/** Makes the encrypted channels of this device. */
internal class Channels(private val keys: () -> KeyPair, private val me: () -> PeerInfo, isKnown: (id: String) -> Boolean) {
    val gate = HandshakeGate(isKnown)

    /** To a device we connect to. */
    fun to(wanted: WantedPeer) = GuardedChannel(SecureChannel.initiator(keys(), me(), wanted))

    /** For a device that connected to us. */
    fun answering() = GuardedChannel(SecureChannel.responder(keys(), me()))
}
