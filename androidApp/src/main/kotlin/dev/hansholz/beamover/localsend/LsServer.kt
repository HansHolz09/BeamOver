package dev.hansholz.beamover.localsend

import android.util.Log
import dev.hansholz.beamover.crypto.Hex
import dev.hansholz.beamover.net.monotonicMillis
import dev.hansholz.beamover.net.stream.Pipe
import java.io.IOException
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class LsServer(
    private val listener: ServerSocket,
    private val tls: LsTls?,
    private val desk: ReceiveDesk,
    private val host: LsReceiverHost,
    private val scope: CoroutineScope,
    /** [failed] is true by then. */
    private val onFailure: () -> Unit = {},
) {
    val port: Int get() = listener.localPort
    private val limiter = ConnectionLimiter()
    @Volatile private var closed = false

    @Volatile var failed = false
        private set

    // Last: it uses everything above.
    private val acceptor: Job = scope.launch(Dispatchers.IO) { acceptLoop() }

    /** Connections that are being served finish on their own. */
    fun close() {
        closed = true
        runCatching { listener.close() }
        acceptor.cancel()
    }

    /**
     * A failed accept rarely means a broken socket (the peer went away first, no free descriptors during a scan): pause
     * and go on. Only a row of other errors counts as its end.
     */
    private suspend fun acceptLoop() {
        var failures = 0
        var pause = ACCEPT_PAUSE_MIN_MS
        while (!closed) {
            val socket = try {
                listener.accept()
            } catch (e: Exception) {
                if (closed) return
                Log.w(LS_TAG, "accept failed", e)
                if (!isOutOfResources(e)) failures++
                if (listener.isClosed || failures >= MAX_ACCEPT_FAILURES) {
                    failed = true
                    onFailure()
                    return
                }
                delay(pause.milliseconds)
                pause = minOf(pause * 2, ACCEPT_PAUSE_MAX_MS)
                continue
            }
            failures = 0
            pause = ACCEPT_PAUSE_MIN_MS
            val address = socket.inetAddress?.hostAddress.orEmpty()
            if (!synchronized(limiter) { limiter.acquire(address) }) {
                Log.d(LS_TAG, "too many connections, refusing one from $address")
                runCatching { socket.close() }
                continue
            }
            scope.launch(serving) {
                try {
                    serve(socket)
                } catch (e: IOException) {
                    Log.d(LS_TAG, "connection from ${socket.inetAddress?.hostAddress}: ${e.message}")
                } catch (e: RuntimeException) {
                    Log.w(LS_TAG, "connection from ${socket.inetAddress?.hostAddress} failed", e)
                } finally {
                    runCatching { socket.close() }
                    desk.releaseBody(socket)
                    synchronized(limiter) { limiter.release(address) }
                }
            }
        }
    }

    private fun isOutOfResources(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.take(8).any { cause -> RESOURCE_ERRORS.any { it in cause.message.orEmpty() } }

    private suspend fun serve(socket: Socket) {
        val remote = LocalSendAddress.normalize(socket.inetAddress?.hostAddress ?: return)
        socket.soTimeout = HANDSHAKE_TIMEOUT_MS
        socket.tcpNoDelay = true
        val certificateFingerprint = if (socket is SSLSocket && tls != null) tls.handshakeAccepted(socket) else null
        // The stream getters may block on a TLS socket.
        val (input, output) = withContext(serving) { HttpIn(socket.getInputStream()) to socket.getOutputStream() }
        while (true) {
            socket.soTimeout = IDLE_TIMEOUT_MS
            val reader = input.head() ?: return
            if (reader.state == HttpHeadState.TOO_LARGE) {
                output.respond(HttpCodec.response(LocalSendReceiver.headTooLarge(), keepAlive = false))
                input.drain(socket, DRAIN_MS)
                return
            }
            val head = reader.request()
            if (head == null) {
                output.respond(HttpCodec.response(LocalSendReceiver.badRequest(), keepAlive = false))
                return
            }
            socket.soTimeout = BODY_TIMEOUT_MS
            val decoder = HttpBodyDecoder(HttpBody.ofRequest(head))
            val offer = OfferSlot()
            val reply = try {
                handle(head, decoder, input, output, socket, remote, certificateFingerprint, offer)
            } catch (e: BodyTooLargeException) {
                LocalSendReceiver.bodyTooLarge()
            } catch (e: BodySlotTakenException) {
                LocalSendReceiver.bodySlotTaken()
            }
            val keepAlive = HttpCodec.keepAlive(head) && decoder.finished && !decoder.failed && !reply.close
            try {
                output.respond(HttpCodec.response(reply, keepAlive))
            } catch (e: IOException) {
                // The sender gave up while the user decided: it will never upload, so free the receiver at once.
                offer.sessionId?.let { desk.end(it, SessionEndReason.SENDER_GONE) }
                throw e
            } finally {
                // The watcher may still sit in a read; the next request must not race it.
                offer.watcher?.join()
            }
            if (!keepAlive) {
                // Refused while the body was still coming: let the sender read why.
                if (!decoder.finished) input.drain(socket, DRAIN_MS)
                return
            }
        }
    }

    private suspend fun handle(
        head: HttpRequestHead,
        decoder: HttpBodyDecoder,
        input: HttpIn,
        output: OutputStream,
        socket: Socket,
        remote: String,
        certificateFingerprint: String?,
        offerSlot: OfferSlot,
    ): HttpReply {
        val route = LocalSendReceiver.route(head.method, head.path)
        if (route == LocalSendRoute.NOT_FOUND) return LocalSendReceiver.notFound()
        if (decoder.failed) return LocalSendReceiver.badRequest()
        if (route == LocalSendRoute.UPLOAD) return upload(head, decoder, input, output, socket, remote)

        val limit = LocalSendReceiver.maxBodyBytes(route)
        val framing = HttpBody.ofRequest(head)
        if (framing.kind == HttpBodyKind.LENGTH && framing.length > limit) return LocalSendReceiver.bodyTooLarge()
        if (framing.kind == HttpBodyKind.LENGTH) desk.claimBody(socket, framing.length)
        if (HttpCodec.expectsContinue(head) && !decoder.finished) output.respond(HttpCodec.continueResponse())
        val body = input.collect(decoder, limit, until = monotonicMillis() + JSON_BODY_MS) { size -> desk.claimBody(socket, size.toLong()) }
        return when (route) {
            LocalSendRoute.INFO -> desk.locked { info(head.query) }
            LocalSendRoute.REGISTER -> {
                val result = desk.locked { register(body, remote, certificateFingerprint, monotonicMillis()) }
                result.peer?.let(host::onPeer)
                result.reply
            }
            LocalSendRoute.PREPARE_UPLOAD -> {
                val result = desk.locked { prepareUpload(head.query, body, remote, certificateFingerprint, monotonicMillis()) }
                desk.releaseBody(socket)
                result.oversized?.let(host::onOversized)
                val offer = result.offer
                when {
                    result.text?.let(host::onText) == false -> HttpReply.error(403, "Rejected")
                    result.reply != null -> result.reply!!
                    offer != null -> {
                        Log.i(LS_TAG, "offer ${offer.sessionId} from ${offer.sender.displayName} ($remote): ${offer.files.size} files, ${offer.totalBytes} bytes")
                        offerSlot.sessionId = offer.sessionId
                        // A sender that gives up closes its connection; unnoticed, the receiver would stay busy (409 for
                        // everyone) until the timeout.
                        val watching = AtomicBoolean(true)
                        socket.soTimeout = WATCH_POLL_MS
                        offerSlot.watcher = scope.launch(serving) {
                            if (input.awaitClose { watching.get() }) {
                                Log.i(LS_TAG, "offer ${offer.sessionId}: sender gone while waiting")
                                desk.end(offer.sessionId, SessionEndReason.SENDER_GONE)
                            }
                        }
                        try {
                            host.decide(offer)
                        } finally {
                            watching.set(false)
                        }
                    }
                    else -> LocalSendReceiver.badRequest()
                }
            }
            LocalSendRoute.CANCEL -> {
                val result = desk.locked { cancel(head.query, remote) }
                result.session?.let(desk::ended)
                result.outgoingSessionId?.let { host.onOutgoingCancel(it, result.remoteAddress) }
                result.reply
            }
        }
    }

    private suspend fun upload(head: HttpRequestHead, decoder: HttpBodyDecoder, input: HttpIn, output: OutputStream, socket: Socket, remote: String): HttpReply {
        val start = desk.locked { beginUpload(head.query, remote, monotonicMillis()) }
        start.reply?.let { return it }
        val ticket = start.ticket ?: return LocalSendReceiver.badRequest()
        desk.track(ticket.sessionId, socket)
        var status: UploadStatus
        var saved: LsFileTarget? = null
        var handle: String? = null
        var savedName = ""
        try {
            if (HttpCodec.expectsContinue(head) && !decoder.finished) output.respond(HttpCodec.continueResponse())
            val target = host.openFile(ticket)
            try {
                val digest = ticket.expectedSha256?.let { MessageDigest.getInstance("SHA-256") }
                var written = 0L
                var reported = 0L
                fun store(bytes: ByteArray, offset: Int, length: Int) {
                    target.output.write(bytes, offset, length)
                    digest?.update(bytes, offset, length)
                    written += length
                    if (written - reported >= PROGRESS_STEP_BYTES) {
                        reported = written
                        host.onProgress(ticket, written)
                    }
                }
                var received = 0L
                fun expect(length: Int) {
                    received += length
                    if (received > ticket.expectedSize) throw IOException("more than the announced ${ticket.expectedSize} bytes")
                }
                val complete = if (ticket.expectedSize <= DIRECT_BYTES) {
                    input.body(decoder) { bytes, offset, length ->
                        expect(length)
                        store(bytes, offset, length)
                    }
                } else coroutineScope {
                    // Decrypting on one thread, hashing and writing on another: a slow disk does not leave the socket
                    // unread.
                    val pipe = Pipe(PIPE_BYTES, PIPE_BUFFERS)
                    val writer = launch(Dispatchers.IO) {
                        while (true) {
                            val slice = pipe.next() ?: break
                            store(slice.bytes, 0, slice.length)
                            pipe.recycle(slice)
                        }
                    }
                    input.body(decoder) { bytes, offset, length ->
                        expect(length)
                        pipe.put(bytes, offset, length)
                        pipe.handOver()
                    }.also {
                        pipe.flush()
                        pipe.end()
                        writer.join()
                    }
                }
                target.output.close()
                host.onProgress(ticket, written)
                status = if (complete) ticket.statusFor(written, digest?.digest()?.let(Hex::lower)) else UploadStatus.FAILED
                if (status == UploadStatus.FAILED) Log.w(LS_TAG, "upload ${ticket.sessionId}/${ticket.fileId}: $written of ${ticket.expectedSize} bytes (body complete: $complete)")
                if (status == UploadStatus.SAVED) {
                    handle = target.commit()
                    savedName = target.name
                    saved = target
                }
            } finally {
                if (handle == null) {
                    runCatching { target.output.close() }
                    target.discard()
                }
            }
        } catch (e: Exception) {
            // Anything, also a MediaStore refusal: the file must be settled, or the session would hang.
            Log.w(LS_TAG, "upload ${ticket.sessionId}/${ticket.fileId} failed: ${e.message}")
            status = UploadStatus.FAILED
        } finally {
            desk.untrack(ticket.sessionId, socket)
        }
        if (status == UploadStatus.CHECKSUM_MISMATCH) Log.w(LS_TAG, "upload ${ticket.sessionId}/${ticket.fileId}: checksum mismatch")
        val end = desk.locked {
            finishUpload(ticket, status, monotonicMillis()).also { end ->
                if (end.reply.status == 200) handle?.let { host.onFileSaved(ticket, it, savedName) }
            }
        }
        // The session ended meanwhile: nobody would see the file.
        if (end.reply.status != 200) saved?.discard()
        end.session?.let(desk::ended)
        return end.reply
    }

    private class OfferSlot {
        var sessionId: String? = null
        var watcher: Job? = null
    }

    private fun OutputStream.respond(bytes: ByteArray) {
        write(bytes)
        flush()
    }

    private companion object {
        const val ACCEPT_PAUSE_MIN_MS = 50L
        const val ACCEPT_PAUSE_MAX_MS = 1_000L
        const val MAX_ACCEPT_FAILURES = 10
        val RESOURCE_ERRORS = listOf("EMFILE", "ENFILE", "ENOBUFS", "ENOMEM", "Too many open files")
        const val DRAIN_MS = 1_000
        const val HANDSHAKE_TIMEOUT_MS = 10_000
        const val IDLE_TIMEOUT_MS = 30_000
        const val BODY_TIMEOUT_MS = 30_000
        /** For all of it: a byte now and then would keep the only place for large bodies. */
        const val JSON_BODY_MS = 60_000L
        const val PROGRESS_STEP_BYTES = 256 * 1024L
        /** Handing a small file over to another thread would not pay. */
        const val DIRECT_BYTES = 1024 * 1024L
        const val PIPE_BYTES = 512 * 1024
        const val PIPE_BUFFERS = 4
        /**
         * Idle connections block a thread each, which BeamOver's transfers would miss on [Dispatchers.IO] itself. One
         * more for the watcher of a waiting offer.
         */
        val serving = Dispatchers.IO.limitedParallelism(ConnectionLimiter.MAX_CONNECTIONS + 1, "localsend-server")
        const val WATCH_POLL_MS = 200
    }
}
