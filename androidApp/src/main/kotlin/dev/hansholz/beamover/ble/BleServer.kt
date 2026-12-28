package dev.hansholz.beamover.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.SystemClock
import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.core.BeamOverProtocol
import dev.hansholz.beamover.core.PeerInfo
import dev.hansholz.beamover.net.control.Channels
import dev.hansholz.beamover.net.control.InboundLink
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope

private const val TAG = "BeamOverBle"
/** Android confirms a new GATT service within milliseconds; after this it is taken for failed. */
private const val SERVICE_ADD_MS = 5_000L
private const val ZOMBIE_LINK_MS = 10_000L
/** From the first sign of life to the first frame of a handshake, which has a deadline of its own. */
private const val PENDING_LINK_MS = 15_000L
/** An open incoming link from the same device gets this long before we read INFO anyway. */
private const val LINK_WAIT_MS = 60_000L
/** It may connect again at once (back-to-back sends). */
private const val LINK_QUIET_MS = 3_000L

/** The GATT service others read and write, and their connections to it. Opened and closed under [lock]. */
@SuppressLint("MissingPermission")
internal class BleServer(
    private val context: Context,
    private val manager: BluetoothManager?,
    private val lock: Any,
    private val scope: CoroutineScope,
    private val info: () -> PeerInfo,
    internal val channels: Channels,
    private val onReady: () -> Unit,
    /** The service was not registered: nobody can reach us through this server. */
    private val onRefused: (why: String) -> Unit,
    /** The device behind the address proved who it is. */
    internal val onEstablished: (address: String, peer: PeerInfo) -> Unit,
    internal val onMessage: (InboundLink, BeamOverMessage) -> Unit,
    /** Has [prune] called again. */
    private val wake: () -> Unit,
) {
    @Volatile internal var gatt: BluetoothGattServer? = null
        private set
    @Volatile internal var outbox: BluetoothGattCharacteristic? = null
        private set
    /** Android has confirmed the service. */
    var ready = false
        private set
    private var readyBy = 0L
    private val links = ConcurrentHashMap<String, PeripheralLink>()
    private val linkClosedAt = ConcurrentHashMap<String, Long>()

    val isOpen: Boolean get() = gatt != null
    val hasLinks: Boolean get() = links.isNotEmpty()

    fun open() {
        val server = manager?.openGattServer(context, callback) ?: error("no GATT server")
        val service = BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(BluetoothGattCharacteristic(INFO, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ))
        service.addCharacteristic(
            BluetoothGattCharacteristic(
                INBOX,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE,
            ),
        )
        val out = BluetoothGattCharacteristic(OUTBOX, BluetoothGattCharacteristic.PROPERTY_NOTIFY, BluetoothGattCharacteristic.PERMISSION_READ)
        out.addDescriptor(BluetoothGattDescriptor(CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        service.addCharacteristic(out)
        try {
            if (!server.addService(service)) error("service refused")
        } catch (e: Exception) {
            runCatching { server.close() }
            throw e
        }
        // The caller holds the lock, so onServiceAdded comes after this.
        gatt = server
        outbox = out
        ready = false
        readyBy = SystemClock.elapsedRealtime() + SERVICE_ADD_MS
    }

    fun close() {
        runCatching { gatt?.close() }
        gatt = null; outbox = null; ready = false
        links.values.toList().also { links.clear() }.forEach { it.closed() }
    }

    fun isOverdue(now: Long): Boolean = isOpen && !ready && now >= readyBy

    fun prune(now: Long) {
        linkClosedAt.entries.removeIf { now - it.value > LINK_QUIET_MS }
        // A killed link whose disconnect never arrives must not swallow that connection forever.
        links.entries.removeIf { it.value.isClosed && now - it.value.closedAt > ZOMBIE_LINK_MS }
        // A stranger who says nothing must not take one of the few connections Android allows.
        links.values.filter { it.isPending(now, PENDING_LINK_MS) }.forEach(::kill)
    }

    /**
     * A lookup in the middle of a peer's send costs it seconds (GATT 133 on both sides) and can drop the link. Never
     * blocks our own lookup forever.
     */
    fun isLinked(address: String, now: Long): Boolean {
        val link = links[address]
        if (link == null || link.isClosed) return now - (linkClosedAt[address] ?: link?.closedAt ?: 0L) < LINK_QUIET_MS
        return now - link.createdAt < LINK_WAIT_MS
    }

    private fun link(device: BluetoothDevice) = links.getOrPut(device.address) { PeripheralLink(device, this, scope).also { wake() } }

    private fun dropLink(device: BluetoothDevice) {
        val link = links.remove(device.address) ?: return
        linkClosedAt[device.address] = SystemClock.elapsedRealtime()
        link.closed()
    }

    /**
     * The closed link stays in [links] until the disconnect callback, so late callbacks cannot create a fresh,
     * unsubscribed link for the same connection.
     */
    internal fun kill(link: PeripheralLink) {
        val server = gatt
        // cancelConnection only affects connections the server itself "connected"; register it first.
        runCatching { server?.connect(link.device, false) }
        runCatching { server?.cancelConnection(link.device) }
        link.closed()
        wake() // it clears the link away if no disconnect follows
    }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService): Unit = synchronized(lock) {
            if (gatt == null || ready) return
            if (status != BluetoothGatt.GATT_SUCCESS) return onRefused("status $status")
            ready = true
            onReady()
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) dropLink(device)
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) { link(device).mtu = mtu }

        override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic) {
            val server = gatt ?: return
            if (characteristic.uuid != INFO) {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, offset, null); return
            }
            val link = link(device)
            // Long reads come in several requests; serve all of them from one snapshot.
            if (offset == 0 || link.infoSnapshot == null) link.infoSnapshot = BeamOverProtocol.encodeInfo(info().publicInfo()).encodeToByteArray()
            val value = link.infoSnapshot!!
            if (offset > value.size) {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null); return
            }
            server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value.copyOfRange(offset, value.size))
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            val link = link(device)
            // A killed link waits for its disconnect; ignore anything the central still writes.
            val ok = characteristic.uuid == INBOX && value != null && !preparedWrite && !link.isClosed
            if (responseNeeded) gatt?.sendResponse(device, requestId, if (ok) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_WRITE_NOT_PERMITTED, offset, null)
            if (!ok) return
            link.received(value)
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            val enable = value?.firstOrNull()?.toInt() == 1
            if (descriptor.uuid == CCCD && enable) link(device).subscribed = true
            if (responseNeeded) gatt?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
            if (descriptor.uuid == CCCD && !enable && links[device.address]?.subscribed == true) dropLink(device)
        }

        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor) {
            val value = if (link(device).subscribed) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            gatt?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            links[device.address]?.pending?.complete(status)
        }
    }
}
