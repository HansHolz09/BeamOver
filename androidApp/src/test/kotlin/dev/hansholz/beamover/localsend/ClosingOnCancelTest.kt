package dev.hansholz.beamover.localsend

import java.net.ServerSocket
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class ClosingOnCancelTest {
    /** Closing the socket makes the read fail, which must not pass for a broken connection. */
    @Test fun aCancelStaysACancel() = runBlocking {
        repeat(50) {
            ServerSocket(0).use { server ->
                val reading = CompletableDeferred<Unit>()
                val end = CompletableDeferred<Throwable>()
                val job = launch(Dispatchers.IO) {
                    try {
                        val socket = Socket("127.0.0.1", server.localPort)
                        closingOnCancel(socket) { reading.complete(Unit); socket.getInputStream().read() }
                    } catch (e: Throwable) {
                        end.complete(e)
                    }
                }
                withTimeout(5.seconds) { reading.await(); job.cancelAndJoin() }
                assertIs<CancellationException>(end.await())
            }
        }
    }
}
