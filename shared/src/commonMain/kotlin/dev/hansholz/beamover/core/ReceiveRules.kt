package dev.hansholz.beamover.core

import kotlin.native.HiddenFromObjC
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Whose files arrive without a question. */
enum class AutoAccept { NOBODY, TRUSTED, EVERYONE }

/** What happens to devices the user has not decided about yet. */
enum class UnknownDevices { ASK, DECLINE }

/** The user's decision about one device. */
@Serializable
enum class DeviceRule {
    /** Its files arrive without a question (while [AutoAccept] allows that at all). */
    @SerialName("accept") ACCEPT,
    /** Known, but asked about every time. Also the rule of a device whose files were accepted just once. */
    @SerialName("ask") ASK,
    /** Nothing arrives from it, no texts either, not even with [AutoAccept.EVERYONE]. */
    @SerialName("block") BLOCK;

    @HiddenFromObjC companion object
}

/** The answer to an offer of files. */
enum class Consent { ACCEPT, ASK, DECLINE }

/**
 * The user's settings for receiving, and the one place that decides what they mean, for BeamOver and
 * for LocalSend senders.
 */
data class ReceiveRules(
    val autoAccept: AutoAccept = AutoAccept.TRUSTED,
    val unknownDevices: UnknownDevices = UnknownDevices.ASK,
    /** Automatic acceptance stops above this total size and asks instead; 0 for no limit. */
    val askAboveBytes: Long = 0,
    /** "Everyone for 10 minutes": until this time (epoch millis) as if [autoAccept] were EVERYONE; 0 for off. */
    val everyoneUntilMillis: Long = 0,
) {
    /** Whether the ten minutes still run. A clock that was set back must not stretch them. */
    fun everyoneForNow(nowMillis: Long): Boolean = everyoneUntilMillis - nowMillis in 1..EVERYONE_MILLIS

    /** What applies at this moment. */
    fun effective(nowMillis: Long): AutoAccept = if (everyoneForNow(nowMillis)) AutoAccept.EVERYONE else autoAccept

    fun withEveryoneForNow(nowMillis: Long): ReceiveRules = copy(everyoneUntilMillis = nowMillis + EVERYONE_MILLIS)

    /** These rules with a lasting choice, which also ends running ten minutes. */
    fun withAutoAccept(choice: AutoAccept): ReceiveRules = copy(autoAccept = choice, everyoneUntilMillis = 0)

    /**
     * Whether files may come in.
     *
     * @param rule the user's decision about the device the sender says it is, or null if there is none
     * @param proven whether the sender proved to be that device: always for BeamOver (its id comes from the
     *   handshake), for LocalSend with a client certificate. Without proof nothing is accepted on the
     *   strength of [rule]; a known device is then asked about, not declined, because it may just have
     *   been set up anew.
     */
    fun consent(rule: DeviceRule?, proven: Boolean, totalBytes: Long, nowMillis: Long): Consent {
        if (rule == DeviceRule.BLOCK) return Consent.DECLINE
        val automatic = when (effective(nowMillis)) {
            AutoAccept.EVERYONE -> true
            AutoAccept.TRUSTED -> rule == DeviceRule.ACCEPT && proven
            AutoAccept.NOBODY -> false
        }
        return when {
            automatic && (askAboveBytes <= 0 || totalBytes <= askAboveBytes) -> Consent.ACCEPT
            automatic || rule != null || unknownDevices == UnknownDevices.ASK -> Consent.ASK
            else -> Consent.DECLINE
        }
    }

    /** Whether a text arrives. Texts are never asked about: they come in, or they are turned away. */
    fun receivesText(rule: DeviceRule?, nowMillis: Long): Boolean = when {
        rule == DeviceRule.BLOCK -> false
        rule != null || unknownDevices == UnknownDevices.ASK -> true
        else -> effective(nowMillis) == AutoAccept.EVERYONE
    }

    companion object {
        const val EVERYONE_MILLIS = 10 * 60 * 1000L
        /** The choices for [askAboveBytes], smallest first; 0 (no limit) goes with them. */
        val SIZE_LIMITS = listOf(100_000_000L, 1_000_000_000L, 5_000_000_000L)
    }
}
