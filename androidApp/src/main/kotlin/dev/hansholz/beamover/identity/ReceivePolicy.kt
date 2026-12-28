package dev.hansholz.beamover.identity

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dev.hansholz.beamover.BeamOverSettings
import dev.hansholz.beamover.core.AutoAccept
import dev.hansholz.beamover.core.Consent
import dev.hansholz.beamover.core.Contacts
import dev.hansholz.beamover.core.DeviceRule
import dev.hansholz.beamover.core.KnownDevices
import dev.hansholz.beamover.core.ReceiveRules
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class Answer {
    DECLINE,
    ACCEPT,
    ACCEPT_ONCE,
    BLOCK,
}

class ReceivePolicy internal constructor(
    private val prefs: SharedPreferences,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context) : this(context.getSharedPreferences(BeamOverSettings.PREFS, Context.MODE_PRIVATE))

    private val _rules = MutableStateFlow(readRules())
    val rules: StateFlow<ReceiveRules> = _rules

    private val _known = MutableStateFlow(KnownDevices.decode(prefs.getString(KNOWN_DEVICES, null)))
    val known: StateFlow<KnownDevices> = _known

    private val _contacts = MutableStateFlow(Contacts.decode(prefs.getString(CONTACTS, null)))
    /** The BeamOver devices this one sent something to. */
    val contacts: StateFlow<Contacts> = _contacts

    fun now(): Long = clock()

    @Synchronized fun updateRules(change: (ReceiveRules) -> ReceiveRules) {
        val next = change(_rules.value)
        if (next == _rules.value) return
        _rules.value = next
        prefs.edit {
            putString(AUTO_ACCEPT, next.autoAccept.name)
            putString(UNKNOWN_DEVICES, next.unknownDevices.name)
            putLong(ASK_ABOVE, next.askAboveBytes)
            putLong(EVERYONE_UNTIL, next.everyoneUntilMillis)
        }
    }

    @Synchronized fun updateKnown(change: (KnownDevices, Long) -> KnownDevices) {
        val next = change(_known.value, clock())
        if (next == _known.value) return
        _known.value = next
        prefs.edit { putString(KNOWN_DEVICES, next.encode()) }
    }

    @Synchronized private fun updateContacts(change: (Contacts) -> Contacts) {
        val next = change(_contacts.value)
        if (next == _contacts.value) return
        _contacts.value = next
        prefs.edit { putString(CONTACTS, next.encode()) }
    }

    /** Something reached [id] over a channel with it. */
    fun reached(id: String, name: String) = updateContacts { it.with(id, name, clock()) }

    /** Whether [id] is a new device with the name of a known one. */
    fun isNamesake(id: String, name: String): Boolean = _known.value.isNamesake(id, name, _contacts.value)

    /** The user has neither decided about it nor sent anything to it. */
    fun isStranger(key: String): Boolean = _known.value.rule(key) == null && _contacts.value.find(key) == null

    fun consent(key: String, proven: Boolean, totalBytes: Long): Consent =
        _rules.value.consent(_known.value.rule(key), proven, totalBytes, clock())

    fun receivesText(key: String): Boolean = _rules.value.receivesText(_known.value.rule(key), clock())

    fun acceptTrusts(): Boolean = _rules.value.autoAccept == AutoAccept.TRUSTED

    fun seen(key: String, name: String) = updateKnown { known, now -> known.seen(key, name, now) }

    fun trusts(answer: Answer, canTrust: Boolean): Boolean = answer == Answer.ACCEPT && canTrust && acceptTrusts()

    /**
     * [canTrust] is false where the sender could not prove who it is. One that is not [proven] does not rename the
     * device, unless the user trusts it. Returns whether the transfer goes ahead.
     */
    fun answered(key: String, name: String, answer: Answer, canTrust: Boolean, proven: Boolean): Boolean {
        if (key.isEmpty()) return answer == Answer.ACCEPT || answer == Answer.ACCEPT_ONCE
        val always = trusts(answer, canTrust)
        fun nameFor(known: KnownDevices) = if (proven || always || known.find(key) == null) name else ""
        when (answer) {
            Answer.DECLINE -> return false
            Answer.BLOCK -> {
                updateKnown { known, now -> known.with(key, nameFor(known), DeviceRule.BLOCK, now) }
                return false
            }
            Answer.ACCEPT, Answer.ACCEPT_ONCE -> {
                updateKnown { known, now -> known.accepted(key, nameFor(known), always, now) }
                return true
            }
        }
    }

    fun setRule(key: String, rule: DeviceRule) = updateKnown { known, now ->
        known.find(key)?.let { known.with(key, it.name, rule, now) } ?: known
    }

    fun forget(key: String) {
        updateKnown { known, _ -> known.without(key) }
        updateContacts { it.without(key) }
    }

    fun forgetAll() {
        updateKnown { _, _ -> KnownDevices() }
        updateContacts { Contacts() }
    }

    private fun readRules(): ReceiveRules {
        val defaults = ReceiveRules()
        return ReceiveRules(
            autoAccept = enumOr(prefs.getString(AUTO_ACCEPT, null), defaults.autoAccept),
            unknownDevices = enumOr(prefs.getString(UNKNOWN_DEVICES, null), defaults.unknownDevices),
            // Only the offered choices: a value from elsewhere must not set an odd limit.
            askAboveBytes = prefs.getLong(ASK_ABOVE, 0).takeIf { it in ReceiveRules.SIZE_LIMITS } ?: 0,
            everyoneUntilMillis = prefs.getLong(EVERYONE_UNTIL, 0),
        )
    }

    private inline fun <reified E : Enum<E>> enumOr(name: String?, default: E): E =
        enumValues<E>().firstOrNull { it.name == name } ?: default

    companion object {
        private const val AUTO_ACCEPT = "receiveAutoAccept"
        private const val UNKNOWN_DEVICES = "receiveUnknownDevices"
        private const val ASK_ABOVE = "receiveAskAboveBytes"
        private const val EVERYONE_UNTIL = "receiveEveryoneUntil"
        private const val KNOWN_DEVICES = "knownDevices"
        private const val CONTACTS = "contacts"
    }
}
