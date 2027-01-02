package dev.hansholz.beamover

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import dev.hansholz.beamover.core.Format
import dev.hansholz.beamover.files.ReceivedItem
import dev.hansholz.beamover.identity.Answer
import dev.hansholz.beamover.transfer.ASK_TIMEOUT_MS
import dev.hansholz.beamover.transfer.IncomingTransfer
import dev.hansholz.beamover.transfer.Phase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

internal class IncomingNotifications(private val app: Context, private val engine: BeamOverEngine, private val onScreen: StateFlow<Boolean>) {
    private val manager: NotificationManager? = app.getSystemService(NotificationManager::class.java)

    fun start(scope: CoroutineScope) {
        manager?.createNotificationChannel(
            NotificationChannel(CHANNEL, Texts.get(R.string.notification_channel_incoming), NotificationManager.IMPORTANCE_HIGH),
        )
        scope.launch {
            // Questions left by an earlier process: nobody waits for their answer any more.
            clear(ASK_ID)
            var shown = emptyMap<String, IncomingTransfer>()
            combine(engine.incoming, engine.localSend.incoming, onScreen) { beamOver, localSend, visible ->
                if (visible) emptyList() else (beamOver + localSend).filter { it.state.phase == Phase.ASK }
            }.distinctUntilChanged().collect { asking ->
                val now = asking.associateBy { it.sessionId }
                (shown.keys - now.keys).forEach { manager?.cancel(it, ASK_ID) }
                // Again if it asks something else: over another link the sender has another code.
                now.filter { (id, offer) -> shown[id] != offer }.forEach { (id, offer) -> post(id, ASK_ID, question(offer)) }
                shown = now
            }
        }
        scope.launch { engine.textArrived.collect { if (!onScreen.value) post(it.id, TEXT_ID, text(it)) } }
        scope.launch { onScreen.collect { if (it) clear(TEXT_ID) } }
    }

    private fun post(tag: String, id: Int, notification: Notification) {
        runCatching { manager?.notify(tag, id, notification) }.onFailure { Log.w("BeamOver", "notification", it) }
    }

    private fun clear(id: Int) {
        runCatching { manager?.activeNotifications?.filter { it.id == id }?.forEach { manager.cancel(it.tag, id) } }
    }

    private fun question(offer: IncomingTransfer): Notification {
        val count = offer.files.size
        // Without invisible characters that would disguise the file type.
        val what = offer.files.singleOrNull()?.let { Format.safeFileName(it.name, Texts.get(R.string.file_fallback_name)) }
            ?: Texts.plural(R.plurals.files_count, count, count)
        val text = Texts.get(R.string.incoming_asking, offer.from, what, Formats.bytes(app, offer.files.sumOf { it.size }))
        val check = offer.state.check
        val warning = if (check?.isNamesake == true) Texts.get(R.string.check_code_namesake) else offer.state.note
        return builder(offer.from, listOfNotNull(text, warning).joinToString("\n"))
            .setSilent(offer.isQuiet)
            // In the header, which a collapsed notification shows, too.
            .setSubText(check?.let { Texts.get(R.string.check_code, it.spaced) })
            .setTimeoutAfter(ASK_TIMEOUT_MS)
            .addAction(0, Texts.get(R.string.action_decline), Reply.intent(app, offer.sessionId, Reply.DECLINE))
            .addAction(0, Texts.get(R.string.action_accept), Reply.intent(app, offer.sessionId, Reply.ACCEPT))
            .build()
    }

    private fun text(item: ReceivedItem): Notification =
        builder(Texts.get(R.string.sheet_text_from, item.from), item.plain.orEmpty().take(MAX_TEXT)).setCategory(NotificationCompat.CATEGORY_MESSAGE).build()

    private fun builder(title: String, text: String) = NotificationCompat.Builder(app, CHANNEL)
        .setSmallIcon(R.drawable.ic_tile)
        .setContentTitle(title)
        .setContentText(text)
        .setStyle(NotificationCompat.BigTextStyle().bigText(text))
        .setPriority(NotificationCompat.PRIORITY_HIGH) // Android 10 and up go by the channel
        // Names and texts stay off a lock screen that hides sensitive content.
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setAutoCancel(true)
        .setContentIntent(app.packageManager.getLaunchIntentForPackage(app.packageName)?.let { PendingIntent.getActivity(app, 0, it, PendingIntent.FLAG_IMMUTABLE) })

    class Reply : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getStringExtra(EXTRA_ID) ?: return
            val answer = when {
                intent.action != ACCEPT -> Answer.DECLINE
                // Whoever holds the locked phone may take the files, but not make the sender a trusted one.
                context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false -> Answer.ACCEPT_ONCE
                else -> Answer.ACCEPT
            }
            context.getSystemService(NotificationManager::class.java)?.cancel(id, ASK_ID)
            // The ids never collide, and an unknown one is ignored.
            val engine = (context.applicationContext as BeamOverApplication).engine
            engine.answer(id, answer)
            engine.localSend.answer(id, answer)
        }

        companion object {
            const val ACCEPT = "accept"
            const val DECLINE = "decline"
            private const val EXTRA_ID = "id"

            /**
             * What keeps two of them apart is the action and the identifier. Extras don't count, and a sender can choose
             * session ids with the same hash code.
             */
            fun intent(context: Context, id: String, action: String): PendingIntent = PendingIntent.getBroadcast(
                context, id.hashCode(),
                Intent(context, Reply::class.java).setAction(action).setIdentifier(id).putExtra(EXTRA_ID, id),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
    }

    private companion object {
        const val CHANNEL = "incoming"
        const val ASK_ID = 8
        const val TEXT_ID = 9
        const val MAX_TEXT = 1_000
    }
}
