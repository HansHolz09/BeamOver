package dev.hansholz.beamover.localsend

import android.util.Log
import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.UserFacing
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.files.FileLostException
import dev.hansholz.beamover.net.monotonicMillis
import dev.hansholz.beamover.net.stream.ReadAhead
import dev.hansholz.beamover.net.stream.Watchdog
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext

/** [FileDto.size] must be exact: it becomes the Content-Length, and receivers discard a file of any other length. */
internal class SendFile(val dto: FileDto, val open: suspend () -> InputStream)

internal sealed interface SendOutcome {
    data object Delivered : SendOutcome
    /**
     * The receiver chose only [sent] files, or did not save the others; [failure] says why the first of these failed. The
     * session is over.
     */
    data class Partial(val sent: Int, val offered: Int, val failure: String?) : SendOutcome
    data object Declined : SendOutcome
    data object Busy : SendOutcome
    data object TooManyAttempts : SendOutcome
    data object NothingAccepted : SendOutcome
    data object PinCancelled : SendOutcome
    /** 403 on an upload. */
    data object StoppedByReceiver : SendOutcome
    data class Failed(val message: String, val storageFull: Boolean = false) : SendOutcome
}

internal interface SendListener {
    fun waiting()

    /**
     * [sessionId] is set if the receiver accepted: a cancel must then name it. Called before a cancelled send can end, so
     * the id is never lost.
     */
    fun answered(sessionId: String?)

    fun progress(sent: Long, total: Long)

    /** Returns null if the user cancels. [wrong]: the last PIN was refused. */
    suspend fun pin(wrong: Boolean): String?
}

/** Telling the receiver that nothing more comes, after a cancel or a failure, is the caller's job. */
internal class LsSend(
    private val local: DeviceInfo,
    private val peer: LocalSendPeer,
    private val connect: (timeoutMillis: Int) -> LsConnection,
    private val listener: SendListener,
    private val stallMs: Int = STALL_MS,
) {
    /**
     * LocalSend 1.19 takes a longer text for a file that it lets the user accept and then waits for, so whatever text it
     * hands out a token for is uploaded.
     */
    suspend fun text(text: String): SendOutcome {
        val id = UUID.randomUUID().toString()
        val bytes = text.encodeToByteArray()
        val file = SendFile(FileDto(id, "$id.txt", bytes.size.toLong(), LocalSendFiles.TEXT_MIME)) { bytes.inputStream() }
        return prepare({ LocalSendSender.textOffer(local, text, id) }, fileCount = { 1 }) { outcome ->
            if (outcome.kind == PrepareOutcomeKind.ACCEPTED) upload(outcome, mapOf(id to file))
            else if (LocalSendFiles.isInlineText(text)) SendOutcome.Delivered
            else SendOutcome.NothingAccepted
        }
    }

    /**
     * [ready] opens and checks the files on an IO thread while the connection comes up; nothing is offered before it is
     * through.
     */
    suspend fun files(ready: suspend () -> List<SendFile>): SendOutcome {
        var byId = emptyMap<String, SendFile>()
        val offer = suspend {
            val files = withContext(Dispatchers.IO) { ready() }
            byId = files.associateBy { it.dto.id }
            LocalSendSender.fileOffer(local, files.map { it.dto })
        }
        return prepare(offer, fileCount = { byId.size }) { outcome ->
            if (outcome.kind == PrepareOutcomeKind.ACCEPTED) upload(outcome, byId) else SendOutcome.NothingAccepted
        }
    }

    private suspend fun upload(outcome: PrepareOutcome, files: Map<String, SendFile>): SendOutcome {
        val accepted = outcome.tokens.mapNotNull { (id, token) -> files[id]?.let { Upload(it, token) } }
        if (accepted.isEmpty()) return SendOutcome.NothingAccepted
        val total = accepted.sumOf { it.file.dto.size }
        val started = monotonicMillis()
        listener.progress(0, total)
        val failed = try {
            uploadAll(outcome.sessionId, accepted, total)
        } catch (e: UploadsEnded) {
            return e.outcome
        }
        val millis = maxOf(1, monotonicMillis() - started)
        val sent = accepted.size - failed.size
        Log.i(LS_TAG, "uploaded $sent of ${files.size} files (${accepted.size} accepted, $total bytes) to ${peer.address} in $millis ms (${total / millis / 1000} MB/s)")
        return when (sent) {
            0 -> failed.first()
            files.size -> SendOutcome.Delivered
            else -> SendOutcome.Partial(sent, files.size, failed.firstOrNull()?.message)
        }
    }

    /** [failure]: how its upload next to others failed; then it is tried once more, alone. */
    private class Upload(val file: SendFile, val token: String, val failure: Failure? = null)

    private class Failure(val outcome: SendOutcome?, val error: IOException?) {
        fun raise(): Nothing = throw error ?: UploadsEnded(outcome!!)
    }

    private class UploadsEnded(val outcome: SendOutcome) : Exception()

    /**
     * Setting up a connection takes most of the time of a small file: those go [PARALLEL] at a time. After a refusal all
     * go one after another, the refused one again: only what a receiver says to a single upload counts.
     */
    private suspend fun uploadAll(sessionId: String, accepted: List<Upload>, total: Long): List<SendOutcome.Failed> = coroutineScope {
        val failed = ConcurrentLinkedQueue<SendOutcome.Failed>()
        val gate = Semaphore(PARALLEL)
        val progress = Progress(total)
        val again = ConcurrentLinkedQueue<Upload>()
        val waiting = ArrayDeque(accepted)
        val sideBySide = AtomicBoolean(accepted.size > 1)
        while (true) {
            var next = again.poll() ?: waiting.firstOrNull()
            var width = if (next != null && next.failure == null && next.file.dto.size <= SMALL_FILE && sideBySide.get()) 1 else PARALLEL
            repeat(width) { gate.acquire() }
            if (next == null) { // the last ones are through; were they refused?
                next = again.poll() ?: break
            } else if (width < PARALLEL && !sideBySide.get()) { // one was refused meanwhile
                repeat(PARALLEL - width) { gate.acquire() }
                width = PARALLEL
            }
            if (next.failure == null) waiting.removeFirst()
            launch {
                val failure = attempt(sessionId, next, progress)
                val ofFile = failure?.outcome as? SendOutcome.Failed
                when {
                    failure == null -> Unit
                    width == PARALLEL && ofFile != null -> {
                        if (ofFile.storageFull && failed.any { it.storageFull }) failure.raise()
                        Log.w(LS_TAG, "${peer.address} did not save a file: ${ofFile.message}")
                        failed += ofFile
                    }
                    width == PARALLEL || !failure.mayBeTheCompany() -> failure.raise()
                    else -> {
                        Log.w(LS_TAG, "${peer.address} refused an upload next to others (${failure.outcome ?: failure.error}), one at a time from now on")
                        sideBySide.set(false)
                        again += Upload(next.file, next.token, failure)
                    }
                }
                repeat(width) { gate.release() }
            }
        }
        failed.toList()
    }

    /** Not if the receiver is gone or somebody else, or the file is the problem. */
    private fun Failure.mayBeTheCompany(): Boolean =
        error == null || !(error is UserFacing || error is CodedException || error is FileLostException || error is SSLPeerUnverifiedException)

    private suspend fun attempt(sessionId: String, next: Upload, progress: Progress): Failure? {
        val reporter = progress.file()
        val failure = try {
            upload(sessionId, next.file, next.token, reporter)?.let { Failure(it, null) }
        } catch (e: IOException) {
            Failure(null, e)
        } ?: return null
        reporter(0)
        // LocalSend refuses a file whose first upload broke off. Then that one tells why, not the refusal.
        val before = next.failure ?: return failure
        return if (failure.outcome == SendOutcome.StoppedByReceiver) before else failure
    }

    private inner class Progress(private val total: Long) {
        private var sent = 0L

        /** Less than before if the file starts again. */
        fun file(): (Long) -> Unit {
            var ofFile = 0L
            return { now ->
                synchronized(this) {
                    sent += now - ofFile
                    ofFile = now
                    listener.progress(sent, total)
                }
            }
        }
    }

    private suspend fun prepare(offer: suspend () -> ByteArray, fileCount: () -> Int, accepted: suspend (PrepareOutcome) -> SendOutcome): SendOutcome {
        var pin: String? = null
        var (body, first) = whileConnecting(offer)
        while (true) {
            val connection = first ?: open()
            first = null
            // The answer only comes once the other user decided; LocalSend itself waits forever.
            connection.socket.soTimeout = DECISION_TIMEOUT_MS
            listener.waiting()
            val outcome = closingOnCancel(connection) {
                val response = connection.exchange(
                    LocalSendSender.prepareUploadRequest(peer, body, pin),
                    maxBody = LocalSendSender.maxPrepareResponseBytes(fileCount()),
                )
                LocalSendSender.prepareOutcome(response.status, response.body).also { outcome ->
                    listener.answered(outcome.sessionId.takeIf { it.isNotEmpty() })
                }
            }
            return when (outcome.kind) {
                PrepareOutcomeKind.ACCEPTED, PrepareOutcomeKind.NO_UPLOAD_NEEDED -> accepted(outcome)
                PrepareOutcomeKind.PIN_REQUIRED -> {
                    pin = listener.pin(wrong = pin != null) ?: return SendOutcome.PinCancelled
                    continue
                }
                PrepareOutcomeKind.REJECTED -> SendOutcome.Declined
                PrepareOutcomeKind.BUSY -> SendOutcome.Busy
                PrepareOutcomeKind.TOO_MANY_ATTEMPTS -> SendOutcome.TooManyAttempts
                PrepareOutcomeKind.NO_SPACE -> SendOutcome.Failed(Texts.text(FailureCode.NO_SPACE))
                PrepareOutcomeKind.FAILED -> {
                    // The peer's own error text is English and unchecked: logged, never shown.
                    Log.w(LS_TAG, "prepare-upload to ${peer.address} failed: ${outcome.status} ${outcome.message.orEmpty().take(200)}")
                    SendOutcome.Failed(Texts.get(R.string.ls_error_status, outcome.status))
                }
            }
        }
    }

    /** The connection is null if the offer took so long that the receiver may have dropped it. */
    private suspend fun whileConnecting(offer: suspend () -> ByteArray): Pair<ByteArray, LsConnection?> {
        val opened = AtomicReference<LsConnection>()
        try {
            return coroutineScope {
                val connecting = async {
                    val opening = monotonicMillis()
                    runInterruptible(Dispatchers.IO) { opened.set(connect(CONNECT_TIMEOUT_MS)) }
                    monotonicMillis().also { Log.d(LS_TAG, "connected to ${peer.address} (TCP + TLS) in ${it - opening} ms") }
                }
                val body = offer()
                val fresh = monotonicMillis() - connecting.await() < MAX_SILENCE_MS
                if (!fresh) opened.getAndSet(null)?.close()
                body to opened.get()
            }
        } catch (e: Throwable) {
            opened.get()?.close()
            throw e
        }
    }

    private suspend fun upload(sessionId: String, file: SendFile, token: String, onSent: (Long) -> Unit): SendOutcome? {
        val head = LocalSendSender.uploadRequestHead(peer, sessionId, file.dto.id, token, HttpCodec.BINARY, file.dto.size)
        val source = ReadAhead.Source(file.dto.fileName, file.dto.size, open = file.open)
        repeat(LocalSendReceiver.MAX_UPLOAD_ATTEMPTS) {
            // The head leaves together with the first bytes: a receiver creates its file as soon as it has the head.
            val status = ReadAhead(head, listOf(source), minOf(BUFFER_BYTES, head.size + file.dto.size).toInt()).use { bytes ->
                // Before the connection: a file that is gone by now never shows up at the receiver.
                bytes.ready(SOURCE_OPEN_MS)
                transmit(openForUpload(), head.size, bytes, onSent)
            }
            when (LocalSendSender.uploadOutcome(status)) {
                UploadOutcome.SAVED -> return null
                UploadOutcome.CHECKSUM_MISMATCH -> onSent(0)
                UploadOutcome.REFUSED -> return SendOutcome.StoppedByReceiver
                UploadOutcome.FAILED -> return if (status == LocalSendReceiver.INSUFFICIENT_STORAGE) SendOutcome.Failed(Texts.text(FailureCode.NO_SPACE), storageFull = true)
                else SendOutcome.Failed(Texts.get(R.string.ls_file_not_saved, file.dto.fileName, status))
            }
        }
        return SendOutcome.Failed(Texts.get(R.string.ls_checksum_mismatch, file.dto.fileName))
    }

    /**
     * A write blocks for as long as the system believes in the connection, up to half an hour after the receiver left. So
     * the connection is closed once it takes nothing for [stallMs].
     */
    private suspend fun transmit(connection: LsConnection, headSize: Int, bytes: ReadAhead, onSent: (Long) -> Unit): Int {
        val dog = Watchdog(stallMs)
        val over = AtomicBoolean()
        try {
            return coroutineScope {
                val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                    try { dog.bite() } finally { if (!over.get()) connection.abort() }
                }
                try {
                    withContext(Dispatchers.IO) {
                        connection.socket.soTimeout = UPLOAD_TIMEOUT_MS
                        var sent = -headSize.toLong()
                        var reported = 0L
                        bytes.forEach(SOURCE_MS, onWait = dog::tick) { buffer, length ->
                            for (offset in 0 until length step WRITE_SLICE) {
                                val n = minOf(WRITE_SLICE, length - offset)
                                connection.output.write(buffer, offset, n)
                                dog.tick()
                                sent += n
                                if (sent - reported >= PROGRESS_STEP_BYTES) {
                                    reported = sent
                                    onSent(sent)
                                }
                            }
                        }
                        connection.output.flush()
                        onSent(sent)
                        // From here on the read timeout watches.
                        dog.limitMs = 2 * UPLOAD_TIMEOUT_MS
                        dog.tick()
                        connection.response("POST", LsConnection.MAX_RESPONSE_BYTES).status.also { over.set(true) }
                    }
                } finally {
                    watcher.cancel()
                }
            }
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive() // a closed socket after a cancel is a cancel, not an error
            throw if (dog.stalled || e is SocketTimeoutException) CodedException(FailureCode.CONNECTION_LOST, e) else e
        } finally {
            connection.close()
        }
    }

    private suspend fun open(): LsConnection {
        val opened = AtomicReference<LsConnection>()
        try {
            runInterruptible(Dispatchers.IO) { opened.set(connect(CONNECT_TIMEOUT_MS)) }
            return opened.get()
        } catch (e: Throwable) {
            opened.get()?.close() // cancelled just as it came up: nobody else knows of it
            throw e
        }
    }

    /**
     * Nothing has been sent until the connection stands, so trying again is safe. LocalSend 1.19 drops connections beyond
     * 8 per device.
     */
    private suspend fun openForUpload(): LsConnection {
        repeat(UPLOAD_CONNECT_ATTEMPTS - 1) { attempt ->
            try {
                return open()
            } catch (e: SSLPeerUnverifiedException) {
                throw e // somebody else answers there
            } catch (e: IOException) {
                Log.w(LS_TAG, "no connection to ${peer.address} for an upload (attempt ${attempt + 1}): $e")
            }
            delay(UPLOAD_CONNECT_PAUSE_MS.milliseconds)
        }
        return open()
    }

    companion object {
        const val CONNECT_TIMEOUT_MS = 5_000
        const val DECISION_TIMEOUT_MS = 10 * 60_000
        const val UPLOAD_TIMEOUT_MS = 60_000
        /** Servers drop connections that stay silent for longer. */
        private const val MAX_SILENCE_MS = 8_000
        private const val UPLOAD_CONNECT_ATTEMPTS = 3
        private const val UPLOAD_CONNECT_PAUSE_MS = 300L
        /** Well below the 8 connections per device LocalSend 1.19 allows. */
        private const val PARALLEL = 3
        /** For larger files the setup of the connection no longer matters. */
        private const val SMALL_FILE = 1024 * 1024L
        private const val STALL_MS = 30_000
        private const val SOURCE_MS = 30_000
        /** More time than inside an upload: the source may have to fetch the file first. */
        private const val SOURCE_OPEN_MS = 60_000
        private const val BUFFER_BYTES = 256 * 1024L
        private const val PROGRESS_STEP_BYTES = 256 * 1024L
        /** The watchdog hears of every slice, so a slow link is not taken for a dead one. */
        private const val WRITE_SLICE = 128 * 1024
    }
}
