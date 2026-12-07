package io.legado.app.ui.book.read

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.FileNotFoundException

class ChapterEditStateTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun batchReplaceIsOneUndoAndRedoWithOriginalSelection() {
        val image = "<img src=\"cover\">"
        val original = "a${image}ba${image}b"
        val projection = ContentEditProjection(original)
        val ranges = findContentMatches(projection.text, "ab", regex = false, matchCase = true)
        val (result, caret) = projection.replaceMatches(ranges, "😀")
        assertEquals("😀${image}😀${image}", result)
        assertEquals(result.lastIndexOf(image), caret)
        val history = ChapterEditHistory()
        val before = EditorSelection(original.length, 0)
        val after = EditorSelection(caret)
        history.record(original, result, before, after)
        assertEquals(original to before, history.step(result, true))
        assertFalse(history.canUndo)
        assertEquals(result to after, history.step(original, false))
        assertFalse(history.canRedo)
    }

    @Test fun insertionAndDeletionAcrossHiddenBoundariesPreserveTagOrder() {
        val image = "<img src=\"one\">"
        val bubble = "<img src=\"two\">"
        val raw = "${image}a${image}${bubble}b$bubble"
        val p = ContentEditProjection(raw)
        val zeroWidth = findContentMatches(p.text, "(?=.)|$", true, true)
        assertEquals("${image}!a${image}${bubble}!b${bubble}!", p.replaceMatches(zeroWidth, "!").first)
        assertEquals(image + image + bubble + bubble, p.replace(0, 2, ""))
        assertEquals("$1\\$1\\", replaceRawMatches("aa", listOf(0..0, 1..1), "$1\\").first)
    }

    @Test fun typingAfterUndoClearsRedoAndNoOpDoesNotCreateHistory() {
        val h = ChapterEditHistory()
        val caret = EditorSelection(1)
        h.record("A", "AB", caret, caret)
        h.step("AB", true)
        h.record("A", "A", caret, caret)
        assertTrue(h.canRedo)
        h.record("A", "AC", caret, caret)
        assertFalse(h.canRedo)
        assertEquals("A", h.step("AC", true)?.first)
        assertNull(h.step("A", true))
    }

    @Test fun readingAnchorChoosesNearestOccurrenceAndFallsBackToClampedPosition() {
        assertEquals(7, resolveEditorPosition("abc... abc", 6, "abc"))
        assertEquals(0, resolveEditorPosition("abc... abc", 2, "abc"))
        assertEquals(2, resolveEditorPosition("abc", 2, "not in source"))
        assertEquals(3, resolveEditorPosition("abc", 999, null))
        assertEquals(0, resolveEditorPosition("", 2, "a"))
    }

    @Test fun coldRecoveryReplacesOnlyThisEditorsSnapshot() {
        val first = ChapterDraftFile(temp.root)
        val second = ChapterDraftFile(temp.root)
        val large = "段落😀\n".repeat(ChapterDraftFile.INLINE_LIMIT)
        first.write("old")
        second.write("other chapter")
        first.write(large)
        val reopened = ChapterDraftFile(temp.root, first.id)
        assertEquals(large, reopened.read())
        reopened.discard()
        assertThrows(FileNotFoundException::class.java) { first.read() }
        assertEquals("other chapter", second.read())
    }
}
