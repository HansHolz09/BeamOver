package dev.hansholz.beamover.localsend

import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.Socket
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

internal class LsConnection(val socket: Socket, val peerFingerprint: String?, private val transport: Socket = socket) : Closeable {
    val output: OutputStream = socket.getOutputStream()
    private val input = HttpIn(socket.getInputStream())

    /** Skips interim 1xx answers such as 100 Continue. */
    fun response(method: String, maxBody: Int): HttpResult {
        while (true) {
            val reader = input.head() ?: throw EOFException("no response")
            val head = reader.response() ?: throw IOException("malformed response")
            if (head.status in 100..199) continue
            val body = input.collect(HttpBodyDecoder(HttpBody.ofResponse(head, method)), maxBody)
            return HttpResult(head.status, body, peerFingerprint)
        }
    }

    fun exchange(request: ByteArray, method: String = "POST", maxBody: Int = MAX_RESPONSE_BYTES): HttpResult {
        output.write(request)
        output.flush()
        return response(method, maxBody)
    }

    override fun close() {
        runCatching { socket.close() }
    }

    /**
     * Closing a TLS socket may wait for the very write that hangs. Shutting the TCP socket down below it ends that write.
     */
    fun abort() {
        runCatching { transport.shutdownInput() }
        runCatching { transport.shutdownOutput() }
        close()
    }

    companion object {
        const val MAX_RESPONSE_BYTES = 1024 * 1024
    }
}

/**
 * Cancelling the coroutine closes [resource] and thereby unblocks the read or write in progress. It is closed afterwards
 * in any case: every request uses its own connection.
 */
internal suspend fun <T> closingOnCancel(resource: Closeable, dispatcher: CoroutineDispatcher = Dispatchers.IO, block: () -> T): T = coroutineScope {
    // Undispatched: cancelled before it ran, it would close nothing, and an interrupt does not end a read.
    val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            runCatching { resource.close() }
        }
    }
    try {
        runInterruptible(dispatcher) { block() }
    } catch (e: IOException) {
        ensureActive() // the close above, not the connection, ended it
        throw e
    } finally {
        watcher.cancel()
        runCatching { resource.close() }
    }
}
