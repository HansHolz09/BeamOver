package dev.hansholz.beamover.files

import kotlin.test.Test
import kotlin.test.assertEquals

class NameClaimsTest {
    private val claims = NameClaims()
    private fun claim(name: String, vararg taken: String, folder: String = "Download/BeamOver/") = claims.claim(folder, name) { it in taken }

    @Test fun takenNamesGetTheNextNumberBeforeTheExtension() {
        assertEquals("a.bin", claim("a.bin", "b.bin").name)
        assertEquals("b (3).bin", claim("b.bin", "b.bin", "b (2).bin").name)
    }

    @Test fun filesAtTheSameTimeNeverShareAName() {
        val first = claim("a.bin")
        assertEquals("a (2).bin", claim("a.bin").name)
        assertEquals("A (3).bin", claim("A.bin").name, "the storage does not tell cases apart")
        assertEquals("a.bin", claim("a.bin", folder = "Download/BeamOver/sub/").name)
        first.release()
        assertEquals("a.bin", claim("a.bin").name)
    }
}
