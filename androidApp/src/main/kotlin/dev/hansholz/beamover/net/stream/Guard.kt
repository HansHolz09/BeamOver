package dev.hansholz.beamover.net.stream

import android.util.Log
import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.crypto.AbortedStreamException
import dev.hansholz.beamover.crypto.BrokenRecordException
import dev.hansholz.beamover.net.monotonicMillis
import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "BeamOver"
/** After a cancel: time to tell the other side, and for that to hang up. */
private const val FAREWELL_MS = 2_500L

/**
 * A blocked read or write only ends when the socket is closed: let [bite] wait next to it and close the socket once that
 * returns.
 */
internal class Watchdog(@Volatile var limitMs: Int) {
    @Volatile private var last = monotonicMillis()
    @Volatile var stalled = false
        private set

    fun tick() { last = monotonicMillis() }

    suspend fun bite() {
        while (monotonicMillis() - last <= limitMs) delay(500.milliseconds)
        stalled = true
    }
}

/**
 * Runs [block] on an IO thread and closes [conduit] when it stalls. After a cancel, [block] and [onCancel] (which may
 * block, next to it) have a moment to tell the other side; then [conduit] is closed under them, the only way to end a
 * blocked read or write.
 */
internal suspend fun <T> guarded(conduit: Conduit, onCancel: () -> Unit = {}, block: suspend CoroutineScope.(Watchdog) -> T): T {
    val dog = Watchdog(STALL_MS)
    conduit.onBytes = dog::tick
    try {
        return coroutineScope {
            val finished = CompletableDeferred<Unit>()
            val closer = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (!finished.isCompleted) withContext(NonCancellable) {
                        val saying = launch(Dispatchers.IO) { onCancel() }
                        withTimeoutOrNull(FAREWELL_MS.milliseconds) { finished.await(); saying.join() }
                        conduit.close()
                    }
                }
            }
            val watcher = launch {
                dog.bite()
                Log.w(TAG, "transfer stalled for ${dog.limitMs / 1000} s, closing")
                conduit.close()
            }
            try {
                withContext(Dispatchers.IO) { block(dog) }
            } finally {
                finished.complete(Unit)
                closer.cancel(); watcher.cancel()
            }
        }
    } catch (e: IOException) {
        currentCoroutineContext().ensureActive() // a closed socket after cancel is a cancel, not an error
        Log.w(TAG, "transfer failed", e)
        throw when {
            dog.stalled || e is SocketTimeoutException -> (dog.limitMs / 1000).let { s ->
                CodedException(FailureCode.CONNECTION_LOST, e, Texts.plural(R.plurals.error_connection_stalled, s, s))
            }
            e is AbortedStreamException -> SenderGaveUpException(e.code)
            e is SocketException || e is EOFException || e is BrokenRecordException -> CodedException(FailureCode.CONNECTION_LOST, e)
            else -> e
        }
    }
}

/** Runs [block], which blocks on [conduit], for at most [ms], even after a cancel; closes the connection if that is not enough. */
internal suspend fun closingAfter(ms: Long, conduit: Conduit, block: suspend () -> Unit) = withContext(NonCancellable + Dispatchers.IO) {
    val timer = launch {
        delay(ms.milliseconds)
        conduit.close()
    }
    runCatching { block() }
    timer.cancel()
}

internal class Throttle(private val total: Long, private val report: (Long, Long) -> Unit, private var done: Long = 0) {
    private var last = 0L

    fun add(n: Long) {
        done += n
        val now = monotonicMillis()
        if (now - last >= 80) {
            last = now
            report(done, total)
        }
    }

    fun finish() = report(total, total)
}

/**
 * Small files all fit into the buffers on the way, so the sender may be through long before the receiver has saved the
 * first of them.
 */
internal fun doneMs(files: Int): Int = (files * 250L).coerceIn(20_000L, 10 * 60_000L).toInt()
