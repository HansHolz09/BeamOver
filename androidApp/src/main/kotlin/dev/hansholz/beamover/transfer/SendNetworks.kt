package dev.hansholz.beamover.transfer

import android.content.Context
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.core.Caps
import dev.hansholz.beamover.core.Route
import dev.hansholz.beamover.core.WifiCredentials
import dev.hansholz.beamover.net.Capabilities
import dev.hansholz.beamover.net.wifi.AwareHost
import dev.hansholz.beamover.net.wifi.Hotspot
import dev.hansholz.beamover.net.wifi.JoinedWifi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** The networks this device brings up or joins for one send, and the radio lock they need. */
internal class SendNetworks(
    private val app: Context,
    private val scope: CoroutineScope,
    capabilities: Capabilities,
    private val radio: RadioLock,
    private val startHotspot: suspend (direct: Boolean, peer: Caps?) -> Hotspot = { direct, peer ->
        Hotspot.start(app, direct = direct, localOnlyFallback = capabilities.localOnlyUsable, peer = peer)
    },
    private val update: (TransferState) -> Unit,
) {
    var hotspot: Hotspot? = null
        private set
    var aware: AwareHost? = null
        private set
    private var joined: JoinedWifi? = null
    private val user = RadioUser(isSend = true)
    var hasRadio = false
        private set
    private var earlyDirect = false
    private var earlyStart: Job? = null
    /** Completed by whoever is first: with the hotspot when it is up, or by [dropEarly]. */
    private var early: CompletableDeferred<Hotspot>? = null

    /** The device this send goes to. */
    fun talksTo(peerId: String) { user.peerId = peerId }

    /** The files are on their way over the network that is up. */
    fun connected() { user.isConnected = hasRadio }

    /** Before it is known whether a hotspot is needed at all; nothing happens while another transfer has the radio. */
    fun startEarly(direct: Boolean) {
        if (!radio.tryLock(user)) return
        hasRadio = true
        earlyDirect = direct
        val early = CompletableDeferred<Hotspot>().also { this.early = it }
        earlyStart = scope.launch {
            try {
                val started = setUp { startHotspot(direct, null) }
                if (!early.complete(started)) started.close()
            } catch (e: Throwable) {
                early.completeExceptionally(e)
            }
        }
    }

    /**
     * An early hotspot is only useful if we host first, and only of the right kind (the platform was a guess at scan
     * time); an early group may also be on 5 GHz, which the peer lacks.
     */
    fun keepEarlyFor(first: Route?, direct: Boolean, peer: Caps?) {
        val unfit = earlyDirect != direct || (earlyDirect && peer?.band5 == false)
        if (first != Route.SENDER_HOTSPOT || unfit) dropEarly()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun dropEarly() {
        val early = early ?: return
        this.early = null
        if (early.completeExceptionally(CancellationException())) earlyStart?.cancel()
        else if (early.getCompletionExceptionOrNull() == null) early.getCompleted().close()
    }

    suspend fun holdRadio() {
        if (hasRadio) return
        radio.lock(user) { update(TransferState(Phase.WAITING, Texts.get(R.string.state_waiting_other_transfer))) }
        hasRadio = true
    }

    /** Only with all networks down. */
    fun releaseRadio() {
        if (!hasRadio) return
        hasRadio = false
        // A cancelled early start may still be inside startLocalOnlyHotspot: let it finish first.
        val starting = earlyStart
        if (starting == null) radio.unlock() else starting.invokeOnCompletion { radio.unlock() }
    }

    /** The files of the device this send goes to are waiting for our radio, and go first. */
    val givesWay: Flow<Unit> get() = radio.givesWay(peerId).filter { it }.map {}

    /** Returns when the radio is ours again, after that receive. */
    suspend fun giveWay() {
        releaseRadio()
        // Until the receive has it: we must not be faster.
        radio.givesWay(peerId).first { !it }
        holdRadio()
    }

    val isPeerSending: Boolean get() = radio.isReceivingFrom(peerId)
    val peerGoesFirst: Boolean get() = radio.goesFirst(peerId)
    private val peerId: String get() = checkNotNull(user.peerId) { "no device yet" }

    suspend fun host(direct: Boolean, peer: Caps?) {
        holdRadio()
        update(TransferState(Phase.CONNECTING, Texts.get(R.string.state_starting_hotspot)))
        val started = early?.await() ?: setUp { startHotspot(direct, peer) }
        early = null
        hotspot = started
        // Joiners that try before the AP beacons reliably often fail (iOS: "Connection failed"). An Android guest of a
        // group looks for it again until it is there.
        if (!(started.isDirect && peer?.p2p == true)) started.awaitSettled()
    }

    suspend fun startAware(sessionId: String, port: Int) {
        holdRadio()
        update(TransferState(Phase.CONNECTING, Texts.get(R.string.state_starting_aware)))
        aware = setUp { AwareHost.start(app, sessionId, port) }
    }

    suspend fun join(wifi: WifiCredentials): JoinedWifi = setUp { JoinedWifi.join(app, wifi, ANDROID_JOIN_MS) }.also { joined = it }

    fun leave(route: Route?) {
        when (route) {
            Route.SENDER_HOTSPOT -> { hotspot?.close(); hotspot = null }
            Route.AWARE -> { aware?.close(); aware = null }
            Route.RECEIVER_HOTSPOT -> { joined?.close(); joined = null }
            else -> Unit
        }
    }

    fun close() {
        joined?.close()
        aware?.close()
        hotspot?.close()
        dropEarly()
        releaseRadio()
    }
}
