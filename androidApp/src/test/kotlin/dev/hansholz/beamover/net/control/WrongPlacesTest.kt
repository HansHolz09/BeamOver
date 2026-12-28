package dev.hansholz.beamover.net.control

import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.core.FailureCode
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class WrongPlacesTest {
    @Test fun aPlaceIsWrongForOneKeyAndAFewMinutes() {
        var now = 1_000L
        val wrong = WrongPlaces<String>(clock = { now })
        wrong.add("aabbccdd", "11:22")
        assertTrue(wrong.has("aabbccdd", "11:22"))
        assertFalse(wrong.has("aabbccdd", "33:44"))
        assertFalse(wrong.has("eeff0011", "11:22"))
        now += 10 * 60_000
        assertFalse(wrong.has("aabbccdd", "11:22"))
    }

    @Test fun whereAnotherDeviceAnswersTheNextPlaceIsTriedOnce() = runBlocking {
        val tried = mutableListOf<String>()
        suspend fun open(place: String): String {
            tried += place
            if (place != "friend") throw CodedException(FailureCode.WRONG_DEVICE)
            return place
        }
        assertEquals("friend", orElsewhere("impostor", { "friend" }, ::open))
        assertFailsWith<CodedException> { orElsewhere("impostor", { null }, ::open) }
        assertFailsWith<CodedException> { orElsewhere("impostor", { "impostor 2" }, ::open) }
        assertEquals(listOf("impostor", "friend", "impostor", "impostor", "impostor 2"), tried)
        assertFailsWith<IOException> { orElsewhere("friend", { error("only for a wrong device") }) { throw IOException("out of range") } }
        Unit
    }
}
