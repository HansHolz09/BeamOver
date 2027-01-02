package dev.hansholz.beamover.localsend

import android.content.Context
import android.os.Build
import android.util.Log
import dev.hansholz.beamover.BeamOverService
import dev.hansholz.beamover.core.Ipv4
import dev.hansholz.beamover.files.History
import dev.hansholz.beamover.files.IncomingSpace
import dev.hansholz.beamover.files.PickedFile
import dev.hansholz.beamover.files.ReceivedItem
import dev.hansholz.beamover.identity.Answer
import dev.hansholz.beamover.identity.ReceivePolicy
import dev.hansholz.beamover.net.lan.Lan
import dev.hansholz.beamover.net.lan.LanWatcher
import dev.hansholz.beamover.net.monotonicMillis
import dev.hansholz.beamover.transfer.IncomingTransfer
import dev.hansholz.beamover.transfer.TransferState
import dev.hansholz.beamover.transfer.withTransferLocks
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Never runs while one of BeamOver's own transfers holds the Wi-Fi radio; only a server with a session stays up. The
 * server outlives visibility, discovery (multicast, scans) does not. Isolated from BeamOver's own paths by its own scope.
 */
class LocalSendHub internal constructor(
    private val app: Context,
    private val name: StateFlow<String>,
    /** Sent along as `beamOverId`, so BeamOver clients list this device once. */
    private val beamOverId: suspend () -> String?,
    history: History,
    policy: ReceivePolicy,
    space: IncomingSpace,
    textArrived: (ReceivedItem) -> Unit,
    fileLost: () -> Unit,
    private val radioBusy: StateFlow<Boolean>,
) {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> Log.e(LS_TAG, "unexpected failure", e) },
    )
    val settings = LocalSendSettings(app)
    private val lanWatcher = LanWatcher(app)

    // RSA key generation takes a moment: done ahead of any use.
    private val identity = scope.async(Dispatchers.IO) { LsIdentityStore(app).loadOrCreate() }
    @Volatile private var ownBeamOverId: String? = null
    @Volatile private var tls: LsTls? = null
    @Volatile private var desk: ReceiveDesk? = null

    private val registry = PeerRegistry()
    private val dialBacks = DialBacks()
    private val tickWake = Channel<Unit>(Channel.CONFLATED)
    private val recent = LsRecentPeers(app)
    private val _peers = MutableStateFlow<List<LocalSendPeer>>(emptyList())
    val peers: StateFlow<List<LocalSendPeer>> = _peers

    private val outbox = LocalSendOutbox(
        scope, tls = { tls }, local = { desk?.local }, lan = { lanWatcher.lan.value }, onChange = ::updateTransferring, fileLost = fileLost,
    )
    val outgoing: StateFlow<Map<String, TransferState>> = outbox.outgoing
    val pinRequest: StateFlow<PinRequest?> = outbox.pinRequest

    private val inbox = LocalSendInbox(
        scope, history, policy, space, desk = { desk }, tls = { tls }, lan = { lanWatcher.lan.value }, onChange = ::updateTransferring,
        wakeTicker = { tickWake.trySend(Unit) }, textArrived = textArrived,
    )
    val incoming: StateFlow<List<IncomingTransfer>> = inbox.incoming

    private val _transferring = MutableStateFlow(false)
    val transferring: StateFlow<Boolean> = _transferring

    private val visible = MutableStateFlow(false)

    /** Only written by the control coroutine. */
    @Volatile private var server: LsServer? = null
    @Volatile private var serverLan: Lan? = null
    @Volatile private var discovery: LsDiscovery? = null
    private var everVisible = false
    private var besideApp = false

    private val _appInstalled = MutableStateFlow(false)
    val appInstalled: StateFlow<Boolean> = _appInstalled

    private val retries = MutableStateFlow(0)
    private var retry: Job? = null
    @Volatile private var restartDiscovery = false

    /** A receive or a send. */
    private val inSession = MutableStateFlow(false)

    fun sendText(peer: LocalSendPeer, text: String) = outbox.sendText(peer, text)
    fun sendFiles(peer: LocalSendPeer, picked: List<PickedFile>) = outbox.sendFiles(peer, picked)
    fun sendTargetName(peerKey: String): String? = outbox.sendTargetName(peerKey)
    fun cancel(peerKey: String) = outbox.cancel(peerKey)
    fun answer(sessionId: String, answer: Answer) = inbox.answer(sessionId, answer)
    fun cancelIncoming(sessionId: String) = inbox.cancelIncoming(sessionId)

    fun setVisible(value: Boolean) {
        visible.value = value
    }

    /** What ran into the refusal starts over at once, not with the next round. */
    fun retryDiscovery() {
        restartDiscovery = true
        retries.update { it + 1 }
    }

    private suspend fun control() {
        val id = try {
            identity.await()
        } catch (e: Exception) {
            Log.e(LS_TAG, "no identity, LocalSend stays off", e)
            return
        }
        Log.i(LS_TAG, "fingerprint ${id.fingerprint}")
        ownBeamOverId = beamOverId()
        tls = LsTls(id)
        val desk = ReceiveDesk(localInfo(id, LocalSend.DEFAULT_PORT), host).also { this.desk = it }
        scope.launch { settings.pin.collect { desk.pin = it } }
        scope.launch {
            name.drop(1).collect {
                desk.local = desk.local.copy(alias = it)
                discovery?.announceNow()
            }
        }
        combine(settings.enabled, lanWatcher.lan, visible, combine(radioBusy, inSession, ::Pair), retries) { enabled, lan, shown, (busy, inSession), _ -> Wanted(enabled, lan, shown, busy, inSession) }
            .collect { wanted ->
                try {
                    reconcile(id, desk, wanted)
                } catch (e: Exception) {
                    Log.e(LS_TAG, "reconcile failed", e)
                }
            }
    }


    private suspend fun reconcile(id: LsIdentity, desk: ReceiveDesk, wanted: Wanted) {
        if (wanted.visible) everVisible = true
        _appInstalled.value = isAppInstalled()
        val serveOn = if (everVisible) wanted.serveOn(serverLan) else null
        val otherPort = _appInstalled.value != besideApp && !wanted.inSession
        if (serveOn != serverLan || (serveOn != null && (server?.failed != false || otherPort))) {
            stopDiscovery()
            server?.close()
            server = null
            serverLan = null
            synchronized(registry) { registry.clear(); dialBacks.clear() }
            publishPeers()
            if (serveOn != null) {
                besideApp = _appInstalled.value
                server = startServer(id, desk, serveOn)
                serverLan = serveOn.takeIf { server != null }
                if (server == null) retryLater()
            } else {
                Log.i(LS_TAG, "off (enabled=${wanted.enabled}, lan=${wanted.lan != null}, radioBusy=${wanted.radioBusy})")
            }
        }
        val discover = server != null && wanted.visible && !wanted.radioBusy
        if (restartDiscovery) {
            restartDiscovery = false
            stopDiscovery()
        }
        if (!wanted.enabled) recent.clear()
        if (discover && discovery == null) {
            val lan = serverLan ?: return
            val tls = tls ?: return
            loggedPeers.clear()
            discoveryStarted = monotonicMillis()
            discovery = withContext(Dispatchers.IO) {
                runCatching {
                    LsDiscovery(app, lan, tls, { desk.local }, ::record, { synchronized(registry) { registry.sightings } }, ::knownPeers, scope)
                }.onFailure { Log.w(LS_TAG, "discovery not started", it) }.getOrNull()
            }
            if (discovery == null) retryLater()
        } else if (!discover) {
            stopDiscovery()
        }
    }

    private fun retryLater(): Unit = synchronized(retries) {
        retry?.cancel()
        retry = scope.launch {
            delay(RETRY_MS.milliseconds)
            retries.update { it + 1 }
        }
    }

    private fun stopDiscovery() {
        discovery?.close()
        discovery = null
    }

    private fun isAppInstalled() = runCatching { app.packageManager.getPackageInfo(LOCALSEND_APP, 0) }.isSuccess

    /**
     * Never listens on BeamOver's hotspot, group or Aware interfaces. The standard port is left to an installed LocalSend
     * app ([besideApp]), even while it does not run: it cannot start its server on a taken port. [FALLBACK_PORT] is
     * always the same, so favorites keep working.
     */
    private suspend fun startServer(id: LsIdentity, desk: ReceiveDesk, lan: Lan): LsServer? = withContext(Dispatchers.IO) {
        val tls = tls ?: return@withContext null
        val listener = listOfNotNull(LocalSend.DEFAULT_PORT.takeUnless { besideApp }, FALLBACK_PORT, 0).firstNotNullOfOrNull { port ->
            try {
                tls.serverSocket(lan.address, port)
            } catch (e: IOException) {
                Log.w(LS_TAG, "port $port cannot be used: ${e.message}")
                null
            }
        }
        if (listener == null) {
            Log.e(LS_TAG, "server not started")
            return@withContext null
        }
        desk.local = localInfo(id, listener.localPort)
        // BeamOver's own address hides a LocalSend app on this same device from the list.
        synchronized(registry) { registry.setLocal(id.fingerprint, listOf(lan.hostAddress)) }
        Log.i(LS_TAG, "server on ${lan.hostAddress}:${listener.localPort} (${lan.interfaceName})")
        LsServer(listener, tls, desk, host, scope, onFailure = ::retryLater)
    }

    private fun localInfo(id: LsIdentity, port: Int) =
        DeviceInfo.local(name.value, Build.MODEL, DeviceType.MOBILE, id.fingerprint, port, https = true, beamOverId = ownBeamOverId)

    private fun record(peer: LocalSendPeer) {
        if (synchronized(registry) { registry.record(peer) }) {
            if (!loggedPeers.containsKey(peer.fingerprint)) {
                loggedPeers[peer.fingerprint] = Unit
                Log.i(LS_TAG, "peer ${peer.displayName} at ${peer.address}:${peer.port} (${if (peer.verified) "verified" else "claimed"}), ${monotonicMillis() - discoveryStarted} ms after discovery start")
            }
            publishPeers()
        }
    }

    private val loggedPeers = ConcurrentHashMap<String, Unit>()
    @Volatile private var discoveryStarted = 0L

    private fun publishPeers() {
        val list = synchronized(registry) { registry.peers() }
        _peers.value = list
        if (list.isNotEmpty()) tickWake.trySend(Unit)
        if (list.isNotEmpty() && settings.enabled.value) recent.remember(list)
    }

    private fun knownPeers(): List<LocalSendPeer> {
        val listed = synchronized(registry) { registry.peers() }
        val networks = listOfNotNull(serverLan?.subnet)
        return listed + recent.load().filter { remembered ->
            Ipv4.isIn(remembered.address, networks) && listed.none { it.fingerprint == remembered.fingerprint }
        }
    }

    private val transferringLock = Any()

    /** Computed and set under one lock, so a stale `true` from a racing thread cannot win. */
    private fun updateTransferring(): Unit = synchronized(transferringLock) {
        _transferring.value = outbox.isActive || inbox.isReceiving
        inSession.value = inbox.isActive || outbox.isActive
    }

    private val host = object : LsReceiverHost {
        override fun onPeer(peer: LocalSendPeer) {
            val discovery = discovery
            val ask = discovery != null && synchronized(registry) { dialBacks.shouldAsk(peer, registry.peer(peer.fingerprint), monotonicMillis()) }
            record(peer)
            if (ask) discovery.dialBack(peer)
        }

        override fun onText(text: ReceivedText) = inbox.onText(text)
        override fun onOversized(offer: OversizedOffer) = inbox.onOversized(offer)
        override suspend fun decide(offer: IncomingOffer) = inbox.decide(offer)
        override fun openFile(ticket: UploadTicket): LsFileTarget = LsDownload(app, ticket)
        override fun onProgress(ticket: UploadTicket, bytes: Long) = inbox.onProgress(ticket, bytes)
        override fun onFileSaved(ticket: UploadTicket, handle: String, name: String) = inbox.onFileSaved(ticket, handle, name)
        override fun onSessionEnd(end: SessionEnd) = inbox.onSessionEnd(end)
        override fun onOutgoingCancel(sessionId: String, remoteAddress: String) = outbox.stoppedByReceiver(sessionId, remoteAddress)
    }

    // Last in the class: everything the coroutines touch is initialised by then.
    init {
        scope.launch { control() }
        scope.launch {
            while (true) {
                // Without a listed peer and a session nothing can time out: wait instead of ticking all night in the
                // background. The minute is a safety net only.
                if (_peers.value.isEmpty() && desk?.isIdle != false) withTimeoutOrNull(TICK_IDLE_MS.milliseconds) { tickWake.receive() }
                delay(1_000.milliseconds)
                desk?.tick()
                if (synchronized(registry) { registry.expire(monotonicMillis()) }) publishPeers()
            }
        }
        scope.launch {
            transferring.collectLatest {
                if (!it) return@collectLatest
                if (!BeamOverService.isRunning) LsTransferService.start(app)
                // Not left to a service: Android starts none while BeamOver is in the background.
                withTransferLocks(app) { awaitCancellation() }
            }
        }
    }

    companion object {
        private const val RETRY_MS = 5_000L
        private const val TICK_IDLE_MS = 60_000L
        private const val LOCALSEND_APP = "org.localsend.localsend_app"
        private const val FALLBACK_PORT = LocalSend.DEFAULT_PORT + 1

        /** Never collides with a BeamOver key. */
        fun key(peer: LocalSendPeer): String = "ls:" + peer.fingerprint.ifEmpty { "${peer.address}:${peer.port}" }
    }
}

internal data class Wanted(val enabled: Boolean, val lan: Lan?, val visible: Boolean, val radioBusy: Boolean, val inSession: Boolean) {
    /**
     * A session keeps the server it has ([current]): many senders open a new connection for every file, and a receiver
     * cancels our send at the port that came with the offer.
     */
    fun serveOn(current: Lan?): Lan? = lan.takeIf { enabled && (!radioBusy || (inSession && it == current)) }
}
