package dev.hansholz.beamover.core

import dev.hansholz.beamover.localsend.DeviceInfo
import dev.hansholz.beamover.localsend.DeviceType
import dev.hansholz.beamover.localsend.LocalSendPeer
import dev.hansholz.beamover.localsend.LocalSendWire
import kotlin.test.*

class PeerDirectoryTest {
    private fun s(key: String, name: String, addresses: List<String> = emptyList(), kind: DeviceKind? = null, platform: Platform? = Platform.IOS) =
        BeamOverSighting(key, key.takeIf { it.length == 8 }, name, platform, kind, addresses)

    @Test fun bluetoothAndLanMergeByKey() {
        val merged = PeerDirectory.merge(
            bluetooth = listOf(s("aaaaaaaa", "iPad"), s("bbbbbbbb", "Pixel", platform = Platform.ANDROID)),
            lan = listOf(s("bbbbbbbb", "Pixel Tablet", listOf("10.0.0.5"), DeviceKind.TABLET), s("cccccccc", "Mac", listOf("10.0.0.9"), DeviceKind.COMPUTER)),
        )
        assertEquals(listOf("iPad", "Mac", "Pixel"), merged.map { it.name })
        val pixel = merged.single { it.key == "bbbbbbbb" }
        assertTrue(pixel.onBluetooth && pixel.onLan)
        assertEquals(DeviceKind.TABLET, pixel.kind, "the LAN fills in a kind Bluetooth does not know")
        assertEquals(Platform.ANDROID, pixel.platform)
        assertEquals(listOf("10.0.0.5"), pixel.addresses)
        val mac = merged.single { it.key == "cccccccc" }
        assertTrue(mac.onLan && !mac.onBluetooth, "a LAN-only device is listed")
        assertFalse(merged.single { it.key == "aaaaaaaa" }.onLan)
    }

    @Test fun deviceGoneFromBothWaysIsGone() {
        val bothGone = PeerDirectory.merge(emptyList(), emptyList())
        assertTrue(bothGone.isEmpty())
        val lanOnly = PeerDirectory.merge(emptyList(), listOf(s("aaaaaaaa", "iPad")))
        assertEquals(1, lanOnly.size)
        val bleKind = PeerDirectory.merge(listOf(s("aaaaaaaa", "iPad", kind = DeviceKind.TABLET)), listOf(s("aaaaaaaa", "iPad (LAN)", kind = DeviceKind.PHONE)))
        assertEquals("iPad", bleKind.single().name)
        assertEquals(DeviceKind.TABLET, bleKind.single().kind)
    }

    private fun ls(id: String, name: String, address: String, beamOverId: String? = null) = LocalSendCandidate(id, name, address, beamOverId)

    @Test fun localSendTwinsOfBeamOverDevicesAreHidden() {
        val beamOver = PeerDirectory.merge(
            listOf(s("aaaaaaaa", "Pixel Tablet", listOf("192.168.1.30/24"))),
            listOf(s("cccccccc", "MacBook", listOf("192.168.1.20"), DeviceKind.COMPUTER)),
        )
        val candidates = listOf(
            ls("A", "Tablet (BeamOver)", "192.168.1.99", beamOverId = "AAAAAAAA"), // BeamOver's own LocalSend side, renamed: matched by beamOverId
            ls("B", "LocalSend Mac", "192.168.1.20"), // the official app on the Mac that runs BeamOver: same address
            ls("C", "Pixel Tablet", "192.168.1.31"), // another device with the same name
            ls("D", "Windows PC", "192.168.1.40"), // LocalSend only
            ls("E", "Phone", "192.168.1.41", beamOverId = "dddddddd"), // a BeamOver device that is not listed as BeamOver
        )
        assertEquals(listOf("C", "D", "E"), PeerDirectory.visibleLocalSend(candidates, beamOver).map { it.id })
        // The BeamOver device leaves: its twins come back.
        assertEquals(candidates, PeerDirectory.visibleLocalSend(candidates, emptyList()))
        val withoutMac = beamOver.filter { it.key != "cccccccc" }
        assertEquals(listOf("B", "C", "D", "E"), PeerDirectory.visibleLocalSend(candidates, withoutMac).map { it.id })
    }

    @Test fun theNameAloneHidesOnlyWhileNothingBetterIsKnown() {
        val beamOver = PeerDirectory.merge(listOf(s("aaaaaaaa", "iPhone", emptyList())), emptyList())
        val candidates = listOf(
            ls("twin", "iPhone", "192.168.1.31"), // its BeamOver side may have no address yet
            ls("other", "iPhone", "192.168.1.32", beamOverId = "bbbbbbbb"), // says itself that it is another device
        )
        assertEquals(listOf("other"), PeerDirectory.visibleLocalSend(candidates, beamOver).map { it.id })
    }

    @Test fun beamOverIdTravelsInLocalSendDescriptions() {
        val info = DeviceInfo.local("Pixel", "Pixel Tablet", DeviceType.MOBILE, "FP", 53317, true, "0123abcd")
        for (bytes in listOf(LocalSendWire.encodeRegister(info), LocalSendWire.encodeInfoResponse(info), LocalSendWire.encodeAnnouncement(info, true))) {
            val text = bytes.decodeToString()
            assertTrue("\"beamOverId\":\"0123abcd\"" in text, text)
            val peer = LocalSendPeer.from(LocalSendWire.decodeDeviceInfo(bytes)!!, "192.168.1.30", "FP", verified = false, nowMillis = 0)
            assertEquals("0123abcd", peer.beamOverId)
        }
        // The official app sends no beamOverId.
        val official = LocalSendWire.decodeDeviceInfo("""{"alias":"Mac","version":"2.1","deviceModel":"MacBook","deviceType":"desktop","fingerprint":"X","port":53317,"protocol":"https","download":false}""".encodeToByteArray())!!
        assertNull(official.beamOverId)
        assertFalse("beamOverId" in LocalSendWire.encodeRegister(DeviceInfo.local("A", null, DeviceType.MOBILE, "FP", 1, true)).decodeToString())
    }
}
