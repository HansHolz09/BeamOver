package dev.hansholz.beamover.core

import kotlin.native.HiddenFromObjC
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A device the user has decided about. */
@Serializable
data class KnownDevice(
    /** The BeamOver device id, or [KnownDevices.localSendKey]. */
    @SerialName("k") val key: String,
    /** The name it had last. */
    @SerialName("n") val name: String = "",
    @SerialName("r") val rule: DeviceRule,
    /** When the user decided or it last sent something, epoch millis. */
    @SerialName("t") val lastMillis: Long = 0,
) {
    val isLocalSend: Boolean get() = key.startsWith(KnownDevices.LOCAL_SEND)

    @HiddenFromObjC companion object
}

/** The devices the user has decided about, as an immutable list that each platform stores as text. */
class KnownDevices(val all: List<KnownDevice> = emptyList()) {
    fun find(key: String): KnownDevice? = if (key.isEmpty()) null else all.firstOrNull { it.key == key }
    fun rule(key: String): DeviceRule? = find(key)?.rule

    /**
     * Whether a LocalSend sender that says it is the BeamOver device [beamOverId] (the first 8 characters of its id)
     * is one the user blocked. Nobody proves a `beamOverId`, so it only ever counts against a sender.
     */
    fun blocksBeamOver(beamOverId: String?): Boolean = PeerDirectory.keyOf(beamOverId)?.let { key ->
        all.any { it.rule == DeviceRule.BLOCK && !it.isLocalSend && PeerDirectory.keyOf(it.key) == key }
    } ?: false

    /**
     * Whether [id] is new to us, but calls itself like a device we know: that one was set up anew,
     * or somebody poses as it. The cards of both sides then say so. A LocalSend device has no code to compare:
     * it stays new until the user trusts it.
     */
    fun isNamesake(id: String, name: String, contacts: Contacts): Boolean {
        val isLocalSend = id.startsWith(LOCAL_SEND)
        val isNew = rule(id).let { it == null || (isLocalSend && it == DeviceRule.ASK) }
        if (!isNew || contacts.find(id) != null) return false
        val look = lookOf(name).ifEmpty { return false }
        val known = all.filter { it.key != id && (isLocalSend || !it.isLocalSend) }.map { it.name } + contacts.all.map { it.name }
        return known.any { lookOf(it).equals(look, ignoreCase = true) }
    }

    /**
     * [name] without differences nobody can see: joiners and variation selectors, the kind and number of spaces,
     * composed or decomposed accents. Letters of another script that look alike stay different.
     */
    private fun lookOf(name: String): String {
        val visible = Format.safeDisplayName(name).filterNot { it in "\u034F\u200C\u200D" || it in '\uFE00'..'\uFE0F' }
        return nfc(visible).map { if (it.isWhitespace()) ' ' else it }.joinToString("").replace(Regex(" +"), " ").trim()
    }

    /** Sets the rule for a device, new or known. A blank name keeps the one it had. */
    fun with(key: String, name: String, rule: DeviceRule, nowMillis: Long): KnownDevices {
        if (key.isEmpty()) return this
        val clean = name.trim().take(MAX_NAME).ifEmpty { find(key)?.name.orEmpty() }
        return KnownDevices(all.filter { it.key != key } + KnownDevice(key, clean, rule, nowMillis))
    }

    /** What an accepted question leaves behind: known from then on, without weakening an earlier decision. */
    fun accepted(key: String, name: String, always: Boolean, nowMillis: Long): KnownDevices =
        with(key, name, if (always || rule(key) == DeviceRule.ACCEPT) DeviceRule.ACCEPT else DeviceRule.ASK, nowMillis)

    /**
     * A known device sent something: remember its current name and the time. Others are not added.
     * Only for senders that proved to be that device: anyone can claim its id and a name.
     */
    fun seen(key: String, name: String, nowMillis: Long): KnownDevices =
        find(key)?.let { with(key, name, it.rule, nowMillis) } ?: this

    fun without(key: String): KnownDevices = KnownDevices(all.filter { it.key != key })

    fun encode(): String = json.encodeToString(all)

    override fun equals(other: Any?) = other is KnownDevices && other.all == all
    override fun hashCode() = all.hashCode()

    companion object {
        internal const val LOCAL_SEND = "ls:"
        private const val MAX_NAME = 60
        private val json = Json { ignoreUnknownKeys = true }

        /** The key of a LocalSend device; empty without a fingerprint, which no device can be known by. */
        fun localSendKey(fingerprint: String): String = fingerprint.trim().uppercase().let { if (it.isEmpty()) "" else LOCAL_SEND + it }

        /** Reads what [encode] wrote. Unreadable text gives an empty list: a damaged file leads to questions, never to more trust. */
        fun decode(text: String?): KnownDevices {
            val stored = runCatching { json.decodeFromString<List<KnownDevice>>(text.orEmpty()) }.getOrDefault(emptyList())
            return KnownDevices(stored.filter { it.key.isNotEmpty() }.distinctBy { it.key })
        }
    }
}
