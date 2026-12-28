package dev.hansholz.beamover.ui

import dev.hansholz.beamover.transfer.Phase
import dev.hansholz.beamover.transfer.TransferState
import dev.hansholz.beamover.ui.dust.DustTiming
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HapticsTest {
    private val good = VibratorFacts(hasVibrator = true, amplitudeControl = true, primitives = true, clickMs = 12, tickMs = 6, resonanceHz = 160f, qFactor = 15f)

    @Test
    fun goodMotorsPass() {
        assertTrue(good.goodEnough())
        // Android 11 tells no durations, and many good phones keep their mechanics to themselves.
        assertTrue(good.copy(clickMs = null, tickMs = null, resonanceHz = null, qFactor = null).goodEnough())
        assertTrue(good.copy(resonanceHz = Float.NaN, qFactor = Float.NaN).goodEnough())
        assertTrue(good.copy(resonanceHz = 0f, qFactor = 0f).goodEnough())
    }

    @Test
    fun cheapMotorsDoNot() {
        assertFalse(good.copy(hasVibrator = false).goodEnough())
        assertFalse(good.copy(amplitudeControl = false).goodEnough())
        assertFalse(good.copy(primitives = false).goodEnough())
        assertFalse(good.copy(clickMs = 100).goodEnough(), "a click that buzzes")
        assertFalse(good.copy(tickMs = 80).goodEnough(), "a tick that buzzes")
        assertFalse(good.copy(clickMs = 0).goodEnough(), "supported, yet without a duration")
        assertFalse(good.copy(resonanceHz = 20f).goodEnough())
        assertFalse(good.copy(resonanceHz = 100f, qFactor = 60f).goodEnough(), "rings on for long")
    }

    @Test
    fun envelopesOutweighEstimatesButNotTheBasics() {
        val slow = good.copy(clickMs = 100, tickMs = 100, envelopes = true)
        assertTrue(slow.goodEnough())
        assertFalse(slow.copy(primitives = false).goodEnough())
        assertFalse(slow.copy(amplitudeControl = false).goodEnough())
    }

    @Test
    fun burstIsFeltOnce() {
        val c = Coalescer()
        assertEquals(1, (0L until 900 step 50).count { c.admit(Signal.TEXT, it) })
        assertTrue(c.admit(Signal.TEXT, 1_000))
    }

    @Test
    fun onlyMoreImportantSignalsCutIn() {
        val c = Coalescer()
        assertTrue(c.admit(Signal.CONNECTED, 0))
        assertTrue(c.admit(Signal.LANDED, 50))
        assertFalse(c.admit(Signal.DUST, 100))
        assertTrue(c.admit(Signal.QUESTION, 150))
        assertFalse(c.admit(Signal.FAILED, 200))
        assertTrue(c.admit(Signal.DUST, 5_000))
    }

    @Test
    fun rateIsLimitedButDustLeavesRoomForOffers() {
        val c = Coalescer()
        repeat(8) { assertTrue(c.admit(Signal.DUST, it * 1_250L)) }
        assertTrue(c.admit(Signal.QUESTION, 8_800))
        val d = Coalescer()
        val kinds = listOf(Signal.LANDED, Signal.TEXT)
        assertEquals(Coalescer.MAX_IN_WINDOW, (0 until 14).count { d.admit(kinds[it % 2], it * 700L) })
        assertTrue(d.admit(Signal.LANDED, 10_700))
    }

    @Test
    fun answerToTouchStandsForTheSignal() {
        val c = Coalescer()
        c.felt(Signal.FAILED, 0) // Reject
        assertFalse(c.admit(Signal.FAILED, 900))
        c.felt(Signal.CONNECTED, 10_000) // Confirm
        assertFalse(c.admit(Signal.CONNECTED, 10_100))
        assertTrue(c.admit(Signal.LANDED, 10_200))
    }

    private fun state(phase: Phase, progress: Float? = null) = TransferState(phase, "", progress)
    private fun TransferBeats.see(vararg states: Pair<String, TransferState>) = update(mapOf(*states))

    @Test
    fun fileSend() {
        val b = TransferBeats(incoming = false)
        assertNull(b.see())
        assertNull(b.see("a" to state(Phase.CONNECTING)))
        assertNull(b.see("a" to state(Phase.WAITING)))
        assertEquals(Signal.CONNECTED, b.see("a" to state(Phase.TRANSFERRING, 0f)))
        assertNull(b.see("a" to state(Phase.TRANSFERRING, 0.5f)))
        // Another route: it starts over, which is no news.
        assertNull(b.see("a" to state(Phase.WAITING)))
        assertNull(b.see("a" to state(Phase.TRANSFERRING, 0f)))
        assertEquals(Signal.LANDED, b.see("a" to state(Phase.DONE)))
        assertNull(b.see("a" to state(Phase.DONE)))
        assertNull(b.see("a" to state(Phase.CONNECTING)))
        assertEquals(Signal.CONNECTED, b.see("a" to state(Phase.TRANSFERRING, 0f)))
        assertEquals(Signal.FAILED, b.see("a" to state(Phase.FAILED)))
    }

    @Test
    fun textSendIsASmallLanding() {
        val b = TransferBeats(incoming = false)
        b.see()
        assertNull(b.see("a" to state(Phase.TRANSFERRING)))
        assertEquals(Signal.SENT, b.see("a" to state(Phase.DONE)))
    }

    @Test
    fun offers() {
        val b = TransferBeats(incoming = true)
        b.see()
        assertEquals(Signal.QUESTION, b.see("a" to state(Phase.ASK)))
        assertNull(b.see("a" to state(Phase.ASK)))
        assertNull(b.see("a" to state(Phase.CONNECTING)), "Accept was felt already")
        assertNull(b.see("a" to state(Phase.TRANSFERRING, 0f)))
        assertEquals(Signal.LANDED, b.see("a" to state(Phase.DONE)))
        assertEquals(Signal.CONNECTED, b.see("a" to state(Phase.DONE), "b" to state(Phase.CONNECTING)), "from a paired device")
        assertNull(b.see("b" to state(Phase.TRANSFERRING, 0f)))
        assertEquals(Signal.QUESTION, b.see("b" to state(Phase.DONE), "c" to state(Phase.ASK)), "the more important of two")
    }

    @Test
    fun ownCancelIsNotAFailure() {
        val b = TransferBeats(incoming = false)
        b.see()
        assertFalse(b.dismiss("a"), "nothing runs")
        b.see("a" to state(Phase.CONNECTING))
        assertTrue(b.dismiss("a"))
        assertFalse(b.dismiss("a"), "only once")
        assertNull(b.see("a" to state(Phase.FAILED)))
        b.see("a" to state(Phase.CONNECTING))
        assertEquals(Signal.FAILED, b.see("a" to state(Phase.FAILED)), "the next one is news again")
    }

    @Test
    fun whatWasThereAtFirstIsNoNews() {
        assertNull(TransferBeats(incoming = true).see("a" to state(Phase.ASK), "b" to state(Phase.DONE)))
    }

    @Test
    fun patternsSayWhatTheyMean() {
        val landing = Signal.LANDED.beats.map { it.scale }
        assertEquals(landing.sorted(), landing, "a landing rises")
        assertTrue(Signal.FAILED.beats.first().scale > Signal.FAILED.beats.last().scale)
        val dust = Signal.DUST.beats
        assertEquals(dust.map { it.scale }.sortedDescending(), dust.map { it.scale }, "dust fades")
        assertTrue(dust.all { it.scale in 0.05f..0.3f })
        assertTrue(Signal.DUST.lengthMs / 1000.0 in DustTiming.Drift.dissolveEnd..DustTiming.Drift.total)
        assertTrue(Signal.entries.all { s -> s.beats.drop(1).all { it.delayMs >= 40 } }, "beats stay apart")
    }
}
