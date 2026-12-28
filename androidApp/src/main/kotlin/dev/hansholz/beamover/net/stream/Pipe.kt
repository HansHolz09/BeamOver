package dev.hansholz.beamover.net.stream

import dev.hansholz.beamover.files.FileChangedException
import dev.hansholz.beamover.files.FileLostException
import dev.hansholz.beamover.net.monotonicMillis
import java.io.Closeable
import java.io.InputStream
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.onSuccess
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One coroutine reads and one writes, so that neither waits for the other's device. A buffer is handed over at once while
 * the other side is idle, and filled up while it is busy.
 */
internal class Pipe(private val bufferSize: Int, private val buffers: Int) {
    class Slice(val bytes: ByteArray, val length: Int)

    // Neither ever suspends a send: there are never more than [buffers] arrays.
    private val free = Channel<ByteArray>(buffers)
    private val full = Channel<Slice>(buffers)
    private var made = 0
    private var current: ByteArray? = null
    private var filled = 0

    private suspend fun room(): ByteArray = current ?: run {
        val next = free.tryReceive().getOrNull() ?: if (made < buffers) ByteArray(bufferSize).also { made++ } else free.receive()
        filled = 0
        next.also { current = it }
    }

    suspend fun fill(max: Long, read: (ByteArray, Int, Int) -> Int): Int {
        val buffer = room()
        val n = read(buffer, filled, minOf(max, (bufferSize - filled).toLong()).toInt())
        if (n > 0) {
            filled += n
            handOver()
        }
        return n
    }

    /** Only full buffers go out; call [handOver] or [flush] once the bytes belong together. */
    suspend fun put(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
        var at = 0
        while (at < length) {
            val buffer = room()
            val n = minOf(length - at, bufferSize - filled)
            bytes.copyInto(buffer, filled, offset + at, offset + at + n)
            filled += n
            at += n
            if (filled == bufferSize) flush()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class) // isEmpty
    fun handOver() {
        if (filled == bufferSize || full.isEmpty) flush()
    }

    fun flush() {
        val buffer = current ?: return
        if (filled == 0) return
        current = null
        full.trySend(Slice(buffer, filled))
    }

    /** The other side gets what was handed over, then the end or [cause]. */
    fun end(cause: Throwable? = null) { full.close(cause) }

    /** Give the slice back with [recycle]. */
    suspend fun next(): Slice? = full.receiveCatching().let { result ->
        result.exceptionOrNull()?.let { throw it }
        result.getOrNull()
    }

    @OptIn(ExperimentalCoroutinesApi::class) // onTimeout
    suspend fun next(onWait: () -> Unit): Slice? {
        full.tryReceive().onSuccess { return it }
        while (true) {
            // Not withTimeout: that could lose a slice which arrives just then.
            val result = select {
                full.onReceiveCatching { it }
                onTimeout(500.milliseconds) { null }
            }
            if (result == null) { onWait(); continue }
            result.exceptionOrNull()?.let { throw it }
            return result.getOrNull()
        }
    }

    fun recycle(slice: Slice) { free.trySend(slice.bytes) }
}

/**
 * A cloud provider or a USB stick may block in a read for good, and nothing interrupts that: a source that stays silent,
 * or a cancel, leaves the read behind. [head] goes out with the first bytes, not before the first file has proven
 * readable.
 */
internal class ReadAhead(private val head: ByteArray, private val sources: List<Source>, bufferSize: Int) : Closeable {
    class Source(val name: String, val size: Long, val from: Long = 0, val open: suspend () -> InputStream)

    private val pipe = Pipe(bufferSize, BUFFERS)
    private var first: Pipe.Slice? = null
    @Volatile private var name = ""
    @Volatile private var input: InputStream? = null
    @Volatile private var movedAt = monotonicMillis()

    private val reader = scope.launch(reading) {
        try {
            read()
            pipe.flush()
            pipe.end()
        } catch (e: Throwable) {
            pipe.flush() // what came before the failure still goes out: complete files are kept
            pipe.end(e)
        }
    }

    private suspend fun read() {
        var head: ByteArray? = head
        for (source in sources) {
            name = source.name
            source.open().use { stream ->
                input = stream
                movedAt = monotonicMillis()
                skip(stream, source)
                var left = source.size
                head?.let { bytes ->
                    val probe = ByteArray(minOf(PROBE_BYTES, left).toInt())
                    val n = if (left > 0) stream.read(probe) else 0
                    if (n < 0) throw FileChangedException(source.name)
                    pipe.put(bytes)
                    pipe.put(probe, length = n)
                    pipe.handOver()
                    left -= n
                    head = null
                }
                while (left > 0) {
                    currentCoroutineContext().ensureActive()
                    val n = pipe.fill(left, stream::read)
                    if (n < 0) throw FileChangedException(source.name)
                    left -= n
                    movedAt = monotonicMillis()
                }
            }
            movedAt = monotonicMillis()
        }
        head?.let { pipe.put(it) }
    }

    /** What cannot jump is read up to there, which may take a while. */
    private suspend fun skip(stream: InputStream, source: Source) {
        var left = source.from
        while (left > 0) {
            currentCoroutineContext().ensureActive()
            val n = stream.skip(left)
            if (n > 0) left -= n
            else if (stream.read() >= 0) left--
            else throw FileChangedException(source.name)
            movedAt = monotonicMillis()
        }
    }

    private suspend fun next(limitMs: Int, onWait: () -> Unit): Pipe.Slice? {
        first?.let { first = null; return it }
        val since = monotonicMillis()
        return pipe.next {
            onWait()
            if (monotonicMillis() - maxOf(since, movedAt) > limitMs) throw FileLostException(name)
        }
    }

    suspend fun ready(limitMs: Int) {
        first = next(limitMs) {}
    }

    /** [onWait] is called while the source, and not the connection, keeps us waiting. */
    suspend fun forEach(limitMs: Int, onWait: () -> Unit, write: (ByteArray, Int) -> Unit) {
        while (true) {
            val slice = next(limitMs, onWait) ?: return
            write(slice.bytes, slice.length)
            pipe.recycle(slice)
        }
    }

    /** A read that still blocks a moment later gets its file closed under it, which helps some sources. */
    override fun close() {
        reader.cancel()
        if (!reader.isCompleted) scope.launch {
            if (withTimeoutOrNull(1_000.milliseconds) { reader.join() } == null) runCatching { input?.close() }
        }
    }

    private companion object {
        const val BUFFERS = 3
        const val PROBE_BYTES = 64 * 1024L
        /** Not the scope of the send: that would wait for a blocked read. */
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        /** Reads that hang must not take the threads of the transfers. */
        val reading = Dispatchers.IO.limitedParallelism(32, "file-sources")
    }
}
