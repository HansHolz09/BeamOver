package dev.hansholz.beamover.crypto

import dev.hansholz.beamover.core.Contacts
import dev.hansholz.beamover.core.DeviceRule
import dev.hansholz.beamover.core.KnownDevices
import dev.hansholz.beamover.core.PeerDirectory

/** The device a connection is meant for. The initiator checks it before it says who it is itself. */
class WantedPeer internal constructor(
    /** Short key of the device the user tapped ([PeerDirectory.keyOf]); null if it is not known yet. */
    val key: String?,
    private val exactId: String?,
    private val advertisedId: String?,
    private val knownIds: Set<String>,
) {
    fun accepts(id: String): Boolean = when {
        key != null && PeerDirectory.keyOf(id) != key -> false
        exactId != null && id != exactId -> false
        advertisedId != null && id != advertisedId -> false
        exactId == null && knownIds.isNotEmpty() && id !in knownIds -> false
        else -> true
    }

    companion object {
        /**
         * @param key short key of the tapped device
         * @param advertisedId only for a LAN connection made from that very DNS-SD record: anyone can
         *   announce one, so it must not decide about a connection over Bluetooth
         * @param sessionId the id this send already talked to, for every further link of the same send
         */
        fun of(key: String?, advertisedId: String?, sessionId: String?, devices: KnownDevices, contacts: Contacts): WantedPeer {
            val known = devices.all.filter { !it.isLocalSend }.map { it.key } + contacts.all.map { it.id }
            // A blocked one does not count: whoever imitated a friend's short key and was blocked would keep the friend out.
            val fitting = known.filterTo(HashSet()) { key != null && PeerDirectory.keyOf(it) == key && devices.rule(it) != DeviceRule.BLOCK }
            return WantedPeer(key, sessionId, advertisedId, fitting)
        }
    }
}
