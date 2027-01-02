package dev.hansholz.beamover.core

import kotlin.test.*

class KnownDevicesTest {
    @Test fun aBlockedBeamOverDeviceIsBlockedOverLocalSendToo() {
        val id = "0123abcd-1111-2222-3333-444444444444"
        val known = KnownDevices().with(id, "Phone", DeviceRule.BLOCK, 1).with("fedcba98-1", "Tablet", DeviceRule.ACCEPT, 1)
        assertTrue(known.blocksBeamOver("0123ABCD"))
        assertFalse(known.blocksBeamOver("fedcba98"))
        assertFalse(known.blocksBeamOver("11111111"))
        assertFalse(known.blocksBeamOver(null))
        assertFalse(known.blocksBeamOver("nonsense"))
    }

    @Test fun devicesRoundTrip() {
        val devices = KnownDevices().with("a", " Pixel ", DeviceRule.ACCEPT, 1).with(KnownDevices.localSendKey("ab12"), "PC", DeviceRule.BLOCK, 2)
        assertEquals(devices, KnownDevices.decode(devices.encode()))
        assertEquals("Pixel", devices.find("a")?.name)
        assertTrue(devices.find("ls:AB12")!!.isLocalSend)
        assertNull(devices.without("a").find("a"))
        assertEquals(KnownDevices(), KnownDevices().with(KnownDevices.localSendKey(" "), "x", DeviceRule.ACCEPT, 1))
    }

    @Test fun acceptingOnceKeepsEarlierTrust() {
        val once = KnownDevices().accepted("a", "A", always = false, nowMillis = 1)
        assertEquals(DeviceRule.ASK, once.rule("a"))
        val always = once.accepted("a", "A", always = true, nowMillis = 2)
        assertEquals(DeviceRule.ACCEPT, always.accepted("a", "", always = false, nowMillis = 3).rule("a"))
        assertEquals("B", always.seen("a", "B", 4).find("a")?.name)
        assertEquals(always, always.seen("other", "x", 4))
    }

    @Test fun damageTrustsNobody() {
        for (text in listOf(null, "", "{broken", "[]", "[{}]")) assertTrue(KnownDevices.decode(text).all.isEmpty(), "$text")
        for (text in listOf(null, "", "{broken", "[]")) assertTrue(Contacts.decode(text).all.isEmpty(), "$text")
    }

    @Test fun aNewDeviceWithAKnownNameStandsOut() {
        val known = KnownDevices().with("a", "Anna's Phone", DeviceRule.ACCEPT, 1).with(KnownDevices.localSendKey("ab"), "PC", DeviceRule.ACCEPT, 1)
            .with("nameless", "", DeviceRule.ASK, 1)
        val contacts = Contacts().with("c", "Tablet", 1)
        assertTrue(known.isNamesake("b", " anna's phone\u202E", contacts))
        assertTrue(known.isNamesake("b", "tablet", contacts))
        assertFalse(known.isNamesake("a", "Anna's Phone", contacts), "the device itself")
        assertFalse(known.isNamesake("c", "Anna's Phone", contacts), "a device we sent to")
        assertFalse(known.isNamesake("b", "Anna", contacts))
        assertFalse(known.isNamesake("b", "PC", contacts), "a LocalSend device is another one")
        assertFalse(known.isNamesake("b", "\u200B", contacts))
    }

    @Test fun aLocalSendDeviceWithAKnownNameStandsOutUntilItIsTrusted() {
        val key = KnownDevices.localSendKey("cd")
        val known = KnownDevices().with("a", "Anna's Phone", DeviceRule.ACCEPT, 1).with(KnownDevices.localSendKey("ab"), "PC", DeviceRule.ACCEPT, 1)
        assertTrue(known.isNamesake(key, "Anna's Phone", Contacts()))
        assertTrue(known.isNamesake(key, "PC", Contacts()))
        assertFalse(known.isNamesake(KnownDevices.localSendKey("ab"), "PC", Contacts()), "the device itself")
        val asked = known.accepted(key, "PC", always = false, 2)
        assertTrue(asked.isNamesake(key, "PC", Contacts()), "accepted once does not make it the other one")
        assertFalse(asked.with(key, "PC", DeviceRule.ACCEPT, 3).isNamesake(key, "PC", Contacts()))
    }

    @Test fun aKnownNameStandsOutHoweverItIsWritten() {
        val known = KnownDevices().with("a", "Ren\u00E9's  Phone", DeviceRule.ACCEPT, 1)
        val contacts = Contacts().with("c", "Re\u0301mi", 1)
        for (name in listOf("Rene\u0301's Phone", "Ren\u00E9's\u00A0Phone\u200C", "Ren\u00E9\u200D's Phone\uFE0F", "Rene\u200C\u0301's \u2003 phone", "R\u00E9mi")) {
            assertTrue(known.isNamesake("b", name, contacts), name)
        }
        assertFalse(known.isNamesake("b", "Rene's Phone", contacts))
        assertFalse(known.isNamesake("b", "\u200C \u200D", contacts))
        assertFalse(known.with("nameless", "\u200C", DeviceRule.ASK, 1).isNamesake("b", "", contacts))
    }

    @Test fun contactsRememberWhomWeSentTo() {
        val contacts = Contacts().with("a", "Tab\u202Elet", 1).with("b", "Phone", 2).with("a", "Tablet", 3)
        assertEquals(contacts, Contacts.decode(contacts.encode()))
        assertEquals(listOf("b", "a"), contacts.all.map { it.id })
        assertEquals("Tablet", contacts.find("a")?.name)
        assertNull(contacts.without("a").find("a"))
        val many = (1..Contacts.MAX + 1).fold(Contacts()) { all, i -> all.with("$i", "x", i.toLong()) }
        assertEquals(Contacts.MAX, many.all.size)
        assertNull(many.find("1"), "the oldest one goes")
    }
}
