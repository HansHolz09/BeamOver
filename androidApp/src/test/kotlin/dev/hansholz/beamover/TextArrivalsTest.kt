package dev.hansholz.beamover

import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.core.PeerInfo
import dev.hansholz.beamover.core.Platform
import dev.hansholz.beamover.core.TextAlerts
import dev.hansholz.beamover.files.History
import dev.hansholz.beamover.files.IncomingSpace
import dev.hansholz.beamover.files.ReceivedItem
import dev.hansholz.beamover.identity.ReceivePolicy
import dev.hansholz.beamover.localsend.DeviceInfo
import dev.hansholz.beamover.localsend.DeviceType
import dev.hansholz.beamover.localsend.LocalSend
import dev.hansholz.beamover.localsend.LocalSendInbox
import dev.hansholz.beamover.localsend.ReceivedText
import dev.hansholz.beamover.net.control.InboundLink
import dev.hansholz.beamover.transfer.FakeApp
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Both ways a text comes in, with the real history and rules. */
class TextArrivalsTest {
    private val app = FakeApp()
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val policy = ReceivePolicy(app)
    private val copied = ArrayList<String?>()
    private val history = History(app, autoCopy = { copied += it.plain })
    private var now = 1_000L
    private val arrivals = TextArrivals(history) { now }
    private val beamOver = TextInbox(scope, policy, arrivals)
    private val localSend = LocalSendInbox(
        scope, history, policy, IncomingSpace { true }, desk = { null }, tls = { null }, lan = { null }, onChange = {}, wakeTicker = {},
        textArrived = { arrivals.arrived(it) },
    )
    private val announced = ArrayList<ReceivedItem>().also { list ->
        scope.launch(start = CoroutineStart.UNDISPATCHED) { arrivals.announced.collect { list += it } }
    }

    @AfterTest fun stop() = scope.cancel()

    private class Link(id: String) : InboundLink {
        override val peer = PeerInfo(id = id, name = "Stranger", platform = Platform.ANDROID)
        override val code = "111111"
        override val isClosed = false
        var shown = 0
        override suspend fun send(message: BeamOverMessage) = Unit
        override fun shown() { shown++ }
    }

    private fun overBeamOver(id: String, text: String = "hello") = Link(id).also { beamOver.receive(it, BeamOverMessage.Text(text, null)) }

    private fun overLocalSend(address: String, text: String = "hello") = localSend.onText(
        ReceivedText(DeviceInfo.local("Stranger", "Test", DeviceType.MOBILE, "", LocalSend.DEFAULT_PORT, https = false), address, "", verified = false, text),
    )

    @Test fun aStrangersTextsOverTheLimitAreOnlyInTheHistory() {
        repeat(TextAlerts.PER_STRANGER) { assertEquals(1, overBeamOver("aa").shown) }
        assertEquals(0, overBeamOver("aa", "one more").shown, "an unseen text explains no handshake")
        assertEquals(TextAlerts.PER_STRANGER, announced.size)
        assertEquals("one more", history.items.value.first().plain)
        assertEquals(1, overBeamOver("bb").shown, "others still get through")
        now += TextAlerts.WINDOW_MILLIS
        assertEquals(1, overBeamOver("aa").shown)
    }

    @Test fun localSendIsLimitedToo() {
        repeat(TextAlerts.PER_STRANGER + 1) { assertTrue(overLocalSend("192.168.0.2", "text $it"), "it did arrive") }
        assertEquals(TextAlerts.PER_STRANGER, announced.size)
        assertEquals("text ${TextAlerts.PER_STRANGER}", history.items.value.first().plain)
    }

    @Test fun whatIsOverTheLimitIsNotCopied() {
        repeat(TextAlerts.PER_STRANGER) { overBeamOver("aa", "$it"); overLocalSend("192.168.0.2", "$it") }
        assertEquals(2 * TextAlerts.PER_STRANGER, copied.size)
        overBeamOver("aa", "one more")
        overLocalSend("192.168.0.2", "one more")
        assertEquals(2 * TextAlerts.PER_STRANGER, copied.size)
        overBeamOver("bb", "from another one")
        assertEquals("from another one", copied.last())
    }

    @Test fun bothCountTogether() {
        repeat(TextAlerts.IN_TOTAL) { if (it % 2 == 0) overBeamOver("id$it") else overLocalSend("192.168.0.$it") }
        assertEquals(TextAlerts.IN_TOTAL, announced.size)
        assertEquals(0, overBeamOver("new").shown)
        overLocalSend("192.168.1.1")
        assertEquals(TextAlerts.IN_TOTAL, announced.size)
    }

    @Test fun knownDevicesAreNotLimited() {
        policy.reached("friend", "Friend")
        repeat(TextAlerts.IN_TOTAL + 5) { assertEquals(1, overBeamOver("friend").shown) }
    }
}
