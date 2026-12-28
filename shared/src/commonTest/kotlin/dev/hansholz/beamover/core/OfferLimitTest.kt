package dev.hansholz.beamover.core

import kotlin.test.*

class OfferLimitTest {
    @Test fun oneQuestionPerDevice() {
        for (rule in listOf(null, DeviceRule.ASK, DeviceRule.ACCEPT)) {
            assertTrue(OfferLimit.admits(rule, undecidedOfPeer = 0, open = 0))
            assertFalse(OfferLimit.admits(rule, undecidedOfPeer = 1, open = 1))
        }
    }

    @Test fun strangersCannotKeepKnownDevicesOut() {
        assertTrue(OfferLimit.admits(null, undecidedOfPeer = 0, open = 7))
        assertFalse(OfferLimit.admits(null, undecidedOfPeer = 0, open = 8))
        assertFalse(OfferLimit.admits(DeviceRule.BLOCK, undecidedOfPeer = 0, open = 8))
        assertTrue(OfferLimit.admits(DeviceRule.ASK, undecidedOfPeer = 0, open = 8))
        assertTrue(OfferLimit.admits(DeviceRule.ACCEPT, undecidedOfPeer = 0, open = 100))
    }
}
