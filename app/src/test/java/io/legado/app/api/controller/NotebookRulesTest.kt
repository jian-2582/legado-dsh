package io.legado.app.api.controller

import io.legado.app.data.entities.Bookmark
import org.junit.Assert.*
import org.junit.Test

class NotebookRulesTest {
    private val note = Bookmark(time = 123456789L, bookName = "古文", bookAuthor = "作者", chapterIndex = 2,
        chapterPos = 15, chapterName = "第二章", bookText = "😀原文", content = "想法")
    private fun rejected(block: () -> Unit) { assertTrue(runCatching(block).exceptionOrNull() is IllegalArgumentException) }

    @Test fun `query is bounded and treats search terms literally`() {
        val defaults = notebookQuery(emptyMap())
        assertEquals(40, defaults.limit)
        assertEquals(0, defaults.offset)
        assertNull(defaults.url)
        val input = notebookQuery(mapOf("url" to listOf("https://book/?a=1&b=2"), "query" to listOf(" %_ "), "offset" to listOf("1000000"), "limit" to listOf("100")))
        assertEquals("%_", input.query)
        assertEquals("https://book/?a=1&b=2", input.url)
        listOf("-1", "1.0", "1e1", "", "999999999999999999").forEach { raw -> rejected { notebookQuery(mapOf("offset" to listOf(raw))) } }
        rejected { notebookQuery(mapOf("offset" to listOf("1000001"))) }
        rejected { notebookQuery(mapOf("limit" to listOf("0"))) }
        rejected { notebookQuery(mapOf("limit" to listOf("101"))) }
        rejected { notebookQuery(mapOf("query" to listOf("x".repeat(201)))) }
        rejected { notebookQuery(mapOf("url" to listOf("x".repeat(20001)))) }
    }
    @Test fun `new notes accept quote only or content only with canonical numeric locations`() {
        val quote = notebookWrite("""{"bookUrl":"b","chapterIndex":2,"chapterPos":15,"bookText":"😀原文"}""")
        assertNull(quote.time)
        assertEquals(2, quote.chapterIndex)
        assertEquals(15, quote.chapterPos)
        assertEquals("😀原文", quote.bookText)
        assertEquals("思考", notebookWrite("""{"bookUrl":"b","content":"思考"}""").content)
        assertEquals(Int.MAX_VALUE, notebookWrite("""{"bookUrl":"b","content":"c","chapterPos":2147483647}""").chapterPos)
    }
    @Test fun `write rejects malformed shapes coercions unsafe integers and blank notes`() {
        listOf(null, "", "[]", "null", "{", "true", "{}",
            """{"bookUrl":"b","content":"   "}""",
            """{"content":"c"}""",
            """{"bookUrl":"b","content":false}""",
            """{"bookUrl":"b","content":null}""",
            """{"bookUrl":"b","bookText":{}}""",
            """{"bookUrl":"b","content":"c","chapterIndex":1.2}""",
            """{"bookUrl":"b","content":"c","chapterIndex":1e2}""",
            """{"bookUrl":"b","content":"c","chapterPos":-1}""",
            """{"bookUrl":"b","content":"c","chapterPos":"15"}""",
            """{"bookUrl":"b","content":"c","chapterPos":2147483648}""",
            """{"bookUrl":"b","content":"c","time":9007199254740992}""",
            """{"bookUrl":"b","content":"c","time":0}""").forEach { json -> rejected { notebookWrite(json) } }
    }
    @Test fun `quote content and request size enforce boundaries`() {
        val quote = "字".repeat(NOTEBOOK_QUOTE_LIMIT)
        val content = "字".repeat(NOTEBOOK_CONTENT_LIMIT)
        assertEquals(quote, notebookWrite("""{"bookUrl":"b","bookText":"$quote","content":"$content"}""").bookText)
        rejected { notebookWrite("""{"bookUrl":"b","bookText":"${quote}字"}""") }
        rejected { notebookWrite("""{"bookUrl":"b","content":"${content}字"}""") }
        rejected { notebookWrite(" ".repeat(150001)) }
    }
    @Test fun `editing and deletion require revision and deletion requires identity`() {
        rejected { notebookWrite("""{"time":1,"content":"c"}""") }
        rejected { notebookWrite("""{"time":1,"revision":"${"A".repeat(64)}","content":"c"}""") }
        rejected { notebookWrite("{}", deleting = true) }
        val revision = notebookRevision(note)
        val input = notebookWrite("""{"time":123456789,"revision":"$revision","content":"c"}""")
        assertEquals(123456789L, input.time)
        assertEquals(123456789L, notebookWrite("""{"time":123456789,"revision":"$revision"}""", deleting = true).time)
    }
    @Test fun `every persisted field participates in stable length-prefixed revisions`() {
        val revision = notebookRevision(note)
        assertTrue(revision.matches(Regex("[a-f0-9]{64}")))
        assertEquals(revision, notebookRevision(note.copy()))
        listOf(note.copy(time = 2), note.copy(bookName = "其他"), note.copy(bookAuthor = "其他"),
            note.copy(chapterIndex = 3), note.copy(chapterPos = 16), note.copy(chapterName = "第三章"),
            note.copy(bookText = "新摘录"), note.copy(content = "新想法")).forEach { assertNotEquals(revision, notebookRevision(it)) }
        assertNotEquals(notebookRevision(note.copy(bookName = "ab", bookAuthor = "c")), notebookRevision(note.copy(bookName = "a", bookAuthor = "bc")))
    }
    @Test fun `optimistic concurrency refuses phone edits and deleted bookmarks`() {
        assertSame(note, requireNotebookRevision(note, notebookRevision(note)))
        rejected { requireNotebookRevision(note.copy(content = "手机已修改"), notebookRevision(note)) }
        rejected { requireNotebookRevision(null, notebookRevision(note)) }
    }
}
