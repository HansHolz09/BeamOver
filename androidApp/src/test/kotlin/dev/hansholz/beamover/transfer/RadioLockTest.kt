package dev.hansholz.beamover.transfer

import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.core.FailureCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class RadioLockTest {
    private val radio = RadioLock(ownId = { "bb" })
    private fun send(to: String?) = RadioUser(isSend = true, to)
    private fun receive(from: String) = RadioUser(isSend = false, from)

    @Test fun anotherTransferIsWaitedForOnlySoLong() = runBlocking {
        assertTrue(radio.tryLock(receive("cc")))
        var waits = 0
        val e = assertFailsWith<CodedException> { radio.lock(receive("dd"), limitMs = 200) { waits++ } }
        assertEquals(FailureCode.BUSY, e.code)
        assertEquals(1, waits)
        radio.unlock()
        assertFalse(radio.busy.value)
        assertFalse(radio.lock(receive("dd")) { waits++ })
        assertEquals(1, waits)
    }

    @Test fun ourOwnSendToTheSameDeviceIsWaitedForUntilItEnds() = runBlocking {
        val sending = send(null)
        radio.tryLock(sending)
        sending.peerId = "aa"
        val receiving = async { radio.lock(receive("aa"), limitMs = 200) {} }
        delay(700.milliseconds)
        assertTrue(receiving.isActive)
        radio.unlock()
        assertFalse(receiving.await(), "the send did not get through, so the offer is still good")
        assertTrue(radio.isReceivingFrom("aa"))
    }

    @Test fun afterOurSendGotThroughTheOfferIsOutOfDate() = runBlocking {
        val sending = send("aa")
        radio.tryLock(sending)
        val receiving = async { radio.lock(receive("aa")) {} }
        delay(200.milliseconds)
        sending.isConnected = true
        radio.unlock()
        assertTrue(receiving.await())
    }

    @Test fun anImpatientReceiveDoesNotWaitForItsOwnDirection() = runBlocking<Unit> {
        radio.tryLock(send("aa"))
        assertFailsWith<CodedException> { radio.lock(receive("aa"), limitMs = 200, isPatient = false) {} }
    }

    /** Two devices that send to each other: only the one with the smaller id lets go, and gets the radio back afterwards. */
    @Test fun ofTwoCrossingSendsOneGivesWay() = runBlocking {
        assertTrue(radio.goesFirst("cc"))
        assertFalse(radio.goesFirst("aa"))
        val order = mutableListOf<String>()
        val sending = send("cc")
        radio.tryLock(sending)
        val receiving = launch {
            radio.lock(receive("cc"), isUrgent = true) {}
            order += "receive"
            delay(300.milliseconds)
            radio.unlock()
        }
        withTimeout(5_000.milliseconds) {
            radio.givesWay("cc").first { it }
            radio.unlock()
            radio.givesWay("cc").first { !it }
            radio.lock(sending) {}
        }
        order += "send"
        receiving.join()
        assertEquals(listOf("receive", "send"), order)
    }

    @Test fun aCancelledWaitLeavesNothingBehind() = runBlocking {
        radio.tryLock(send("cc"))
        val waiting = launch { radio.lock(receive("cc"), isUrgent = true) {} }
        withTimeout(5_000.milliseconds) { radio.givesWay("cc").first { it } }
        waiting.cancelAndJoin()
        assertFalse(radio.givesWay("cc").first())
        radio.unlock()
        assertTrue(radio.tryLock(receive("cc")))
    }
}
