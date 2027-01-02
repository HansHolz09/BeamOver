package dev.hansholz.beamover.net.lan

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import dev.hansholz.beamover.localsend.LS_TAG
import dev.hansholz.beamover.net.Net
import dev.hansholz.beamover.net.socketOrPlain
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Socket
import javax.net.SocketFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * [network] is null for the hotspot this phone hosts (system tethering): that interface has no Android Network, and its
 * clients are reached on the local route.
 */
internal data class Lan(
    val network: Network?,
    val interfaceName: String,
    val address: Inet4Address,
    val prefixLength: Int,
) {
    val hostAddress: String get() = address.hostAddress ?: ""

    /** "192.168.178.23/24" */
    val subnet: String get() = "$hostAddress/$prefixLength"

    val socketFactory: SocketFactory get() = network?.socketFactory ?: SocketFactory.getDefault()

    fun socket(): Socket = socketFactory.socketOrPlain()
}

/**
 * Only networks with internet capability count, so neither LocalSend nor the LAN control ever ends up on one of
 * BeamOver's private links. Without one, the hotspot this phone shares (system tethering) counts as the LAN.
 */
internal class LanWatcher(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val links = LinkedHashMap<Network, LinkProperties>()
    private val _lan = MutableStateFlow<Lan?>(null)
    val lan: StateFlow<Lan?> = _lan

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            synchronized(links) { links[network] = linkProperties }
            publish()
        }

        override fun onLost(network: Network) {
            synchronized(links) { links.remove(network) }
            publish()
        }
    }

    @Volatile private var tethered: Lan? = null

    private val tetherReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val active = runCatching { intent.getStringArrayListExtra(Net.EXTRA_ACTIVE_TETHER) }.getOrNull().orEmpty()
            retries.removeCallbacksAndMessages(null)
            look(active, attempt = 0)
        }
    }
    private val retries = Handler(Looper.getMainLooper())

    /** The hotspot interface gets its address a moment after it is reported. */
    private fun look(active: List<String>, attempt: Int) {
        tethered = active.firstNotNullOfOrNull(::tetheredLan)
        if (attempt == 0) Log.i(LS_TAG, "hotspot interfaces: $active -> ${tethered?.interfaceName ?: "none"}")
        publish()
        if (tethered == null && active.isNotEmpty() && attempt < 5) retries.postDelayed({ look(active, attempt + 1) }, 1_000L)
    }

    init {
        runCatching {
            // Exported: the network stack sends it under its own uid, which a not-exported receiver never hears. It is a
            // protected broadcast, so no app can fake it.
            ContextCompat.registerReceiver(context.applicationContext, tetherReceiver, IntentFilter(Net.ACTION_TETHER_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED)
        }.onFailure { Log.w(LS_TAG, "cannot watch the hotspot", it) }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching { connectivity?.registerNetworkCallback(request, callback) }
            .onFailure { Log.w(LS_TAG, "cannot watch networks", it) }
    }

    private fun publish() {
        val chosen = synchronized(links) {
            links.firstNotNullOfOrNull { (network, properties) ->
                val name = properties.interfaceName ?: return@firstNotNullOfOrNull null
                properties.linkAddresses
                    .firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress && !it.address.isLinkLocalAddress }
                    ?.let { Lan(network, name, it.address as Inet4Address, it.prefixLength) }
            }
        } ?: tethered
        if (_lan.value != chosen) {
            Log.i(LS_TAG, "network: ${chosen?.let { "${it.interfaceName} ${it.subnet}" } ?: "none"}")
            _lan.value = chosen
        }
    }
}

/** A bridged (dual-band) hotspot carries its address on the bridge, e.g. "ap_br_wlan2" for "wlan2". */
private fun tetheredLan(name: String): Lan? = listOf(name, "ap_br_$name").firstNotNullOfOrNull { candidate ->
    runCatching {
        val nif = NetworkInterface.getByName(candidate)?.takeIf { it.isUp && !it.isLoopback } ?: return@runCatching null
        nif.interfaceAddresses
            .firstOrNull { it.address is Inet4Address && it.address.isSiteLocalAddress }
            ?.let { Lan(null, candidate, it.address as Inet4Address, it.networkPrefixLength.toInt()) }
    }.getOrNull()
}
