package dev.hansholz.beamover.ui.composer

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** In dp, with an app bar down to 100. */
class KeyboardBarTest {
    private fun leaves(rowTop: Float, editorHeight: Float, keyboardTop: Float, caretInEditor: Float = 40f): Boolean {
        val editorTop = rowTop + 60
        return rowLeavesView(rowTop, editorTop, editorTop, editorTop + editorHeight, editorTop + caretInEditor, 100f, keyboardTop)
    }

    @Test fun staysWhereNothingHasToScroll() = assertFalse(leaves(rowTop = 300f, editorHeight = 140f, keyboardTop = 560f))

    @Test fun staysIfItScrollsUpToTheAppBarAtMost() {
        assertFalse(leaves(rowTop = 400f, editorHeight = 340f, keyboardTop = 500f))
        assertTrue(leaves(rowTop = 400f, editorHeight = 340f, keyboardTop = 499f))
    }

    @Test fun leavesInLandscape() = assertTrue(leaves(rowTop = 200f, editorHeight = 140f, keyboardTop = 170f))

    @Test fun onlyTheCaretCountsInAnEditorTooHighForTheSpace() {
        assertFalse(leaves(rowTop = 200f, editorHeight = 340f, keyboardTop = 350f, caretInEditor = 40f))
        assertTrue(leaves(rowTop = 200f, editorHeight = 340f, keyboardTop = 350f, caretInEditor = 330f))
    }

    @Test fun leavesIfScrolledOutAlready() = assertTrue(leaves(rowTop = 80f, editorHeight = 140f, keyboardTop = 560f))
}
