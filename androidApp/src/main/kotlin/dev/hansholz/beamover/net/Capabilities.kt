package dev.hansholz.beamover.net

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.net.wifi.aware.WifiAwareManager
import android.os.Build
import android.util.Log
import androidx.core.content.edit
import dev.hansholz.beamover.core.Caps
import dev.hansholz.beamover.core.HotspotRecord
import dev.hansholz.beamover.net.wifi.group

private const val TAG = "BeamOver"

class Capabilities(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("hotspot-health", Context.MODE_PRIVATE)
    private val wifi get() = app.getSystemService(WifiManager::class.java)

    /**
     * Without a cellular radio the country code comes only from the Wi-Fi connection. Where the hotspot tears that down
     * (no STA + AP, e.g. Pixel Tablet), the AP runs in the world domain ("00") and sends no beacons, although reported as
     * enabled.
     */
    val localOnlyUsable: Boolean
        get() {
            val pm = app.packageManager
            val telephony = if (Build.VERSION.SDK_INT >= 33) pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_RADIO_ACCESS)
            else pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
            return telephony || staAp
        }

    @Suppress("DEPRECATION") // the only way without a network callback; the frequency needs no permission
    val channel: Int get() = runCatching { wifi?.connectionInfo?.frequency }.getOrNull()?.coerceAtLeast(0) ?: 0

    /** Unknown before Android 11: assume no. */
    private val staAp: Boolean get() = Build.VERSION.SDK_INT >= 30 && wifi?.isStaApConcurrencySupported == true

    val p2p: Boolean get() = app.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT) && nearbyWifiAllowed()

    /** Data paths with "any peer" publishers need Android 12. */
    val aware: Boolean
        get() = Build.VERSION.SDK_INT >= 31 &&
            app.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE) &&
            nearbyWifiAllowed() &&
            app.getSystemService(WifiAwareManager::class.java)?.isAvailable == true

    /** Wi-Fi scan results need fine location (NEARBY_WIFI_DEVICES does not cover them) and location on. */
    val canScan: Boolean
        get() = app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED &&
            Net.isLocationEnabled(app)

    val hostsDirectGroup: Boolean
        get() {
            if (!p2p) return false
            if (!localOnlyUsable) return true
            val now = System.currentTimeMillis()
            return record(direct = false).verdict(now) == false && record(direct = true).verdict(now) != false
        }

    fun current(): Caps {
        val wifi = wifi
        val direct = hostsDirectGroup
        val now = System.currentTimeMillis()
        val hosted = when {
            !nearbyWifiAllowed() -> false // may not open one at all, so peers need not count on it
            direct -> record(direct = true).verdict(now)
            localOnlyUsable -> record(direct = false).verdict(now)
            else -> false // neither a visible hotspot nor a group: nothing to offer
        }
        return Caps(
            aware = aware,
            staAp = staAp,
            band5 = wifi?.is5GHzBandSupported == true,
            hotspot = hosted,
            directHost = direct,
            p2p = p2p,
            l2cap = app.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true,
            wifiOn = wifi?.isWifiEnabled == true,
            channel = channel,
            resume = true,
        )
    }

    fun joined(direct: Boolean) = store(direct, record(direct).joined(System.currentTimeMillis()))

    fun missed(direct: Boolean) = store(direct, record(direct).missed(System.currentTimeMillis()))

    private fun record(direct: Boolean): HotspotRecord {
        val kind = kind(direct)
        return HotspotRecord(prefs.getInt("$kind.misses", 0), prefs.getLong("$kind.missAt", 0L), prefs.getLong("$kind.okAt", 0L))
    }

    private fun store(direct: Boolean, record: HotspotRecord) {
        val kind = kind(direct)
        Log.d(TAG, "hosted $kind: $record")
        prefs.edit {
            putInt("$kind.misses", record.misses)
            putLong("$kind.missAt", record.lastMissAt)
            putLong("$kind.okAt", record.lastOkAt)
        }
    }

    private fun kind(direct: Boolean) = if (direct) "group" else "lohs"

    private fun nearbyWifiAllowed(): Boolean = if (Build.VERSION.SDK_INT >= 33) {
        app.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
    } else {
        app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED && Net.isLocationEnabled(app)
    }
}
