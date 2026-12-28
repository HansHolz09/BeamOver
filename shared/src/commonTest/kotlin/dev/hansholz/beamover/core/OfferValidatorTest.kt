package dev.hansholz.beamover.core

import dev.hansholz.beamover.localsend.LocalSendReceiver
import kotlin.test.*

class OfferValidatorTest {
    private val offer = BeamOverMessage.Offer(
        "51d", "0f".repeat(32), listOf(FileMeta("a", 1)), Route.LAN, TcpEndpoint(listOf("192.168.1.2"), 40000),
    )

    @Test fun offersAreChecked() {
        assertNull(OfferValidator.check(offer))
        for (key in listOf("", "x", "0f".repeat(16), "0F".repeat(32), "0f".repeat(33), "0f".repeat(31) + "0g"))
            assertEquals(ValidationError.INVALID_OFFER, OfferValidator.check(offer.copy(key = key)), key)
        // Every id BeamOver makes passes; a name, a path or a blank is not one.
        for (id in listOf("0123456789ab", "3F2504E0-4F89-41D3-9A0C-0305E82C3301")) assertNull(OfferValidator.check(offer.copy(sessionId = id)), id)
        for (id in listOf("", "composer", "../a", "a b", "a\n", "a".repeat(65))) assertNotNull(OfferValidator.check(offer.copy(sessionId = id)), id)
        assertNotNull(OfferValidator.check(offer.copy(endpoint = TcpEndpoint(listOf("evil.example"), 40000))))
        assertNotNull(OfferValidator.check(offer.copy(endpoint = TcpEndpoint(listOf("192.168.1.2"), 22))))
        assertNotNull(OfferValidator.check(offer.copy(route = Route.SENDER_HOTSPOT)))
        assertNull(OfferValidator.check(offer.copy(route = Route.RECEIVER_HOTSPOT, endpoint = null)))
    }

    @Test fun aSessionIsRepeatedOnlyWithItsKey() {
        assertTrue(OfferValidator.sameSession(offer.copy(route = Route.BLUETOOTH, resume = true), offer))
        assertFalse(OfferValidator.sameSession(offer.copy(key = "1f".repeat(32)), offer))
        assertFalse(OfferValidator.sameSession(offer.copy(sessionId = "51e"), offer))
    }

    @Test fun offeredSizesCannotOverflowTheTotal() {
        val good = offer.copy(files = listOf(FileMeta("a", OfferValidator.MAX_FILE_BYTES)))
        assertNull(OfferValidator.check(good))
        // Two of these would sum to a negative total (and trap in Swift).
        val huge = 0x4000000000000000L
        assertNotNull(OfferValidator.check(good.copy(files = listOf(FileMeta("a", huge), FileMeta("b", huge)))))
        assertNotNull(OfferValidator.check(good.copy(files = listOf(FileMeta("a", OfferValidator.MAX_FILE_BYTES + 1)))))
        assertNotNull(OfferValidator.check(good.copy(files = listOf(FileMeta("a", -1)))))
        // The most files of the largest size still have a total that fits.
        assertTrue(Long.MAX_VALUE / OfferValidator.MAX_FILE_BYTES >= maxOf(OfferValidator.MAX_FILES, LocalSendReceiver.MAX_FILES))
    }

    @Test fun everyRouteNeedsItsDetails() {
        val aware = offer.copy(route = Route.AWARE, endpoint = null, wifi = WifiCredentials("beamover-sid", "0123456789abcdef"))
        assertNull(OfferValidator.check(aware))
        assertNotNull(OfferValidator.check(aware.copy(wifi = null)))
        assertNull(OfferValidator.check(aware.copy(route = Route.BLUETOOTH, wifi = null)))
        assertNull(OfferValidator.check(BeamOverMessage.ChannelReady("sid", 0x81)))
        assertNotNull(OfferValidator.check(BeamOverMessage.ChannelReady("sid", 0)))
        val service = BeamOverMessage.PeerWifiReady("5e55", "08b83ef6-f6d6-4bc2-91ac-d126c81ac090")
        assertNull(OfferValidator.check(service))
        for (bad in listOf("", "short", "a".repeat(64), "with space 123", "dots.local.name")) assertNotNull(OfferValidator.check(service.copy(service = bad)), bad)
    }

    @Test fun groupOwnerDetailsAreChecked() {
        val wifi = WifiCredentials("DIRECT-ab-BeamOver", "12345678", null, 5745, "aa:bb:cc:00:11:22")
        val ready = BeamOverMessage.HotspotReady("sid", wifi, TcpEndpoint(listOf("192.168.49.1"), 40000))
        assertNull(OfferValidator.check(ready))
        assertNotNull(OfferValidator.check(ready.copy(wifi = wifi.copy(owner = "aa:bb"))))
        assertNotNull(OfferValidator.check(ready.copy(wifi = wifi.copy(frequency = 12))))
        assertNull(OfferValidator.check(ready.copy(wifi = wifi.copy(linkLocal = "fe80::1c2b:3aff:fe4d:5e6f"))))
        assertNotNull(OfferValidator.check(ready.copy(wifi = wifi.copy(linkLocal = "2001:db8::1"))))
        assertNotNull(OfferValidator.check(ready.copy(wifi = wifi.copy(linkLocal = "fe80::1%wlan0"))))
    }

    @Test fun shortTextsStayAsTheyAre() {
        val text = BeamOverMessage.Text("Hallo", "<b>Hallo</b>")
        assertSame(text, OfferValidator.clamp(text))
    }

    @Test fun longTextsLoseTheirFormattingFirst() {
        val plain = "a".repeat(OfferValidator.MAX_TEXT_CHARS - 10)
        val clamped = OfferValidator.clamp(BeamOverMessage.Text(plain, "<b>$plain</b>"))
        assertEquals(plain, clamped.plain)
        assertNull(clamped.html)
    }

    @Test fun hugeTextsAreCutWithoutSplittingACharacter() {
        val plain = "a".repeat(OfferValidator.MAX_TEXT_CHARS - 1) + "😀" + "b".repeat(100)
        val clamped = OfferValidator.clamp(BeamOverMessage.Text(plain))
        assertTrue(clamped.plain.length <= OfferValidator.MAX_TEXT_CHARS)
        assertFalse(clamped.plain.last().isHighSurrogate())
    }
}
