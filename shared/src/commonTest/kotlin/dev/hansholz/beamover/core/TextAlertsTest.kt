package dev.hansholz.beamover.core

import kotlin.test.*

class TextAlertsTest {
    private val alerts = TextAlerts()

    @Test fun aStrangerIsHeardTwentyTimesInTenMinutes() {
        repeat(20) { assertTrue(alerts.admits(it * 1_000L, "a")) }
        assertFalse(alerts.admits(20_000, "a"))
        assertTrue(alerts.admits(20_000, "b"), "another one still is")
        assertFalse(alerts.admits(TextAlerts.WINDOW_MILLIS - 1, "a"))
        assertTrue(alerts.admits(TextAlerts.WINDOW_MILLIS, "a"), "the first one is over")
        assertFalse(alerts.admits(TextAlerts.WINDOW_MILLIS, "a"))
    }

    @Test fun newIdsDoNotHelp() {
        repeat(60) { assertTrue(alerts.admits(0, "id$it")) }
        assertFalse(alerts.admits(0, "id60"))
    }

    @Test fun knownDevicesAreAlwaysHeard() {
        repeat(100) { assertTrue(alerts.admits(0, null)) }
        repeat(60) { alerts.admits(0, "id$it") }
        assertTrue(alerts.admits(0, null))
    }
}
