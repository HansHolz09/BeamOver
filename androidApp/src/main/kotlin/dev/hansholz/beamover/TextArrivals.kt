package dev.hansholz.beamover

import android.util.Log
import dev.hansholz.beamover.core.TextAlerts
import dev.hansholz.beamover.files.History
import dev.hansholz.beamover.files.ReceivedItem
import dev.hansholz.beamover.net.monotonicMillis
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/** Where received texts of BeamOver and LocalSend alike end up: one [TextAlerts] limits both together. */
internal class TextArrivals(private val history: History, private val clock: () -> Long = ::monotonicMillis) {
    private val alerts = TextAlerts()
    private val _announced = MutableSharedFlow<ReceivedItem>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val announced: SharedFlow<ReceivedItem> = _announced

    /** Never waits. False if strangers have called often enough: the text is in the history only. */
    fun arrived(item: ReceivedItem): Boolean {
        val heard = synchronized(alerts) { alerts.admits(clock(), item.stranger) }
        history.add(item, copy = heard)
        if (!heard) {
            Log.i("BeamOver", "too many texts of strangers: ${item.id} only goes to the history")
            return false
        }
        return _announced.tryEmit(item)
    }
}
