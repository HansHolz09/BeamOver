package dev.hansholz.beamover.transfer

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The CPU lock ends by itself, should BeamOver ever fail to release it; [withTransferLocks] renews it. */
private const val WAKE_MS = 10 * 60_000L

/**
 * The low-latency Wi-Fi lock only works with the screen on and BeamOver in front. Up to Android 13 the high-performance
 * one also works with the screen off; from Android 14 on it is only another name for the first.
 */
internal suspend fun <T> withTransferLocks(context: Context, block: suspend () -> T): T {
    val power = context.getSystemService(PowerManager::class.java)
    val wifi = context.getSystemService(WifiManager::class.java)
    val wake = power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "beamover:transfer")?.apply { setReferenceCounted(false) }
    @Suppress("DEPRECATION")
    val modes = listOfNotNull(
        WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
        WifiManager.WIFI_MODE_FULL_HIGH_PERF.takeIf { Build.VERSION.SDK_INT < 34 },
    )
    val wifiLocks = modes.mapNotNull { mode ->
        wifi?.createWifiLock(mode, "beamover:transfer")?.apply { setReferenceCounted(false); runCatching { acquire() } }
    }
    try {
        return coroutineScope {
            val renewing = launch(start = CoroutineStart.UNDISPATCHED) {
                while (true) {
                    wake?.acquire(WAKE_MS)
                    delay((WAKE_MS / 2).milliseconds)
                }
            }
            try { block() } finally { renewing.cancel() }
        }
    } finally {
        wifiLocks.forEach { runCatching { it.release() } }
        runCatching { wake?.release() }
    }
}
