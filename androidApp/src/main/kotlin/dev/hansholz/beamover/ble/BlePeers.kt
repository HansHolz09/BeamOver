package dev.hansholz.beamover.ble

import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.SystemClock
import android.util.Log
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.core.BeamOverProtocol
import dev.hansholz.beamover.core.DeviceKind
import dev.hansholz.beamover.core.Ipv4
import dev.hansholz.beamover.core.PeerInfo
import dev.hansholz.beamover.core.Platform
import dev.hansholz.beamover.core.PublicInfo
import dev.hansholz.beamover.net.control.WrongPlaces
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "BeamOverBle"
private const val PEER_TIMEOUT_MS = 9_000L
/** The scan response with BeamOver's manufacturer data may still follow the first advert. */
private const val RESOLVE_SETTLE_MS = 400L
private const val RESOLVE_TIMEOUT_MS = 9_000L
private val RESOLVE_BACKOFF_MS = longArrayOf(2_000L, 5_000L, 10_000L, 15_000L)
private const val CACHE_LIMIT = 256

/** BeamOver advert fields stay once seen: not every scan result has the scan response. */
internal data class Sighting(
    val address: String,
    val device: BluetoothDevice,
    val lastSeen: Long,
    val firstSeen: Long,
    val advertName: String?,
    val idPrefix: String?,
)

/** Which device is behind the addresses the scan sees, and what it is called. */
internal class BlePeers(
    private val context: Context,
    private val isSendingTo: (String) -> Boolean,
    /** Whether the device is connected to us, or was a moment ago. */
    private val isLinked: (address: String, now: Long) -> Boolean,
) {
    private val _peers = MutableStateFlow<List<NearbyPeer>>(emptyList())
    val peers: StateFlow<List<NearbyPeer>> = _peers
    /** Several addresses can belong to one device (rotation). */
    private val seen = ConcurrentHashMap<String, Sighting>()
    private val publishLock = Any()
    private val newSighting = Channel<Unit>(Channel.CONFLATED)

    /** Survives the peer timing out. */
    private val resolved = ConcurrentHashMap<String, Resolved>()
    private class Resolved(val info: PublicInfo, val addresses: List<String>)
    /** So a rotated address with a known id shows at once. */
    private val names = ConcurrentHashMap<String, Known>()
    private data class Known(val name: String, val platform: Platform, val kind: DeviceKind? = null)
    private val retries = ConcurrentHashMap<String, Retry>()
    private class Retry(var fails: Int = 0, var nextAt: Long = 0L)
    private val wrong = WrongPlaces<String>()

    val isEmpty: Boolean get() = seen.isEmpty()

    fun clear() { seen.clear(); _peers.value = emptyList() }

    suspend fun awaitSighting() = newSighting.receive()

    /** True for an address that was not in sight before. */
    fun sighted(result: ScanResult): Boolean {
        val record = result.scanRecord ?: return false
        val address = result.device.address
        val previous = seen[address]
        val advert = parseAdvert(record.getManufacturerSpecificData(MANUFACTURER_ID))
        val now = SystemClock.elapsedRealtime()
        // The iOS local name is ignored on purpose: iOS merges the adverts of all apps (e.g. "FlyingCarpet").
        val sighting = Sighting(
            address, result.device, now, previous?.firstSeen ?: now,
            advertName = advert?.name ?: previous?.advertName,
            idPrefix = advert?.idPrefix ?: previous?.idPrefix,
        )
        seen[address] = sighting
        if (previous == null) newSighting.trySend(Unit)
        if (advert?.name != null) {
            val known = names[advert.idPrefix]
            names[advert.idPrefix] = Known(advert.name, known?.platform ?: Platform.ANDROID, known?.kind)
        }
        if (previous == null || previous.advertName != sighting.advertName || previous.idPrefix != sighting.idPrefix) publish()
        return previous == null
    }

    /** From an encrypted link, which also tells the networks of the device. */
    fun learn(address: String, peer: PeerInfo) = learn(address, peer.publicInfo(), peer.networks.map(Ipv4::addressOf))

    private fun learn(address: String, info: PublicInfo, addresses: List<String>) {
        resolved[address] = Resolved(info, addresses)
        retries.remove(address)
        idKey(info.id)?.let { names[it] = Known(info.name, info.platform, info.kind ?: names[it]?.kind) }
        publish()
    }

    fun refuse(peer: NearbyPeer): NearbyPeer? {
        wrong.add(peer.key, peer.address ?: return null)
        publish()
        return _peers.value.firstOrNull { it.key == peer.key }?.takeUnless { wrong.has(it.key, it.address.orEmpty()) }
    }

    private fun identityOf(s: Sighting): String = when {
        s.idPrefix != null -> s.idPrefix
        // Without an id prefix the address stays the key while a send runs, so the ring stays put.
        isSendingTo(s.address) -> s.address
        else -> resolved[s.address]?.info?.id?.let(::idKey) ?: s.address
    }

    private fun displayOf(s: Sighting, identity: String): Known? {
        val cached = names[identity]
        resolved[s.address]?.info?.let { if (it.name.isNotBlank()) return Known(it.name, it.platform, it.kind ?: cached?.kind) }
        s.advertName?.let { return Known(it, cached?.platform ?: Platform.ANDROID, cached?.kind) }
        return cached
    }

    private fun needsInfo(s: Sighting): Boolean =
        resolved[s.address] == null && s.advertName == null && (s.idPrefix == null || names[s.idPrefix] == null)

    fun nextToResolve(): Sighting? {
        val now = SystemClock.elapsedRealtime()
        return seen.values
            .filter { s ->
                needsInfo(s) &&
                    now - s.firstSeen >= RESOLVE_SETTLE_MS &&
                    now - s.lastSeen <= PEER_TIMEOUT_MS &&
                    (retries[s.address]?.nextAt ?: 0L) <= now &&
                    !isSendingTo(identityOf(s)) &&
                    !isLinked(s.address, now)
            }
            .minByOrNull { retries[it.address]?.fails ?: 0 }
    }

    suspend fun resolve(s: Sighting) {
        val address = s.address
        val info = withTimeoutOrNull(RESOLVE_TIMEOUT_MS.milliseconds) {
            runCatching { readInfo(s.device) }
                .onFailure { Log.d(TAG, "INFO $address: ${it.message}") }
                .getOrNull()
        }
        if (info != null) {
            Log.d(TAG, "INFO $address: '${info.name}' (${info.platform})")
            learn(address, info, addresses = emptyList())
            return
        }
        val retry = retries.getOrPut(address) { Retry() }
        retry.fails++
        retry.nextAt = SystemClock.elapsedRealtime() + RESOLVE_BACKOFF_MS[(retry.fails - 1).coerceAtMost(RESOLVE_BACKOFF_MS.lastIndex)]
    }

    private suspend fun readInfo(device: BluetoothDevice): PublicInfo = GattClient(context, device).use { gatt ->
        gatt.connect(5_000)
        gatt.discover(4_000)
        BeamOverProtocol.decodeInfo(gatt.readInfo(3_000).decodeToString()) ?: throw IOException(Texts.get(R.string.error_peer_info_unreadable))
    }

    /** [timeOut] is false while nothing is scanned: then silence says nothing. */
    fun prune(now: Long, timeOut: Boolean) {
        // A peer we are sending to keeps its bubble even if its address went quiet.
        if (timeOut) seen.values.removeIf { now - it.lastSeen > PEER_TIMEOUT_MS && !isSendingTo(identityOf(it)) }
        publish()
        retries.entries.removeIf { !seen.containsKey(it.key) && now - it.value.nextAt > 60_000L }
        if (resolved.size > CACHE_LIMIT) resolved.keys.retainAll(seen.keys)
        if (names.size > CACHE_LIMIT) names.keys.retainAll(seen.values.map(::identityOf).toSet())
    }

    private fun publish(): Unit = synchronized(publishLock) {
        val best = HashMap<String, NearbyPeer>()
        val (impostors, others) = seen.values.sortedBy { it.lastSeen }.partition { wrong.has(identityOf(it), it.address) }
        // The last one of an identity counts.
        for (s in impostors + others) {
            val identity = identityOf(s)
            val known = displayOf(s, identity) ?: continue
            if (known.name.isBlank()) continue
            val addresses = resolved[s.address]?.addresses.orEmpty()
            best[identity] = NearbyPeer(identity, known.name, known.platform, s.device, s.address, known.kind, addresses = addresses)
        }
        _peers.value = best.values.sortedWith(compareBy({ it.name.lowercase() }, { it.key }))
    }
}
