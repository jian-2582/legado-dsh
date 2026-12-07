package io.legado.app.web.mcp

import com.google.gson.Gson
import io.legado.app.data.entities.BookChapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class McpExpandBackupJsonTest {
    private val gson = Gson()
    private val original = McpExpandTools.TocBackup(
        time = 1234,
        chapters = listOf(BookChapter(url = "chapter://one", bookUrl = "book://original", title = "原目录")),
        totalChapterNum = 1,
        durChapterIndex = 0,
        durChapterPos = 123,
        firstChapterText = "扩写前的正文",
    )

    @Test fun `expanded book backups preserve stable fields and the original content`() {
        val json = gson.toJsonTree(original).asJsonObject
        assertEquals(setOf("time", "chapters", "totalChapterNum", "durChapterIndex", "durChapterPos", "firstChapterText"), json.keySet())
        assertEquals(original, gson.fromJson(json, McpExpandTools.TocBackup::class.java))
    }

    @Test fun `previously obfuscated backups remain readable and are rewritten with stable keys`() {
        val json = gson.toJsonTree(original).asJsonObject
        for ((name, legacy) in mapOf("time" to "a", "chapters" to "b", "totalChapterNum" to "c", "durChapterIndex" to "d", "durChapterPos" to "e", "firstChapterText" to "f")) {
            json.add(legacy, json.remove(name))
        }
        val restored = gson.fromJson(json, McpExpandTools.TocBackup::class.java)
        assertEquals(original, restored)
        val rewritten = gson.toJsonTree(restored).asJsonObject
        assertFalse(rewritten.has("a"))
        assertEquals("扩写前的正文", rewritten["firstChapterText"].asString)
    }
}
