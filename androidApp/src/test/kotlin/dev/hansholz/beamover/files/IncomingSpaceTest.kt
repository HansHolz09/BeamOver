package dev.hansholz.beamover.files

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IncomingSpaceTest {
    private var free = 5_000L
    private val space = IncomingSpace { it <= free }

    @Test fun twoThatOnlyFitOneByOneAreNotBothTaken() {
        assertTrue(space.reserve("a", 3_000))
        assertFalse(space.fits(3_000))
        assertFalse(space.reserve("b", 3_000))
        assertTrue(space.reserve("c", 2_000))
        space.release("c")
        // What has arrived is gone from the free space already.
        free -= 2_000
        space.missing("a", 1_000)
        assertTrue(space.fits(2_000))
        assertFalse(space.fits(2_001))
        space.release("a")
        assertTrue(space.reserve("b", 3_000))
    }

    @Test fun progressAfterTheEndReservesNothing() {
        space.reserve("a", 3_000)
        space.release("a")
        space.missing("a", 3_000)
        assertTrue(space.fits(5_000))
    }
}
