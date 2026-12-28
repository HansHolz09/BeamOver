package dev.hansholz.beamover.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReceiveRulesTest {
    private val now = 1_800_000_000_000L
    private fun ReceiveRules.of(rule: DeviceRule?, proven: Boolean = true, bytes: Long = 10) = consent(rule, proven, bytes, now)

    @Test fun defaultsAskOnceAndThenTrust() {
        val rules = ReceiveRules()
        assertEquals(Consent.ASK, rules.of(null))
        assertEquals(Consent.ASK, rules.of(DeviceRule.ASK))
        assertEquals(Consent.ACCEPT, rules.of(DeviceRule.ACCEPT))
        assertEquals(Consent.DECLINE, rules.of(DeviceRule.BLOCK))
    }

    @Test fun claimedIdentityIsNotEnough() {
        assertEquals(Consent.ASK, ReceiveRules().of(DeviceRule.ACCEPT, proven = false))
        assertEquals(Consent.ASK, ReceiveRules(unknownDevices = UnknownDevices.DECLINE).of(DeviceRule.ACCEPT, proven = false))
    }

    @Test fun nobodyAlwaysAsks() {
        val rules = ReceiveRules(AutoAccept.NOBODY)
        assertEquals(Consent.ASK, rules.of(DeviceRule.ACCEPT))
        assertEquals(Consent.ASK, rules.of(null))
        assertEquals(Consent.DECLINE, rules.copy(unknownDevices = UnknownDevices.DECLINE).of(null))
    }

    @Test fun everyoneMeansAllButBlocked() {
        val rules = ReceiveRules(AutoAccept.EVERYONE, UnknownDevices.DECLINE)
        assertEquals(Consent.ACCEPT, rules.of(null, proven = false))
        assertEquals(Consent.ACCEPT, rules.of(DeviceRule.ASK))
        assertEquals(Consent.DECLINE, rules.of(DeviceRule.BLOCK))
        assertTrue(rules.receivesText(null, now))
        assertFalse(rules.receivesText(DeviceRule.BLOCK, now))
    }

    @Test fun largeTransfersAreAskedAbout() {
        for (rules in listOf(ReceiveRules(askAboveBytes = 100), ReceiveRules(AutoAccept.EVERYONE, UnknownDevices.DECLINE, askAboveBytes = 100))) {
            assertEquals(Consent.ACCEPT, rules.of(DeviceRule.ACCEPT, bytes = 100))
            assertEquals(Consent.ASK, rules.of(DeviceRule.ACCEPT, bytes = 101))
        }
        assertEquals(Consent.DECLINE, ReceiveRules(unknownDevices = UnknownDevices.DECLINE, askAboveBytes = 100).of(null, bytes = 101))
    }

    @Test fun tenMinutesEnd() {
        val rules = ReceiveRules(AutoAccept.NOBODY).withEveryoneForNow(now)
        assertEquals(AutoAccept.EVERYONE, rules.effective(now))
        assertEquals(AutoAccept.EVERYONE, rules.effective(now + ReceiveRules.EVERYONE_MILLIS - 1))
        assertEquals(AutoAccept.NOBODY, rules.effective(now + ReceiveRules.EVERYONE_MILLIS))
        assertEquals(AutoAccept.NOBODY, rules.effective(now - 1), "clock set back")
        assertEquals(AutoAccept.TRUSTED, rules.withAutoAccept(AutoAccept.TRUSTED).effective(now))
    }

    @Test fun textsFromUnknownDevices() {
        assertTrue(ReceiveRules().receivesText(null, now))
        val strict = ReceiveRules(unknownDevices = UnknownDevices.DECLINE)
        assertFalse(strict.receivesText(null, now))
        assertTrue(strict.receivesText(DeviceRule.ASK, now))
    }
}
