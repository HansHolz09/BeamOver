package dev.hansholz.beamover.net.lan

import android.util.Log
import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.crypto.SecureChannel
import dev.hansholz.beamover.crypto.SecureResult
import dev.hansholz.beamover.net.blocking
import dev.hansholz.beamover.net.control.Channels
import dev.hansholz.beamover.net.control.InboundLink
import dev.hansholz.beamover.net.monotonicMillis
import java.io.EOFException
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "BeamOverLan"
private const val MAX_CONNECTIONS = 8
private const val LOOK_MS = 5_000L
/** About six seconds with the growing pauses. */
private const val MAX_ACCEPT_FAILURES = 6
private const val ACCEPT_PAUSE_MS = 100L

/** Each open connection blocks a thread, which the transfers on [Dispatchers.IO] would miss. */
private val serving = Dispatchers.IO.limitedParallelism(MAX_CONNECTIONS, "lan-control")

/** Accepts control connections from the local network and hands on what comes over them. */
internal class LanServer(
    private val scope: CoroutineScope,
    private val channels: Channels,
    private val onMessage: (InboundLink, BeamOverMessage) -> Unit,
    /** The server closed itself after too many failures. */
    private val onFailed: () -> Unit,
    /** Whether an offer that came over the link is still open. */
    private val isInUse: (InboundLink) -> Boolean,
    private val limits: Limits = Limits(),
) {
    class Limits(
        /** Keeps a single device from taking all [MAX_CONNECTIONS] and locking the others out. */
        val perAddress: Int = 3,
        val handshakeMs: Long = SecureChannel.HANDSHAKE_MILLIS,
        /** For a connection without an open session. */
        val idleMs: Long = 60_000L,
    )

    private class Connection(val socket: Socket, val address: String) {
        @Volatile var link: LanInboundLink? = null
    }

    /** The oldest first. */
    private val connections = ArrayList<Connection>()

    /** Null if the port cannot be opened. */
    suspend fun open(lan: Lan): ServerSocket? {
        val server = withContext(Dispatchers.IO) {
            runCatching { ServerSocket(0, 16, lan.address).apply { reuseAddress = true } }
                .onFailure { Log.w(TAG, "no control server", it) }.getOrNull()
        } ?: return null
        Log.i(TAG, "control server on ${lan.hostAddress}:${server.localPort}")
        scope.launch(Dispatchers.IO) { acceptLoop(server, lan) }
        return server
    }

    /**
     * One failure says little (the peer went away first, too many open files for a moment): pause and go on. After a row
     * of them a new server is started.
     */
    private suspend fun acceptLoop(server: ServerSocket, lan: Lan) {
        var failures = 0
        while (true) {
            val socket = try {
                server.accept()
            } catch (e: IOException) {
                if (server.isClosed) return
                Log.w(TAG, "accept failed", e)
                if (++failures >= MAX_ACCEPT_FAILURES) {
                    runCatching { server.close() }
                    onFailed()
                    return
                }
                delay((ACCEPT_PAUSE_MS shl failures).milliseconds)
                continue
            }
            failures = 0
            val remote = socket.inetAddress
            val address = remote?.hostAddress.orEmpty()
            val connection = Connection(socket, address)
            if (!inSubnet(remote, lan) || !admit(connection)) {
                Log.w(TAG, "refused control connection from $address")
                runCatching { socket.close() }
                continue
            }
            // Only the reads run on [serving]: with all its threads blocked, the deadlines would not run there.
            scope.launch {
                try { serve(connection) } finally { synchronized(connections) { connections -= connection } }
            }
        }
    }

    /** When all places are taken, one gives way that no known device and no open offer needs: of the address with the most. */
    private fun admit(new: Connection): Boolean = synchronized(connections) {
        val held = connections.groupingBy { it.address }.eachCount()
        if ((held[new.address] ?: 0) >= limits.perAddress) return false
        if (connections.size >= MAX_CONNECTIONS) {
            val spare = connections.filter { c -> c.link?.let { !channels.gate.isKnown(it.peer.id) && !isInUse(it) } ?: true }
                .maxByOrNull { held.getValue(it.address) } ?: return false
            Log.d(TAG, "all places taken, closing the connection from ${spare.address}")
            connections -= spare
            runCatching { spare.socket.close() }
        }
        connections += new
        true
    }

    private suspend fun serve(connection: Connection) {
        val socket = connection.socket
        val link = try {
            blocking(socket, limits.handshakeMs, serving) { handshake(socket) }
        } catch (e: Exception) {
            // Probes close right away (EOF): not worth a line.
            if (e !is EOFException) Log.d(TAG, "control handshake from ${connection.address}: ${e.message}")
            null
        }
        if (link == null) {
            runCatching { socket.close() }
            return
        }
        Log.d(TAG, "control connection from '${link.first.peer.name}' (${connection.address})")
        val (session, inbound) = link
        connection.link = inbound
        try {
            receiveAll(session, inbound)
        } catch (_: IOException) {
        } catch (e: RuntimeException) {
            Log.w(TAG, "control connection from '${session.peer.name}'", e)
        }
    }

    private suspend fun receiveAll(session: LanSession, inbound: LanInboundLink): Unit = coroutineScope {
        val usedAt = AtomicLong(monotonicMillis())
        val watch = launch(start = CoroutineStart.UNDISPATCHED) {
            while (true) {
                delay(minOf(LOOK_MS, limits.idleMs).milliseconds)
                if (isInUse(inbound)) usedAt.set(monotonicMillis())
                else if (monotonicMillis() - usedAt.get() >= limits.idleMs) {
                    Log.d(TAG, "control connection from '${session.peer.name}' idle, closing")
                    return@launch session.close()
                }
            }
        }
        try {
            withContext(serving) {
                session.receiveAll {
                    usedAt.set(monotonicMillis())
                    onMessage(inbound, it)
                }
            }
        } finally { watch.cancel() }
    }

    private suspend fun handshake(socket: Socket): Pair<LanSession, LanInboundLink>? {
        socket.keepAlive = true
        socket.tcpNoDelay = true
        val frames = LanFrames(socket)
        val channel = channels.answering()
        frames.readPreamble()
        val first = frames.read(channel.maxFrame)
        val knock = channels.gate.knock(socket.inetAddress?.hostAddress.orEmpty()) ?: return null
        val answer = knock.answer { if (socket.isClosed) SecureResult.Failed else channel.receive(first) } ?: return null
        frames.writePreamble()
        frames.write(answer)
        val result = channel.receive(frames.read(channel.maxFrame)) as? SecureResult.Established ?: return null
        knock.established(result.peer.id)
        val session = LanSession(socket, frames, channel, result.peer, result.code)
        return session to LanInboundLink(session, onShown = knock::shown)
    }

    private fun inSubnet(remote: InetAddress?, lan: Lan): Boolean {
        val r = (remote as? Inet4Address)?.address ?: return false
        val l = lan.address.address
        val bits = lan.prefixLength.coerceIn(0, 32)
        val mask = if (bits == 0) 0 else -1 shl (32 - bits)
        fun int(b: ByteArray) = ((b[0].toInt() and 0xFF) shl 24) or ((b[1].toInt() and 0xFF) shl 16) or ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
        return int(r) and mask == int(l) and mask
    }
}
