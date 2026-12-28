package dev.hansholz.beamover.net

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import dev.hansholz.beamover.core.PeerRoutes

private const val TAG = "BeamOver"

class RouteStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("route-memory", Context.MODE_PRIVATE)

    init {
        // Peers not met for months: their figures have faded to the defaults anyway.
        val now = System.currentTimeMillis()
        val stale = prefs.all.filterValues { PeerRoutes.decode(it as? String).isStale(now) }.keys
        if (stale.isNotEmpty()) prefs.edit { stale.forEach(::remove) }
    }

    operator fun get(peerId: String): PeerRoutes = PeerRoutes.decode(prefs.getString(peerId, null))

    /** Peers without an id are not remembered. */
    fun update(peerId: String, change: (PeerRoutes, Long) -> PeerRoutes): Unit = synchronized(this) {
        if (peerId.isEmpty()) return
        val routes = change(this[peerId], System.currentTimeMillis())
        Log.d(TAG, "routes $peerId: ${routes.encode()}")
        prefs.edit { putString(peerId, routes.encode()) }
    }
}
