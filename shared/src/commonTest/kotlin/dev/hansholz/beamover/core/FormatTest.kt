package dev.hansholz.beamover.core

import dev.hansholz.beamover.localsend.DeviceInfo
import dev.hansholz.beamover.localsend.LocalSendFiles
import kotlin.test.*

class FormatTest {
    @Test fun fileNames() {
        assertEquals("passwd", Format.safeFileName("../../etc/passwd", "file"))
        assertEquals("file", Format.safeFileName("..", "file"))
        assertEquals("a (2).txt", Format.numbered("a.txt", 2))
    }

    @Test fun senderNamesLoseInvisibleCharacters() {
        // An unterminated override in the name would turn around the file name after it in "%1$s wants to send %2$s".
        assertEquals("Anna", Format.safeDisplayName(" Anna\u202E "))
        assertEquals("Mom's \"Phone\" <2>?", Format.safeDisplayName("Mom's \"Phone\"\u2066 <2>?\u0000"))
        assertEquals("", Format.safeDisplayName("\u202E\u200B"))
        assertEquals(Format.MAX_DISPLAY_NAME, Format.safeDisplayName("x".repeat(500)).length)
        assertEquals(Format.MAX_DISPLAY_NAME - 1, Format.safeDisplayName("x".repeat(Format.MAX_DISPLAY_NAME - 1) + "\uD83D\uDE00").length)
        assertEquals("Anna", DeviceInfo(alias = "Anna\u202E").displayName)
    }

    @Test fun fileNamesLoseInvisibleCharacters() {
        // A right-to-left override would show "invoice\u202Efdp.apk" as "invoicekpa.pdf".
        assertEquals("invoicefdp.apk", Format.safeFileName("invoice\u202Efdp.apk", "file"))
        assertEquals("abcdefgh.txt", Format.safeFileName("a\u200Eb\u200Fc\u2066d\u2069e\u061Cf\u200Bg\uFEFFh.txt", "file"))
        assertEquals("ab.txt", Format.safeFileName("a\u2028b\u0085.txt", "file"))
        assertEquals("file", Format.safeFileName("\u202E\u202C", "file"))
        // Joiners and everything visible stay: emoji sequences, Persian, umlauts.
        val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67.jpg"
        assertEquals(family, Format.safeFileName(family, "file"))
        assertEquals("\u0645\u06CC\u200C\u062E\u0648\u0627\u0647\u0645.pdf", Format.safeFileName("\u0645\u06CC\u200C\u062E\u0648\u0627\u0647\u0645.pdf", "file"))
        assertEquals("B\u00FCcher.pdf", Format.safeFileName("B\u00FCcher.pdf", "file"))
        assertEquals("Urlaub/invoicefdp.apk", LocalSendFiles.safeRelativePath("Url\u202Daub/invoice\u202Efdp.apk"))
    }

    @Test fun progress() {
        assertEquals(0.42, Format.fraction(420, 1_000))
        assertEquals(1.0, Format.fraction(1_200, 1_000))
        assertEquals(1.0, Format.fraction(0, 0))
        assertEquals(0.0, Format.fraction(-5, 10))
    }

    @Test fun fileNamesAreCappedInBytesAndKeepTheirExtension() {
        val name = "写".repeat(150) + ".jpeg" // 450 bytes of CJK
        val safe = Format.safeFileName(name, "file")
        assertTrue(Format.utf8Length(safe) <= Format.MAX_NAME_BYTES, "${Format.utf8Length(safe)} bytes")
        assertTrue(safe.endsWith(".jpeg"))
        assertEquals("ok.txt", Format.safeFileName("ok.txt", "file"))
    }

    @Test fun emojiAreNeverCutInHalf() {
        val safe = Format.capName("😀".repeat(100) + ".png")
        assertTrue(Format.utf8Length(safe) <= Format.MAX_NAME_BYTES)
        assertFalse(safe.removeSuffix(".png").last().isHighSurrogate())
    }

    @Test fun utf8LengthCountsLikeTheEncoder() {
        for (text in listOf("abc", "äöü", "写字", "😀x")) {
            assertEquals(text.encodeToByteArray().size, Format.utf8Length(text), text)
        }
    }

    @Test fun localSendPathsAreBounded() {
        val deep = (1..40).joinToString("/") { "d$it" } + "/" + "x".repeat(400) + ".txt"
        val path = LocalSendFiles.safeRelativePath(deep)
        val segments = path.split('/')
        assertTrue(segments.size <= LocalSendFiles.MAX_PATH_DEPTH)
        assertTrue(segments.last().endsWith(".txt"))
        assertTrue(segments.all { Format.utf8Length(it) <= Format.MAX_NAME_BYTES })
    }
}
