package dev.hansholz.beamover.files

import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.UserFacing
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal class FileLease(files: List<PickedFile>) : Closeable {
    private val held = files.map { it.source }.filter { it.retain() }
    private val closed = AtomicBoolean()

    override fun close() {
        if (!closed.getAndSet(true)) held.forEach { it.release() }
    }
}

internal class FileChangedException(fileName: String) : IOException(Texts.get(R.string.error_file_changed, fileName)), UserFacing

/**
 * [check] opens every file before anything is offered, so an unreadable one ends the send right there. Opened files stay
 * open (up to [maxOpen]): a grant that ends meanwhile does no harm.
 */
internal class OutgoingFiles(private val entries: List<Entry>, private val maxOpen: Int = MAX_OPEN) : Closeable {
    class Entry(val name: String, val mime: String?, val open: suspend () -> OpenedFile)

    class Checked(val name: String, val mime: String?, val size: Long, val modified: Long?, val dated: Boolean, val open: suspend () -> InputStream)

    private val held = HashMap<Int, InputStream>()
    private var pipeHeld = false
    private var closed = false

    /** Throws [FileLostException] naming those that cannot be read. Call on an IO thread. */
    suspend fun check(): List<Checked> = coroutineScope {
        // What the last attempt left open begins somewhere in the middle, or is old.
        synchronized(held) { pipeHeld = false; held.values.toList().also { held.clear() } }.forEach { runCatching { it.close() } }
        val gate = Semaphore(OPEN_AT_ONCE)
        val results = entries.mapIndexed { i, entry -> async { gate.withPermit { runCatching { check(i, entry) } } } }.awaitAll()
        val errors = results.map { it.exceptionOrNull() }
        errors.firstOrNull { it is CancellationException || it is Error }?.let { throw it }
        val lost = entries.filterIndexed { i, _ -> errors[i] != null }.map { it.name }
        if (lost.isNotEmpty()) throw FileLostException(lost, errors.firstNotNullOf { it })
        results.map { it.getOrThrow() }
    }

    private suspend fun check(index: Int, entry: Entry): Checked {
        val opened = abandonable {
            // One byte proves more than an open: some providers only fail on the first read.
            openExact(entry).also { try { it.stream.peek() } catch (e: Throwable) { it.close(); throw e } }
        }
        val size = opened.size
        keep(index, opened)
        return Checked(entry.name, entry.mime, size, opened.modified, opened.dated) { take(index, size) }
    }

    private fun keep(index: Int, file: Exact) {
        val kept = synchronized(held) {
            (!closed && index < maxOpen && !(file.pipe && pipeHeld)).also {
                if (it) held[index] = file.stream
                if (it && file.pipe) pipeHeld = true
            }
        }
        if (!kept) file.stream.close()
    }

    private suspend fun take(index: Int, announced: Long): InputStream {
        synchronized(held) { held.remove(index) }?.let { return it }
        val entry = entries[index]
        val (stream, size) = try {
            abandonable { openExact(entry) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw FileLostException(listOf(entry.name), e)
        }
        if (size != announced) {
            stream.close()
            throw FileChangedException(entry.name)
        }
        return stream
    }

    private data class Exact(val stream: ExactStream, val size: Long, val pipe: Boolean, val modified: Long?, val dated: Boolean) : Closeable {
        override fun close() = stream.close()
    }

    /**
     * Leaves [block] behind on a cancel: a cloud provider may block in an open until the download is done, and nothing
     * interrupts that. What such a call still opens is closed.
     */
    @OptIn(DelicateCoroutinesApi::class)
    private suspend fun abandonable(block: suspend () -> Exact): Exact = suspendCancellableCoroutine { waiting ->
        val job = GlobalScope.launch(Dispatchers.IO) {
            val result = try {
                block()
            } catch (e: Throwable) {
                waiting.resumeWithException(e)
                return@launch
            }
            waiting.resume(result) { _, late, _ -> late.close() }
        }
        waiting.invokeOnCancellation { job.cancel() }
    }

    private suspend fun openExact(entry: Entry): Exact {
        val opened = entry.open()
        val size = opened.size ?: run { opened.close(); throw IOException("size of ${entry.name} unknown") }
        return Exact(ExactStream(entry.name, opened, size), size, opened.pipe, opened.modified, opened.dated)
    }

    override fun close() {
        val left = synchronized(held) { closed = true; held.values.toList().also { held.clear() } }
        left.forEach { runCatching { it.close() } }
    }

    /**
     * Gives exactly [size] bytes. A failing read, an early end or a pipe that goes on is reported as the file's fault,
     * not as a broken connection.
     */
    private class ExactStream(private val name: String, private val file: OpenedFile, size: Long) : InputStream() {
        private val input = file.stream
        private var left = size
        private var peeked = -1

        fun peek() {
            if (left > 0) peeked = input.read().also { if (it < 0) wrongSize() }
            if (left == 1L) checkEnd()
        }

        private fun wrongSize(): Nothing {
            file.onWrongSize()
            throw FileChangedException(name)
        }

        private fun checkEnd() {
            if (file.pipe && input.read() >= 0) wrongSize()
        }

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (left == 0L) return -1
            // The byte read by peek() goes in front of what is read next, not out on its own.
            val before = if (peeked >= 0) 1 else 0
            if (before == 1) {
                b[off] = peeked.toByte()
                peeked = -1
                left--
            }
            val want = minOf((len - before).toLong(), left).toInt()
            if (want == 0) return before
            val n = try {
                input.read(b, off + before, want)
            } catch (e: Exception) {
                throw FileLostException(listOf(name), e)
            }
            if (n < 0) wrongSize()
            left -= n
            if (left == 0L) checkEnd()
            return before + n
        }

        override fun skip(n: Long): Long {
            if (n <= 0 || left == 0L) return 0
            val gone = if (peeked >= 0) {
                peeked = -1
                1L
            } else try {
                val want = minOf(n, left)
                if (file.pipe) input.read(ByteArray(minOf(want, 64 * 1024L).toInt())).toLong() else input.skip(want)
            } catch (e: Exception) {
                throw FileLostException(listOf(name), e)
            }
            if (gone < 0) wrongSize()
            left -= gone
            if (left == 0L) checkEnd()
            return gone
        }

        override fun close() = input.close()
    }

    private companion object {
        /** Far below the descriptor limit of an app, also with several sends at once. */
        const val MAX_OPEN = 64
        const val OPEN_AT_ONCE = 6
    }
}
