package dev.hansholz.beamover.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.core.BeamOverProtocol
import dev.hansholz.beamover.core.BleLink
import dev.hansholz.beamover.core.FailureCode
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** One connection to the GATT service of another device, never used again. All operations are strictly sequential. */
@SuppressLint("MissingPermission")
internal class GattClient(
    private val context: Context,
    private val device: BluetoothDevice,
    /** On a binder thread, in the order of arrival. */
    private val onChunk: (ByteArray) -> Unit = {},
    private val onDropped: () -> Unit = {},
) : Closeable {
    // Read on binder threads (stale-callback guard), so volatile.
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var inbox: BluetoothGattCharacteristic? = null
    @Volatile private var mtu = 23
    @Volatile private var phy: Int? = null
    @Volatile private var infoReadMs = 0L
    private val ops = Mutex()
    @Volatile private var closed = false
    private val connected = CompletableDeferred<Unit>()
    @Volatile private var op: CompletableDeferred<Any?>? = null

    /** Valid once [readInfo] returned. */
    val quality: BleLink get() = BleLink(mtu, phy?.let { it == BluetoothDevice.PHY_LE_2M }, infoReadMs)

    /** The largest chunk one write or notification carries. */
    val chunkSize: Int get() = mtu - 3

    suspend fun connect(timeoutMs: Long) {
        @Suppress("DEPRECATION")
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw IOException(Texts.get(R.string.error_bluetooth_connect_failed))
        withTimeoutOrNull(timeoutMs.milliseconds) { connected.await() } ?: throw CodedException(FailureCode.TIMED_OUT)
    }

    /** Large packets and a short interval, as far as the peer goes along. */
    suspend fun speedUp() {
        val g = gatt()
        hurry()
        runCatching { g.setPreferredPhy(BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED) }
        runCatching { mtu = run(5_000) { g.requestMtu(BeamOverProtocol.PREFERRED_MTU) } as Int }
    }

    /** What the device says about itself in clear text: good for the device list and for nothing else. */
    suspend fun readInfo(timeoutMs: Long): ByteArray {
        val info = characteristic(INFO)
        val readAt = SystemClock.elapsedRealtime()
        val bytes = run(timeoutMs) { gatt().readCharacteristic(info) } as ByteArray
        // One request, one response: about two connection intervals (only if INFO fits into one packet).
        infoReadMs = if (bytes.size <= mtu - 1) SystemClock.elapsedRealtime() - readAt else 0
        return bytes
    }

    /** Chunks arrive and [write] works from here on. */
    suspend fun subscribe() {
        val g = gatt()
        inbox = characteristic(INBOX)
        val outbox = characteristic(OUTBOX)
        g.setCharacteristicNotification(outbox, true)
        val cccd = outbox.getDescriptor(CCCD)
        run(5_000) {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
        }
    }

    private fun gatt() = gatt ?: throw IOException(Texts.get(R.string.error_disconnected))

    private fun characteristic(uuid: UUID): BluetoothGattCharacteristic =
        gatt().getService(SERVICE)?.getCharacteristic(uuid) ?: throw IOException(Texts.get(R.string.error_beamover_not_running))

    /**
     * Android reuses a peer's cached service list while its database hash is unchanged. A Mac does not change that hash
     * when an app adds its service after Bluetooth was toggled, so the cache can lack BeamOver for good.
     */
    suspend fun discover(timeoutMs: Long) {
        val g = gatt()
        run(timeoutMs) { g.discoverServices() }
        if (g.getService(SERVICE) != null || !clearCache(g)) return
        Log.i("BeamOverBle", "${device.address}: BeamOver service missing, discovering again without the cache")
        delay(300.milliseconds)
        run(timeoutMs) { g.discoverServices() }
    }

    /** BluetoothGatt.refresh() is hidden, but the only way to drop a stale service cache. */
    @SuppressLint("DiscouragedPrivateApi") // no public API clears the cache; failure is harmless
    private fun clearCache(g: BluetoothGatt): Boolean = runCatching {
        BluetoothGatt::class.java.getMethod("refresh").invoke(g) as? Boolean == true
    }.getOrDefault(false)

    /**
     * Bluetooth and 2.4 GHz Wi-Fi share one radio on most devices; a fast-polling link starves the peer's Wi-Fi scan
     * while it joins our network.
     */
    fun relax() {
        runCatching { gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER) }
    }

    fun hurry() {
        runCatching { gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
    }

    suspend fun write(chunk: ByteArray) {
        val g = gatt()
        val characteristic = inbox ?: throw IOException(Texts.get(R.string.error_not_connected))
        var busy = 0
        while (true) {
            try {
                run(5_000) { write(g, characteristic, chunk) }
                return
            } catch (_: BusyException) {
                if (++busy > 100) throw IOException(Texts.get(R.string.error_bluetooth_busy))
                delay(5.milliseconds)
            }
        }
    }

    private fun write(g: BluetoothGatt, c: BluetoothGattCharacteristic, chunk: ByteArray): Boolean {
        val type = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        return if (Build.VERSION.SDK_INT >= 33) {
            when (g.writeCharacteristic(c, chunk, type)) {
                BluetoothStatusCodes.SUCCESS -> true
                BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY -> throw BusyException()
                else -> false
            }
        } else {
            @Suppress("DEPRECATION")
            c.writeType = type
            @Suppress("DEPRECATION")
            c.value = chunk
            @Suppress("DEPRECATION")
            if (g.writeCharacteristic(c)) true else throw BusyException()
        }
    }

    private suspend fun run(timeoutMs: Long, start: () -> Boolean): Any? = ops.withLock {
        if (closed) throw IOException(Texts.get(R.string.error_disconnected))
        val deferred = CompletableDeferred<Any?>()
        op = deferred
        val started = try { start() } catch (e: Throwable) { op = null; throw e }
        if (!started) { op = null; throw IOException(Texts.get(R.string.error_bluetooth_operation_refused)) }
        // A callback may complete with null, so box the value; only our own timeout yields null here.
        try {
            (withTimeoutOrNull(timeoutMs.milliseconds) { Box(deferred.await()) } ?: throw CodedException(FailureCode.TIMED_OUT)).value
        } finally { op = null }
    }

    private fun finish(value: Any?) { op?.complete(value) }
    private fun fail(message: String) { op?.completeExceptionally(IOException(message)) }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (closed) { runCatching { g.close() }; return }
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                connected.complete(Unit)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connected.completeExceptionally(IOException(Texts.get(R.string.error_connection_failed_code, status)))
                fail(Texts.get(R.string.error_disconnected))
                if (g == gatt) onDropped()
                runCatching { g.close() }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) = finish(mtu)

        /** May come unasked, so it must not finish an operation. */
        override fun onPhyUpdate(g: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) phy = txPhy
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) =
            if (status == BluetoothGatt.GATT_SUCCESS) finish(Unit) else fail(Texts.get(R.string.error_services_not_found, status))

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) =
            if (status == BluetoothGatt.GATT_SUCCESS) finish(value) else fail(Texts.get(R.string.error_read_failed, status))

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT >= 33) return
            @Suppress("DEPRECATION")
            if (status == BluetoothGatt.GATT_SUCCESS) finish(c.value ?: ByteArray(0)) else fail(Texts.get(R.string.error_read_failed, status))
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) =
            if (status == BluetoothGatt.GATT_SUCCESS) finish(Unit) else fail(Texts.get(R.string.error_write_failed, status))

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) =
            if (status == BluetoothGatt.GATT_SUCCESS) finish(Unit) else fail(Texts.get(R.string.error_subscribe_failed, status))

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) = onChunk(value)

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= 33) return
            @Suppress("DEPRECATION")
            c.value?.let(onChunk)
        }
    }

    override fun close() {
        closed = true
        val g = gatt ?: return
        gatt = null
        runCatching { g.disconnect() }
        runCatching { g.close() }
    }

    private class Box(val value: Any?)

    private class BusyException : RuntimeException()
}
