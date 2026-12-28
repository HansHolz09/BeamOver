package dev.hansholz.beamover.transfer

import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.core.Caps
import dev.hansholz.beamover.core.DeviceRule
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.core.FileMeta
import dev.hansholz.beamover.core.Ids
import dev.hansholz.beamover.core.PeerInfo
import dev.hansholz.beamover.core.Platform
import dev.hansholz.beamover.core.Route
import dev.hansholz.beamover.core.TcpEndpoint
import dev.hansholz.beamover.failureOf
import dev.hansholz.beamover.files.History
import dev.hansholz.beamover.files.IncomingSpace
import dev.hansholz.beamover.identity.Answer
import dev.hansholz.beamover.identity.MemoryPrefs
import dev.hansholz.beamover.identity.ReceivePolicy
import dev.hansholz.beamover.net.Capabilities
import dev.hansholz.beamover.net.RouteStore
import java.net.ServerSocket
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class FileReceiverTest {
    private val app = FakeApp()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val policy = ReceivePolicy(MemoryPrefs()) { 1_800_000_000_000L }
    private val told = mutableListOf<Pair<String, BeamOverMessage.Failure>>()
    private val receiver = FileReceiver(
        app, scope, policy, History(app), Capabilities(app), RouteStore(app), NoScan, RadioLock(ownId = { "bb" }), IncomingSpace { it <= 5_000 },
        tell = { peer, failure -> synchronized(told) { told += peer.id to failure } },
    )
    private val phone = PeerInfo(id = "aa", name = "Phone", platform = Platform.ANDROID, caps = Caps(l2cap = true, resume = true))
    /** Takes connections and never answers. */
    private val silent = ServerSocket(0)

    @AfterTest fun end() {
        scope.cancel()
        silent.close()
    }

    private fun offer(size: Long = 3_000, port: Int = silent.localPort) = BeamOverMessage.Offer(
        Ids.session(), Ids.streamKey(), listOf(FileMeta("film.mov", size)), Route.LAN, TcpEndpoint(listOf("127.0.0.1"), port),
    )

    private fun test(block: suspend () -> Unit) = runBlocking { withTimeout(20_000.milliseconds) { block() } }

    private suspend fun card(phase: Phase, from: String = "Phone") =
        receiver.incoming.first { list -> list.any { it.from == from && it.state.phase == phase } }.first { it.from == from && it.state.phase == phase }

    private suspend fun accept(from: String = "Phone") = receiver.answer(card(Phase.ASK, from).sessionId, Answer.ACCEPT_ONCE)

    @Test fun afterAFailedLanTheOfferMayComeOverAnotherLink() = test {
        val lan = Inbound(phone, "111111")
        val first = offer(port = ServerSocket(0).use { it.localPort })
        receiver.onOffer(lan, first)
        accept()
        assertEquals(Route.LAN, assertIs<BeamOverMessage.NeedHotspot>(lan.sent.receive()).failed)
        // The old link closes while the offer over the new one is on its way.
        lan.isClosed = true
        delay(700.milliseconds)
        val bluetooth = Inbound(phone, "222222")
        receiver.onOffer(bluetooth, first.copy(route = Route.BLUETOOTH, endpoint = null))
        // Nobody is asked again. There is no Bluetooth here, so the next thing to hear is that this did not work either.
        assertEquals(Route.BLUETOOTH, assertIs<BeamOverMessage.NeedHotspot>(bluetooth.sent.receive()).failed)
        assertEquals("222222", receiver.incoming.value.single().state.check?.code)
        assertTrue(lan.sent.isEmpty)
    }

    @Test fun theSenderMayEndItOverAnyLinkButNobodyElse() = test {
        val offer = offer()
        receiver.onOffer(Inbound(phone), offer)
        accept()
        card(Phase.CONNECTING)
        val failure = failureOf(offer.sessionId, FailureCode.CANCELLED_BY_SENDER)
        receiver.onFailure(Inbound(phone.copy(id = "dd")), failure)
        assertTrue(receiver.isBusy)
        receiver.onFailure(Inbound(phone), failure)
        assertTrue(!receiver.isBusy)
        card(Phase.FAILED)
    }

    @Test fun aCancelWithoutALinkGoesOverANewOne() = test {
        val link = Inbound(phone)
        val offer = offer()
        receiver.onOffer(link, offer)
        accept()
        val card = card(Phase.CONNECTING)
        link.isClosed = true
        receiver.cancelIncoming(card.sessionId)
        while (synchronized(told) { told.isEmpty() }) delay(10.milliseconds)
        assertEquals("aa" to failureOf(offer.sessionId, FailureCode.CANCELLED_BY_RECEIVER), told.single())
    }

    @Test fun twoOffersThatOnlyFitOneByOneAreNotBothTaken() = test {
        val first = Inbound(phone)
        val second = Inbound(phone.copy(id = "dd", name = "Tablet"))
        receiver.onOffer(first, offer())
        receiver.onOffer(second, offer())
        accept()
        card(Phase.CONNECTING)
        // Asked before the other one was accepted.
        accept("Tablet")
        assertEquals(FailureCode.NO_SPACE.wire, assertIs<BeamOverMessage.Failure>(second.sent.receive()).code)
        // Its end makes room again.
        receiver.cancelIncoming(card(Phase.CONNECTING).sessionId)
        val third = Inbound(phone.copy(id = "ee", name = "Other"))
        receiver.onOffer(third, offer())
        accept("Other")
        card(Phase.CONNECTING, "Other")
    }

    private suspend fun Inbound.refusal() = assertIs<BeamOverMessage.Failure>(withTimeout(5_000.milliseconds) { sent.receive() }).code

    @Test fun theFilesInQuestionCannotBeSwapped() = test {
        val link = Inbound(phone)
        val offer = offer()
        receiver.onOffer(link, offer)
        val asked = card(Phase.ASK)
        val other = offer.copy(files = listOf(FileMeta("film.apk", 4_000)))
        receiver.onOffer(link, other)
        assertEquals(FailureCode.DECLINED.wire, link.refusal())
        receiver.answer(asked.sessionId, Answer.ACCEPT)
        // Nor does it come back as a new question.
        receiver.onOffer(link, other)
        assertEquals(FailureCode.DECLINED.wire, link.refusal())
        assertFalse(receiver.incoming.value.any { it.state.phase == Phase.ASK })
        assertNull(policy.known.value.rule("aa"))
    }

    @Test fun theSameOfferOverANewLinkIsAskedWithItsCode() = test {
        val offer = offer()
        val old = Inbound(phone, "111111")
        receiver.onOffer(old, offer)
        card(Phase.ASK)
        receiver.onOffer(Inbound(phone, "222222"), offer)
        receiver.incoming.first { list -> list.singleOrNull()?.let { it.state.phase == Phase.ASK && it.state.check?.code == "222222" } == true }
        accept()
        card(Phase.CONNECTING)
    }

    @Test fun oneQuestionPerDevice() = test {
        val link = Inbound(phone)
        receiver.onOffer(link, offer())
        card(Phase.ASK)
        receiver.onOffer(link, offer())
        assertEquals(FailureCode.BUSY.wire, link.refusal())
        // It starts anew after its connection broke.
        link.isClosed = true
        val again = Inbound(phone)
        receiver.onOffer(again, offer(size = 4_000))
        receiver.incoming.first { list -> list.any { it.state.phase == Phase.ASK && it.files.single().size == 4_000L } }
        assertTrue(again.sent.isEmpty)
    }

    @Test fun strangersCannotFillThePlacesOfAKnownDevice() = test {
        repeat(8) { receiver.onOffer(Inbound(phone.copy(id = "e$it", name = "Stranger $it")), offer()) }
        val ninth = Inbound(phone.copy(id = "f0", name = "Stranger 8"))
        receiver.onOffer(ninth, offer())
        assertEquals(FailureCode.BUSY.wire, ninth.refusal())
        policy.updateKnown { known, now -> known.with("aa", "Phone", DeviceRule.ASK, now) }
        receiver.onOffer(Inbound(phone), offer())
        card(Phase.ASK)
    }
}
