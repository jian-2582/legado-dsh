package io.legado.app.api.controller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChapterEditControllerTest {
    @Test
    fun parsesValidPayloadAndRejectsMissingOrInvalidFields() {
        val editId = "12345678-1234-1234-1234-123456789abc"
        val parsed = parseChapterEditWrite("""{"editId":"$editId","content":"原文\n译文😀"}""")
        assertEquals(editId, parsed?.editId)
        assertEquals("原文\n译文😀", parsed?.content)

        assertNull(parseChapterEditWrite(null))
        assertNull(parseChapterEditWrite("not-json"))
        assertNull(parseChapterEditWrite("{}"))
        assertNull(parseChapterEditWrite("""{"editId":"short","content":"正文"}"""))
        assertNull(parseChapterEditWrite("""{"editId":"$editId","content":null}"""))
    }

    @Test
    fun rejectsBodyAboveConfiguredLimit() {
        val editId = "12345678-1234-1234-1234-123456789abc"
        val json = """{"editId":"$editId","content":"${"x".repeat(ChapterEditController.MAX_CHAPTER_CHARS + 1)}"}"""
        assertNull(parseChapterEditWrite(json))
    }
}
