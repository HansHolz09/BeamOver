package dev.hansholz.beamover.localsend

import android.content.Context
import androidx.core.content.edit

/** Only where to reach the devices is kept; none is shown before it answered again. */
internal class LsRecentPeers(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(): List<LocalSendPeer> = read().map { entry ->
        LocalSendPeer(entry.fingerprint, "", null, DeviceType.DESKTOP, entry.address, entry.port, entry.https, LocalSend.PROTOCOL_VERSION, verified = false, lastSeenMillis = 0)
    }

    fun remember(peers: List<LocalSendPeer>) {
        val stored = read()
        val (overHttps, overHttp) = peers.filter { it.fingerprint.isNotEmpty() }.partition { it.https }
        // Without HTTPS nobody proves a fingerprint: such a peer neither takes the place of one that did, nor crowds it out.
        val fresh = overHttps.filter { it.verified } + overHttp.filter { peer -> stored.none { it.https && it.fingerprint == peer.fingerprint } }
        if (fresh.isEmpty()) return
        val now = System.currentTimeMillis()
        val keep = stored.filter { known -> fresh.none { it.fingerprint == known.fingerprint } }
        val list = (fresh.map { Entry(it.fingerprint, it.address, it.port, it.https, now) } + keep).sortedByDescending { it.https }
        prefs.edit { putString(KEY, list.take(LIMIT).joinToString("\n") { "${it.fingerprint}\t${it.address}\t${it.port}\t${it.https}\t${it.seen}" }) }
    }

    fun clear() {
        prefs.edit { remove(KEY) }
    }

    private class Entry(val fingerprint: String, val address: String, val port: Int, val https: Boolean, val seen: Long)

    private fun read(): List<Entry> {
        val cutoff = System.currentTimeMillis() - LIFETIME_MS
        return prefs.getString(KEY, null).orEmpty().lineSequence().mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size != 5) return@mapNotNull null
            val port = parts[2].toIntOrNull()?.takeIf { it in 1..65535 } ?: return@mapNotNull null
            val seen = parts[4].toLongOrNull() ?: return@mapNotNull null
            Entry(parts[0], parts[1], port, parts[3] == "true", seen).takeIf { it.seen > cutoff && it.fingerprint.isNotEmpty() }
        }.toList()
    }

    private companion object {
        const val PREFS = "localsend_recent"
        const val KEY = "peers"
        const val LIMIT = 32
        const val LIFETIME_MS = 7 * 24 * 3600 * 1000L
    }
}
