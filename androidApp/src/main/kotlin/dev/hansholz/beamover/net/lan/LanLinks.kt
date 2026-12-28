package dev.hansholz.beamover.net.lan

import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.core.BleLink
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.core.LanAdvert
import dev.hansholz.beamover.core.PeerInfo
import dev.hansholz.beamover.crypto.SecureChannel
import dev.hansholz.beamover.crypto.SecureResult
import dev.hansholz.beamover.net.blocking
import dev.hansholz.beamover.net.control.ControlLink
import dev.hansholz.beamover.net.control.GuardedChannel
import dev.hansholz.beamover.net.control.InboundLink
import java.io.IOException
import java.net.Socket
import javax.net.SocketFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val WRITE_MS = 15_000L

/** A control connection whose handshake is complete, for either side. */
internal class LanSession(private val socket: Socket, private val frames: LanFrames, private val channel: GuardedChannel, val peer: PeerInfo, val code: String) {
    private val writes = Mutex()
    @Volatile var isClosed = false
        private set

    suspend fun send(message: BeamOverMessage) = writes.withLock {
        try {
            blocking(socket, WRITE_MS) { frames.write(channel.seal(message)) }
        } catch (e: IOException) {
            close()
            throw e
        }
    }

    /** Blocks until the connection ends, always with an exception. */
    fun receiveAll(onMessage: (BeamOverMessage) -> Unit): Nothing = try {
        while (true) when (val result = channel.receive(frames.read(channel.maxFrame))) {
            is SecureResult.Message -> onMessage(result.message)
            SecureResult.Unknown -> Unit
            else -> throw IOException("broken channel")
        }
        @Suppress("UNREACHABLE_CODE") error("unreachable")
    } finally {
        close()
        channel.close()
    }

    fun close() {
        isClosed = true
        runCatching { socket.close() }
    }
}

class LanClientLink internal constructor(
    private val advert: LanAdvert,
    private val channel: GuardedChannel,
    private val factory: SocketFactory,
) : ControlLink {
    override val incoming = Channel<BeamOverMessage>(Channel.UNLIMITED)
    override val quality: BleLink? get() = null
    override val viaLan: Boolean get() = true
    override val peer: PeerInfo get() = opened().peer
    override val code: String get() = opened().code

    @Volatile private var session: LanSession? = null
    @Volatile private var closed = false
    private val reader = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override suspend fun open() {
        val socket = connectFirst(advert.addresses, advert.port, factory)
        // Around the call, not inside: a cancel can come before its block even starts.
        val session = try {
            blocking(socket, SecureChannel.HANDSHAKE_MILLIS) { handshake(socket) }
        } catch (e: Throwable) {
            runCatching { socket.close() }
            throw e
        }
        this.session = session
        if (closed) {
            session.close()
            throw IOException(Texts.get(R.string.error_disconnected))
        }
        reader.launch {
            try {
                session.receiveAll { incoming.trySend(it) }
            } catch (_: IOException) {
                // Like a Bluetooth drop: readers see a Failure without session.
                if (!closed) incoming.trySend(BeamOverMessage.Failure("", Texts.text(FailureCode.CONNECTION_LOST), FailureCode.CONNECTION_LOST.wire))
            }
        }
    }

    private fun handshake(socket: Socket): LanSession {
        socket.keepAlive = true
        socket.tcpNoDelay = true
        val frames = LanFrames(socket)
        frames.writePreamble()
        frames.write(channel.start())
        frames.readPreamble()
        return when (val result = channel.receive(frames.read(channel.maxFrame))) {
            is SecureResult.Established -> {
                frames.write(checkNotNull(result.reply))
                LanSession(socket, frames, channel, result.peer, result.code)
            }
            is SecureResult.WrongDevice -> throw CodedException(FailureCode.WRONG_DEVICE)
            else -> throw IOException(Texts.get(R.string.error_handshake_refused))
        }
    }

    private fun opened() = checkNotNull(session) { "not open" }

    override suspend fun send(message: BeamOverMessage) =
        (session ?: throw IOException(Texts.get(R.string.error_not_connected))).send(message)

    override fun close() {
        closed = true
        session?.close()
        incoming.close()
        reader.cancel()
    }
}

internal class LanInboundLink(private val session: LanSession, private val onShown: () -> Unit) : InboundLink {
    override val peer: PeerInfo get() = session.peer
    override val code: String get() = session.code
    override val isClosed: Boolean get() = session.isClosed
    override suspend fun send(message: BeamOverMessage) = session.send(message)
    override fun shown() = onShown()
}
