package dev.hansholz.beamover.net.wifi

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import dev.hansholz.beamover.net.Capabilities
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "BeamOver"

/**
 * Some hotspots start without error but never send a beacon (see [Capabilities.localOnlyUsable]); the system join dialog
 * then searches for half a minute.
 */
object Visibility {
    private const val SCANS = 2
    private const val TIMEOUT_MS = 10_000L

    /** Null = cannot tell: no permission, or the scans did not finish in time (throttled at 4 per 2 minutes). */
    @SuppressLint("MissingPermission")
    suspend fun check(context: Context, ssid: String): Boolean? {
        val app = context.applicationContext
        if (!Capabilities(app).canScan) return null
        val wifi = app.getSystemService(WifiManager::class.java) ?: return null
        @Suppress("DEPRECATION") // ScanResult.SSID is still filled; wifiSsid needs API 33
        fun listed() = runCatching { wifi.scanResults.any { it.SSID == ssid } }.getOrDefault(false)
        if (listed()) return true
        val fresh = Channel<Unit>(Channel.CONFLATED)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false)) fresh.trySend(Unit)
            }
        }
        val filter = IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED) else app.registerReceiver(receiver, filter)
        try {
            return withTimeoutOrNull(TIMEOUT_MS.milliseconds) {
                var misses = 0
                while (misses < SCANS) {
                    @Suppress("DEPRECATION") // still the only way for apps to ask for a scan
                    wifi.startScan()
                    fresh.receive()
                    if (listed()) return@withTimeoutOrNull true
                    misses++
                    Log.d(TAG, "visibility $ssid: not in fresh scan $misses/$SCANS")
                }
                false
            }
        } finally {
            runCatching { app.unregisterReceiver(receiver) }
        }
    }
}
