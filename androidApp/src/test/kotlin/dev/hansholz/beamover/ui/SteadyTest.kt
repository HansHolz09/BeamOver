package dev.hansholz.beamover.ui

import androidx.compose.ui.text.AnnotatedString
import dev.hansholz.beamover.transfer.CodeCheck
import dev.hansholz.beamover.transfer.IncomingTransfer
import dev.hansholz.beamover.transfer.Phase
import dev.hansholz.beamover.transfer.TransferState
import dev.hansholz.beamover.ui.received.shown
import dev.hansholz.beamover.ui.theme.card
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SteadyTest {
    private val moving = TransferState(Phase.TRANSFERRING, "41 %", 0.41f)

    @Test
    fun onlyProgressAndItsTextAreIgnored() {
        assertTrue(SteadyState.equivalent(moving, moving.copy(detail = "42 %", progress = 0.42f)))
        assertTrue(SteadyState.equivalent(null, null))
        assertFalse(SteadyState.equivalent(null, moving))
        assertFalse(SteadyState.equivalent(moving, null))
        assertFalse(SteadyState.equivalent(moving, moving.copy(note = "via Bluetooth")))
        assertFalse(SteadyState.equivalent(moving, moving.copy(check = CodeCheck("123456"))))
        assertFalse(SteadyState.equivalent(moving, TransferState(Phase.DONE, "Sent")))
        assertFalse(SteadyState.equivalent(moving.copy(progress = null), moving))
        assertFalse(SteadyState.equivalent(TransferState(Phase.WAITING, "a"), TransferState(Phase.WAITING, "b")))
    }

    @Test
    fun cardsChangeWithEverythingElse() {
        val card = IncomingTransfer("1", "Mac", emptyList(), moving)
        val further = card.copy(state = moving.copy(progress = 0.9f))
        assertTrue(SteadyCards.equivalent(listOf(card), listOf(further)))
        assertFalse(SteadyCards.equivalent(listOf(card), listOf(card, card.copy(sessionId = "2"))))
        assertFalse(SteadyCards.equivalent(listOf(card), listOf(further.copy(sessionId = "2"))))
        assertFalse(SteadyCards.equivalent(listOf(card), listOf(card.copy(state = TransferState(Phase.DONE, "Saved")))))
    }

    @Test
    fun aCardLaysOutOnlyTheStartOfALongText() {
        val short = AnnotatedString("one\ntwo")
        assertSame(short, short.shown(6))
        // One line more than the card has room for, so that it still ends in an ellipsis.
        assertEquals("1\n2\n3\n4\n5\n6\n7\n…", AnnotatedString((1..100).joinToString("\n")).shown(6).text)
        assertEquals(4_202, AnnotatedString("x".repeat(100_000)).shown(6).length)
        // No half of an emoji at the cut.
        assertEquals(4_201, AnnotatedString("x" + "😀".repeat(50_000)).shown(6).length)
        val long = AnnotatedString("x".repeat(100_000))
        assertSame(long, long.shown(Int.MAX_VALUE))
    }
}
