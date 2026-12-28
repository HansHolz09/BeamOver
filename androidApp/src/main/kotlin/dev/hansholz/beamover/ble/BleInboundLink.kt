package dev.hansholz.beamover.ble

import android.util.Log
import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.core.PeerInfo
import dev.hansholz.beamover.crypto.SecureChannel
import dev.hansholz.beamover.crypto.SecureResult
import dev.hansholz.beamover.net.control.HandshakeGate
import dev.hansholz.beamover.net.control.InboundLink
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val TAG = "BeamOverBle"

/** The encrypted channel of one app that connected to us over [link]. */
internal class BleInboundLink(private val link: PeripheralLink, private val server: BleServer, private val scope: CoroutineScope) : InboundLink {
    private val channel = server.channels.answering()
    private var knock: HandshakeGate.Knock? = null
    private var deadline: Job? = null
    @Volatile private var who: SecureResult.Established? = null
    @Volatile private var ended = false

    override val peer: PeerInfo get() = checkNotNull(who).peer
    override val code: String get() = checkNotNull(who).code
    override val isClosed: Boolean get() = ended || link.isClosed

    val maxFrame: Int get() = channel.maxFrame

    fun begin(first: ByteArray) {
        val knock = server.channels.gate.knock(link.device.address) ?: return server.kill(link)
        this.knock = knock
        deadline = scope.launch {
            delay(SecureChannel.HANDSHAKE_MILLIS.milliseconds)
            if (who != null) return@launch
            Log.d(TAG, "${link.device.address}: handshake not finished in time")
            link.drop(this@BleInboundLink)
        }
        scope.launch {
            val answer = knock.answer { channel.receive(first) } ?: return@launch link.drop(this@BleInboundLink)
            try {
                link.send {
                    // Whoever has the link by now would take it for the answer to its own message.
                    if (ended) throw IOException("replaced")
                    answer
                }
            } catch (e: IOException) {
                Log.d(TAG, "${link.device.address}: handshake not answered: ${e.message}")
                link.drop(this@BleInboundLink)
            }
        }
    }

    /** In the order of arrival. A peer that does not wait for our answer has its frame taken for a bad first one. */
    fun received(frame: ByteArray) {
        when (val result = channel.receive(frame)) {
            is SecureResult.Established -> {
                deadline?.cancel()
                who = result
                knock?.established(result.peer.id)
                server.onEstablished(link.device.address, result.peer)
            }
            is SecureResult.Message -> server.onMessage(this, result.message)
            SecureResult.Unknown -> Unit
            else -> link.drop(this)
        }
    }

    /** Another channel has the link, or it is gone. */
    fun replaced() {
        ended = true
        deadline?.cancel()
        knock?.gone()
        channel.close()
    }

    override suspend fun send(message: BeamOverMessage) = link.send { channel.seal(message) }

    override fun shown() { knock?.shown() }
}
