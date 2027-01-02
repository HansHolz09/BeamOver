package dev.hansholz.beamover.net.lan

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import dev.hansholz.beamover.core.LanAdvert
import dev.hansholz.beamover.core.LanControl
import dev.hansholz.beamover.core.PeerDirectory
import dev.hansholz.beamover.core.PeerInfo
import dev.hansholz.beamover.net.control.WrongPlaces
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.net.SocketFactory
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "BeamOverLan"
private const val RESOLVE_ATTEMPTS = 3
private const val RESOLVE_PAUSE_MS = 3_000L
private const val REPROBE_MS = 30_000L
private const val SECOND_PROBE_MS = 3_000L

/**
 * Entries go when their service is lost, after two failed probes in a row, or when the LAN changes, but never while a
 * send to the device runs ([isSendingTo]). Devices that Bluetooth sees are not probed.
 */
internal class LanDiscovery(
    private val app: Context,
    private val nsd: NsdManager?,
    private val scope: CoroutineScope,
    private val info: () -> PeerInfo,
    private val socketFactory: () -> SocketFactory,
    private val bluetoothSees: (String) -> Boolean,
    private val onFailed: () -> Unit,
) {
    private val wifi = app.getSystemService(WifiManager::class.java)
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "beamover-nsd").apply { isDaemon = true } }

    private val _peers = MutableStateFlow<List<LanAdvert>>(emptyList())
    val peers: StateFlow<List<LanAdvert>> = _peers

    /** The device's bubble carries the progress and the way to cancel, so it stays listed. */
    @Volatile var isSendingTo: (String) -> Boolean = { false }

    private var discovery: NsdManager.DiscoveryListener? = null
    private var discoveryJob: Job? = null
    /** Set from NsdManager's callback. A rejected start would otherwise count as running until the LAN changes. */
    @Volatile private var failedDiscovery: Any? = null
    private var multicast: WifiManager.MulticastLock? = null

    private val adverts = ConcurrentHashMap<String, LanAdvert>()
    private val reached = ConcurrentHashMap<String, Long>()
    private val missed = ConcurrentHashMap.newKeySet<String>()
    private val infoCallbacks = ConcurrentHashMap<String, Any>()
    private val resolving = Mutex()
    private val announced = ConcurrentHashMap.newKeySet<String>()

    private val wrong = WrongPlaces<LanAdvert>()

    fun refuse(advert: LanAdvert): LanAdvert? {
        wrong.add(advert.key, advert)
        publish()
        return adverts.values.firstOrNull { it.key == advert.key && !wrong.has(it.key, it) }
    }

    fun unreachable(key: String) {
        if (reached.remove(key) == null) return
        _peers.update { list -> list.filterNot { it.key == key } } // also during the send that found out
        publish()
    }

    fun start(lan: Lan) {
        if (discovery != null && discovery === failedDiscovery) stop()
        if (discovery != null || !isAllowed()) return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) { Log.d(TAG, "discovery started") }
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "discovery failed: $errorCode")
                failedDiscovery = this
                onFailed()
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onServiceFound(found: NsdServiceInfo) = follow(lan, found)
            override fun onServiceLost(lost: NsdServiceInfo) = forget(lost.serviceName)
        }
        multicast = wifi?.createMulticastLock("beamover-lan")?.apply { setReferenceCounted(false); runCatching { acquire() } }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) nsd?.discoverServices(LanControl.TYPE, NsdManager.PROTOCOL_DNS_SD, lan.network, executor, listener)
            else nsd?.discoverServices(LanControl.TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onSuccess { discovery = listener }.onFailure { Log.w(TAG, "discover", it); releaseMulticast(); onFailed() }
        // A start that threw left no listener, so this runs again on the retry: keep one probe loop.
        discoveryJob?.cancel()
        discoveryJob = scope.launch {
            while (isActive) {
                delay(REPROBE_MS.milliseconds)
                for (advert in adverts.values.distinctBy { it.key }) if (!bluetoothSees(advert.key)) probe(advert)
            }
        }
    }

    /**
     * Without the permission Android 17 reports the discovery as started, but it finds nothing, not even once the
     * permission is there. [LanHub.retryFailed] starts it then.
     */
    private fun isAllowed() = Build.VERSION.SDK_INT < 37 ||
        app.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    fun stop() {
        discoveryJob?.cancel()
        discoveryJob = null
        discovery?.let { l -> runCatching { nsd?.stopServiceDiscovery(l) } }
        discovery = null
        if (Build.VERSION.SDK_INT >= 34) infoCallbacks.values.forEach { cb -> runCatching { nsd?.unregisterServiceInfoCallback(cb as NsdManager.ServiceInfoCallback) } }
        infoCallbacks.clear()
        announced.clear()
        releaseMulticast()
        adverts.clear()
        reached.clear()
        missed.clear()
        publish()
    }

    private fun releaseMulticast() {
        multicast?.let { runCatching { if (it.isHeld) it.release() } }
        multicast = null
    }

    private fun follow(lan: Lan, found: NsdServiceInfo) {
        val name = found.serviceName ?: return
        if (Build.VERSION.SDK_INT >= 34) {
            if (infoCallbacks.containsKey(name)) return
            val callback = infoCallback(lan, name)
            infoCallbacks[name] = callback
            runCatching { nsd?.registerServiceInfoCallback(found, executor, callback) }.onFailure { infoCallbacks.remove(name) }
        } else {
            announced += name
            scope.launch {
                // Only one resolve runs at a time before Android 14, and one that got no answer may still block the next.
                repeat(RESOLVE_ATTEMPTS) { attempt ->
                    if (attempt > 0) delay(RESOLVE_PAUSE_MS.milliseconds)
                    if (name !in announced) return@launch // gone, or discovery ended
                    resolving.withLock { resolve(found) }?.let { take(lan, name, it); return@launch }
                }
            }
        }
    }

    @RequiresApi(34)
    private fun infoCallback(lan: Lan, name: String) = object : NsdManager.ServiceInfoCallback {
        override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) { infoCallbacks.remove(name) }
        override fun onServiceUpdated(updated: NsdServiceInfo) = take(lan, name, updated)
        override fun onServiceLost() = forget(name)
        override fun onServiceInfoCallbackUnregistered() = Unit
    }

    private suspend fun resolve(found: NsdServiceInfo): NsdServiceInfo? = withTimeoutOrNull(5_000.milliseconds) {
        suspendCancellableCoroutine { continuation ->
            @Suppress("DEPRECATION")
            val ok = runCatching {
                nsd?.resolveService(found, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) { if (continuation.isActive) continuation.resume(null) }
                    override fun onServiceResolved(info: NsdServiceInfo) { if (continuation.isActive) continuation.resume(info) }
                })
            }.isSuccess
            if (!ok && continuation.isActive) continuation.resume(null)
        }
    }

    private fun take(lan: Lan, name: String, resolved: NsdServiceInfo) {
        val txt = resolved.attributes.orEmpty().mapNotNull { (k, v) -> v?.let { k to it.decodeToString() } }.toMap()
        val hosts = if (Build.VERSION.SDK_INT >= 34) resolved.hostAddresses else {
            @Suppress("DEPRECATION")
            listOfNotNull(resolved.host)
        }
        val advert = LanControl.parse(txt, listOf(lan.subnet), hosts.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }, resolved.port) ?: return
        if (advert.key == PeerDirectory.keyOf(info().id)) return // ourselves
        val before = adverts.put(name, advert)
        if (before == null || before.addresses != advert.addresses || before.port != advert.port) {
            Log.d(TAG, "found '${advert.name}' ${advert.key} at ${advert.addresses}:${advert.port}")
            scope.launch { probe(advert) }
        } else if (before != advert) {
            publish()
        }
    }

    private fun forget(name: String) {
        announced.remove(name)
        val gone = adverts.remove(name) ?: return
        if (adverts.values.none { it.key == gone.key }) { reached.remove(gone.key); missed.remove(gone.key) }
        Log.d(TAG, "lost '${gone.name}' ${gone.key}")
        publish()
    }

    /** A phone saving power misses a probe now and then, so a listed device goes only after a second miss. */
    private suspend fun probe(advert: LanAdvert) {
        val ok = runCatching { connectFirst(advert.addresses, advert.port, socketFactory()).close() }.isSuccess
        if (!ok) Log.d(TAG, "probe of ${advert.key} at ${advert.addresses}:${advert.port} failed")
        // Meanwhile the record or the whole discovery may be gone.
        if (adverts.values.none { it.key == advert.key }) return
        when {
            ok -> { reached[advert.key] = SystemClock.elapsedRealtime(); missed.remove(advert.key) }
            !reached.containsKey(advert.key) || isSendingTo(advert.key) -> Unit
            missed.add(advert.key) -> scope.launch {
                delay(SECOND_PROBE_MS.milliseconds)
                // Not if it answered another probe or left the list meanwhile.
                if (advert.key in missed) adverts.values.firstOrNull { it.key == advert.key }?.let { probe(it) }
            }
            else -> { reached.remove(advert.key); missed.remove(advert.key) }
        }
        publish()
    }

    /** Also at the end of a send: a device kept only because of it may go. */
    fun publish() = _peers.update { listed ->
        val (impostors, others) = adverts.values.filter { reached.containsKey(it.key) }.partition { wrong.has(it.key, it) }
        // What a send runs to stays, whatever happened to its record.
        (others + impostors + listed.filter { isSendingTo(it.key) })
            .distinctBy { it.key }.sortedBy { it.name.lowercase() }
    }
}
