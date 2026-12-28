package dev.hansholz.beamover.net.wifi

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.edit
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.core.Caps
import dev.hansholz.beamover.core.Ids
import dev.hansholz.beamover.core.RoutePlanner
import dev.hansholz.beamover.core.WifiCredentials
import dev.hansholz.beamover.diagnostics.Diagnostics
import dev.hansholz.beamover.net.Capabilities
import dev.hansholz.beamover.net.Net
import java.io.Closeable
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "BeamOver"

/** Joiners that come before a fresh hotspot beacons reliably often fail to associate. */
private const val HOTSPOT_SETTLE_MS = 1_750L
/** Measured: the owner address appears within a second where tethering serves the group. */
private const val GROUP_ADDRESS_MS = 6_000L
private const val QUIRKS = "hotspot-quirks"
private const val GROUP_WITHOUT_ADDRESS = "groupWithoutAddressAt"
private const val GROUP_QUIRK_MS = 7L * 24 * 60 * 60 * 1000
private const val GROUP_START_MS = 15_000L
/** A group is up within a second where it works. */
private const val GROUP_UP_MS = 4_000L
/** The local-only hotspot takes 1 to 4 s. */
private const val LOCAL_ONLY_START_MS = 15_000L

class Hotspot internal constructor(
    private val closer: () -> Unit,
    val credentials: WifiCredentials,
    val addresses: List<String>,
    private val upAt: Long,
    val isDirect: Boolean,
) : Closeable {
    override fun close() { runCatching { closer() } }

    /** Call before handing out the credentials. */
    suspend fun awaitSettled() {
        val left = upAt + HOTSPOT_SETTLE_MS - SystemClock.elapsedRealtime()
        if (left <= 0) return
        Log.d(TAG, "hotspot ${credentials.ssid}: settling $left ms before sharing credentials")
        delay(left.milliseconds)
    }

    companion object {
        /**
         * A Wi-Fi Direct group first: its WPA2-only security is ours to choose (older iPads do not join the WPA2/WPA3
         * transition networks of the local-only hotspot), and it mostly runs next to the normal Wi-Fi. Needs
         * NEARBY_WIFI_DEVICES (13+) or fine location with location services on.
         */
        @SuppressLint("MissingPermission")
        suspend fun start(context: Context, direct: Boolean, localOnlyFallback: Boolean = true, peer: Caps? = null): Hotspot {
            val wifi = context.applicationContext.getSystemService(WifiManager::class.java) ?: throw IOException(Texts.get(R.string.error_no_wifi))
            val before = Net.localAddresses().toSet()
            // Other Android peers use the local-only hotspot: some phones fail as P2P clients with FORMATION_FAILED. Some
            // ROMs never serve DHCP on a group's interface (learned below): skip the group there.
            val quirks = context.getSharedPreferences(QUIRKS, Context.MODE_PRIVATE)
            val groupUnserved = System.currentTimeMillis() - quirks.getLong(GROUP_WITHOUT_ADDRESS, 0) in 0..GROUP_QUIRK_MS
            var group = if (direct && !(groupUnserved && localOnlyFallback)) {
                runCatching { withTimeout(GROUP_START_MS.milliseconds) { startDirectGroup(context, peer) } }
                    .onFailure { if (!localOnlyFallback) throw IOException(Texts.get(R.string.error_group_not_starting), it) }
                    .onFailure { Log.w(TAG, "Wi-Fi Direct group not available, using the local-only hotspot", it) }
                    .getOrNull()
            } else null
            try {
                if (group != null && group.awaitOwnerAddress(GROUP_ADDRESS_MS) == null) {
                    // Without Android's tethering service peers associate but get no address (seen on a LineageOS build
                    // that only tethers "p2p0", while groups run on "p2p-p2p0-0"). Remember it and use the hotspot.
                    Log.w(TAG, "Wi-Fi Direct group got no address: no DHCP for clients, using the local-only hotspot")
                    quirks.edit { putLong(GROUP_WITHOUT_ADDRESS, System.currentTimeMillis()) }
                    runCatching { group.close() }
                    group = null
                    if (!localOnlyFallback) throw IOException(Texts.get(R.string.error_direct_unsupported))
                }
                if (group != null) {
                    val address = group.ownerAddress().orEmpty()
                    val linkLocal = group.linkLocal()
                    val credentials = group.credentials.copy(linkLocal = linkLocal)
                    Log.d(TAG, "Wi-Fi Direct group ${credentials.ssid} serves $address and $linkLocal")
                    return Hotspot(group::close, credentials, (listOf(address) + Net.localAddresses()).distinct(), SystemClock.elapsedRealtime(), isDirect = true)
                }
            } catch (e: Throwable) {
                // Cancelled while waiting for the address: nobody else knows of the group yet.
                runCatching { group?.close() }; throw e
            }
            val (credentials, closer) = startDefaultRetrying(context, wifi, afterGroup = direct).let { reservation ->
                val creds = credentialsOf(reservation) ?: run { reservation.close(); throw IOException(Texts.get(R.string.error_hotspot_unreadable)) }
                Log.d(TAG, "local-only hotspot: securityType=${if (Build.VERSION.SDK_INT >= 30) reservation.softApConfiguration.securityType else -1}")
                creds to { reservation.close() }
            }
            try {
                // The interface gets its address a moment after start.
                val fresh = awaitAddress(before, 5_000) { true }
                val addresses = (fresh + Net.localAddresses()).distinct()
                Log.d(TAG, "hotspot started: ssid=${credentials.ssid} new=$fresh all=$addresses")
                return Hotspot(closer, credentials, addresses, SystemClock.elapsedRealtime(), isDirect = false)
            } catch (e: Throwable) {
                runCatching { closer() }; throw e
            }
        }

        /**
         * Right after a Wi-Fi Direct group was removed the radio can still be busy and the start fails (Xperia Z3
         * Compact: ERROR_GENERIC).
         */
        private suspend fun startDefaultRetrying(context: Context, wifi: WifiManager, afterGroup: Boolean): WifiManager.LocalOnlyHotspotReservation {
            if (!afterGroup) return startDefault(context, wifi)
            repeat(3) { attempt ->
                try {
                    return startDefault(context, wifi)
                } catch (e: IOException) {
                    Log.w(TAG, "local-only hotspot after a group, attempt ${attempt + 1} failed: ${e.message}")
                    delay(1_500.milliseconds)
                }
            }
            return startDefault(context, wifi)
        }

        private suspend fun awaitAddress(before: Set<String>, timeoutMs: Long, wanted: (String) -> Boolean): List<String> {
            val until = SystemClock.elapsedRealtime() + timeoutMs
            while (true) {
                val fresh = Net.localAddresses().filter { it !in before && wanted(it) }
                if (fresh.isNotEmpty() || SystemClock.elapsedRealtime() >= until) return fresh
                delay(100.milliseconds)
            }
        }

        /**
         * Best first. On its own Android puts the group on the channel of the host's Wi-Fi, which may be slow 2.4 GHz.
         * Where a country does not allow a channel, the start fails at once.
         */
        private fun groupChannels(context: Context, peer: Caps?): List<WifiP2pConfig.Builder.() -> Unit> {
            fun band(band: Int): WifiP2pConfig.Builder.() -> Unit = { setGroupOperatingBand(band) }
            fun channel(mhz: Int): WifiP2pConfig.Builder.() -> Unit = { setGroupOperatingFrequency(mhz) }
            val auto = band(WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
            when (val forced = Diagnostics.p2pBand(context)) {
                0 -> Unit
                1 -> return listOf(band(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ))
                2 -> return listOf(band(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ))
                else -> return listOf(channel(forced))
            }
            val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
            if (peer?.band5 == false) return listOf(band(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ), auto)
            if (wifi?.is5GHzBandSupported == false) return listOf(auto)
            return listOf(
                channel(RoutePlanner.groupChannel(Capabilities(context).channel, peer?.channel ?: 0)),
                band(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ),
                auto,
            )
        }

        @SuppressLint("MissingPermission")
        private suspend fun startDirectGroup(context: Context, peer: Caps?): DirectGroup {
            val p2p = context.getSystemService(WifiP2pManager::class.java) ?: throw IOException(Texts.get(R.string.error_no_direct))
            val channel = p2p.initialize(context, Looper.getMainLooper(), null) ?: throw IOException(Texts.get(R.string.error_direct_unavailable))
            try {
                leaveGroup(p2p, channel) // one left over from an earlier session would block ours
                val alphabet = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
                val tag = Ids.token().take(2).map { alphabet[it.code % alphabet.length] }.joinToString("")
                val name = "DIRECT-$tag-BeamOver"
                val passphrase = Ids.token().take(16)
                var failure: IOException? = null
                for (choose in groupChannels(context, peer)) {
                    try {
                        val config = WifiP2pConfig.Builder().setNetworkName(name).setPassphrase(passphrase).apply(choose).build()
                        Log.d(TAG, "starting Wi-Fi Direct group $name")
                        whileBusy { p2pCall("create") { p2p.createGroup(channel, config, it) } }
                        // Right after createGroup, some devices (Xperia, Android 11) still report the previous group:
                        // only our name counts.
                        val group = withTimeoutOrNull(GROUP_UP_MS.milliseconds) {
                            var info = p2p.group(channel)
                            while (info?.isGroupOwner != true || info.networkName != name || info.`interface` == null) {
                                delay(100.milliseconds)
                                info = p2p.group(channel)
                            }
                            info
                        } ?: throw IOException(Texts.get(R.string.error_group_not_starting))
                        val frequency = group.frequency.takeIf { it > 0 }
                        Log.d(TAG, "Wi-Fi Direct group up: ${group.networkName} on ${group.`interface`} freq=$frequency")
                        return DirectGroup(WifiCredentials(name, passphrase, null, frequency), group.`interface`) {
                            p2p.removeGroup(channel, null)
                            channel.close()
                        }
                    } catch (e: IOException) {
                        Log.w(TAG, "Wi-Fi Direct group: this band or channel did not work, next", e)
                        failure = e
                        leaveGroup(p2p, channel)
                    }
                }
                throw failure ?: IOException(Texts.get(R.string.error_group_not_starting))
            } catch (e: Throwable) {
                runCatching { p2p.removeGroup(channel, null) }
                runCatching { channel.close() }
                throw e
            }
        }

        @SuppressLint("MissingPermission")
        private suspend fun startDefault(context: Context, wifi: WifiManager): WifiManager.LocalOnlyHotspotReservation =
            // Some systems never call back, and a send would wait for good. A start that comes later is closed.
            withTimeoutOrNull(LOCAL_ONLY_START_MS.milliseconds) { requestDefault(context, wifi) }
                ?: throw IOException(locationHint(context) ?: hotspotError(0))

        @SuppressLint("MissingPermission")
        private suspend fun requestDefault(context: Context, wifi: WifiManager): WifiManager.LocalOnlyHotspotReservation =
            suspendCancellableCoroutine { cont ->
                val callback = object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                        if (cont.isActive) cont.resume(reservation) { _, r, _ -> r.close() } else reservation.close()
                    }
                    override fun onStopped() {
                        // Before it was up: another app took the radio.
                        if (cont.isActive) cont.resumeWithException(IOException(hotspotError(0)))
                    }
                    override fun onFailed(reason: Int) {
                        Log.w(TAG, "hotspot failed: $reason")
                        if (cont.isActive) cont.resumeWithException(IOException(locationHint(context) ?: hotspotError(reason)))
                    }
                }
                try {
                    wifi.startLocalOnlyHotspot(callback, Handler(Looper.getMainLooper()))
                } catch (e: Exception) {
                    cont.resumeWithException(IOException(locationHint(context) ?: Texts.get(R.string.error_hotspot_not_allowed, e.message.orEmpty()), e))
                }
            }

        private fun credentialsOf(reservation: WifiManager.LocalOnlyHotspotReservation): WifiCredentials? {
            if (Build.VERSION.SDK_INT >= 30) {
                val config = reservation.softApConfiguration
                val ssid = if (Build.VERSION.SDK_INT >= 33) config.wifiSsid?.toString() else @Suppress("DEPRECATION") config.ssid
                val pass = config.passphrase ?: return null
                val security = when (config.securityType) {
                    SoftApConfiguration.SECURITY_TYPE_WPA3_SAE -> "wpa3"
                    else -> null
                }
                return WifiCredentials(ssid?.trim('"') ?: return null, pass, security)
            }
            @Suppress("DEPRECATION")
            val config = reservation.wifiConfiguration ?: return null
            @Suppress("DEPRECATION")
            return WifiCredentials(config.SSID?.trim('"') ?: return null, config.preSharedKey?.trim('"') ?: return null)
        }

        private fun locationHint(context: Context) =
            if (Build.VERSION.SDK_INT <= 32 && !Net.isLocationEnabled(context)) Texts.get(R.string.error_hotspot_needs_location) else null

        private fun hotspotError(reason: Int) = when (reason) {
            WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE -> Texts.get(R.string.error_hotspot_incompatible)
            WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED -> Texts.get(R.string.error_hotspot_disallowed)
            WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL -> Texts.get(R.string.error_hotspot_no_channel)
            else -> Texts.get(R.string.error_hotspot_failed, reason)
        }
    }
}
