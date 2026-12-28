package dev.hansholz.beamover.net.stream

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.SystemClock
import android.util.Log
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.crypto.RecordFormat
import dev.hansholz.beamover.crypto.RecordKeys
import dev.hansholz.beamover.crypto.StreamKeys
import dev.hansholz.beamover.net.blocking
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketException

private const val TAG = "BeamOver"

/** The channel is "insecure" (no Bluetooth pairing); the session's key keeps strangers out. */
@SuppressLint("MissingPermission")
object L2cap {
    private const val CHUNK = RecordFormat.BLUETOOTH_PLAIN
    private const val HANDSHAKE_MS = 5_000L

    /** Close it once [accept] returned. */
    fun listen(context: Context): BluetoothServerSocket {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) throw IOException(Texts.get(R.string.error_bluetooth_off))
        return adapter.listenUsingInsecureL2capChannel()
    }

    internal suspend fun accept(server: BluetoothServerSocket, keys: StreamKeys, timeoutMs: Long): Conduit {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        return acceptPeer(
            next = {
                val left = deadline - SystemClock.elapsedRealtime()
                if (left <= 0) throw IOException(Texts.get(R.string.error_peer_not_connected_bluetooth))
                blocking(server, left) { server.accept() }
            },
            handshake = { socket ->
                blocking(socket, HANDSHAKE_MS) { conduit(socket, StreamHandshake.accepting(keys, socket.inputStream, socket.outputStream)) }
                    .also { Log.d(TAG, "l2cap: accepted ${socket.remoteDevice.address}") }
            },
        )
    }

    internal suspend fun connect(device: BluetoothDevice, psm: Int, keys: StreamKeys, timeoutMs: Long): Conduit {
        val socket = device.createInsecureL2capChannel(psm)
        try {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            blocking(socket, timeoutMs) { socket.connect() }
            val conduit = blocking(socket, minOf(HANDSHAKE_MS, deadline - SystemClock.elapsedRealtime())) {
                conduit(socket, StreamHandshake.connecting(keys, socket.inputStream, socket.outputStream))
            }
            Log.d(TAG, "l2cap: connected to ${device.address} psm=$psm, max packet ${socket.maxTransmitPacketSize}")
            return conduit
        } catch (e: Throwable) {
            runCatching { socket.close() }
            throw e
        }
    }

    private fun conduit(socket: BluetoothSocket, keys: RecordKeys) =
        Conduit(LinkInput(socket.inputStream), LinkOutput(socket.outputStream), keys, CHUNK, RecordFormat.BLUETOOTH_PLAIN, socket)
}

/** Bluetooth sockets report a dropped link as a plain IOException; [Tcp] knows SocketException as "lost". */
private inline fun <T> lost(block: () -> T): T = try {
    block()
} catch (e: SocketException) {
    throw e
} catch (e: IOException) {
    throw SocketException(e.message).apply { initCause(e) }
}

private class LinkInput(input: InputStream) : FilterInputStream(input) {
    override fun read(): Int = lost { super.read() }
    override fun read(b: ByteArray, off: Int, len: Int): Int = lost { super.read(b, off, len) }
}

private class LinkOutput(output: OutputStream) : FilterOutputStream(output) {
    override fun write(b: Int) = lost { out.write(b) }
    // FilterOutputStream would write byte by byte.
    override fun write(b: ByteArray, off: Int, len: Int) = lost { out.write(b, off, len) }
    override fun flush() = lost { out.flush() }
}
