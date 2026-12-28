package dev.hansholz.beamover.ble

import android.bluetooth.BluetoothDevice
import android.content.Context
import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.core.BleLink
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.core.FrameAssembler
import dev.hansholz.beamover.core.Frames
import dev.hansholz.beamover.core.PeerInfo
import dev.hansholz.beamover.crypto.SecureChannel
import dev.hansholz.beamover.crypto.SecureResult
import dev.hansholz.beamover.net.control.ControlLink
import dev.hansholz.beamover.net.control.GuardedChannel
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** A few chunks: a cancel lets them go out, because half a frame costs the whole link. */
private const val ALWAYS_FINISHED = 4 * 1024

/** One instance per send. */
class CentralLink internal constructor(
    private val context: Context,
    private val device: BluetoothDevice,
    private val newChannel: () -> GuardedChannel,
) : ControlLink {
    override val incoming = Channel<BeamOverMessage>(Channel.UNLIMITED)
    override val viaLan: Boolean get() = false
    override val quality: BleLink get() = opened().gatt.quality
    override val peer: PeerInfo get() = opened().who.peer
    override val code: String get() = opened().who.code

    @Volatile private var connection: Connection? = null
    @Volatile private var closed = false

    private fun opened() = checkNotNull(connection) { "not open" }

    override suspend fun open() {
        var lastError: Throwable? = null
        repeat(2) { attempt ->
            val next = Connection()
            try {
                next.open()
                connection = next
                if (closed) throw CancellationException("closed")
                if (!next.isGone) return
                while (incoming.tryReceive().isSuccess) continue
                throw IOException(Texts.get(R.string.error_disconnected))
            } catch (e: Throwable) {
                next.close()
                // Real cancellation (our own timeouts are IOExceptions) must propagate unchanged.
                if (e is CancellationException || (e is CodedException && e.code == FailureCode.WRONG_DEVICE)) throw e
                lastError = e
                if (attempt == 0) delay(300.milliseconds) // the classic GATT 133 hiccup usually clears on retry
            }
        }
        throw IOException(Texts.get(R.string.error_device_unreachable), lastError)
    }

    private inner class Connection {
        val gatt = GattClient(context, device, onChunk = ::received, onDropped = ::dropped)
        lateinit var who: SecureResult.Established
            private set
        @Volatile var isGone = false
            private set
        private val channel = newChannel()
        private val assembler = FrameAssembler()
        private val established = CompletableDeferred<SecureResult.Established>()
        private val writes = Mutex()

        suspend fun open() {
            gatt.connect(10_000)
            gatt.speedUp()
            gatt.discover(8_000)
            gatt.readInfo(5_000) // for the link quality only: what it says proves nothing
            gatt.subscribe()
            // From the first message on: each step before has its own limit, and may take longer in all.
            withTimeoutOrNull(SecureChannel.HANDSHAKE_MILLIS.milliseconds) {
                write(channel.start())
                who = established.await()
                write(checkNotNull(who.reply))
            } ?: throw CodedException(FailureCode.TIMED_OUT)
        }

        private suspend fun write(frame: ByteArray) {
            for (chunk in Frames.chunk(frame, gatt.chunkSize)) gatt.write(chunk)
        }

        suspend fun send(message: BeamOverMessage) = writes.withLock {
            val frame = channel.seal(message)
            try {
                if (frame.size <= ALWAYS_FINISHED) withContext(NonCancellable) { write(frame) } else write(frame)
            } catch (e: Throwable) {
                dropped()
                close()
                throw e
            }
        }

        private fun received(chunk: ByteArray) {
            val frame = synchronized(assembler) {
                assembler.feed(chunk, channel.maxFrame).also { if (assembler.refused) return broken() }
            } ?: return
            when (val result = channel.receive(frame)) {
                is SecureResult.Established -> established.complete(result)
                is SecureResult.WrongDevice -> established.completeExceptionally(CodedException(FailureCode.WRONG_DEVICE))
                is SecureResult.Message -> incoming.trySend(result.message)
                SecureResult.Unknown -> Unit
                is SecureResult.Reply, SecureResult.Failed -> broken()
            }
        }

        private fun broken() {
            dropped()
            close()
        }

        private fun dropped() {
            isGone = true
            val during = established.completeExceptionally(IOException(Texts.get(R.string.error_disconnected)))
            // Readers hear of it as a message; an open() still running gets the exception, and may try again.
            if (!during && connection === this) incoming.trySend(BeamOverMessage.Failure("", Texts.get(R.string.error_bluetooth_disconnected)))
        }

        fun close() {
            gatt.close()
            channel.close()
        }
    }

    override suspend fun send(message: BeamOverMessage) =
        (connection ?: throw IOException(Texts.get(R.string.error_not_connected))).send(message)

    override fun relax() { connection?.gatt?.relax() }

    override fun hurry() { connection?.gatt?.hurry() }

    override fun close() {
        closed = true
        connection?.close()
        incoming.close()
    }
}
