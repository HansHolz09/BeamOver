package dev.hansholz.beamover

import android.content.Context
import android.util.Log
import dev.hansholz.beamover.ble.BleHub
import dev.hansholz.beamover.ble.NearbyPeer
import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.core.BeamOverSighting
import dev.hansholz.beamover.core.DeviceKind
import dev.hansholz.beamover.core.DeviceRule
import dev.hansholz.beamover.core.LanAdvert
import dev.hansholz.beamover.core.LocalSendCandidate
import dev.hansholz.beamover.core.MergedPeer
import dev.hansholz.beamover.core.PeerDirectory
import dev.hansholz.beamover.core.PeerInfo
import dev.hansholz.beamover.core.Platform
import dev.hansholz.beamover.core.RichText
import dev.hansholz.beamover.files.FileCopy
import dev.hansholz.beamover.files.FileLease
import dev.hansholz.beamover.files.FileSelection
import dev.hansholz.beamover.files.History
import dev.hansholz.beamover.files.IncomingSpace
import dev.hansholz.beamover.files.PickedFile
import dev.hansholz.beamover.files.ReceivedItem
import dev.hansholz.beamover.identity.Answer
import dev.hansholz.beamover.identity.DeviceIdentity
import dev.hansholz.beamover.identity.ReceivePolicy
import dev.hansholz.beamover.localsend.LocalSendHub
import dev.hansholz.beamover.localsend.LocalSendPeer
import dev.hansholz.beamover.net.Capabilities
import dev.hansholz.beamover.net.Net
import dev.hansholz.beamover.net.RouteStore
import dev.hansholz.beamover.net.control.Channels
import dev.hansholz.beamover.net.control.Controls
import dev.hansholz.beamover.net.control.InboundLink
import dev.hansholz.beamover.net.control.await
import dev.hansholz.beamover.net.lan.LanHub
import dev.hansholz.beamover.transfer.FileReceiver
import dev.hansholz.beamover.transfer.FileSender
import dev.hansholz.beamover.transfer.IncomingTransfer
import dev.hansholz.beamover.transfer.Phase
import dev.hansholz.beamover.transfer.RadioLock
import dev.hansholz.beamover.transfer.TransferState
import dev.hansholz.beamover.transfer.withTransferLocks
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

private const val TAG = "BeamOver"
private const val MAX_UNHANDLED = 64

class BeamOverEngine(private val app: Context) {
    /** An unexpected exception ends its coroutine, not the whole app in the background. */
    internal val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> Log.e(TAG, "unexpected failure", e) },
    )
    val identity = DeviceIdentity(app, scope)
    val history = History(app)
    val policy = ReceivePolicy(app)
    val settings = BeamOverSettings(app)
    private val capabilities = Capabilities(app)
    private val routes = RouteStore(app)
    private val channels = Channels(
        keys = { identity.keys.pair }, me = ::myInfo,
        isKnown = { id -> policy.known.value.rule(id).let { it != null && it != DeviceRule.BLOCK } },
    )
    val ble = BleHub(app, scope, channels, info = ::myInfo, identified = { identity.ready() })

    /** Handled strictly one after another: an Offer before its Failure. Only a flood fills it. */
    private val inbox = Channel<Pair<InboundLink, BeamOverMessage>>(MAX_UNHANDLED)

    val lan = LanHub(
        app, scope, channels, info = ::myInfo, identified = { identity.ready() },
        bluetoothSees = { key -> ble.peers.value.any { it.key == key } },
        onMessage = { link, message -> inbox.trySendBlocking(link to message) }, // the peer waits, too
    )

    val peers: StateFlow<List<NearbyPeer>> = combine(ble.peers, lan.peers, ::mergePeers)
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** Lives in the process so it survives Activity recreation. */
    val selection = FileSelection(app, scope)

    private val _outgoing = MutableStateFlow<Map<String, TransferState>>(emptyMap())
    val outgoing: StateFlow<Map<String, TransferState>> = _outgoing

    private val texts = TextArrivals(history)
    val textArrived: SharedFlow<ReceivedItem> = texts.announced

    private val sendJobs = ConcurrentHashMap<String, Job>()
    private val sendNames = ConcurrentHashMap<String, String>()

    fun sendTargetName(peerKey: String): String? = sendNames[peerKey]
    private val radio = RadioLock(ownId = { identity.keys.id })
    private val space = IncomingSpace()
    private val controls = Controls(app, ble, lan, routes, policy, channels)
    /** By peer: the last thing still talking to it. Over Bluetooth, a next link would take the channel from it. */
    private val lastWords = ConcurrentHashMap<String, Job>()
    private val sender = FileSender(app, scope, policy, capabilities, routes, ble, controls, radio) { key, block ->
        // Stored before it runs: one that ends at once would stay, and with it the service.
        val job = scope.launch(start = CoroutineStart.LAZY) { block() }
        lastWords[key] = job
        job.invokeOnCompletion { lastWords.remove(key, job) }
        job.start()
    }
    private val textInbox = TextInbox(scope, policy, texts)
    private val receiver = FileReceiver(app, scope, policy, history, capabilities, routes, ble, radio, space, ::tell)

    val incoming: StateFlow<List<IncomingTransfer>> = receiver.incoming

    val isBusy: Boolean get() = sendJobs.isNotEmpty() || lastWords.isNotEmpty() || receiver.isBusy

    val localSend = LocalSendHub(
        app, identity.name, beamOverId = { PeerDirectory.keyOf(identity.ready().id) }, history, policy, space,
        textArrived = { texts.arrived(it) },
        fileLost = selection::dropUnreadable,
        radioBusy = radio.busy,
    )

    init {
        ble.onMessage = { link, message -> inbox.trySend(link to message) }
        ble.isSendingTo = { key -> sendJobs.containsKey(key) }
        ble.isBusy = { isBusy }
        lan.isInUse = receiver::uses
        lan.isSendingTo = { key -> sendJobs.containsKey(key) || _outgoing.value.containsKey(key) }
        scope.launch { for ((link, message) in inbox) runCatching { onMessage(link, message) }.onFailure { Log.w(TAG, "message", it) } }
        scope.launch { identity.name.drop(1).collect { ble.refreshAdvertisement(); lan.refreshAdvertisement() } }
    }

    private fun myInfo() = PeerInfo(
        id = identity.keys.id,
        name = identity.name.value,
        platform = Platform.ANDROID,
        networks = Net.wifiNetworks(app),
        caps = capabilities.current(),
        kind = DeviceKind.ofAndroid(app.resources.configuration.smallestScreenWidthDp),
    )

    private fun mergePeers(bluetooth: List<NearbyPeer>, lanPeers: List<LanAdvert>): List<NearbyPeer> {
        val byBluetooth = bluetooth.associateBy { it.key }
        val byLan = lanPeers.associateBy { it.key }
        val merged = PeerDirectory.merge(
            bluetooth.map { BeamOverSighting(it.key, PeerDirectory.keyOf(it.key), it.name, it.platform, it.kind, it.addresses) },
            lanPeers.map { BeamOverSighting(it.key, it.key, it.name, it.platform, it.kind, it.addresses) },
        )
        return merged.map { m ->
            val b = byBluetooth[m.key]
            NearbyPeer(m.key, m.name, m.platform, b?.device, b?.address, m.kind, byLan[m.key], m.addresses)
        }
    }

    fun localSendBesides(localSendPeers: List<LocalSendPeer>, beamOver: List<NearbyPeer>): List<LocalSendPeer> {
        val merged = beamOver.map { MergedPeer(it.key, PeerDirectory.keyOf(it.key), it.name, it.platform, it.kind, it.device != null, it.lan != null, it.addresses) }
        val visible = PeerDirectory.visibleLocalSend(localSendPeers.map { LocalSendCandidate(LocalSendHub.key(it), it.displayName, it.address, it.beamOverId) }, merged)
            .mapTo(HashSet()) { it.id }
        return localSendPeers.filter { LocalSendHub.key(it) in visible }
    }

    fun sendText(target: NearbyPeer, plain: String, html: String?) = launchSend(target) { peer, before, update ->
        update(TransferState(Phase.CONNECTING, Texts.get(R.string.state_connecting)))
        before?.join()
        controls.open(peer, "text", talkedTo = null).use { link ->
            update(TransferState(Phase.TRANSFERRING, Texts.get(R.string.state_sending)))
            link.send(BeamOverMessage.Text(plain, html?.takeIf(RichText::hasFormatting)))
            link.await<BeamOverMessage.Ack>(10.seconds)
            policy.reached(link.peer.id, link.peer.name)
        }
        update(TransferState(Phase.DONE, Texts.get(R.string.state_sent)))
    }

    fun sendFiles(target: NearbyPeer, picked: List<PickedFile>) {
        // Held from the tap on: the user may remove the files, or share others, while they are sent.
        val lease = FileLease(picked)
        val job = launchSend(target) { peer, before, update ->
            // First of all, so that the service sees a transfer running.
            update(TransferState(Phase.CONNECTING, Texts.get(R.string.state_connecting)))
            BeamOverService.start(app)
            before?.join()
            withTransferLocks(app) { sender.send({ latest(peer) }, picked, update) }
        }
        if (job == null) lease.close() else job.invokeOnCompletion { lease.close() }
    }

    /** Over for the user at once; the job still tells the receiver and takes down its networks. */
    fun cancel(peerKey: String) {
        val job = sendJobs[peerKey] ?: return
        val wasRunning = synchronized(sendJobs) {
            showIfCurrent(peerKey, job) { TransferState(Phase.FAILED, Texts.get(R.string.state_cancelled), check = it?.check) } &&
                sendJobs.remove(peerKey, job)
        }
        if (!wasRunning) return
        clearLater(peerKey)
        job.cancel()
    }

    /** Not after a cancel or for the job before: another send may have the bubble. */
    private fun showIfCurrent(peerKey: String, job: Job, next: (TransferState?) -> TransferState): Boolean = synchronized(sendJobs) {
        if (sendJobs[peerKey] !== job) return false
        _outgoing.update { it + (peerKey to next(it[peerKey])) }
        true
    }

    private fun clearLater(peerKey: String) {
        scope.launch {
            delay(4_000.milliseconds)
            _outgoing.update { map -> if (map[peerKey]?.isFinished == true) map - peerKey else map }
            lan.sendEnded()
        }
    }

    /** Tells the sender of a session that it is over, when its own link is gone. */
    private suspend fun tell(peer: PeerInfo, failure: BeamOverMessage.Failure) {
        if (sender.tell(peer.id, failure)) return
        val key = PeerDirectory.keyOf(peer.id)
        val nearby = peers.value.firstOrNull { it.key == key } ?: return
        controls.open(nearby, failure.sessionId, talkedTo = peer.id).use { it.send(failure) }
    }

    private fun latest(peer: NearbyPeer): NearbyPeer = peers.value.firstOrNull { it.key == peer.key } ?: peer

    /**
     * Keyed by identity, so the ring stays on its bubble when the address rotates. Null if a send to this peer still
     * runs. Before it opens a link, [block] waits for what is `before` it.
     */
    private fun launchSend(target: NearbyPeer, block: suspend (peer: NearbyPeer, before: Job?, update: (TransferState) -> Unit) -> Unit): Job? {
        val peer = latest(target)
        val key = peer.key
        if (sendJobs[key]?.isActive == true) return null
        val before = lastWords[key]
        lateinit var job: Job
        val update: (TransferState) -> Unit = { state -> showIfCurrent(key, job) { state } }
        fun fail(text: String) = showIfCurrent(key, job) { TransferState(Phase.FAILED, text, check = it?.check) }
        // Stored before it runs: a send that ends at once must not leave a stale entry.
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                block(peer, before, update)
            } catch (e: TimeoutCancellationException) {
                fail(Texts.get(R.string.state_timed_out))
            } catch (e: CancellationException) {
                fail(Texts.get(R.string.state_cancelled))
            } catch (e: Throwable) {
                Log.w(TAG, "send failed", e)
                fail(Texts.error(e, Texts.message(e)))
                if (FileCopy.isLostAccess(e)) selection.dropUnreadable()
            }
            if (sendJobs.remove(key, coroutineContext.job)) clearLater(key)
        }
        sendJobs[key] = job
        sendNames[key] = peer.name
        lastWords[key] = job
        job.invokeOnCompletion { lastWords.remove(key, job) }
        job.start()
        return job
    }

    fun answer(sessionId: String, answer: Answer) = receiver.answer(sessionId, answer)

    fun cancelIncoming(sessionId: String) = receiver.cancelIncoming(sessionId)

    private fun onMessage(link: InboundLink, message: BeamOverMessage) {
        when (message) {
            is BeamOverMessage.Text -> textInbox.receive(link, message)
            is BeamOverMessage.Offer -> receiver.onOffer(link, message)
            is BeamOverMessage.NeedHotspot -> receiver.onSenderMissed(link, message)
            is BeamOverMessage.Failure -> {
                receiver.onFailure(link, message)
                sender.onFailure(link.peer.id, message)
            }
            else -> Unit
        }
    }
}
