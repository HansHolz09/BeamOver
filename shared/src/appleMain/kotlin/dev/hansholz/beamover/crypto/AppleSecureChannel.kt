// Called from the Swift apps through the Kotlin framework, which the IDE cannot see.
@file:Suppress("unused")

package dev.hansholz.beamover.crypto

import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.core.PeerInfo
import dev.hansholz.beamover.core.toByteArray
import dev.hansholz.beamover.core.toNSData
import platform.Foundation.NSData

/** The cases of [SecureResult]. */
enum class SecureEventKind { REPLY, ESTABLISHED, WRONG_DEVICE, MESSAGE, UNKNOWN, FAILED }

/** [SecureResult] in one class; what a [kind] does not have is null. */
class SecureEvent internal constructor(
    val kind: SecureEventKind,
    /** REPLY, and ESTABLISHED at the initiator: the frame to send. */
    val reply: NSData? = null,
    /** ESTABLISHED and WRONG_DEVICE. */
    val peer: PeerInfo? = null,
    /** ESTABLISHED: the verification code. */
    val code: String? = null,
    /** MESSAGE. */
    val message: BeamOverMessage? = null,
)

/** [SecureChannel] with NSData; the same rules apply. */
class AppleSecureChannel private constructor(private val inner: SecureChannel) {
    val established: Boolean get() = inner.established
    val maxFrame: Int get() = inner.maxFrame

    fun start(): NSData? = inner.start()?.toNSData()

    fun receive(frame: NSData): SecureEvent = when (val result = inner.receive(frame.toByteArray())) {
        is SecureResult.Reply -> SecureEvent(SecureEventKind.REPLY, reply = result.frame.toNSData())
        is SecureResult.Established ->
            SecureEvent(SecureEventKind.ESTABLISHED, reply = result.reply?.toNSData(), peer = result.peer, code = result.code)
        is SecureResult.WrongDevice -> SecureEvent(SecureEventKind.WRONG_DEVICE, peer = result.peer)
        is SecureResult.Message -> SecureEvent(SecureEventKind.MESSAGE, message = result.message)
        SecureResult.Unknown -> SecureEvent(SecureEventKind.UNKNOWN)
        SecureResult.Failed -> SecureEvent(SecureEventKind.FAILED)
    }

    @Throws(IllegalArgumentException::class, IllegalStateException::class)
    fun seal(message: BeamOverMessage): NSData = inner.seal(message).toNSData()

    fun close() = inner.close()

    companion object {
        val HANDSHAKE_MILLIS: Long get() = SecureChannel.HANDSHAKE_MILLIS

        fun initiator(identity: AppleKeyPair, me: PeerInfo, wanted: WantedPeer): AppleSecureChannel =
            AppleSecureChannel(SecureChannel.initiator(identity.keyPair(), me, wanted))

        fun responder(identity: AppleKeyPair, me: PeerInfo): AppleSecureChannel =
            AppleSecureChannel(SecureChannel.responder(identity.keyPair(), me))

        /** See [SecureChannel.startsHandshake]. */
        fun startsHandshake(frame: NSData): Boolean = SecureChannel.startsHandshake(frame.toByteArray())
    }
}
