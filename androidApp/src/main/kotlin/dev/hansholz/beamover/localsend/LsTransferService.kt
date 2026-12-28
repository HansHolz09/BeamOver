package dev.hansholz.beamover.localsend

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.hansholz.beamover.BeamOverApplication
import dev.hansholz.beamover.R
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Only started where [dev.hansholz.beamover.BeamOverService] does not keep the process going already. */
class LsTransferService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watching = false
    private var latestStart = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStart = startId
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (e: Exception) {
            // E.g. the daily dataSync budget is used up: the transfer still runs while BeamOver is visible.
            Log.w(LS_TAG, "foreground service refused", e)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!watching) {
            watching = true
            scope.launch { stopWhenIdle() }
        }
        return START_NOT_STICKY
    }

    /** Never while a newer start is on its way: Android kills an app whose service is stopped before startForeground. */
    private suspend fun stopWhenIdle() {
        (application as BeamOverApplication).engine.localSend.transferring.collectLatest { transferring ->
            while (!transferring) {
                delay(IDLE_MS.milliseconds)
                if (stopSelfResult(latestStart)) return@collectLatest
            }
        }
    }

    /** Android 15+: the dataSync budget ran out. The transfer goes on as long as BeamOver stays alive. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(LS_TAG, "foreground service timed out")
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.notification_channel_transfers), NotificationManager.IMPORTANCE_LOW))
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            android.app.PendingIntent.getActivity(this, 0, it, android.app.PendingIntent.FLAG_IMMUTABLE)
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle(getString(R.string.notification_localsend_title))
            .setContentText(getString(R.string.notification_localsend_text))
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(open)
            .build()
    }

    companion object {
        private const val CHANNEL = "transfers"
        private const val NOTIFICATION_ID = 53317
        private const val IDLE_MS = 2_000L

        /** Fails quietly where Android forbids it. */
        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, LsTransferService::class.java)) }
                .onFailure { Log.w(LS_TAG, "cannot start foreground service", it) }
        }
    }
}
