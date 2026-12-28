package dev.hansholz.beamover.net

import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.core.FailureCode
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Sockets ignore thread interrupts, so [socket] is closed when the caller is cancelled or [timeoutMs] is over; that ends
 * whatever [block] waits for. One deadline for all of [block]: somebody who sends byte by byte does not extend it.
 */
internal suspend fun <T> blocking(
    socket: Closeable,
    timeoutMs: Long,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    block: suspend CoroutineScope.() -> T,
): T = coroutineScope {
    val over = AtomicBoolean(false)
    val guard = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            delay(timeoutMs.milliseconds)
        } finally {
            if (over.compareAndSet(false, true)) runCatching { socket.close() }
        }
    }
    try {
        val result = withContext(dispatcher, block)
        if (!over.compareAndSet(false, true)) throw IOException("closed at the deadline")
        result
    } catch (e: IOException) {
        currentCoroutineContext().ensureActive()
        throw if (over.get()) CodedException(FailureCode.TIMED_OUT, e) else e
    } finally {
        over.set(true)
        guard.cancel()
    }
}
