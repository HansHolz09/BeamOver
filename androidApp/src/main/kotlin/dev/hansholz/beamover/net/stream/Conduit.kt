package dev.hansholz.beamover.net.stream

import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.UserFacing
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.core.FileMeta
import dev.hansholz.beamover.core.StreamWire
import dev.hansholz.beamover.crypto.RecordFormat
import dev.hansholz.beamover.crypto.RecordInputStream
import dev.hansholz.beamover.crypto.RecordKeys
import dev.hansholz.beamover.crypto.RecordOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket

/** A killed app often leaves no RST behind. */
internal const val STALL_MS = 10_000

/** [open] gives the bytes from the start, at least as many as [meta] says. */
class OutgoingFile(val meta: FileMeta, val open: suspend () -> InputStream)

/** An encrypted connection for files, between two devices that both proved to know the session's key. */
class Conduit internal constructor(
    rawInput: InputStream,
    rawOutput: OutputStream,
    keys: RecordKeys,
    /** Bluetooth moves a few hundred KB/s at best: small records keep the stall watchdog fed and cancellation quick. */
    val chunkSize: Int,
    maxPlain: Int,
    private val closer: Closeable,
    /** A Bluetooth socket has none; the watchdog covers it. */
    private val readTimeout: (Int) -> Unit = {},
) : Closeable {
    /** Called for bytes on the way, not for whole records: those may take a while to fill up on a slow link. */
    @Volatile internal var onBytes: () -> Unit = {}
    /** The other side heard from us that the transfer is over, and why. */
    @Volatile internal var isPeerTold = false

    private val raw = object : InputStream() {
        override fun read(): Int = rawInput.read().also { if (it >= 0) onBytes() }
        override fun read(b: ByteArray, off: Int, len: Int): Int = rawInput.read(b, off, len).also { if (it > 0) onBytes() }
        override fun close() = rawInput.close()
    }

    /** Gives out verified bytes only. */
    val input: InputStream = RecordInputStream(raw, keys.receive)

    val output: RecordOutputStream = RecordOutputStream(
        object : OutputStream() {
            override fun write(b: Int) = rawOutput.write(b).also { onBytes() }
            override fun write(b: ByteArray, off: Int, len: Int) = rawOutput.write(b, off, len).also { onBytes() }
            override fun flush() = rawOutput.flush()
            override fun close() = rawOutput.close()
        },
        keys.send, maxPlain,
    )

    fun setReadTimeout(ms: Int) = readTimeout(ms)

    /** Blocks until the other side hangs up. */
    internal fun dropInput() {
        val scratch = ByteArray(64 * 1024)
        while (raw.read(scratch, 0, scratch.size) >= 0) continue
    }

    override fun close() { runCatching { closer.close() } }

    companion object {
        internal fun of(socket: Socket, keys: RecordKeys) = Conduit(
            socket.getInputStream(), socket.getOutputStream(), keys,
            StreamWire.BUFFER_SIZE, RecordFormat.MAX_PLAIN, socket,
        ) { socket.soTimeout = it }
    }
}

internal class UnconfirmedException : IOException(Texts.get(R.string.error_receipt_not_confirmed))

/** The sender ended the transfer on purpose: nothing more will come, over no connection. */
internal class SenderGaveUpException(code: FailureCode?) : IOException(Texts.text(code ?: FailureCode.CANCELLED_BY_SENDER)), UserFacing
