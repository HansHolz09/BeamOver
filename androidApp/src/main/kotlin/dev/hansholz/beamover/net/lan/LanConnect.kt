package dev.hansholz.beamover.net.lan

import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.net.control.await
import dev.hansholz.beamover.net.socketOrPlain
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch

private const val CONNECT_MS = 1_500
private val connectScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * The attempts run side by side and are not waited for: a blocking connect cannot be cancelled, and the loser closes its
 * own socket.
 */
internal suspend fun connectFirst(addresses: List<String>, port: Int, factory: SocketFactory): Socket {
    if (addresses.isEmpty()) throw CodedException(FailureCode.MISSING_ADDRESS)
    val winner = CompletableDeferred<Socket>()
    val attempts = addresses.map { address ->
        connectScope.launch {
            val socket = factory.socketOrPlain()
            try {
                socket.connect(InetSocketAddress(address, port), CONNECT_MS)
                if (!winner.complete(socket)) socket.close()
            } catch (_: Exception) {
                runCatching { socket.close() }
            }
        }
    }
    connectScope.launch {
        attempts.joinAll()
        winner.completeExceptionally(IOException(Texts.get(R.string.error_device_unreachable)))
    }
    try {
        return winner.await()
    } catch (e: CancellationException) {
        // Nobody waits any more: one that just won is closed here.
        @OptIn(ExperimentalCoroutinesApi::class)
        if (!winner.completeExceptionally(e)) runCatching { winner.getCompleted().close() }
        throw e
    }
}
