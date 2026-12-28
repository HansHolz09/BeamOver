package dev.hansholz.beamover.net.control

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.ble.BleHub
import dev.hansholz.beamover.ble.CentralLink
import dev.hansholz.beamover.ble.NearbyPeer
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.core.LanAdvert
import dev.hansholz.beamover.core.PeerDirectory
import dev.hansholz.beamover.core.Route
import dev.hansholz.beamover.crypto.WantedPeer
import dev.hansholz.beamover.identity.ReceivePolicy
import dev.hansholz.beamover.net.RouteStore
import dev.hansholz.beamover.net.lan.LanHub
import java.io.IOException
import kotlinx.coroutines.CancellationException

private const val TAG = "BeamOver"

/**
 * LAN first: a connect and three small frames take milliseconds, where Bluetooth needs about two seconds for connect,
 * MTU, service discovery and INFO.
 */
class Controls internal constructor(
    private val app: Context,
    private val ble: BleHub,
    private val lan: LanHub,
    private val routes: RouteStore,
    private val policy: ReceivePolicy,
    private val channels: Channels,
) {
    /** [talkedTo]: the id of the device this send already had a link with; no other one will do from then on. */
    suspend fun open(peer: NearbyPeer, tag: String, talkedTo: String?): ControlLink {
        val advert = peer.lan
        val lanBroken = advert != null && routes[advert.id][Route.LAN].verdict(System.currentTimeMillis()) == false
        // The verdict is about files, which connect the other way round. Without Bluetooth, trying beats giving up.
        if (advert == null || (lanBroken && peer.device != null)) return bluetooth(peer, tag, talkedTo)
        return lanFirst(
            overLan = {
                try {
                    orElsewhere(advert, { lan.refuse(it) }) { overLan(peer, it, tag, talkedTo) }
                } catch (e: IOException) {
                    lan.unreachable(advert.key)
                    throw e
                }
            },
            bluetooth = if (peer.device == null) null else suspend { bluetooth(peer, tag, talkedTo) },
        )
    }

    private suspend fun overLan(peer: NearbyPeer, advert: LanAdvert, tag: String, talkedTo: String?): ControlLink {
        val started = SystemClock.elapsedRealtime()
        val link = lan.link(advert, wanted(peer, advert.id, talkedTo))
        try {
            link.open()
            Log.d(TAG, "send $tag: control over LAN, open ${SystemClock.elapsedRealtime() - started} ms")
            return link
        } catch (e: Throwable) {
            link.close()
            if (e !is CancellationException) Log.w(TAG, "send $tag: LAN control failed after ${SystemClock.elapsedRealtime() - started} ms: ${e.message}")
            throw e
        }
    }

    suspend fun bluetooth(peer: NearbyPeer, tag: String, talkedTo: String?): ControlLink =
        orElsewhere(peer, ble::refuse) { overBluetooth(it, tag, talkedTo) }

    private suspend fun overBluetooth(peer: NearbyPeer, tag: String, talkedTo: String?): ControlLink {
        val device = peer.device ?: throw IOException(Texts.get(R.string.error_device_unreachable))
        val started = SystemClock.elapsedRealtime()
        // Anyone can announce a DNS-SD record, so its id does not decide about a Bluetooth connection.
        val link = CentralLink(app, device) { channels.to(wanted(peer, advertisedId = null, talkedTo)) }
        try {
            link.open()
            Log.d(TAG, "send $tag: control over Bluetooth, open ${SystemClock.elapsedRealtime() - started} ms")
            peer.address?.let { ble.learn(it, link.peer) }
            return link
        } catch (e: Throwable) {
            link.close()
            throw e
        }
    }

    private fun wanted(peer: NearbyPeer, advertisedId: String?, talkedTo: String?) =
        WantedPeer.of(PeerDirectory.keyOf(peer.key), advertisedId, talkedTo, policy.known.value, policy.contacts.value)
}

/** If another device answers at [first], once more at the place [refuse] names instead, if there is one. */
internal suspend fun <P : Any, T> orElsewhere(first: P, refuse: (P) -> P?, open: suspend (P) -> T): T = try {
    open(first)
} catch (e: CodedException) {
    val other = if (e.code == FailureCode.WRONG_DEVICE) refuse(first) else null
    open(other ?: throw e)
}

/** [bluetooth] also takes over if another device answers over the LAN; then only that is worth telling if both fail. */
internal suspend fun <T> lanFirst(overLan: suspend () -> T, bluetooth: (suspend () -> T)?): T {
    val lanFailure = try {
        return overLan()
    } catch (e: IOException) {
        if (bluetooth == null) throw e
        e
    }
    return try {
        bluetooth()
    } catch (e: IOException) {
        throw if ((lanFailure as? CodedException)?.code == FailureCode.WRONG_DEVICE) lanFailure else e
    }
}
