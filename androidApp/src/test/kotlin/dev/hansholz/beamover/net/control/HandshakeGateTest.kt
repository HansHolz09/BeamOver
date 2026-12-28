package dev.hansholz.beamover.net.control

import dev.hansholz.beamover.crypto.SecureResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class HandshakeGateTest {
    private var now = 1_000_000L
    private val gate = HandshakeGate(isKnown = { it == "friend" }, clock = { now })
    private val reply = SecureResult.Reply(byteArrayOf(1))

    private fun test(block: suspend () -> Unit) = runBlocking { withTimeout(20_000.milliseconds) { block() } }

    /** Answered at once, or this fails. */
    private suspend fun knock(result: SecureResult = reply, then: HandshakeGate.Knock.() -> Unit = {}) {
        val knock = checkNotNull(gate.knock("address"))
        val answer = withTimeout(1_000.milliseconds) { knock.answer { result } }
        assertEquals(result is SecureResult.Reply, answer != null)
        knock.then()
        now += 10
    }

    @Test fun knownDevicesAndWhatTheUserSawDoNotWait() = test {
        repeat(20) {
            knock { established("friend") }
            knock { established("stranger"); shown() }
            knock(SecureResult.Failed)
        }
    }

    @Test fun whoTriesCodesUnseenIsSlowedDown() = test {
        repeat(9) { knock { established("stranger") } }
        val waiting = assertNotNull(gate.knock("address"))
        assertNull(gate.knock("address"), "one waits already")
        // Somebody else goes first, and the one that waited gets no answer.
        val friend = assertNotNull(gate.knock("friend's address"))
        assertNull(waiting.answer { error("not its turn") })
        assertNotNull(friend.answer { reply })
    }

    @Test fun aConnectionThatEndsWhileItWaitsLeavesItsPlace() = test {
        repeat(9) { knock() }
        val replaced = assertNotNull(gate.knock("address"))
        replaced.gone()
        assertNull(replaced.answer { error("gone") })
        val cancelled = assertNotNull(gate.knock("address"))
        runBlocking {
            val answering = async(start = CoroutineStart.UNDISPATCHED) { cancelled.answer { reply } }
            answering.cancel()
        }
        assertNotNull(gate.knock("address"))
    }

    @Test fun anAnswerThatWentOutCounts() = test {
        repeat(9) { knock { gone() } }
        assertNotNull(gate.knock("address"))
        assertNull(gate.knock("address"))
    }
}
