package dev.hansholz.beamover.net.stream

import android.util.Log
import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.UserFacing
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.core.StreamWire
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "BeamOver"
/** After giving up, for the receiver to hang up; after a failed write, for its reason to arrive. */
private const val LAST_WORD_MS = 1_000L
/** Between two looks whether the send was cancelled. */
private const val WRITE_SLICE = 128 * 1024

/** With [resumed], the receiver first says where an earlier connection broke, and only what is missing follows. */
internal suspend fun pushFiles(conduit: Conduit, files: List<OutgoingFile>, resumed: Boolean = false, onProgress: (Long, Long) -> Unit) = guarded(conduit) { dog ->
    val (firstFile, offset) = if (resumed) {
        conduit.setReadTimeout(STALL_MS)
        val bytes = ByteArray(StreamWire.RESUME_SIZE).also { DataInputStream(conduit.input).readFully(it) }
        StreamWire.parseResumeAt(bytes, files.map { it.meta.size }) ?: throw IOException("bad resume point")
    } else 0 to 0L
    if (resumed) Log.d(TAG, "going on with file ${firstFile + 1} of ${files.size} at byte $offset")

    val answer = CompletableDeferred<Answer>()
    // The receiver says nothing while all goes well: the watchdog looks after the connection.
    conduit.setReadTimeout(0)
    launch(Dispatchers.IO) {
        answer.complete(readAnswer(conduit.input))
        // Whatever is being written is not wanted any more.
        if (answer.await() is Answer.Failed) conduit.close()
    }
    val writer = Writer(conduit)
    try {
        writer.write(files, firstFile, offset, dog, onProgress)
        dog.limitMs = doneMs(files.size)
        dog.tick()
        when (val result = answer.await()) {
            Answer.Done -> conduit.isPeerTold = true
            is Answer.Failed -> throw result.error
            is Answer.Ended -> throw result.error ?: UnconfirmedException()
        }
    } catch (e: Throwable) {
        val reason = withContext(NonCancellable) {
            val said = !writer.isBroken && answer.isActive && writer.giveUp()
            val last = withTimeoutOrNull(LAST_WORD_MS.milliseconds) { answer.await() }
            // Hanging up is how the receiver confirms that it has read our reason.
            conduit.isPeerTold = last is Answer.Failed || (said && last != null)
            last as? Answer.Failed
        }
        conduit.close() // ends the reader, too
        currentCoroutineContext().ensureActive()
        throw reason?.error ?: e
    }
}

private class Writer(private val conduit: Conduit) {
    /** The connection failed, not one of our files. */
    var isBroken = false
        private set

    private inline fun toPeer(write: () -> Unit) = try {
        write()
    } catch (e: IOException) {
        isBroken = true
        throw e
    }

    suspend fun write(files: List<OutgoingFile>, firstFile: Int, offset: Long, dog: Watchdog, onProgress: (Long, Long) -> Unit) {
        val sources = files.drop(firstFile).mapIndexed { i, file ->
            val from = if (i == 0) offset else 0L
            ReadAhead.Source(file.meta.name, file.meta.size - from, from, file.open)
        }
        // Only goes out once the first file gave its first bytes: nothing is announced that cannot follow.
        val manifest = StreamWire.manifest(files.map { it.meta })
        var header = manifest.size // bytes in front that do not count as progress of the files
        val progress = Throttle(files.sumOf { it.meta.size }, onProgress, done = files.take(firstFile).sumOf { it.meta.size } + offset)
        val context = currentCoroutineContext()
        ReadAhead(manifest, sources, conduit.chunkSize).use { bytes ->
            // Not longer than the receiver waits for the next byte; but then it is the file's fault.
            bytes.forEach(STALL_MS, onWait = dog::tick) { buffer, length ->
                var at = 0
                while (at < length) {
                    context.ensureActive()
                    val n = minOf(WRITE_SLICE, length - at)
                    toPeer { conduit.output.write(buffer, at, n) }
                    at += n
                    val ofHeader = minOf(header, n)
                    header -= ofHeader
                    if (n > ofHeader) progress.add((n - ofHeader).toLong())
                }
            }
        }
        toPeer { conduit.output.flush() }
        progress.finish()
    }

    /** The records so far are complete, so this one can follow; without it the receiver would wait for us to come back. */
    fun giveUp(): Boolean = runCatching { conduit.output.abort(FailureCode.CANCELLED_BY_SENDER) }.isSuccess
}

/** For a reason this version does not know. It is the receiver's decision all the same, so no other connection is tried. */
internal class ReceiverFailedException : IOException(Texts.get(R.string.error_receipt_not_confirmed)), UserFacing

private sealed interface Answer {
    data object Done : Answer
    class Failed(val error: IOException) : Answer
    /** Null: the receiver hung up without a word. */
    class Ended(val error: IOException?) : Answer
}

/** Blocks until the receiver has something to say or the connection ends. */
private fun readAnswer(input: InputStream): Answer = try {
    when (input.read()) {
        StreamWire.DONE.toInt() -> Answer.Done
        StreamWire.FAILED.toInt() -> {
            val length = input.read()
            val code = if (length !in 1..64) null else StreamWire.parseFailed(ByteArray(length).also { DataInputStream(input).readFully(it) })
            Answer.Failed(if (code != null) CodedException(code) else ReceiverFailedException())
        }
        else -> Answer.Ended(null)
    }
} catch (e: IOException) {
    Answer.Ended(e)
}
