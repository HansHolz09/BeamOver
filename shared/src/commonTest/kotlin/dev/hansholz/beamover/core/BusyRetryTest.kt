package dev.hansholz.beamover.core

import kotlin.test.*

class BusyRetryTest {
    @Test fun theTimeRunsFromTheFirstBusyAnswer() {
        val retry = BusyRetry()
        assertTrue(retry.again(100_000))
        assertTrue(retry.again(144_999))
        assertFalse(retry.again(145_000))
        assertFalse(retry.again(146_000))
    }
}
