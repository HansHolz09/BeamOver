package dev.hansholz.beamover.net.stream

import android.util.Log
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.crypto.RecordKeys
import dev.hansholz.beamover.crypto.StreamKeys
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore

private const val TAG = "BeamOver"
/** So many connections prove themselves at a time; further ones wait. */
internal const val SIDE_BY_SIDE = 16

/** [StreamKeys] over a connection. Both calls block: the caller closes the connection at its deadline. */
internal object StreamHandshake {
    /** [isFirst] claims the session for this connection: the server commits to whichever gets our confirmation. */
    fun connecting(keys: StreamKeys, input: InputStream, output: OutputStream, isFirst: () -> Boolean = { true }): RecordKeys {
        val client = keys.client()
        output.write(client.hello)
        output.flush()
        val reply = ByteArray(StreamKeys.REPLY_SIZE).also { DataInputStream(input).readFully(it) }
        val finish = client.finish(reply) ?: refused()
        if (!isFirst()) throw IOException("another connection was first")
        output.write(finish.confirmation)
        output.flush()
        return finish.keys
    }

    /** Returns once the peer has proven that it knows the key. */
    fun accepting(keys: StreamKeys, input: InputStream, output: OutputStream): RecordKeys {
        val server = keys.server()
        val hello = ByteArray(StreamKeys.HELLO_SIZE).also { DataInputStream(input).readFully(it) }
        output.write(server.reply(hello) ?: refused())
        output.flush()
        val confirmation = ByteArray(StreamKeys.CONFIRMATION_SIZE).also { DataInputStream(input).readFully(it) }
        return server.finish(confirmation) ?: refused()
    }

    private fun refused(): Nothing = throw IOException(Texts.get(R.string.error_handshake_refused))
}

/**
 * The first connection that proves itself. The handshakes run side by side, so a stranger who says nothing does not keep
 * the peer waiting.
 */
internal suspend fun <S : Closeable> acceptPeer(
    /** Null if nobody came for now; fails when it is time to give up. May block for a second. */
    next: suspend () -> S?,
    handshake: suspend (S) -> Conduit,
): Conduit {
    val winner = CompletableDeferred<Conduit>()
    // Not the caller's scope: that would wait for a blocked accept.
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val slots = Semaphore(SIDE_BY_SIDE)
    scope.launch {
        try {
            while (true) {
                slots.acquire()
                ensureActive()
                val socket = next()
                if (socket == null) {
                    slots.release()
                    continue
                }
                // Undispatched: it runs even if the peer has just won, and closes the socket.
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        val conduit = handshake(socket)
                        if (!winner.complete(conduit)) conduit.close()
                    } catch (e: Exception) {
                        runCatching { socket.close() }
                        if (e is CancellationException) throw e
                        Log.d(TAG, "accept: handshake failed: $e")
                    } finally {
                        slots.release()
                    }
                }
            }
        } catch (e: Exception) {
            // One of those still at it may be the peer. This loop has a slot of its own.
            repeat(SIDE_BY_SIDE - 1) { slots.acquire() }
            winner.completeExceptionally(e)
        }
    }
    try {
        return winner.await()
    } catch (e: CancellationException) {
        @OptIn(ExperimentalCoroutinesApi::class)
        if (!winner.completeExceptionally(e) && winner.getCompletionExceptionOrNull() == null) winner.getCompleted().close()
        throw e
    } finally {
        scope.cancel()
    }
}
