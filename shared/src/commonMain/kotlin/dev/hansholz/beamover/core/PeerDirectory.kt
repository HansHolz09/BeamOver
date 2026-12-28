package dev.hansholz.beamover.core

/**
 * A BeamOver device as one way of finding it sees it: a Bluetooth scan or the LAN ([LanControl]).
 * [key] is the platform's key of the device bubble (the same for both ways once the id is known);
 * [idKey] its identity key ([PeerDirectory.keyOf]) if known.
 */
data class BeamOverSighting(
    val key: String,
    val idKey: String?,
    val name: String,
    val platform: Platform?,
    val kind: DeviceKind?,
    /** IPv4 addresses of the device on the LAN: from its DNS-SD record, or from [PeerInfo.networks]. */
    val addresses: List<String>,
)

/** One device bubble: the Bluetooth and LAN sightings of one identity merged. */
data class MergedPeer(
    val key: String,
    val idKey: String?,
    val name: String,
    val platform: Platform?,
    val kind: DeviceKind?,
    val onBluetooth: Boolean,
    val onLan: Boolean,
    val addresses: List<String>,
)

/** A LocalSend device as the list would show it, for [PeerDirectory.visibleLocalSend]. */
data class LocalSendCandidate(
    /** The platform's key of the LocalSend bubble (fingerprint). */
    val id: String,
    val name: String,
    /** Where its server was seen. */
    val address: String,
    /** The BeamOver identity key a BeamOver device announces in its LocalSend description (`beamOverId`), if any. */
    val beamOverId: String?,
)

/**
 * The rules that turn what Bluetooth, the LAN and LocalSend discovery see into the device list. Nothing in
 * it is proven: ids, names and addresses are what devices claim.
 */
object PeerDirectory {
    /**
     * Identity key of a device id: its first 8 hex chars, lower case, which is all a Bluetooth advert has
     * room for. Only for display and merging: finding a key pair for a given 32 bits takes minutes.
     */
    fun keyOf(id: String?): String? =
        id?.trim()?.take(8)?.lowercase()?.takeIf { it.length == 8 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }

    /**
     * One entry per key, sorted by name, then key. Bluetooth's name, platform and kind come first, the LAN
     * fills gaps.
     */
    fun merge(bluetooth: List<BeamOverSighting>, lan: List<BeamOverSighting>): List<MergedPeer> {
        val byKey = LinkedHashMap<String, MergedPeer>()
        for (s in bluetooth) {
            byKey[s.key] = MergedPeer(s.key, s.idKey, s.name, s.platform, s.kind, onBluetooth = true, onLan = false, addresses = s.addresses)
        }
        for (s in lan) {
            val known = byKey[s.key]
            byKey[s.key] = if (known == null) {
                MergedPeer(s.key, s.idKey, s.name, s.platform, s.kind, onBluetooth = false, onLan = true, addresses = s.addresses)
            } else {
                known.copy(
                    idKey = known.idKey ?: s.idKey,
                    name = known.name.ifBlank { s.name },
                    platform = known.platform ?: s.platform,
                    kind = known.kind ?: s.kind,
                    onLan = true,
                    // The LAN's own record is the fresher source of where the device is.
                    addresses = (s.addresses + known.addresses).distinct(),
                )
            }
        }
        return byKey.values.filter { it.name.isNotBlank() }.sortedWith(compareBy({ it.name.lowercase() }, { it.key }))
    }

    /**
     * The LocalSend devices worth listing next to [beamOver]: a device that is visible as a BeamOver device is
     * shown once, as the BeamOver device. It is the same device if
     *  - it announces the BeamOver identity of a listed BeamOver device (`beamOverId`, sent by BeamOver's own LocalSend side),
     *  - it sends no BeamOver identity, and its address is the LAN address of a listed BeamOver device (e.g. the
     *    official LocalSend app running on a Mac that also runs BeamOver), or
     *  - it has the name of a listed BeamOver device of which nothing better is known yet: no address, or no
     *    identity if this one sends its own. Never the name alone: without a name of their own, two
     *    iPhones are both called "iPhone".
     * Once the BeamOver device is gone, its LocalSend twin is listed again.
     */
    fun visibleLocalSend(candidates: List<LocalSendCandidate>, beamOver: List<MergedPeer>): List<LocalSendCandidate> {
        if (beamOver.isEmpty()) return candidates
        val keys = beamOver.mapNotNullTo(HashSet()) { it.idKey }
        val addresses = beamOver.flatMapTo(HashSet()) { peer -> peer.addresses.map(Ipv4::addressOf) }
        val unlocated = beamOver.filter { it.addresses.isEmpty() }.mapTo(HashSet()) { it.name }
        val unidentified = beamOver.filter { it.idKey == null }.mapTo(HashSet()) { it.name }
        return candidates.filter { ls ->
            val key = keyOf(ls.beamOverId)
            val twin = if (key != null) key in keys || ls.name in unidentified
            else Ipv4.addressOf(ls.address) in addresses || ls.name in unlocated
            !twin
        }
    }
}
