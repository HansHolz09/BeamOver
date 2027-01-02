package dev.hansholz.beamover

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.hansholz.beamover.transfer.Phase
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Without a foreground service the cached-apps freezer stops BeamOver within seconds of leaving the screen: Bluetooth
 * requests time out and the network is blocked (`APP_BACKGROUND`).
 */
class BeamOverService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watching = false
    private var latestStart = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStart = startId
        try {
            goForeground(shown)
        } catch (e: Exception) {
            // Android does not allow the start from the background, or Bluetooth permissions are missing.
            Log.w(TAG, "foreground service refused", e)
            isRunning = false
            stopSelf(startId)
            return START_NOT_STICKY
        }
        isRunning = true
        val engine = (application as BeamOverApplication).engine
        // After a reboot or an update nobody opened BeamOver yet: be reachable without scanning.
        if (canUseBluetooth(this)) engine.ble.startReachable()
        engine.lan.setService(true)
        if (!watching) {
            watching = true
            scope.launch { stopWhenIdle(engine) }
            scope.launch { showTransfers(engine) }
        }
        return START_STICKY
    }

    /**
     * Never while a newer start is on its way: Android kills an app whose service is stopped before it answered a start
     * with startForeground.
     */
    private suspend fun stopWhenIdle(engine: BeamOverEngine) {
        fun needed() = engine.settings.backgroundReceive.value || engine.localSend.transferring.value ||
            engine.outgoing.value.values.any { !it.isFinished } || engine.incoming.value.any { !it.state.isFinished }
        combine(engine.settings.backgroundReceive, engine.outgoing, engine.incoming, engine.localSend.transferring) { _, _, _, _ -> needed() }
            .distinctUntilChanged()
            .collectLatest { needed ->
                while (!needed) {
                    delay(IDLE_MS.milliseconds)
                    // Before the last look: a LocalSend transfer that begins meanwhile then starts its own service.
                    isRunning = false
                    if (!needed() && !engine.isBusy && stopSelfResult(latestStart)) {
                        Log.d(TAG, "background service no longer needed")
                        return@collectLatest
                    }
                    isRunning = true
                    // Still busy, e.g. taking down a network: not with the progress of a transfer that is over.
                    if (!needed()) show(emptyList())
                }
            }
    }

    private var shown: List<Running> = emptyList()

    private data class Running(val sending: Boolean, val id: String, val name: String, val detail: String, val percent: Int?)

    /** At most twice a second, which Android allows. */
    private suspend fun showTransfers(engine: BeamOverEngine) {
        combine(engine.outgoing, engine.incoming, engine.localSend.outgoing, engine.localSend.incoming) { out, inc, lsOut, lsInc ->
            (out + lsOut).filterValues { !it.isFinished }.map { (key, state) ->
                Running(true, key, (engine.sendTargetName(key) ?: engine.localSend.sendTargetName(key)).orEmpty(), state.detail, state.progress?.let { (it * 100).toInt() })
            } + (inc + lsInc).filter { it.state.phase != Phase.ASK && !it.state.isFinished }.map {
                Running(false, it.sessionId, it.from, it.state.detail, it.state.progress?.let { p -> (p * 100).toInt() })
            }
        }.distinctUntilChanged().conflate().collect { running ->
            if (running.isEmpty() && !engine.settings.backgroundReceive.value) return@collect
            show(running)
            delay(500.milliseconds)
        }
    }

    private fun show(running: List<Running>) {
        if (running == shown) return
        val sameId = idFor(running) == idFor(shown)
        shown = running
        runCatching {
            if (sameId) getSystemService(NotificationManager::class.java)?.notify(idFor(running), notification(running))
            else goForeground(running)
        }.onFailure { Log.w(TAG, "notification", it) }
    }

    /**
     * Another id takes the notification before it away. Under the same id it would stay for good, with its last progress,
     * where the user turned the category of the next one off: Android then drops the update.
     */
    private fun goForeground(running: List<Running>) =
        ServiceCompat.startForeground(this, idFor(running), notification(running), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)

    private fun idFor(running: List<Running>) = if (running.isEmpty()) READY_ID else TRANSFERS_ID

    override fun onDestroy() {
        isRunning = false
        val app = application as BeamOverApplication
        app.engine.lan.setService(false)
        if (!app.onScreen.value) app.engine.ble.hide()
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(running: List<Running>): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.notification_channel_ready), NotificationManager.IMPORTANCE_MIN).apply { setShowBadge(false) },
        )
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        if (running.isEmpty()) return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle(getString(R.string.notification_ready_title))
            .setContentText(getString(R.string.notification_ready_text))
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
            .setContentIntent(open)
            .build()

        manager?.createNotificationChannel(
            NotificationChannel(TRANSFERS_CHANNEL, getString(R.string.notification_channel_transfers), NotificationManager.IMPORTANCE_LOW),
        )
        val builder = NotificationCompat.Builder(this, TRANSFERS_CHANNEL)
            .setSmallIcon(R.drawable.ic_tile)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
        val one = running.singleOrNull()
        if (one != null) {
            val title = if (one.sending) R.string.notification_sending_to else R.string.notification_receiving_from
            builder.setContentTitle(getString(title, one.name))
                .setContentText(one.detail)
                .setProgress(100, one.percent ?: 0, one.percent == null)
                .addAction(0, getString(R.string.action_cancel), Cancel.intent(this, one.sending, one.id))
        } else {
            val percents = running.map { it.percent }
            builder.setContentTitle(resources.getQuantityString(R.plurals.notification_transfers, running.size, running.size))
                .setContentText(running.joinToString(", ") { it.name })
                .setProgress(100, percents.filterNotNull().average().toInt(), null in percents)
        }
        return builder.build()
    }

    class Cancel : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getStringExtra(EXTRA_ID) ?: return
            val engine = (context.applicationContext as BeamOverApplication).engine
            if (intent.getBooleanExtra(EXTRA_SENDING, false)) {
                engine.cancel(id)
                engine.localSend.cancel(id)
            } else {
                engine.cancelIncoming(id)
                engine.localSend.cancelIncoming(id)
            }
        }

        companion object {
            private const val EXTRA_ID = "id"
            private const val EXTRA_SENDING = "sending"

            fun intent(context: Context, sending: Boolean, id: String): PendingIntent = PendingIntent.getBroadcast(
                context, id.hashCode(),
                Intent(context, Cancel::class.java).setIdentifier(id).putExtra(EXTRA_ID, id).putExtra(EXTRA_SENDING, sending),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
    }

    class Starter : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED ->
                    if (BeamOverSettings.backgroundReceiveEnabled(context)) start(context)
            }
        }
    }

    companion object {
        private const val TAG = "BeamOver"
        private const val CHANNEL = "ready"
        private const val TRANSFERS_CHANNEL = "transfers"
        private const val READY_ID = 7
        private const val TRANSFERS_ID = 10
        private const val IDLE_MS = 2_000L

        @Volatile var isRunning = false
            private set

        /** The service type connectedDevice needs the Bluetooth permissions. */
        fun canUseBluetooth(context: Context): Boolean = Build.VERSION.SDK_INT < 31 ||
            listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
                .all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

        /** Fails quietly where Android forbids the start from the background. */
        fun start(context: Context) {
            if (!canUseBluetooth(context)) return
            runCatching { ContextCompat.startForegroundService(context, Intent(context, BeamOverService::class.java)) }
                .onFailure { Log.w(TAG, "cannot start the background service", it) }
        }
    }
}
