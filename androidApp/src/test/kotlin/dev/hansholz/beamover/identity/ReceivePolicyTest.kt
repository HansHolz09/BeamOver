package dev.hansholz.beamover.identity

import android.content.SharedPreferences
import dev.hansholz.beamover.core.AutoAccept
import dev.hansholz.beamover.core.Consent
import dev.hansholz.beamover.core.DeviceRule
import dev.hansholz.beamover.core.KnownDevices
import dev.hansholz.beamover.core.ReceiveRules
import dev.hansholz.beamover.core.UnknownDevices
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReceivePolicyTest {
    private val prefs = MemoryPrefs()
    private var now = 1_800_000_000_000L
    private fun policy() = ReceivePolicy(prefs) { now }

    @Test fun rulesSurviveARestart() {
        policy().updateRules { ReceiveRules(AutoAccept.NOBODY, UnknownDevices.DECLINE, 1_000_000_000L).withEveryoneForNow(now) }
        val rules = policy().rules.value
        assertEquals(AutoAccept.NOBODY, rules.autoAccept)
        assertEquals(UnknownDevices.DECLINE, rules.unknownDevices)
        assertEquals(1_000_000_000L, rules.askAboveBytes)
        assertEquals(AutoAccept.EVERYONE, rules.effective(now))
        now += ReceiveRules.EVERYONE_MILLIS + 1
        assertEquals(AutoAccept.NOBODY, policy().rules.value.effective(now))
    }

    @Test fun damagedValuesFallBackToDefaults() {
        prefs.edit().putString("receiveAutoAccept", "SOMETIMES").putLong("receiveAskAboveBytes", 7).putString("knownDevices", "{oops").apply()
        val policy = policy()
        assertEquals(ReceiveRules(), policy.rules.value)
        // Unreadable devices give questions, never more trust.
        assertNull(policy.known.value.rule("alice"))
    }

    @Test fun acceptTrustsWhereTrustedDevicesAreAccepted() {
        val policy = policy()
        assertTrue(policy.answered("a", "Anna", Answer.ACCEPT, canTrust = true, proven = true))
        assertEquals(DeviceRule.ACCEPT, policy.known.value.rule("a"))
        assertEquals("Anna", policy.known.value.find("a")?.name)
        assertTrue(policy.answered("b", "Ben", Answer.ACCEPT_ONCE, canTrust = true, proven = true))
        assertEquals(DeviceRule.ASK, policy.known.value.rule("b"))
    }

    @Test fun acceptWithoutAutomaticAcceptanceOnlyRemembers() {
        val policy = policy()
        policy.updateRules { it.withAutoAccept(AutoAccept.NOBODY) }
        assertFalse(policy.acceptTrusts())
        policy.answered("a", "Anna", Answer.ACCEPT, canTrust = true, proven = true)
        assertEquals(DeviceRule.ASK, policy.known.value.rule("a"))
    }

    @Test fun unprovenSendersAreNeverTrusted() {
        val policy = policy()
        val key = KnownDevices.localSendKey("ab12")
        assertTrue(policy.answered(key, "Laptop", Answer.ACCEPT, canTrust = false, proven = false))
        assertEquals(DeviceRule.ASK, policy.known.value.rule(key))
        assertTrue(policy.answered("", "Nobody", Answer.ACCEPT, canTrust = false, proven = false))
        assertEquals(1, policy.known.value.all.size)
    }

    @Test fun blockTurnsEverythingAway() {
        val policy = policy()
        policy.updateRules { it.withEveryoneForNow(now) }
        assertFalse(policy.answered("a", "Anna", Answer.BLOCK, canTrust = true, proven = true))
        assertEquals(Consent.DECLINE, policy.consent("a", proven = true, totalBytes = 1))
        assertFalse(policy.receivesText("a"))
        assertFalse(policy.answered("b", "Ben", Answer.DECLINE, canTrust = true, proven = true))
        assertNull(policy.known.value.rule("b"))
    }

    @Test fun textsFromUnknownDevicesFollowTheSetting() {
        val policy = policy()
        assertTrue(policy.receivesText("stranger"))
        policy.updateRules { it.copy(unknownDevices = UnknownDevices.DECLINE) }
        assertFalse(policy.receivesText("stranger"))
        policy.answered("friend", "Friend", Answer.ACCEPT_ONCE, canTrust = true, proven = true)
        assertTrue(policy.receivesText("friend"))
    }

    @Test fun seenKeepsNamesOfKnownDevicesOnly() {
        val policy = policy()
        policy.answered("a", "Old name", Answer.ACCEPT, canTrust = true, proven = true)
        now += 1_000
        policy.seen("a", "New name")
        policy.seen("stranger", "Stranger")
        assertEquals(listOf("New name"), policy.known.value.all.map { it.name })
        assertEquals(now, policy.known.value.find("a")?.lastMillis)
        assertEquals("New name", policy().known.value.find("a")?.name)
    }

    @Test fun anUnprovenClaimNeitherRenamesNorTakesOverAKnownDevice() {
        val policy = policy()
        policy.answered("mom", "Mom's phone", Answer.ACCEPT, canTrust = true, proven = true)
        // Someone claims her id: the entry keeps its name.
        assertTrue(policy.answered("mom", "Spam Bot", Answer.ACCEPT_ONCE, canTrust = true, proven = false))
        assertEquals("Mom's phone", policy.known.value.find("mom")?.name)
        assertFalse(policy.answered("mom", "Spam Bot", Answer.BLOCK, canTrust = true, proven = false))
        assertEquals("Mom's phone", policy.known.value.find("mom")?.name)
        policy.setRule("mom", DeviceRule.ASK)
        policy.answered("mom", "Mom's new phone", Answer.ACCEPT, canTrust = true, proven = false)
        assertEquals("Mom's new phone", policy.known.value.find("mom")?.name)
    }

    @Test fun deviceListChangesAreStored() {
        val policy = policy()
        for (key in listOf("a", "b")) policy.answered(key, key, Answer.ACCEPT, canTrust = true, proven = true)
        policy.setRule("a", DeviceRule.BLOCK)
        policy.setRule("unknown", DeviceRule.ACCEPT)
        assertEquals(DeviceRule.BLOCK, policy().known.value.rule("a"))
        assertNull(policy().known.value.rule("unknown"))
        policy.forgetAll()
        assertTrue(policy().known.value.all.isEmpty())
    }

    @Test fun devicesReachedAreKeptUntilTheyAreForgotten() {
        val policy = policy()
        policy.reached("aaaa", "Anna")
        policy.reached("bbbb", "Ben")
        assertEquals("Anna", policy().contacts.value.find("aaaa")?.name)
        assertTrue(policy.known.value.all.isEmpty(), "sending to a device gives it no rights")
        policy.forget("aaaa")
        assertNull(policy().contacts.value.find("aaaa"))
        policy.forgetAll()
        assertTrue(policy().contacts.value.all.isEmpty())
    }

    @Test fun aNewDeviceWithAKnownNameStandsOut() {
        val policy = policy()
        policy.answered("mom", "Mom's phone", Answer.ACCEPT, canTrust = true, proven = true)
        policy.reached("mac", "MacBook")
        assertTrue(policy.isNamesake("other", "mom's PHONE"))
        assertTrue(policy.isNamesake("other", "MacBook"))
        assertFalse(policy.isNamesake("mom", "Mom's phone"))
        assertFalse(policy.isNamesake("mac", "MacBook"))
        assertFalse(policy.isNamesake("other", "Somebody"))
    }
}

internal class MemoryPrefs : SharedPreferences {
    private val values = HashMap<String, Any?>()

    override fun getAll(): Map<String, *> = HashMap(values)
    override fun getString(key: String, defValue: String?) = values[key] as? String ?: defValue
    override fun getStringSet(key: String, defValues: Set<String>?) = defValues
    override fun getInt(key: String, defValue: Int) = values[key] as? Int ?: defValue
    override fun getLong(key: String, defValue: Long) = values[key] as? Long ?: defValue
    override fun getFloat(key: String, defValue: Float) = values[key] as? Float ?: defValue
    override fun getBoolean(key: String, defValue: Boolean) = values[key] as? Boolean ?: defValue
    override fun contains(key: String) = key in values
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val changes = HashMap<String, Any?>()
        private var clear = false
        override fun putString(key: String, value: String?) = apply { changes[key] = value }
        override fun putStringSet(key: String, values: Set<String>?) = apply { changes[key] = values }
        override fun putInt(key: String, value: Int) = apply { changes[key] = value }
        override fun putLong(key: String, value: Long) = apply { changes[key] = value }
        override fun putFloat(key: String, value: Float) = apply { changes[key] = value }
        override fun putBoolean(key: String, value: Boolean) = apply { changes[key] = value }
        override fun remove(key: String) = apply { changes[key] = null }
        override fun clear() = apply { clear = true }
        override fun commit(): Boolean { apply(); return true }
        override fun apply() {
            if (clear) values.clear()
            changes.forEach { (k, v) -> if (v == null) values.remove(k) else values[k] = v }
        }
    }
}
