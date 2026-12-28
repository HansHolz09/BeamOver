package dev.hansholz.beamover.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log

private const val TAG = "BeamOverBle"
private const val SCAN_WINDOW_MS = 30_000L
private const val MAX_SCAN_STARTS = 4
/** Before Android downgrades a long scan to opportunistic (30 min). */
private const val SCAN_REFRESH_MS = 25 * 60_000L

/** Everything but the callback runs under [lock]. */
@SuppressLint("MissingPermission")
internal class BleScanner(
    private val adapter: () -> BluetoothAdapter?,
    private val lock: Any,
    private val onResult: (ScanResult) -> Unit,
) {
    @Volatile var scanning = false
        private set
    @Volatile private var holds = 0
    val held: Boolean get() = holds > 0
    private val starts = ArrayDeque<Long>()
    @Volatile private var startedAt = 0L
    /** The adapter returns null for it while turning off. */
    @Volatile private var last: BluetoothLeScanner? = null

    fun hold() { holds++; stop() }

    fun release() { holds = (holds - 1).coerceAtLeast(0) }

    /** Always attempted: the flag can drift from the stack, and stopScan is idempotent. */
    fun stop() {
        runCatching { (adapter()?.bluetoothLeScanner ?: last)?.stopScan(callback) }
        scanning = false
    }

    fun start() {
        runCatching { startNow() }.onFailure { Log.w(TAG, "scan", it) }
    }

    fun refresh(now: Long) {
        if (held) return
        if (scanning && now - startedAt > SCAN_REFRESH_MS) stop()
        if (!scanning) start()
    }

    private fun startNow() {
        if (held) return
        val scanner = adapter()?.bluetoothLeScanner ?: return
        last = scanner
        if (scanning) return
        // Android silently throttles apps that start 5+ scans in 30 s; skip and let the prune loop retry.
        val now = SystemClock.elapsedRealtime()
        while (starts.isNotEmpty() && now - starts.first() > SCAN_WINDOW_MS) starts.removeFirst()
        if (starts.size >= MAX_SCAN_STARTS) return
        val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build())
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .setReportDelay(0)
            .build()
        scanner.startScan(filters, settings, callback)
        starts.addLast(now)
        startedAt = now
        scanning = true
    }

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = onResult(result)
        override fun onBatchScanResults(results: MutableList<ScanResult>) = results.forEach(onResult)
        override fun onScanFailed(errorCode: Int) {
            Log.w(TAG, "scan failed: $errorCode")
            // Leftover registration with our callback: unregister it so the retry succeeds.
            if (errorCode == SCAN_FAILED_ALREADY_STARTED) synchronized(lock) { stop() } else scanning = false
        }
    }
}
