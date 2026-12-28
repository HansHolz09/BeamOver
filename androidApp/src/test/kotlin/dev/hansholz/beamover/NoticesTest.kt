package dev.hansholz.beamover

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The file itself: the apps show it as it is. */
class NoticesTest {
    private val notices = Notices.parse(File("../${Notices.ASSET}").readText())

    @Test fun everyLicenseComesWithItsText() {
        assertEquals(notices.works.mapTo(HashSet()) { it.license }, notices.licenses.mapTo(HashSet<String?>()) { it.title })
        assertTrue(notices.licenses.all { it.text.length > 1_000 })
    }

    @Test fun showsWhatIsInThisAppOnly() {
        val titles = notices.works.map { it.title }
        assertContains(titles, "Google Sans Flex")
        assertTrue("Apache Harmony" !in titles, "only in the Apple apps")
        assertEquals(titles.distinct(), titles)
    }

    @Test fun textsAreCompleteAndPlain() {
        val logo = notices.works.single { it.title == "LocalSend logo" }
        assertContains(logo.text, "Tien Nam Do")
        assertContains(logo.text, "not affiliated")
        for (notice in notices.works + notices.licenses) {
            assertTrue("**" !in notice.text && "](" !in notice.text && "`" !in notice.text, notice.title)
        }
        assertTrue(notices.licenses.last().text.endsWith("DEALINGS IN THE FONT SOFTWARE."))
    }
}
