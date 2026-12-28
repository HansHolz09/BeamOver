package dev.hansholz.beamover.net.wifi

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.NetworkInfo
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.util.Log
import androidx.core.content.ContextCompat
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import java.io.Closeable
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "BeamOver"

/** Android tells the outcome of a Wi-Fi Direct connect by broadcast only. */
internal class P2pStates(private val context: Context) : Closeable {
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private var connecting = false
    @Volatile var failed = false
        private set

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            @Suppress("DEPRECATION") // still what the framework sends, and the only place that names a failure
            val state = (intent.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO) as? NetworkInfo)?.detailedState
            Log.d(TAG, "Wi-Fi Direct state: $state")
            @Suppress("DEPRECATION")
            when (state) {
                NetworkInfo.DetailedState.CONNECTING -> connecting = true
                NetworkInfo.DetailedState.FAILED, NetworkInfo.DetailedState.DISCONNECTED -> if (connecting) failed = true
                else -> Unit
            }
            changes.trySend(Unit)
        }
    }

    init {
        ContextCompat.registerReceiver(context, receiver, IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun clear() { connecting = false; failed = false; changes.tryReceive() }
    suspend fun awaitChange(maxMs: Long) { withTimeoutOrNull(maxMs.milliseconds) { changes.receive() } }
    override fun close() { runCatching { context.unregisterReceiver(receiver) } }
}

@SuppressLint("MissingPermission")
internal suspend fun WifiP2pManager.group(channel: WifiP2pManager.Channel): WifiP2pGroup? =
    suspendCancellableCoroutine { cont -> requestGroupInfo(channel) { if (cont.isActive) cont.resume(it) } }

/** The next group would fail or be mixed up with one that is still there. */
internal suspend fun leaveGroup(p2p: WifiP2pManager, channel: WifiP2pManager.Channel) {
    val old = p2p.group(channel) ?: return
    Log.d(TAG, "Wi-Fi Direct: ending the group ${old.networkName} first")
    runCatching { p2pCall("remove") { p2p.removeGroup(channel, it) } }
    withTimeoutOrNull(3_000.milliseconds) { while (p2p.group(channel) != null) delay(100.milliseconds) }
}

/** The framework is busy with an earlier group, or a discovery. */
internal suspend fun whileBusy(call: suspend () -> Unit) {
    for (wait in listOf(300L, 700L, 1_500L)) {
        try { return call() } catch (e: DirectException) { if (e.reason != WifiP2pManager.BUSY) throw e }
        delay(wait.milliseconds)
    }
    call()
}

internal class DirectException(val reason: Int) : IOException(Texts.get(R.string.error_direct_failed, reason))

internal suspend fun p2pCall(what: String, block: (WifiP2pManager.ActionListener) -> Unit) = suspendCancellableCoroutine { cont ->
    block(object : WifiP2pManager.ActionListener {
        override fun onSuccess() { if (cont.isActive) cont.resume(Unit) }
        override fun onFailure(reason: Int) {
            Log.w(TAG, "Wi-Fi Direct $what failed: $reason")
            if (cont.isActive) cont.resumeWithException(DirectException(reason))
        }
    })
}
