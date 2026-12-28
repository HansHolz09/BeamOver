package dev.hansholz.beamover.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import dev.hansholz.beamover.core.PeerInfo

private const val TAG = "BeamOverBle"
private const val RETRY_MIN_MS = 3_000L
private const val RETRY_MAX_MS = 30_000L

/** Everything but the callback runs under [lock]. */
@SuppressLint("MissingPermission")
internal class BleAdvertiser(
    private val adapter: () -> BluetoothAdapter?,
    private val lock: Any,
    private val info: () -> PeerInfo,
    /** Before the service is confirmed, a device that connects finds nothing: do not advertise yet. */
    private val serviceReady: () -> Boolean,
    /** Has [retry] called again. */
    private val wake: () -> Unit,
) {
    @Volatile var advertising = false
        private set
    /** The adapter returns null for it while turning off. */
    @Volatile private var last: BluetoothLeAdvertiser? = null
    private var withName = true
    @Volatile private var retriedLeftover = false
    @Volatile private var retryAt = 0L
    @Volatile private var retryDelay = RETRY_MIN_MS

    fun reset() {
        stop()
        retriedLeftover = false
    }

    fun stop() {
        runCatching { (adapter()?.bluetoothLeAdvertiser ?: last)?.stopAdvertising(callback) }
        advertising = false
        wake() // starts it again if the caller does not manage to
    }

    fun retry(now: Long) {
        if (!serviceReady() || advertising || now < retryAt) return
        // A failed start can stay registered (older stacks then answer ALREADY_STARTED): clear it first.
        stop()
        start()
    }

    fun start() {
        runCatching { startNow() }.onFailure { Log.w(TAG, "advertise", it) }
    }

    private fun startNow() {
        if (!serviceReady()) return // follows once it is confirmed
        val advertiser = adapter()?.bluetoothLeAdvertiser ?: return
        last = advertiser
        if (advertising) return
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(SERVICE))
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .build()
        val response = AdvertiseData.Builder().setIncludeDeviceName(false).apply {
            val me = info()
            val name = if (withName) truncateUtf8(me.name, ADVERT_NAME_BYTES) else ByteArray(0)
            // The id prefix lets scanners merge rotating addresses.
            idBytes(me.id)?.let { addManufacturerData(MANUFACTURER_ID, byteArrayOf(ADVERT_LAYOUT) + it + name) }
        }.build()
        advertiser.startAdvertising(settings, data, response, callback)
        advertising = true
    }

    private val callback = object : AdvertiseCallback() {
        override fun onStartFailure(errorCode: Int) {
            Log.w(TAG, "advertising failed: $errorCode")
            when (errorCode) {
                ADVERTISE_FAILED_DATA_TOO_LARGE if withName -> synchronized(lock) {
                    advertising = false
                    withName = false
                    start()
                }
                // A leftover registration with our callback: clear it and start once more.
                ADVERTISE_FAILED_ALREADY_STARTED if !retriedLeftover -> synchronized(lock) {
                    retriedLeftover = true
                    stop()
                    start()
                }
                // No free slot (other apps hold them) or a controller error. Without the retry a single failure leaves us
                // invisible for good.
                else -> synchronized(lock) {
                    advertising = false
                    retryAt = SystemClock.elapsedRealtime() + retryDelay
                    retryDelay = (retryDelay * 2).coerceAtMost(RETRY_MAX_MS)
                    wake()
                }
            }
        }

        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            retriedLeftover = false
            retryDelay = RETRY_MIN_MS
        }
    }
}
