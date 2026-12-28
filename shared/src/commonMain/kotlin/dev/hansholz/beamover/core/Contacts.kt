package dev.hansholz.beamover.core

import kotlin.native.HiddenFromObjC
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A BeamOver device this one sent something to. */
@Serializable
data class Contact(
    /** Its full, authenticated id. */
    @SerialName("k") val id: String,
    @SerialName("n") val name: String,
    /** When something last reached it, epoch millis. */
    @SerialName("t") val lastMillis: Long,
) { @HiddenFromObjC companion object }

/**
 * The devices this one sent to, as an immutable list that each platform stores as text. Bluetooth adverts
 * carry only the short key of an id; the full one is what a later send insists on
 * ([dev.hansholz.beamover.crypto.WantedPeer]).
 */
class Contacts(val all: List<Contact> = emptyList()) {
    fun find(id: String): Contact? = all.firstOrNull { it.id == id }

    /** Something reached [id] over a channel with it. */
    fun with(id: String, name: String, nowMillis: Long): Contacts =
        Contacts((all.filter { it.id != id } + Contact(id, Format.safeDisplayName(name), nowMillis)).takeLast(MAX))

    /** The user forgot the device. */
    fun without(id: String): Contacts = Contacts(all.filter { it.id != id })

    fun encode(): String = json.encodeToString(all)

    override fun equals(other: Any?) = other is Contacts && other.all == all
    override fun hashCode() = all.hashCode()

    companion object {
        const val MAX = 200
        private val json = Json { ignoreUnknownKeys = true }

        /** Reads what [encode] wrote; unreadable text gives an empty list. */
        fun decode(text: String?): Contacts {
            val stored = runCatching { json.decodeFromString<List<Contact>>(text.orEmpty()) }.getOrDefault(emptyList())
            return Contacts(stored.distinctBy { it.id })
        }
    }
}
