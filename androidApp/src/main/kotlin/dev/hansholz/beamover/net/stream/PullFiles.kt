package dev.hansholz.beamover.net.stream

import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.core.FileMeta
import dev.hansholz.beamover.core.StreamWire
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val PIPE_BUFFERS = 4
/** Received into memory and saved by [SAVERS] at once. */
private const val SMALL_FILE = 1024 * 1024L
private const val SAVERS = 4
private const val SKIP_MS = 60_000
private const val LINGER_MS = 3_000
/** Input that is not read any more makes the system reset the connection, and our reason with it. */
private const val DRAIN_MS = 2_000L

/**
 * [partial] keeps what arrived when the connection breaks. With [resumed], the sender waits to hear where to go on. A
 * cancel is told to the sender.
 */
internal suspend fun pullFiles(
    conduit: Conduit,
    partial: PartialReceive,
    resumed: Boolean,
    onManifest: (List<FileMeta>) -> Unit,
    onProgress: (Long, Long) -> Unit,
): List<Pair<FileMeta, String>> = partial.using {
    val lastWord = LastWord(conduit)
    guarded(conduit, onCancel = { lastWord.failed(FailureCode.CANCELLED_BY_RECEIVER) }) { dog ->
        val (firstFile, offset) = if (resumed) partial.point() else 0 to 0L
        // The sender may first have to read a file up to there, and says nothing meanwhile.
        dog.limitMs = if (offset > 0) SKIP_MS else STALL_MS
        conduit.setReadTimeout(dog.limitMs)
        try {
            if (resumed) lastWord.before { it.write(StreamWire.resumeAt(firstFile, offset)); it.flush() }
            val input = DataInputStream(conduit.input)
            val header = ByteArray(4).also(input::readFully)
            val body = ByteArray(StreamWire.manifestLength(header)).also(input::readFully)
            val files = StreamWire.parseManifest(body)
            onManifest(files)
            dog.limitMs = STALL_MS
            conduit.setReadTimeout(STALL_MS)
            partial.begin(files.size)
            val progress = Throttle(files.sumOf { it.size }, onProgress, done = files.take(firstFile).sumOf { it.size } + offset)
            val handles = receive(input, files, firstFile, offset, partial, conduit.chunkSize, dog, progress)
            progress.finish()
            lastWord.done()
            // Let the sender hang up first: tearing the link down right away (Wi-Fi Aware, hotspot) can drop DONE in
            // flight.
            dog.limitMs = LINGER_MS
            dog.tick()
            conduit.setReadTimeout(LINGER_MS)
            runCatching { input.read() }
            files.zip(handles)
        } catch (e: Throwable) {
            // The sender hears why nothing more is wanted. For a broken connection there is nobody to tell.
            val refusal = (e as? CodedException)?.code?.takeIf { it != FailureCode.CONNECTION_LOST && it != FailureCode.TIMED_OUT }
            if (refusal != null || !currentCoroutineContext().isActive) closingAfter(DRAIN_MS, conduit) {
                lastWord.failed(refusal ?: FailureCode.CANCELLED_BY_RECEIVER)
                conduit.dropInput()
            }
            throw e
        }
    }
}

/** What the receiver writes. Its last word, one of [done] and [failed], is said once, whoever comes first. */
private class LastWord(private val conduit: Conduit) {
    private var said = false

    @Synchronized fun before(write: (OutputStream) -> Unit) { if (!said) write(conduit.output) }

    @Synchronized fun done() {
        if (said) return
        said = true
        conduit.output.apply { write(byteArrayOf(StreamWire.DONE)); flush() }
    }

    @Synchronized fun failed(code: FailureCode) {
        if (said) return
        said = true
        runCatching { conduit.output.apply { write(StreamWire.failed(code)); flush() } }
    }
}

private class Small(val index: Int, val meta: FileMeta, val bytes: ByteArray)

/**
 * One thread doing both leaves the socket unread while MediaStore (FUSE) writes, and the sender waits. Creating and
 * publishing small files takes most of the time, so several are saved at once. If it ends early, [partial] keeps the
 * beginning of a large file.
 */
private suspend fun receive(
    input: DataInputStream, files: List<FileMeta>, firstFile: Int, offset: Long, partial: PartialReceive,
    chunkSize: Int, dog: Watchdog, progress: Throttle,
): List<String> {
    val handles = partial.handles
    val coming = files.withIndex().drop(firstFile)
    // Saved before the connection broke, though one in front of them was not: they come again for nothing.
    val known = coming.filter { handles[it.index] != null }.mapTo(HashSet()) { it.index }
    val (small, large) = coming.filter { it.index !in known }.partition { it.value.size <= SMALL_FILE }
    var lost: IOException? = null
    coroutineScope {
        val whole = Channel<Small>(SAVERS)
        val pipe = Pipe(chunkSize, PIPE_BUFFERS)
        repeat(minOf(SAVERS, small.size)) {
            launch(Dispatchers.IO) {
                for (file in whole) {
                    partial.small(file.meta, file.index).use { out ->
                        out.write(file.bytes, file.bytes.size)
                        handles[file.index] = out.finish()
                    }
                    dog.tick()
                }
            }
        }
        if (large.isNotEmpty()) launch(Dispatchers.IO) {
            for ((index, meta) in large) {
                var slice = pipe.next() ?: return@launch
                val out = partial.open(meta, index)
                var left = meta.size - if (index == firstFile) offset else 0L
                while (true) {
                    try {
                        out.write(slice.bytes, slice.length)
                        partial.wrote(slice.length)
                        dog.tick() // a slow disk is progress, too
                        left -= slice.length
                        pipe.recycle(slice)
                        if (left == 0L) handles[index] = out.finish()
                    } catch (e: Throwable) {
                        partial.drop() // storage failed: how much of it is good is not known
                        throw e
                    }
                    if (left == 0L) break
                    slice = pipe.next() ?: return@launch
                }
                partial.drop()
                dog.tick()
            }
        }
        suspend fun count(n: Int) {
            if (n < 0) throw CodedException(FailureCode.CONNECTION_LOST)
            dog.tick()
            progress.add(n.toLong())
            currentCoroutineContext().ensureActive()
        }
        try {
            val scratch = if (known.isEmpty()) ByteArray(0) else ByteArray(StreamWire.BUFFER_SIZE)
            for ((index, meta) in coming) {
                if (index in known) {
                    var left = meta.size
                    while (left > 0) left -= input.read(scratch, 0, minOf(left, scratch.size.toLong()).toInt()).also { count(it) }
                } else if (meta.size <= SMALL_FILE) {
                    val bytes = ByteArray(meta.size.toInt())
                    var at = 0
                    while (at < bytes.size) at += input.read(bytes, at, bytes.size - at).also { count(it) }
                    whole.send(Small(index, meta, bytes))
                } else {
                    var left = meta.size - if (index == firstFile) offset else 0L
                    while (left > 0) left -= pipe.fill(left, input::read).also { count(it) }
                    pipe.flush() // a slice never holds bytes of two files
                }
            }
            // Nothing more is due from the sender, which waits as long as this for our DONE.
            dog.limitMs = doneMs(files.size)
        } catch (e: IOException) {
            lost = e
        }
        whole.close()
        pipe.end()
    }
    lost?.let { throw it }
    return handles.map { checkNotNull(it) }
}
