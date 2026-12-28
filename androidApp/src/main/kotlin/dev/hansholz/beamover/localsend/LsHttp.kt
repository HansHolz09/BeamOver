package dev.hansholz.beamover.localsend

import dev.hansholz.beamover.UserFacing
import dev.hansholz.beamover.net.monotonicMillis
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.net.SocketTimeoutException

internal const val LS_TAG = "BeamOverLS"
internal class UserFacingException(message: String) : IOException(message), UserFacing
internal class BodyTooLargeException : IOException("body too large")
/** Another connection already has a large body in memory. */
internal class BodySlotTakenException : IOException("another large body")

/** Bytes behind a message (pipelining, an early next request) are kept for the next one. */
internal class HttpIn(private val input: InputStream) {
    private val buffer = ByteArray(64 * 1024)
    private var pending: ByteArray = EMPTY

    /** Null if the peer closed the connection cleanly before sending anything: how keep-alive connections end. */
    fun head(): HttpHeadReader? {
        val reader = HttpHeadReader()
        var fed = pending.isNotEmpty()
        if (fed) reader.feed(pending)
        while (reader.state == HttpHeadState.INCOMPLETE) {
            val n = input.read(buffer)
            if (n < 0) {
                if (!fed) return null
                throw EOFException("connection closed inside a message head")
            }
            if (n > 0) {
                reader.feed(buffer, 0, n)
                fed = true
            }
        }
        pending = if (reader.state == HttpHeadState.COMPLETE) reader.remainder() else EMPTY
        return reader
    }

    /**
     * Waits for the peer to close. The socket needs a short read timeout so that [active] is checked often. Must not run
     * at the same time as any other read.
     */
    fun awaitClose(active: () -> Boolean): Boolean {
        while (active()) {
            val n = try {
                input.read(buffer)
            } catch (e: SocketTimeoutException) {
                continue
            } catch (e: IOException) {
                return active()
            }
            // Once the decision is made the response goes out and the client may close at once: not a lost sender.
            if (n < 0) return active()
            if (n > 0) {
                pending += buffer.copyOf(n)
                return false
            }
        }
        return false
    }

    /**
     * False if the peer closed early or the framing is broken. Fails if [until] ([monotonicMillis]) is over, also while
     * the peer goes on sending. Inline, so that [sink] may suspend.
     */
    inline fun body(decoder: HttpBodyDecoder, until: Long = Long.MAX_VALUE, sink: (ByteArray, Int, Int) -> Unit): Boolean {
        if (!decoder.finished && !decoder.failed && pending.isNotEmpty()) {
            val chunk = pending
            val out = decoder.feed(chunk)
            if (out.isNotEmpty()) sink(out, 0, out.size)
            pending = chunk.copyOfRange(chunk.size - decoder.surplus, chunk.size)
        }
        while (!decoder.finished && !decoder.failed) {
            val n = input.read(buffer)
            if (n < 0) return decoder.completeAtEnd()
            if (monotonicMillis() > until) throw SocketTimeoutException("the body takes too long")
            if (n == 0) continue
            val out = decoder.feed(buffer, 0, n)
            if (out.isNotEmpty()) sink(out, 0, out.size)
            if (decoder.finished) pending = buffer.copyOfRange(n - decoder.surplus, n)
        }
        return decoder.finished && !decoder.failed
    }

    /** [grows] hears of every size before the memory for it is used. */
    fun collect(decoder: HttpBodyDecoder, limit: Int, until: Long = Long.MAX_VALUE, grows: (size: Int) -> Unit = {}): ByteArray {
        val out = ByteArrayOutputStream()
        val complete = body(decoder, until) { bytes, offset, length ->
            if (out.size() + length > limit) throw BodyTooLargeException()
            grows(out.size() + length)
            out.write(bytes, offset, length)
        }
        if (!complete) throw EOFException("body cut off")
        return out.toByteArray()
    }

    /** Closing a socket with unread bytes resets the connection, and the peer would get that instead of the answer. */
    fun drain(socket: Socket, millis: Int) {
        val end = monotonicMillis() + millis
        try {
            while (true) {
                val left = end - monotonicMillis()
                if (left <= 0) return
                socket.soTimeout = left.toInt()
                if (input.read(buffer) < 0) return
            }
        } catch (_: IOException) {
            // Timed out or gone: either way there is nothing left to wait for.
        }
    }

    private companion object {
        val EMPTY = ByteArray(0)
    }
}

internal class HttpResult(val status: Int, val body: ByteArray, val peerFingerprint: String?)
