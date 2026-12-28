package dev.hansholz.beamover.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AnimatedRowsTest {
    private fun rows(items: String) = AnimatedRows(items.toList()) { it }

    /** Leaving rows in lower case. */
    private fun AnimatedRows<Char>.shown() = rows.joinToString("") { if (it.stays) "${it.item}" else it.item.lowercase() }

    @Test fun aRemovedRowKeepsItsPlaceUntilItHasFoldedAway() {
        val rows = rows("ABCD")
        rows.follow("ACD".toList(), 20)
        assertEquals("AbCD", rows.shown())
        rows.follow("CD".toList(), 20)
        assertEquals("abCD", rows.shown())
        rows.dropGone()
        assertEquals("abCD", rows.shown(), "still visible")
    }

    @Test fun theLastRowFoldsAwayToo() {
        val rows = rows("A")
        rows.follow(emptyList(), 20)
        assertEquals("a", rows.shown())
        rows.follow("BC".toList(), 20)
        assertEquals("aBC", rows.shown())
        rows.follow("BCA".toList(), 20)
        assertEquals("BCA", rows.shown(), "picked again meanwhile")
    }

    @Test fun manyNewRowsComeInParts() {
        val rows = rows("A")
        assertTrue(rows.follow(('A'..'J').toList(), 4))
        assertEquals("ABCDE", rows.shown())
        assertTrue(rows.follow(('A'..'J').toList(), 4))
        assertFalse(rows.follow(('A'..'J').toList(), 4))
        assertEquals("ABCDEFGHIJ", rows.shown())
    }

    @Test fun whatIsThereAtFirstIsNotAnimated() {
        assertTrue(rows("AB").rows.all { it.visibility.isIdle && it.visibility.currentState })
        assertFalse(rows("A").apply { follow("AB".toList(), 20) }.rows.last().visibility.isIdle)
    }
}
