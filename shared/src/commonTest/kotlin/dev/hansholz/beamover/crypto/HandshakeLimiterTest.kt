package dev.hansholz.beamover.crypto

import kotlin.test.*

class HandshakeLimiterTest {
    private val minute = 60_000L
    private val limiter = HandshakeLimiter()

    private fun begin(now: Long, source: String = "stranger") = limiter.begin(now, source)

    /** A handshake that is answered. */
    private fun answered(now: Long, source: String = "stranger") = begin(now, source)!!.also { assertTrue(limiter.startAnswer(it)) }

    @Test fun nineAreFreeThenOneInFiveSeconds() {
        repeat(9) { assertEquals(0, answered(it.toLong()).delayMillis) }
        assertEquals(5_000 - 2, answered(10).delayMillis)
        assertNull(begin(11), "one is waiting already")
        assertEquals(0, begin(8 + 5_000 + 5_000)!!.delayMillis)
    }

    @Test fun theDelayCountsFromTheLastAnswer() {
        repeat(9) { answered(0) }
        assertEquals(4_000, answered(1_000).delayMillis)
        assertEquals(5_000, answered(5_000).delayMillis)
        assertEquals(0, answered(20_000).delayMillis)
    }

    @Test fun sixtyExplainedOnesAreFree() {
        repeat(60) { i -> answered(i.toLong(), "friend").let { assertEquals(0, it.delayMillis); limiter.explained(it) } }
        assertEquals(5_000 - 1, begin(60, "friend")!!.delayMillis)
    }

    @Test fun aKnownIdentityDoesNotBuyMoreCodes() {
        var now = 0L
        var codes = 0
        while (now < 10 * minute) {
            val attempt = begin(now)
            if (attempt != null) {
                now += attempt.delayMillis
                assertTrue(limiter.startAnswer(attempt))
                limiter.explained(attempt)
                codes++
            }
            now += 10
        }
        assertTrue(codes in 60..185, "$codes")
    }

    @Test fun strangersDoNotMakeKnownDevicesWaitForEachOther() {
        repeat(9) { answered(0) }
        repeat(20) { i -> answered(5_000L + i, "friend").let { assertEquals(0, it.delayMillis); limiter.explained(it) } }
    }

    @Test fun explainingTwiceCountsOnce() {
        val attempt = answered(0)
        repeat(100) { limiter.explained(attempt) }
        assertEquals(0, begin(1)!!.delayMillis)
    }

    @Test fun whoGotNoAnswerDoesNotCount() {
        repeat(100) { limiter.refused(begin(it.toLong())!!) }
        repeat(9) { assertEquals(0, answered(200).delayMillis) }
        val waiting = begin(200)!!
        assertEquals(5_000, waiting.delayMillis)
        limiter.refused(waiting)
        assertEquals(4_900, begin(300)!!.delayMillis, "the place is free again")
    }

    @Test fun bothBudgetsAreForgottenAfterTenMinutes() {
        repeat(9) { answered(it * minute) }
        assertTrue(answered(8 * minute).delayMillis > 0)
        assertEquals(0, answered(11 * minute).delayMillis)
        val later = 30 * minute
        repeat(60) { limiter.explained(answered(later)) }
        assertEquals(0, begin(later + 9 * minute)!!.delayMillis)
        assertEquals(5_000, begin(later + 9 * minute)!!.delayMillis)
        assertEquals(0, begin(later + 10 * minute)!!.delayMillis)
    }

    @Test fun oneAddressCannotKeepTheOnlyPlace() {
        repeat(9) { answered(0) }
        val stranger = begin(1_000)!!
        val friend = begin(2_000, "friend")!!
        assertEquals(3_000, friend.delayMillis, "the time the stranger was given")
        assertNull(begin(2_001), "it does not get it back")
        assertNull(begin(2_002, "other friend"), "first come, first served among equals")
        assertFalse(limiter.startAnswer(stranger))
        limiter.refused(stranger)
        assertTrue(limiter.startAnswer(friend))
    }

    @Test fun aKnownDeviceCannotKeepItEither() {
        repeat(60) { limiter.explained(answered(0, "known")) }
        val known = begin(0, "known")!!
        assertEquals(4_000, begin(1_000, "friend")!!.delayMillis)
        assertFalse(limiter.startAnswer(known))
    }

    @Test fun anAnswerOnItsWayIsNotTakenBack() {
        repeat(9) { answered(0) }
        // The timers of the platforms may be a little early.
        val stranger = begin(0)!!
        assertTrue(limiter.startAnswer(stranger))
        assertNull(begin(4_999, "friend"))
        assertEquals(5_000, begin(5_000, "friend")!!.delayMillis)
    }
}
