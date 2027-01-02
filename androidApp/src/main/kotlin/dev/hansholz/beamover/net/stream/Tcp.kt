package dev.hansholz.beamover.net.stream

import android.util.Log
import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.crypto.StreamKeys
import dev.hansholz.beamover.localsend.ConnectionLimiter
import dev.hansholz.beamover.net.blocking
import dev.hansholz.beamover.net.monotonicMillis
import dev.hansholz.beamover.net.socketOrPlain
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "BeamOver"

/** The connections of the Wi-Fi routes. */
object Tcp {
    /** For all three messages, on both sides. */
    private const val HANDSHAKE_MS = 5_000L
    private const val CONNECT_ATTEMPT_MS = 2_500L
    /** A single device must not take all [SIDE_BY_SIDE] places; the peer itself needs a few for its parallel attempts. */
    private const val PER_ADDRESS = 6

    fun listen(): ServerSocket = ServerSocket().apply {
        reuseAddress = true
        bind(InetSocketAddress(0), 16)
    }

    /** [deadline] ([monotonicMillis]) is re-read on every round, so callers can extend it. */
    internal suspend fun accept(server: ServerSocket, keys: StreamKeys, deadline: () -> Long): Conduit {
        val limiter = ConnectionLimiter(SIDE_BY_SIDE, PER_ADDRESS)
        fun address(socket: Socket) = socket.inetAddress?.hostAddress.orEmpty()
        return acceptPeer(
            next = {
                val left = deadline() - monotonicMillis()
                if (left <= 0) throw IOException(Texts.get(R.string.error_peer_not_connected))
                server.soTimeout = left.coerceAtMost(1_000).toInt().coerceAtLeast(1)
                val socket = try { server.accept() } catch (_: SocketTimeoutException) { null }
                socket?.takeIf { synchronized(limiter) { limiter.acquire(address(it)) } }.also { if (it == null) socket?.close() }
            },
            handshake = { socket ->
                val address = address(socket)
                try {
                    blocking(socket, HANDSHAKE_MS) {
                        tune(socket)
                        Conduit.of(socket, StreamHandshake.accepting(keys, socket.getInputStream(), socket.getOutputStream()))
                    }.also { Log.d(TAG, "accept: connected from $address") }
                } finally {
                    synchronized(limiter) { limiter.release(address) }
                }
            },
        )
    }

    /**
     * Retried until [timeoutMs]: the peer's hotspot may still be handing out DHCP leases. All attempts are awaited before
     * giving up: a connection the peer may have committed to is never dropped.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    internal suspend fun connect(
        addresses: List<String>,
        port: Int,
        keys: StreamKeys,
        timeoutMs: Long,
        /** For addresses whose text form is not enough (IPv6 link-local and its interface). */
        addressFor: (String) -> InetAddress? = { null },
        factoryFor: (String) -> SocketFactory? = { null },
    ): Conduit {
        require(addresses.isNotEmpty()) { "no address" }
        val deadline = monotonicMillis() + timeoutMs
        val winner = CompletableDeferred<Conduit>()
        val attempts = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val busy = ConcurrentHashMap.newKeySet<String>()
        /** Whoever has it confirms; given back if that fails. */
        val claim = AtomicBoolean(false)
        val errors = ConcurrentHashMap<String, Throwable>()
        var lastError: Throwable? = null
        Log.d(TAG, "connect: trying $addresses:$port for ${timeoutMs / 1000} s")
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val left = deadline - monotonicMillis()
                if (left <= 0) break
                for (ip in addresses) {
                    if (left < 300 || !busy.add(ip)) continue
                    attempts.launch {
                        try {
                            val target = addressFor(ip)?.let { InetSocketAddress(it, port) } ?: InetSocketAddress(ip, port)
                            val conduit = attempt(target, keys, factoryFor(ip), deadline, claim)
                            if (!winner.complete(conduit)) conduit.close()
                        } catch (e: Throwable) {
                            lastError = e
                            errors[ip] = e
                        } finally {
                            busy.remove(ip)
                        }
                    }
                }
                withTimeoutOrNull(minOf(left, 350).milliseconds) { winner.join() }
                if (winner.isCompleted) return winner.await().also { Log.d(TAG, "connect: connected") }
            }
            // Attempts are bounded by the deadline: one may still win.
            attempts.coroutineContext.job.children.toList().joinAll()
            if (winner.isCompleted) return winner.await()
            Log.w(TAG, "connect: failed: " + errors.entries.joinToString { "${it.key}: ${it.value}" })
            throw IOException(Texts.get(R.string.error_unreachable_on_wifi, describe(lastError)), lastError)
        } catch (e: CancellationException) {
            if (!winner.completeExceptionally(e)) winner.getCompleted().close()
            throw e
        } finally {
            winner.cancel()
            attempts.cancel()
        }
    }

    private suspend fun attempt(target: InetSocketAddress, keys: StreamKeys, factory: SocketFactory?, deadline: Long, claim: AtomicBoolean): Conduit {
        val socket = factory?.socketOrPlain() ?: Socket()
        var claimed = false
        try {
            tune(socket)
            // Long enough for one SYN retransmission (after 1 s); parallel attempts cover the rest.
            val connectMs = minOf(CONNECT_ATTEMPT_MS, deadline - monotonicMillis()).coerceAtLeast(1)
            // The connect ends by itself; the margin only covers a cancel.
            blocking(socket, connectMs + 1_000) { socket.connect(target, connectMs.toInt()) }
            return blocking(socket, HANDSHAKE_MS) {
                val records = StreamHandshake.connecting(keys, socket.getInputStream(), socket.getOutputStream()) {
                    claim.compareAndSet(false, true).also { claimed = it }
                }
                Conduit.of(socket, records)
            }
        } catch (e: Throwable) {
            runCatching { socket.close() }
            if (claimed) claim.set(false)
            throw e
        }
    }

    private fun describe(e: Throwable?): String = when (e) {
        null -> Texts.get(R.string.tcp_reason_no_answer)
        is SocketTimeoutException, is CodedException -> Texts.get(R.string.tcp_reason_timeout)
        is ConnectException -> Texts.get(if (e.message?.contains("ECONNREFUSED") == true) R.string.tcp_reason_refused else R.string.tcp_reason_no_connection)
        is NoRouteToHostException -> Texts.get(R.string.tcp_reason_no_route)
        else -> e.message?.take(60) ?: e.javaClass.simpleName
    }

    // No SO_RCVBUF / SO_SNDBUF: setting them switches Linux's buffer autotuning off. A fixed 2 MB gave 5.8 MB/s where
    // autotuning got 17.
    private fun tune(socket: Socket) {
        runCatching { socket.tcpNoDelay = true }
        runCatching { socket.keepAlive = true }
    }
}
