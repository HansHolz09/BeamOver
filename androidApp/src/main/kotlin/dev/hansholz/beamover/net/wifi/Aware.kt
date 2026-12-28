package dev.hansholz.beamover.net.wifi

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.ScanResult
import android.net.wifi.aware.AttachCallback
import android.net.wifi.aware.DiscoverySessionCallback
import android.net.wifi.aware.PeerHandle
import android.net.wifi.aware.PublishConfig
import android.net.wifi.aware.PublishDiscoverySession
import android.net.wifi.aware.SubscribeConfig
import android.net.wifi.aware.SubscribeDiscoverySession
import android.net.wifi.aware.WifiAwareManager
import android.net.wifi.aware.WifiAwareNetworkInfo
import android.net.wifi.aware.WifiAwareNetworkSpecifier
import android.net.wifi.aware.WifiAwareSession
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.core.Ids
import dev.hansholz.beamover.core.WifiCredentials
import dev.hansholz.beamover.net.Capabilities
import dev.hansholz.beamover.net.control.await
import java.io.Closeable
import java.io.IOException
import java.net.Inet6Address
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "BeamOver"

private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
private const val ATTACH_MS = 5_000L
/** The framework is still cleaning up the failed data path. */
private const val HOST_AGAIN_MS = 100L

/** Needs Android 12 (data paths with any peer). */
@SuppressLint("MissingPermission")
class AwareHost private constructor(
    val credentials: WifiCredentials,
    private val closer: () -> Unit,
) : Closeable {
    override fun close() = closer()

    companion object {
        suspend fun start(context: Context, sessionId: String, port: Int): AwareHost {
            // "Any peer" publishers need Android 12; Capabilities.aware never offers Aware below that.
            if (Build.VERSION.SDK_INT < 31) throw IOException(Texts.get(R.string.error_aware_publish_failed))
            val app = context.applicationContext
            val manager = app.getSystemService(WifiAwareManager::class.java) ?: throw IOException(Texts.get(R.string.error_no_aware))
            val cm = app.getSystemService(ConnectivityManager::class.java) ?: throw IOException(Texts.get(R.string.error_no_wifi))
            val service = "beamover-$sessionId"
            val passphrase = Ids.token()
            val session = attach(manager)
            var publish: PublishDiscoverySession? = null
            // Changed on the main thread only, except by `close`.
            var callback: ConnectivityManager.NetworkCallback? = null
            val closed = AtomicBoolean(false)
            val close = {
                closed.set(true)
                callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
                runCatching { publish?.close() }
                runCatching { session.close() }
                Unit
            }
            try {
                publish = withTimeoutOrNull(ATTACH_MS.milliseconds) {
                    suspendCancellableCoroutine { cont ->
                        session.publish(publishConfig(manager, service), object : DiscoverySessionCallback() {
                            override fun onPublishStarted(started: PublishDiscoverySession) {
                                if (cont.isActive) cont.resume(started) { _, s, _ -> s.close() } else started.close()
                            }
                            override fun onSessionConfigFailed() {
                                if (cont.isActive) cont.resumeWithException(IOException(Texts.get(R.string.error_aware_publish_failed)))
                            }
                        }, mainHandler)
                    }
                } ?: throw IOException(Texts.get(R.string.error_aware_publish_slow))
                // A data path that failed or ended uses the request up, so it is made anew: the receiver tries again.
                val specifier = WifiAwareNetworkSpecifier.Builder(publish).setPskPassphrase(passphrase).setPort(port).build()
                fun request() {
                    if (closed.get()) return
                    val next = object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) { Log.d(TAG, "aware $service: data path up") }
                        override fun onLost(network: Network) = again("lost")
                        override fun onUnavailable() = again("failed")

                        private fun again(what: String) {
                            Log.d(TAG, "aware $service: data path $what")
                            if (callback !== this) return
                            runCatching { cm.unregisterNetworkCallback(this) }
                            callback = null
                            mainHandler.postDelayed(::request, HOST_AGAIN_MS)
                        }
                    }
                    callback = next
                    runCatching { cm.requestNetwork(awareRequest(specifier), next, mainHandler) }
                        .onFailure { Log.w(TAG, "aware $service: no data path request", it) }
                }
                withContext(Dispatchers.Main) { request() }
                Log.d(TAG, "aware $service: published, port $port")
                return AwareHost(WifiCredentials(service, passphrase, null), close)
            } catch (e: Throwable) {
                close()
                throw e
            }
        }
    }
}

@SuppressLint("MissingPermission")
class AwarePeer private constructor(
    private val cm: ConnectivityManager,
    private val service: String,
    private val passphrase: String,
    private val session: WifiAwareSession,
    private val discovery: SubscribeDiscoverySession,
    private val sender: PeerHandle,
) : Closeable {
    override fun close() {
        runCatching { discovery.close() }
        runCatching { session.close() }
    }

    suspend fun open(timeoutMs: Long): AwareLink {
        val ready = CompletableDeferred<AwareLink>()
        val specifier = WifiAwareNetworkSpecifier.Builder(discovery, sender).setPskPassphrase(passphrase).build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var info: WifiAwareNetworkInfo? = null
            private var props: LinkProperties? = null
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                info = caps.transportInfo as? WifiAwareNetworkInfo
                offer(network)
            }
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                props = lp
                offer(network)
            }
            override fun onUnavailable() { ready.completeExceptionally(IOException(Texts.get(R.string.error_aware_no_connection))) }

            // Capabilities come before link properties; the interface name is needed to scope the address.
            private fun offer(network: Network) {
                val info = info ?: return
                val props = props ?: return
                val address = info.peerIpv6Addr ?: return
                if (info.port <= 0) return
                val close = { runCatching { cm.unregisterNetworkCallback(this) }; Unit }
                if (ready.complete(AwareLink(network, scoped(address, props), info.port, close)) && Build.VERSION.SDK_INT >= 33) {
                    Log.d(TAG, "aware $service: channels ${info.channelInfoList.map { "${it.channelFrequencyMhz}/${it.channelBandwidth}" }}")
                }
            }
        }
        try {
            cm.requestNetwork(awareRequest(specifier), callback, mainHandler)
            return withTimeoutOrNull(timeoutMs.milliseconds) { ready.await() }
                ?: throw IOException(Texts.get(R.string.error_aware_no_connection))
        } catch (e: Throwable) {
            runCatching { cm.unregisterNetworkCallback(callback) }
            throw e
        }
    }

    companion object {
        /** [UnavailableException] if the service never showed up. */
        suspend fun find(context: Context, credentials: WifiCredentials, timeoutMs: Long): AwarePeer {
            val app = context.applicationContext
            val manager = app.getSystemService(WifiAwareManager::class.java) ?: throw IOException(Texts.get(R.string.error_no_aware))
            val cm = app.getSystemService(ConnectivityManager::class.java) ?: throw IOException(Texts.get(R.string.error_no_wifi))
            val service = credentials.ssid
            var session: WifiAwareSession? = null
            var subscribe: SubscribeDiscoverySession? = null
            try {
                return withTimeoutOrNull(timeoutMs.milliseconds) {
                    val attached = attach(manager).also { session = it }
                    val found = CompletableDeferred<PeerHandle>()
                    val started = CompletableDeferred<SubscribeDiscoverySession>()
                    attached.subscribe(subscribeConfig(manager, service), object : DiscoverySessionCallback() {
                        override fun onSubscribeStarted(s: SubscribeDiscoverySession) { subscribe = s; started.complete(s) }
                        override fun onSessionConfigFailed() { started.completeExceptionally(IOException(Texts.get(R.string.error_aware_search_failed))) }
                        override fun onServiceDiscovered(peer: PeerHandle, info: ByteArray?, filter: List<ByteArray>?) { found.complete(peer) }
                    }, mainHandler)
                    val discovery = started.await()
                    val sender = found.await()
                    Log.d(TAG, "aware $service: found the sender")
                    AwarePeer(cm, service, credentials.passphrase, attached, discovery, sender)
                } ?: throw UnavailableException(Texts.get(R.string.error_aware_sender_not_found))
            } catch (e: Throwable) {
                runCatching { subscribe?.close() }
                runCatching { session?.close() }
                throw e
            }
        }
    }
}

class AwareLink internal constructor(
    val network: Network,
    val peer: Inet6Address,
    val port: Int,
    private val closer: () -> Unit,
) : Closeable {
    override fun close() = closer()
}

/** A link-local address is only usable with its interface. */
private fun scoped(address: Inet6Address, props: LinkProperties): Inet6Address {
    if (address.scopedInterface != null || address.scopeId != 0) return address
    val iface = props.interfaceName?.let { runCatching { NetworkInterface.getByName(it) }.getOrNull() } ?: return address
    // Throws "no scope_id found" if the interface has no link-local address (yet, or any more). In a NetworkCallback an
    // exception would crash BeamOver.
    return runCatching { Inet6Address.getByAddress(null, address.address, iface) }.getOrDefault(address)
}

private fun awareRequest(specifier: WifiAwareNetworkSpecifier) = NetworkRequest.Builder()
    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
    .setNetworkSpecifier(specifier)
    .build()

private suspend fun attach(manager: WifiAwareManager): WifiAwareSession = withTimeoutOrNull(ATTACH_MS.milliseconds) {
    suspendCancellableCoroutine { cont ->
        manager.attach(object : AttachCallback() {
            override fun onAttached(session: WifiAwareSession) {
                if (cont.isActive) cont.resume(session) { _, s, _ -> s.close() } else session.close()
            }
            override fun onAttachFailed() {
                if (cont.isActive) cont.resumeWithException(IOException(Texts.get(R.string.error_aware_unavailable)))
            }
        }, mainHandler)
    }
} ?: throw IOException(Texts.get(R.string.error_aware_not_responding))

/** Without it, two devices that just switched Aware on may need 10 s and more to find each other. */
private fun instant(manager: WifiAwareManager): Boolean = Build.VERSION.SDK_INT >= 33 &&
    runCatching { manager.characteristics?.isInstantCommunicationModeSupported == true }.getOrDefault(false)

private fun publishConfig(manager: WifiAwareManager, service: String) = PublishConfig.Builder().setServiceName(service)
    .apply { if (Build.VERSION.SDK_INT >= 33 && instant(manager)) setInstantCommunicationModeEnabled(true, ScanResult.WIFI_BAND_5_GHZ) }
    .build()

private fun subscribeConfig(manager: WifiAwareManager, service: String) = SubscribeConfig.Builder().setServiceName(service)
    .apply { if (Build.VERSION.SDK_INT >= 33 && instant(manager)) setInstantCommunicationModeEnabled(true, ScanResult.WIFI_BAND_5_GHZ) }
    .build()
