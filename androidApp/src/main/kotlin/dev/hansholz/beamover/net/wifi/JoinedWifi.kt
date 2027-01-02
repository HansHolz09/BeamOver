package dev.hansholz.beamover.net.wifi

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.core.Ipv4
import dev.hansholz.beamover.core.TcpEndpoint
import dev.hansholz.beamover.core.WifiCredentials
import dev.hansholz.beamover.crypto.StreamKeys
import dev.hansholz.beamover.net.stream.Conduit
import dev.hansholz.beamover.net.stream.Tcp
import java.io.Closeable
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.NoRouteToHostException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "BeamOver"
/** Usually; newer Android versions may choose another one. */
private const val GROUP_OWNER = "192.168.49.1"

class JoinedWifi private constructor(
    private val network: Network?,
    private val cm: ConnectivityManager,
    private val callback: ConnectivityManager.NetworkCallback?,
    private val direct: Pair<WifiP2pManager, WifiP2pManager.Channel>? = null,
    private val groupInterface: String? = null,
) : Closeable {
    override fun close() {
        callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        direct?.let { (p2p, channel) ->
            runCatching { p2p.removeGroup(channel, null) }
            runCatching { channel.close() }
        }
    }

    /**
     * In a Wi-Fi Direct group the IPv6 link-local address answers at once; IPv4 follows when DHCP is through. Elsewhere
     * the host is the network's router: its gateway is a sure candidate.
     */
    internal suspend fun connect(credentials: WifiCredentials, endpoint: TcpEndpoint, keys: StreamKeys, timeoutMs: Long): Conduit {
        if (network == null) {
            val iface = groupInterface?.let { runCatching { NetworkInterface.getByName(it) }.getOrNull() }
            val local = credentials.linkLocal?.takeIf { iface != null }
            // The host's other addresses would lead over a LAN both are in: slower, and its firewall may stall us.
            val candidates = (listOfNotNull(local, GROUP_OWNER) + endpoint.addresses).distinct()
            return Tcp.connect(candidates, endpoint.port, keys, timeoutMs, addressFor = { address ->
                when {
                    // Only usable with the interface; it fails until that has a link-local address of its own.
                    address == local -> Inet6Address.getByAddress(null, InetAddress.getByName(local).address, iface)
                    address == GROUP_OWNER || Ipv4.isIn(address, groupIpv4()) -> null
                    else -> throw NoRouteToHostException("$address is not in the group")
                }
            })
        }
        val own = awaitIpv4()
        if (own.isEmpty()) throw IOException(Texts.get(R.string.error_wifi_join_failed, credentials.ssid))
        val candidates = (endpoint.addresses + gateways()).distinct()
        return Tcp.connect(candidates, endpoint.port, keys, timeoutMs) { network.socketFactory }
    }

    private fun groupIpv4(): List<String> = groupInterface?.let(NetworkInterface::getByName)?.interfaceAddresses.orEmpty()
        .filter { it.address is Inet4Address }
        .map { "${it.address.hostAddress}/${it.networkPrefixLength}" }

    private fun ipv4(): List<String> = network?.let(cm::getLinkProperties)?.linkAddresses.orEmpty()
        .filter { it.address is Inet4Address && !it.address.isLinkLocalAddress }
        .map { "${it.address.hostAddress}/${it.prefixLength}" }

    /** onAvailable can come before DHCP is done. */
    private suspend fun awaitIpv4(timeoutMs: Long = 10_000): List<String> {
        val until = SystemClock.elapsedRealtime() + timeoutMs
        var own = ipv4()
        while (own.isEmpty() && SystemClock.elapsedRealtime() < until) {
            delay(100.milliseconds)
            own = ipv4()
        }
        Log.d(TAG, "joined wifi: ipv4=$own")
        return own
    }

    private fun gateways(): List<String> {
        val props = network?.let(cm::getLinkProperties) ?: return emptyList()
        val routes = props.routes.filter { it.hasGateway() }.mapNotNull { (it.gateway as? Inet4Address)?.hostAddress }
        val dhcp = if (Build.VERSION.SDK_INT >= 30) props.dhcpServerAddress?.hostAddress else null
        return (routes + listOfNotNull(dhcp)).distinct()
    }

    companion object {
        /**
         * Shows a system dialog. A fresh hotspot is sometimes not found at first: an unavailable network is retried once.
         */
        suspend fun join(context: Context, credentials: WifiCredentials, timeoutMs: Int = 60_000): JoinedWifi {
            val wifi = context.getSystemService(WifiManager::class.java)
            if ((credentials.frequency ?: 0) >= 4_900 && wifi?.is5GHzBandSupported == false) {
                // Not an UnavailableException: the host's network is fine and must not count as a miss.
                throw IOException(Texts.get(R.string.error_wifi_5ghz_only, credentials.ssid))
            }
            // Another Android hosting a Wi-Fi Direct group: the normal network request dialog does not even list DIRECT-
            // networks.
            if (credentials.ssid.startsWith("DIRECT-")) {
                try {
                    return joinDirect(context, credentials)
                } catch (e: IOException) {
                    // With the channel known, a network request would not find it either.
                    if (credentials.frequency != null) throw e
                    Log.w(TAG, "Wi-Fi Direct join of ${credentials.ssid} failed, trying a network request", e)
                }
            }
            return coroutineScope {
                // Runs next to the system dialog: a network the scan cannot find ends the wait early.
                val check = launch {
                    if (Visibility.check(context, credentials.ssid) == false) {
                        Log.w(TAG, "join wifi ${credentials.ssid}: not in scan results, giving up early")
                        throw UnavailableException(Texts.get(R.string.error_wifi_out_of_range, credentials.ssid))
                    }
                }
                try { joinWithRetry(context, credentials, timeoutMs) } finally { check.cancel() }
            }
        }

        private suspend fun joinWithRetry(context: Context, credentials: WifiCredentials, timeoutMs: Int): JoinedWifi {
            val until = SystemClock.elapsedRealtime() + timeoutMs
            val asked = SystemClock.elapsedRealtime()
            try {
                return joinOnce(context, credentials, timeoutMs)
            } catch (e: UnavailableException) {
                // Android reports a tapped "Cancel" the same way as "not found"; a quick answer is the user.
                if (SystemClock.elapsedRealtime() - asked < JOIN_DISMISS_MS) throw DeclinedException(e)
                val left = until - SystemClock.elapsedRealtime() - JOIN_RETRY_DELAY_MS
                if (left < JOIN_RETRY_MIN_MS) throw e
                Log.d(TAG, "join wifi ${credentials.ssid}: retrying in $JOIN_RETRY_DELAY_MS ms")
                delay(JOIN_RETRY_DELAY_MS.milliseconds)
                return joinOnce(context, credentials, left.toInt())
            }
        }

        /**
         * Without a dialog. The config names no owner address: Android would insist on exactly that one, and a group's
         * radio address is mostly not its owner's device address. The radio gives a try up after about a second and
         * easily misses a host that serves two channels, so the tries follow one another quickly.
         */
        @SuppressLint("MissingPermission")
        private suspend fun joinDirect(context: Context, credentials: WifiCredentials): JoinedWifi {
            val p2p = context.getSystemService(WifiP2pManager::class.java) ?: throw IOException(Texts.get(R.string.error_no_direct))
            val channel = p2p.initialize(context, Looper.getMainLooper(), null) ?: throw IOException(Texts.get(R.string.error_direct_unavailable))
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: throw IOException(Texts.get(R.string.error_no_wifi))
            val states = P2pStates(context)
            try {
                leaveGroup(p2p, channel)
                val until = SystemClock.elapsedRealtime() + DIRECT_JOIN_MS
                var tries = 0
                while (true) {
                    val left = until - SystemClock.elapsedRealtime()
                    if (left < DIRECT_TRY_MIN_MS) throw UnavailableException(Texts.get(R.string.error_wifi_not_found, credentials.ssid))
                    // Every third try searches all channels: the host's may have moved.
                    val frequency = credentials.frequency.takeIf { ++tries % 3 != 0 }
                    val config = WifiP2pConfig.Builder().setNetworkName(credentials.ssid).setPassphrase(credentials.passphrase)
                        .apply { frequency?.let(::setGroupOperatingFrequency) }
                        .build()
                    Log.d(TAG, "joining Wi-Fi Direct group ${credentials.ssid} freq=$frequency, try $tries")
                    states.clear()
                    val iface = try {
                        whileBusy { p2pCall("connect") { p2p.connect(channel, config, it) } }
                        withTimeoutOrNull(minOf(left, DIRECT_TRY_MS).milliseconds) { awaitJoined(p2p, channel, credentials.ssid, states) }
                    } catch (e: DirectException) {
                        if (e.reason != WifiP2pManager.BUSY && e.reason != WifiP2pManager.ERROR) throw e
                        null
                    }
                    if (iface != null) {
                        Log.d(TAG, "joined Wi-Fi Direct group ${credentials.ssid} on $iface, try $tries")
                        return JoinedWifi(null, cm, null, p2p to channel, iface)
                    }
                    if (!states.failed) runCatching { p2p.cancelConnect(channel, null) }
                    leaveGroup(p2p, channel)
                    delay(DIRECT_PAUSE_MS.milliseconds)
                }
            } catch (e: Throwable) {
                runCatching { p2p.cancelConnect(channel, null) }
                runCatching { p2p.removeGroup(channel, null) }
                runCatching { channel.close() }
                throw e
            } finally {
                states.close()
            }
        }

        /** Checks the name: a leftover group would look just as joined. */
        private suspend fun awaitJoined(p2p: WifiP2pManager, channel: WifiP2pManager.Channel, ssid: String, states: P2pStates): String? {
            while (true) {
                p2p.group(channel)?.takeIf { !it.isGroupOwner && it.networkName == ssid }?.`interface`?.let { return it }
                if (states.failed) return null
                states.awaitChange(250)
            }
        }

        private suspend fun joinOnce(context: Context, credentials: WifiCredentials, timeoutMs: Int): JoinedWifi {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: throw IOException(Texts.get(R.string.error_no_wifi))
            val specifier = WifiNetworkSpecifier.Builder().setSsid(credentials.ssid).apply {
                if (credentials.security == "wpa3" && Build.VERSION.SDK_INT >= 30) setWpa3Passphrase(credentials.passphrase)
                else setWpa2Passphrase(credentials.passphrase)
            }.build()
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build()
            return suspendCancellableCoroutine { cont ->
                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        Log.d(TAG, "joined wifi ${credentials.ssid}: $network")
                        if (cont.isActive) cont.resume(JoinedWifi(network, cm, this)) { _, joined, _ -> joined.close() }
                    }
                    override fun onUnavailable() {
                        Log.w(TAG, "join wifi ${credentials.ssid}: unavailable")
                        runCatching { cm.unregisterNetworkCallback(this) }
                        if (cont.isActive) cont.resumeWithException(UnavailableException())
                    }
                }
                cm.requestNetwork(request, callback, timeoutMs)
                cont.invokeOnCancellation { runCatching { cm.unregisterNetworkCallback(callback) } }
            }
        }

        /** One try takes 0.4 to 1 s when it works. */
        private const val DIRECT_JOIN_MS = 14_000L
        /** The framework itself gives up after 10 s. */
        private const val DIRECT_TRY_MS = 6_000L
        private const val DIRECT_TRY_MIN_MS = 1_500L
        /** After a failed try the framework refuses the next one for a moment. */
        private const val DIRECT_PAUSE_MS = 150L
        private const val JOIN_RETRY_DELAY_MS = 2_000L
        private const val JOIN_DISMISS_MS = 3_000L
        /** At least this much of the budget must be left to be worth a second dialog. */
        private const val JOIN_RETRY_MIN_MS = 10_000L
    }
}

class UnavailableException(message: String = Texts.get(R.string.error_wifi_unavailable)) : IOException(message)

class DeclinedException(cause: Throwable) : IOException(Texts.get(R.string.error_wifi_declined), cause)
