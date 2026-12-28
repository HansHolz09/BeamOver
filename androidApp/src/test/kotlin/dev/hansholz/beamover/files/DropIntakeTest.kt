package dev.hansholz.beamover.files

import android.net.FakeUri
import android.provider.DocumentsContract
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DropIntakeTest {
    private val picture = FakeUri("shot.png")
    private val sheet = FakeUri("cells.xlsx")
    private val folder = DropPart(ClipPart(uri = FakeUri("photos")), DocumentsContract.Document.MIME_TYPE_DIR)
    private fun choose(vararg parts: DropPart) = DropIntake.choose(parts.toList())

    @Test fun aPictureWinsOverItsCaption() = assertEquals(
        Dropped(listOf(picture)),
        choose(DropPart(ClipPart("A caption", "<p>A caption</p>", picture, "shot.png"), "image/png")),
    )

    @Test fun cellsAreText() = assertEquals(
        Dropped(html = "cell"),
        choose(DropPart(ClipPart("cell", uri = sheet, name = "cells.xlsx"), "application/vnd.ms-excel")),
    )

    @Test fun filesWinOverOtherTexts() = assertEquals(
        Dropped(listOf(sheet)),
        choose(DropPart(ClipPart("a note")), DropPart(ClipPart(uri = sheet, name = "cells.xlsx"), "application/vnd.ms-excel")),
    )

    @Test fun foldersAreLeftOutAndCounted() {
        assertEquals(Dropped(listOf(picture), folders = 2), choose(folder, DropPart(ClipPart(uri = picture), "image/png"), folder))
        assertEquals(Dropped(folders = 1), choose(folder))
    }

    @Test fun formattingAndLinksStay() {
        assertEquals("<b>x</b>", choose(DropPart(ClipPart("x", "<b>x</b>"))).html)
        assertEquals("https://test/a", choose(DropPart(ClipPart(uri = FakeUri("a", scheme = "https")))).html)
    }

    @Test fun nothingUsable() {
        for (part in listOf(ClipPart(" "), ClipPart(intent = true), ClipPart(uri = FakeUri("x", scheme = "file")), ClipPart(uri = FakeUri("x", scheme = "intent"))))
            assertEquals(Dropped(), choose(DropPart(part)))
        assertNull(DropIntake.plain("<p> </p>"))
    }
}
