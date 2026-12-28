package dev.hansholz.beamover.ui

import androidx.compose.runtime.BroadcastFrameClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

class LiveProgressTest {
    private var now = 5_000_000_000L
    private val live = LiveProgress(TOTAL, clock = { now })

    private data class Figures(val percent: Int, val bytes: Long, val speed: Float, val left: Int?)

    private fun figures() = Figures(live.percent, live.bytes, live.bytesPerSecond, live.secondsLeft)

    private fun passes(millis: Long) { now += millis * 1_000_000 }

    /** Draws a frame every 16 ms and reports every 80 ms, as the engine does. Returns the times of new figures. */
    private fun run(seconds: Int, progressAt: (seconds: Float) -> Float?): List<Long> = runBlocking {
        val frames = BroadcastFrameClock()
        val loop = launch(frames, CoroutineStart.UNDISPATCHED) { live.animate() }
        val start = now
        val changes = ArrayList<Long>()
        var before = figures()
        var fraction = 0f
        var moved = 0
        for (frame in 0 until seconds * 1_000 / 16) {
            if (frame % 5 == 0) progressAt((now - start) / 1e9f)?.let(live::report)
            frames.sendFrame(now)
            yield()
            assertTrue(live.fraction >= fraction && live.percent >= before.percent && live.bytes >= before.bytes, "never backwards")
            if (live.fraction > fraction) moved++
            fraction = live.fraction
            if (figures() != before) changes += (now - start) / 1_000_000
            before = figures()
            passes(16)
        }
        glidingFrames = moved
        loop.cancel()
        changes
    }

    private var glidingFrames = 0

    @Test
    fun figuresChangeTogetherOnceASecondWhileTheBarGlides() {
        val changes = run(seconds = 10) { 0.05f + it * 0.05f }
        assertEquals(0L, changes.first(), "the first ones at once")
        assertTrue(changes.zipWithNext { a, b -> b - a }.all { it in 1_000..1_100 }, "$changes")
        assertTrue(changes.size in 9..10, "$changes")
        assertTrue(glidingFrames > 600, "$glidingFrames of 625 frames")
        assertEquals(live.percent, (live.bytes * 100 / TOTAL).toInt())
        assertNotNull(live.secondsLeft)
    }

    @Test
    fun theEndDoesNotWait() {
        live.report(0.4f)
        passes(300)
        live.report(0.9f)
        assertEquals(40, live.percent)
        live.finish()
        assertEquals(Figures(100, TOTAL, 0f, null), figures())
        live.report(0.95f)
        assertEquals(100, live.percent)
    }

    @Test
    fun allBytesOutCountsAsTheEnd() {
        live.report(0.4f)
        passes(100)
        live.report(1f)
        assertEquals(100, live.percent)
        assertEquals(TOTAL, live.bytes)
    }

    /** A transfer that starts over on another route reports less than before. */
    @Test
    fun survivesProgressThatFallsBack() {
        run(seconds = 6) { if (it < 3) 0.2f + it * 0.1f else it * 0.01f }
        assertTrue(live.percent in 47..50 && live.bytesPerSecond >= 0f && live.fraction > 0f)
    }

    @Test
    fun aStalledTransferShowsNoSpeed() {
        run(seconds = 3) { it * 0.1f }
        assertTrue(live.bytesPerSecond > 0f)
        val last = 0.29f
        live.report(last)
        assertTrue(live.percent < 29)
        run(seconds = 3) { null }
        assertEquals(0f, live.bytesPerSecond)
        assertNull(live.secondsLeft)
        assertEquals(29, live.percent)
    }

    private companion object {
        const val TOTAL = 1_000_000_000L
    }
}
