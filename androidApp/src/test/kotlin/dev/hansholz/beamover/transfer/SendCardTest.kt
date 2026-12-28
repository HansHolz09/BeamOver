package dev.hansholz.beamover.transfer

import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.core.BleLink
import dev.hansholz.beamover.core.PeerInfo
import dev.hansholz.beamover.core.Platform
import dev.hansholz.beamover.identity.Answer
import dev.hansholz.beamover.identity.MemoryPrefs
import dev.hansholz.beamover.identity.ReceivePolicy
import dev.hansholz.beamover.net.control.ControlLink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.channels.Channel

class SendCardTest {
    private val policy = ReceivePolicy(MemoryPrefs()) { 1_800_000_000_000L }
    private val shown = mutableListOf<TransferState>()
    private val card = SendCard(policy) { shown += it }
    private val connecting = TransferState(Phase.CONNECTING, "connecting")
    private val moving = TransferState(Phase.TRANSFERRING, "41 %", 0.41f)

    private class Link(id: String, name: String, override val code: String) : ControlLink {
        override val incoming = Channel<BeamOverMessage>()
        override val peer = PeerInfo(id = id, name = name, platform = Platform.IOS)
        override val quality: BleLink? = null
        override val viaLan = true
        override suspend fun open() = Unit
        override suspend fun send(message: BeamOverMessage) = Unit
        override fun close() = Unit
    }

    @Test fun aNewDeviceShowsItsCodeUntilTheEnd() {
        card.update(connecting)
        assertNull(shown.last().check)
        card.offering(Link("mac", "Mac", "123456"))
        card.update(connecting)
        card.answered()
        card.update(moving)
        // The transfer goes on over another link: the receiver's card has the code of that one, too.
        card.offering(Link("mac", "Mac", "654321"))
        card.update(TransferState(Phase.DONE, "sent"))
        assertEquals(listOf("123456", "123456", "654321"), shown.drop(1).map { it.check?.code })
    }

    @Test fun aKnownOneOnlyWhileItsUserIsAsked() {
        policy.reached("mac", "Mac")
        card.update(connecting)
        val link = Link("mac", "Mac", "123456")
        card.offering(link)
        card.update(connecting)
        assertNull(shown.last().check)
        card.waiting()
        assertEquals("123 456", shown.last().check?.spaced)
        card.answered()
        assertNull(shown.last().check)
        card.waiting()
        assertNull(shown.last().check, "the answer was faster")
        card.offering(link)
        card.waiting()
        assertNull(shown.last().check, "another route over the same link asks nobody again")
        card.offering(Link("mac", "Mac", "654321"))
        card.waiting()
        assertEquals("654321", shown.last().check?.code, "the receiver may have been restarted")
    }

    @Test fun aNamesakeIsMarked() {
        policy.answered("mom", "Mom's phone", Answer.ACCEPT, canTrust = true, proven = true)
        card.offering(Link("stranger", "Mom's phone", "123456"))
        card.update(connecting)
        assertEquals(CodeCheck("123456", isNamesake = true), shown.last().check)
    }
}
