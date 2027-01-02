package dev.hansholz.beamover.ble

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
import android.util.Log
import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.core.PeerInfo
import dev.hansholz.beamover.diagnostics.Diagnostics
import dev.hansholz.beamover.net.control.Channels
import dev.hansholz.beamover.net.control.InboundLink
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "BeamOverBle"
private const val PRUNE_MS = 1_500L
/** Only a safety net: the loop is woken when there is something to look after. */
private const val PRUNE_IDLE_MS = 60_000L
private const val SCAN_PAUSE_DELAY_MS = 30_000L
private const val SERVER_RETRY_MIN_MS = 3_000L
private const val SERVER_RETRY_MAX_MS = 30_000L

/** Brings advertising, scanning and the GATT server up and down together, whatever Bluetooth itself does. */
class BleHub internal constructor(
    private val context: Context,
    private val scope: CoroutineScope,
    channels: Channels,
    info: () -> PeerInfo,
    /** Returns once this device has its identity. */
    identified: suspend () -> Unit,
) : SharedScan {
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val adapter get() = manager?.adapter

    private val lock = Any()
    private val pruneWake = Channel<Unit>(Channel.CONFLATED)
    private val wake: () -> Unit = { pruneWake.trySend(Unit) }

    private val server: BleServer = BleServer(
        context, manager, lock, scope, info, channels,
        onReady = { serverRetryDelay = SERVER_RETRY_MIN_MS; advertiser.start() },
        onRefused = ::dropServer, onEstablished = ::established, onMessage = { link, message -> onMessage?.invoke(link, message) }, wake = wake,
    )
    private val advertiser = BleAdvertiser({ adapter }, lock, info, serviceReady = { started && server.ready }, wake = wake)
    private val directory = BlePeers(context, { isSendingTo(it) }, server::isLinked)
    private val scanner = BleScanner({ adapter }, lock) { if (directory.sighted(it)) wake() }

    val peers: StateFlow<List<NearbyPeer>> = directory.peers

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running

    var onMessage: ((InboundLink, BeamOverMessage) -> Unit)? = null

    var isSendingTo: (String) -> Boolean = { false }
    var isBusy: () -> Boolean = { false }

    private var pruneJob: Job? = null
    private var pauseJob: Job? = null
    private var started = false
    /** There is nothing to advertise before. */
    private var identified = false
    /** Set by every teardown, cleared by bringUp(); STATE_ON rebuilds only while this is set. */
    private var stale = true
    /** An OFF was seen while the adapter really was off; cleared by STATE_ON. */
    private var offHandled = false
    private var scanWanted = false
    private var serverRetryAt = 0L
    private var serverRetryDelay = SERVER_RETRY_MIN_MS

    private val isBluetoothOn: Boolean get() = adapter?.isEnabled == true

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                // Broadcasts can arrive late (cached app), so act on the adapter's real state, not the event. A late OFF
                // after a rebuild must not touch fresh state.
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> when {
                    !isBluetoothOn -> { synchronized(lock) { offHandled = true }; stop() }
                    // The whole toggle happened while we were cached: the stack was reset under us.
                    !synchronized(lock) { offHandled } -> {
                        stop()
                        synchronized(lock) { offHandled = true; if (started) bringUp(scanWanted) }
                    }
                }
                // A late ON after start() already rebuilt finds stale == false and does nothing.
                BluetoothAdapter.STATE_ON -> synchronized(lock) { offHandled = false; if (started && stale) bringUp(scanWanted) }
            }
        }
    }

    init {
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        val app = context.applicationContext
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else app.registerReceiver(stateReceiver, filter)
        }.onFailure { Log.w(TAG, "state receiver", it) }
        scope.launch {
            identified()
            synchronized(lock) {
                this@BleHub.identified = true
                if (started) bringUp(scanWanted)
            }
        }
        // Strictly one at a time.
        scope.launch {
            while (isActive) guardedRound {
                val next = if (isBluetoothOn && !isBusy()) directory.nextToResolve() else null
                when {
                    next != null -> directory.resolve(next)
                    directory.isEmpty -> directory.awaitSighting()
                    else -> delay(250.milliseconds)
                }
            }
        }
    }

    /** A surprise from a Bluetooth stack must not end the loop for good. */
    private suspend fun guardedRound(round: suspend () -> Unit) {
        try {
            round()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "unexpected failure", e)
            delay(1_000.milliseconds)
        }
    }

    fun start() {
        if (Diagnostics.noBle(context)) return
        synchronized(lock) {
            pauseJob?.cancel()
            scanWanted = true
            started = true
            if (!isBluetoothOn) { _running.value = false; return }
            bringUp(scan = true)
        }
    }

    fun startReachable(): Unit = synchronized(lock) {
        if (started || Diagnostics.noBle(context)) return
        started = true
        if (!isBluetoothOn) { _running.value = false; return }
        bringUp(scan = false)
    }

    private fun bringUp(scan: Boolean) {
        if (!isBluetoothOn || !identified) return
        // Stop calls during TURNING_OFF may not have reached the stack: clear leftover registrations first.
        if (stale) { scanner.stop(); advertiser.reset() }
        runCatching { if (!server.isOpen) server.open() }.onFailure { Log.w(TAG, "server", it) }
        if (!server.isOpen) {
            retryServerLater()
        } else {
            stale = false
            advertiser.start() // waits for the service if the server is new
            if (scan) scanner.start()
        }
        if (pruneJob?.isActive != true) pruneJob = scope.launch {
            while (isActive) guardedRound {
                if (idle()) withTimeoutOrNull(PRUNE_IDLE_MS.milliseconds) { pruneWake.receive() } else delay(PRUNE_MS.milliseconds)
                prune()
            }
        }
        wake()
        _running.value = true
    }

    /** Whatever ends this calls [wake]. */
    private fun idle(): Boolean = synchronized(lock) {
        server.ready && (advertiser.advertising || !started) && !scanWanted && !scanner.scanning && directory.isEmpty && !server.hasLinks
    }

    private fun retryServerLater() {
        serverRetryAt = SystemClock.elapsedRealtime() + serverRetryDelay
        serverRetryDelay = (serverRetryDelay * 2).coerceAtMost(SERVER_RETRY_MAX_MS)
    }

    /** Under [lock]. */
    private fun dropServer(why: String) {
        Log.w(TAG, "GATT service not registered: $why")
        advertiser.stop()
        server.close()
        retryServerLater()
    }

    /** Debounced: quick app switches must not burn Android's budget of 5 scans per 30 s. */
    fun pauseScanning(): Unit = synchronized(lock) {
        scanWanted = false
        pauseJob?.cancel()
        pauseJob = scope.launch {
            delay(SCAN_PAUSE_DELAY_MS.milliseconds)
            synchronized(lock) { if (!scanWanted) scanner.stop() }
        }
    }

    /** E.g. after the system Location setting came back on (API <= 30). */
    fun restartScan(): Unit = synchronized(lock) {
        if (Diagnostics.noBle(context)) return
        pauseJob?.cancel()
        scanWanted = true
        wake()
        scanner.stop()
        scanner.start()
    }

    fun stop(): Unit = synchronized(lock) {
        stale = true
        pauseJob?.cancel()
        scanner.stop()
        advertiser.stop()
        pruneJob?.cancel()
        server.close()
        directory.clear()
        _running.value = false
    }

    /** Others don't find this device any more until the next start; open links go on. */
    fun hide(): Unit = synchronized(lock) {
        started = false
        advertiser.stop()
    }

    fun refreshAdvertisement(): Unit = synchronized(lock) {
        if (!started) return
        advertiser.stop()
        advertiser.start()
    }

    override fun holdScan(): Unit = synchronized(lock) { scanner.hold() }

    override fun releaseScan(): Unit = synchronized(lock) {
        scanner.release()
        if (scanWanted) scanner.start()
    }

    fun learn(address: String, info: PeerInfo) = directory.learn(address, info)

    /** Another device than [peer] answered at its address. Returns the device at another address that announces its key. */
    fun refuse(peer: NearbyPeer): NearbyPeer? = directory.refuse(peer)

    /** Saves the INFO lookup: one collides with the peer's own connection (GATT 133) and can take it down under its send. */
    private fun established(address: String, peer: PeerInfo) = learn(address, peer)

    private fun prune() {
        val now = SystemClock.elapsedRealtime()
        directory.prune(now, timeOut = !scanner.held)
        server.prune(now)
        synchronized(lock) {
            if (!started || !isBluetoothOn) return
            // Common right after STATE_ON.
            if (!server.isOpen) {
                if (now >= serverRetryAt) bringUp(scanWanted)
                return
            }
            if (server.isOverdue(now)) return dropServer("no answer")
            advertiser.retry(now)
            if (scanWanted) scanner.refresh(now)
        }
    }
}
