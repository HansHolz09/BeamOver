package dev.hansholz.beamover.net.lan

import android.content.Context
import android.net.nsd.NsdManager
import android.util.Log
import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.core.LanAdvert
import dev.hansholz.beamover.core.PeerInfo
import dev.hansholz.beamover.crypto.WantedPeer
import dev.hansholz.beamover.net.control.Channels
import dev.hansholz.beamover.net.control.InboundLink
import java.net.ServerSocket
import javax.net.SocketFactory
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "BeamOverLan"
private const val RETRY_MIN_MS = 5_000L
private const val RETRY_MAX_MS = 120_000L

/** Finds BeamOver devices on the local network, is found there, and connects to them. */
class LanHub internal constructor(
    app: Context,
    private val scope: CoroutineScope,
    private val channels: Channels,
    info: () -> PeerInfo,
    /** Returns once this device has its identity. */
    identified: suspend () -> Unit,
    /** By key; these are not probed. */
    bluetoothSees: (String) -> Boolean,
    onMessage: (InboundLink, BeamOverMessage) -> Unit,
) {
    private val nsd = app.getSystemService(NsdManager::class.java)
    private val watcher = LanWatcher(app)
    private val server = LanServer(scope, channels, onMessage, onFailed = ::retryLater, isInUse = { isInUse(it) })
    private val announcement = LanAnnouncement(nsd, info, onRegistered = { retryMs = RETRY_MIN_MS }, onFailed = ::retryLater)
    private val discovery = LanDiscovery(app, nsd, scope, info, { socketFactory }, bluetoothSees, onFailed = ::retryLater)

    private val service = MutableStateFlow(false)
    private val visible = MutableStateFlow(false)
    private val refresh = MutableStateFlow(0)

    val peers: StateFlow<List<LanAdvert>> = discovery.peers

    val onLan: Flow<Boolean> = watcher.lan.map { it != null }.distinctUntilChanged()

    var isSendingTo: (String) -> Boolean by discovery::isSendingTo
    /** Whether an offer that came over the link is still open. */
    var isInUse: (InboundLink) -> Boolean = { true }

    // Only written by the control coroutine.
    @Volatile private var lan: Lan? = null
    @Volatile private var socket: ServerSocket? = null
    @Volatile private var retryMs = RETRY_MIN_MS
    private var retryJob: Job? = null

    val socketFactory: SocketFactory get() = lan?.socketFactory ?: SocketFactory.getDefault()

    init {
        scope.launch {
            identified()
            combine(watcher.lan, service, visible, refresh) { lan, service, visible, _ -> Triple(lan, service || visible, visible) }
                .collect { (lan, reachable, visible) ->
                    runCatching { reconcile(lan, reachable, visible) }.onFailure { Log.w(TAG, "reconcile", it) }
                }
        }
    }

    fun setService(on: Boolean) { service.value = on }

    fun setVisible(on: Boolean) { visible.value = on }

    fun refreshAdvertisement() { refresh.value++ }

    /** Without permission (Android 17: local network access) NsdManager fails, and nothing else would trigger another try. */
    fun retryFailed() {
        retryMs = RETRY_MIN_MS
        refresh.value++
    }

    private fun retryLater() {
        val wait = retryMs
        retryMs = (wait * 2).coerceAtMost(RETRY_MAX_MS)
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(wait.milliseconds)
            refresh.value++
        }
    }

    /** Another device than [advert] promises answered. Returns another record with its key. */
    fun refuse(advert: LanAdvert): LanAdvert? = discovery.refuse(advert)

    fun unreachable(key: String) = discovery.unreachable(key)

    fun sendEnded() = discovery.publish()

    private suspend fun reconcile(newLan: Lan?, reachable: Boolean, discover: Boolean) {
        val serveOn = newLan.takeIf { reachable }
        if (serveOn != lan || (serveOn != null && socket?.isClosed != false)) {
            discovery.stop()
            announcement.unregister()
            socket?.let { s -> withContext(Dispatchers.IO) { runCatching { s.close() } } }
            socket = null
            lan = null
            if (serveOn != null) {
                socket = server.open(serveOn)
                if (socket != null) lan = serveOn else retryLater()
            } else {
                Log.i(TAG, "off (lan=${newLan != null}, reachable=$reachable)")
            }
        }
        val current = lan
        val s = socket
        if (current != null && s != null) announcement.register(current, s.localPort)
        if (current != null && s != null && discover) discovery.start(current) else discovery.stop()
    }

    fun link(advert: LanAdvert, wanted: WantedPeer): LanClientLink = LanClientLink(advert, channels.to(wanted), socketFactory)
}
