package dev.hansholz.beamover.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothStatusCodes
import android.os.Build
import android.os.SystemClock
import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.core.FrameAssembler
import dev.hansholz.beamover.core.Frames
import dev.hansholz.beamover.crypto.SecureChannel
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The connection of a device to our GATT service. Its apps share it: whichever starts a handshake last has the
 * [channel].
 */
@SuppressLint("MissingPermission")
internal class PeripheralLink(val device: BluetoothDevice, private val server: BleServer, private val scope: CoroutineScope) {
    @Volatile var mtu = 23
    @Volatile var subscribed = false
        set(value) { field = value; addressed() }
    @Volatile var pending: CompletableDeferred<Int>? = null
    @Volatile var isClosed = false; private set
    @Volatile var closedAt = 0L
    val createdAt = SystemClock.elapsedRealtime()
    /** When it subscribed or wrote for the first time. An INFO read, or our own connection to the device, is neither. */
    @Volatile private var addressedAt = 0L
    var infoSnapshot: ByteArray? = null
    private val assembler = FrameAssembler()
    @Volatile private var channel: BleInboundLink? = null
    private val writes = Mutex()

    private fun addressed() { if (addressedAt == 0L) addressedAt = SystemClock.elapsedRealtime() }

    /** It wants something of us, but has not begun a handshake for [millis]. */
    fun isPending(now: Long, millis: Long): Boolean = !isClosed && channel == null && addressedAt != 0L && now - addressedAt > millis

    /** Called for one chunk after the other, on a binder thread. */
    fun received(chunk: ByteArray): Unit = synchronized(this) {
        addressed()
        val frame = assembler.feed(chunk, channel?.maxFrame ?: SecureChannel.MAX_HANDSHAKE_FRAME)
        if (assembler.refused) return server.kill(this)
        if (frame == null) return
        if (SecureChannel.startsHandshake(frame)) {
            channel?.replaced()
            channel = BleInboundLink(this, server, scope).also { it.begin(frame) }
        } else {
            channel?.received(frame) ?: server.kill(this)
        }
    }

    /** [ended] failed. Harmless for the connection if another one has taken over since. */
    fun drop(ended: BleInboundLink) {
        if (synchronized(this) { channel === ended && !isClosed }) server.kill(this)
    }

    fun closed() {
        val first = synchronized(this) { !isClosed.also { isClosed = true } }
        if (first) {
            closedAt = SystemClock.elapsedRealtime()
            synchronized(this) { channel }?.replaced()
        }
        pending?.complete(-1)
    }

    /** [frame] is made when nothing else is on its way any more, so that frames go out in the order they were sealed. */
    suspend fun send(frame: () -> ByteArray) = writes.withLock {
        withTimeoutOrNull(5_000.milliseconds) {
            while (!subscribed) { if (isClosed) throw IOException(Texts.get(R.string.error_disconnected)); delay(25.milliseconds) }
        } ?: throw CodedException(FailureCode.TIMED_OUT)
        val gatt = server.gatt ?: throw IOException(Texts.get(R.string.error_bluetooth_off))
        val characteristic = server.outbox ?: throw IOException(Texts.get(R.string.error_bluetooth_off))
        // A sealed frame that stops halfway breaks the channel: drop the link. A late confirmation of the last chunk
        // only fails the send.
        var unfinished = false
        try {
            val chunks = Frames.chunk(frame().also { unfinished = true }, (mtu - 3).coerceAtLeast(20))
            chunks.forEachIndexed { index, chunk ->
                sendChunk(gatt, characteristic, chunk) { if (index == chunks.lastIndex) unfinished = false }
            }
        } catch (e: Throwable) {
            if (unfinished) server.kill(this)
            throw e
        }
    }

    private suspend fun sendChunk(gatt: BluetoothGattServer, characteristic: BluetoothGattCharacteristic, chunk: ByteArray, onAccepted: () -> Unit) {
        var attempt = 0
        while (true) {
            if (isClosed) throw IOException(Texts.get(R.string.error_disconnected))
            val sent = CompletableDeferred<Int>().also { pending = it }
            // closed() may have run before pending was published; volatile order makes one side see it.
            if (isClosed) throw IOException(Texts.get(R.string.error_disconnected))
            val accepted = if (Build.VERSION.SDK_INT >= 33) {
                gatt.notifyCharacteristicChanged(device, characteristic, false, chunk) == BluetoothStatusCodes.SUCCESS
            } else {
                // One characteristic is shared by all links: set + notify must be atomic.
                synchronized(characteristic) {
                    @Suppress("DEPRECATION")
                    characteristic.value = chunk
                    @Suppress("DEPRECATION")
                    gatt.notifyCharacteristicChanged(device, characteristic, false)
                }
            }
            if (accepted) {
                onAccepted()
                val status = withTimeoutOrNull(4_000.milliseconds) { sent.await() } ?: throw CodedException(FailureCode.TIMED_OUT)
                if (status == -1) throw IOException(Texts.get(R.string.error_disconnected))
                return
            }
            if (++attempt > 50) throw IOException(Texts.get(R.string.error_send_failed))
            delay(10.milliseconds)
        }
    }
}
