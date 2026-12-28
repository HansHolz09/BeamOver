package dev.hansholz.beamover.net.control

import dev.hansholz.beamover.crypto.HandshakeLimiter
import dev.hansholz.beamover.crypto.SecureResult
import dev.hansholz.beamover.net.monotonicMillis
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** One [HandshakeLimiter] for Bluetooth and the LAN: counted apart, a stranger would have twice the attempts. */
internal class HandshakeGate(val isKnown: (id: String) -> Boolean, private val clock: () -> Long = ::monotonicMillis) {
    private val limiter = HandshakeLimiter()

    /** For a first frame from the address [source]. Null: turn the connection away. */
    @Synchronized fun knock(source: String): Knock? = limiter.begin(clock(), source)?.let(::Knock)

    /** One handshake that somebody else started. */
    inner class Knock(private val attempt: HandshakeLimiter.Attempt) {
        private var isAnswered = false

        /**
         * Waits until it is this handshake's turn; [receive] then gives the first frame to the channel. Returns the
         * answer; null: close the connection without one.
         */
        suspend fun answer(receive: () -> SecureResult): ByteArray? {
            try {
                delay(attempt.delayMillis.milliseconds)
            } catch (e: CancellationException) {
                gone()
                throw e
            }
            if (!synchronized(this@HandshakeGate) { limiter.startAnswer(attempt).also { isAnswered = it } }) return null
            val reply = receive() as? SecureResult.Reply
            if (reply == null) synchronized(this@HandshakeGate) { limiter.refused(attempt) }
            return reply?.frame
        }

        /** The connection ended. If it was still waiting, nobody learned a code, and another one may wait instead. */
        fun gone() = synchronized(this@HandshakeGate) { if (!isAnswered) limiter.refused(attempt) }

        fun established(id: String) { if (isKnown(id)) shown() }

        /** What the peer sent is in front of the user. */
        fun shown() = synchronized(this@HandshakeGate) { limiter.explained(attempt) }
    }
}
