package dev.hansholz.beamover.transfer

import android.util.Log
import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.net.control.InboundLink
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val TAG = "BeamOver"

internal const val ASK_TIMEOUT_MS = 60_000L
internal const val HOTSPOT_GRACE_MS = 60_000L // covers the peer's join + IPv4 wait + 30 s connect
internal const val JOIN_CONNECT_MS = 30_000L
/** Shorter than with an iPhone: the pair has other routes. */
internal const val ANDROID_JOIN_MS = 25_000

/**
 * Whatever Android throws (a permission withdrawn, Bluetooth just switched off) means that this route does not work, not
 * the transfer.
 */
internal inline fun <T> setUp(block: () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: RuntimeException) {
    Log.w("BeamOver", "a route could not be set up", e)
    throw IOException(e.message, e)
}

/** Fails once [link] has been closed for [graceMs]: the peer is gone, so waiting on is pointless. */
internal suspend fun <T> untilLinkLost(link: InboundLink, graceMs: Long, block: suspend () -> T): T = coroutineScope {
    val watcher = launch {
        while (!link.isClosed) delay(500.milliseconds)
        delay(graceMs.milliseconds)
        Log.w(TAG, "Bluetooth link lost")
        throw CodedException(FailureCode.CONNECTION_LOST)
    }
    try { block() } finally { watcher.cancel() }
}
