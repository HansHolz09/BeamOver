package dev.hansholz.beamover.localsend

import dev.hansholz.beamover.net.lan.Lan
import java.net.Inet4Address
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WantedTest {
    private fun lan(address: String) = Lan(null, "wlan0", InetAddress.getByName(address) as Inet4Address, 24)
    private val home = lan("192.168.1.5")
    private val wanted = Wanted(enabled = true, home, visible = true, radioBusy = false, inSession = false)

    /** The receiver of a send can cancel it only at the server whose port came with the offer. */
    @Test fun aSessionKeepsItsServerWhileOneOfOurOwnTransfersHasTheRadio() {
        assertEquals(home, wanted.serveOn(null))
        assertNull(wanted.copy(radioBusy = true).serveOn(home))
        assertEquals(home, wanted.copy(radioBusy = true, inSession = true).serveOn(home))
        assertNull(wanted.copy(radioBusy = true, inSession = true).serveOn(null), "none is started then")
        assertNull(wanted.copy(radioBusy = true, inSession = true).serveOn(lan("10.0.0.5")))
        assertNull(wanted.copy(enabled = false, inSession = true).serveOn(home))
    }
}
