package dev.hansholz.beamover.crypto

import dev.hansholz.beamover.core.Contacts
import dev.hansholz.beamover.core.DeviceRule
import dev.hansholz.beamover.core.KnownDevices
import kotlin.test.*

class WantedPeerTest {
    private val key = "0123abcd"
    private val friend = key + "0".repeat(24)
    private val second = key + "1".repeat(24)
    private val stranger = key + "f".repeat(24)
    private val other = "ffffffff" + "0".repeat(24)
    private val noDevices = KnownDevices()
    private val noContacts = Contacts()

    @Test fun theShortKeyMustFit() {
        val wanted = WantedPeer.of(key, null, null, noDevices, noContacts)
        assertTrue(wanted.accepts(stranger))
        assertFalse(wanted.accepts(other))
    }

    @Test fun theAdvertisedIdCountsExactly() {
        val wanted = WantedPeer.of(key, advertisedId = friend, null, noDevices, noContacts)
        assertTrue(wanted.accepts(friend))
        assertFalse(wanted.accepts(stranger))
    }

    @Test fun knownDevicesWithThatKeyAreTheOnlyOnes() {
        val devices = noDevices.with(friend, "A", DeviceRule.ASK, 1).with(other, "B", DeviceRule.ACCEPT, 1)
        val wanted = WantedPeer.of(key, null, null, devices, noContacts.with(second, "C", 1))
        assertTrue(wanted.accepts(friend))
        assertTrue(wanted.accepts(second))
        assertFalse(wanted.accepts(stranger))
        assertFalse(WantedPeer.of(key, advertisedId = stranger, null, devices, noContacts).accepts(stranger), "a record in the LAN does not overrule them")
    }

    @Test fun aBlockedImpostorDoesNotReplaceTheFriend() {
        val devices = noDevices.with(stranger, "A", DeviceRule.BLOCK, 1)
        assertTrue(WantedPeer.of(key, null, null, devices, noContacts).accepts(friend))
        assertTrue(WantedPeer.of(key, null, null, devices, noContacts.with(stranger, "A", 1)).accepts(friend), "also after a send to it")
    }

    @Test fun laterLinksOfASendReachTheSameDevice() {
        val contacts = noContacts.with(friend, "A", 1).with(second, "B", 1)
        val wanted = WantedPeer.of(key, null, sessionId = second, noDevices, contacts)
        assertTrue(wanted.accepts(second))
        assertFalse(wanted.accepts(friend))
        assertFalse(WantedPeer.of(null, null, sessionId = second, noDevices, noContacts).accepts(friend))
    }
}
