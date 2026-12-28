package dev.hansholz.beamover.net.control

import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.crypto.SecureChannel
import dev.hansholz.beamover.crypto.SecureResult
import java.io.IOException

/** A [SecureChannel] for a link whose reader, senders and closer are different threads. */
internal class GuardedChannel(private val channel: SecureChannel) {
    val established: Boolean @Synchronized get() = channel.established
    val maxFrame: Int @Synchronized get() = channel.maxFrame

    @Synchronized fun start(): ByteArray = checkNotNull(channel.start()) { "only the initiator starts" }

    @Synchronized fun receive(frame: ByteArray): SecureResult = channel.receive(frame)

    /** The frame has to be sent completely, and in this order; else the link must be closed. */
    @Synchronized fun seal(message: BeamOverMessage): ByteArray {
        if (!channel.established) throw IOException(Texts.get(R.string.error_disconnected))
        return channel.seal(message)
    }

    @Synchronized fun close() = channel.close()
}
