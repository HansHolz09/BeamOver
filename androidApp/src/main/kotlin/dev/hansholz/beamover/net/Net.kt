package dev.hansholz.beamover.net

import android.content.Context
import android.content.IntentFilter
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.core.location.LocationManagerCompat
import dev.hansholz.beamover.core.Ipv4
import dev.hansholz.beamover.net.wifi.group
import java.net.Inet4Address
import java.net.NetworkInterface

object Net {
    private val cellularPrefixes = listOf("rmnet", "ccmni", "v4-", "pdp", "clat", "dummy", "tun", "ppp", "ip6tnl", "sit", "lo")

    fun wifiNetworks(context: Context): List<String> {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        @Suppress("DEPRECATION")
        val client = cm.allNetworks.asSequence().filter { isLan(cm.getNetworkCapabilities(it)) }
            .flatMap { cm.getLinkProperties(it)?.linkAddresses.orEmpty() }
            .filter { it.address is Inet4Address && !it.address.isLoopbackAddress && !it.address.isLinkLocalAddress }
            .map { "${it.address.hostAddress}/${it.prefixLength}" }
        return (client + tetheredNetworks(context)).distinct().toList()
    }

    /** BeamOver's own local-only hotspot and Wi-Fi Direct group are not tethering and never appear here. */
    fun tetheredNetworks(context: Context): List<String> = runCatching {
        @Suppress("UnspecifiedRegisterReceiverFlag") // reads the sticky intent only, registers no receiver
        val sticky = context.registerReceiver(null, IntentFilter(ACTION_TETHER_STATE_CHANGED))
        // A bridged (dual-band) hotspot carries its address on the bridge, e.g. "ap_br_wlan2" for "wlan2".
        sticky?.getStringArrayListExtra(EXTRA_ACTIVE_TETHER).orEmpty().flatMap { listOf(it, "ap_br_$it") }.flatMap { name ->
            val nif = runCatching { NetworkInterface.getByName(name) }.getOrNull()?.takeIf { it.isUp } ?: return@flatMap emptyList()
            nif.interfaceAddresses.filter { it.address is Inet4Address && it.address.isSiteLocalAddress }
                .map { "${it.address.hostAddress}/${it.networkPrefixLength}" }
        }.distinct()
    }.getOrDefault(emptyList())

    const val ACTION_TETHER_STATE_CHANGED = "android.net.conn.TETHER_STATE_CHANGED"
    const val EXTRA_ACTIVE_TETHER = "tetherArray"

    /**
     * When the Wi-Fi has no internet, cellular is the default network and cannot reach LAN addresses: sockets must be
     * bound.
     */
    fun wifiNetworkFor(context: Context, ip: String): Network? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        @Suppress("DEPRECATION")
        return cm.allNetworks.firstOrNull { network ->
            isLan(cm.getNetworkCapabilities(network)) &&
                cm.getLinkProperties(network)?.linkAddresses.orEmpty()
                    .filter { it.address is Inet4Address }
                    .any { Ipv4.sharesSubnet(listOf("${it.address.hostAddress}/${it.prefixLength}"), listOf("$ip/32")) }
        }
    }

    /** Wi-Fi, or Ethernet (a tablet dock, a USB adapter); never a VPN. */
    private fun isLan(capabilities: NetworkCapabilities?): Boolean = capabilities != null &&
        !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
        (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))

    /** Android 10 to 12 need it for BLE scans and local-only hotspots. */
    fun isLocationEnabled(context: Context): Boolean {
        val lm = context.getSystemService(LocationManager::class.java) ?: return true
        return LocationManagerCompat.isLocationEnabled(lm)
    }

    fun localAddresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback && cellularPrefixes.none { p -> it.name.startsWith(p) } }
            .flatMap { it.inetAddresses.asSequence() }
            .filterIsInstance<Inet4Address>()
            .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            .mapNotNull { it.hostAddress }
            .distinct()
            .toList()
    }.getOrDefault(emptyList())
}
