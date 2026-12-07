package io.legado.app.web.dsh

import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DshWebReadingContextTest {
    @After fun clear() = DshWebReadingContext.clearForTest()

    @Test fun `web reader context expires and is removed on tab clear`() {
        val context = DshWebReadingContext.Context("book://web", "书名", "作者", 7, "第八章", 123)
        assertTrue(DshWebReadingContext.update(DshWebReadingContext.Update("tab_1", context), now = 1000))
        assertEquals(7, DshWebReadingContext.current(now = 2000)?.chapterIndex)
        assertNull(DshWebReadingContext.current(now = 32_001))

        assertTrue(DshWebReadingContext.update(DshWebReadingContext.Update("tab_2", context), now = 40_000))
        assertTrue(DshWebReadingContext.update(DshWebReadingContext.Update("tab_2", null), now = 41_000))
        assertNull(DshWebReadingContext.current(now = 42_000))
    }

    @Test fun `web command payload and screenshot width survive the queue`() = runBlocking {
        val context = DshWebReadingContext.Context("book://web", "书名", "作者", 7, "第八章", 123)
        assertTrue(DshWebReadingContext.update(DshWebReadingContext.Update("tab_1", context), now = 1000))
        val command = DshWebReadingContext.Command("cfg-1", "readConfig", "set", payload = "{\"fontSize\":22}", maxWidth = 480)
        val queued = DshWebReadingContext.enqueue("tab_1", command, now = 1100)
        assertNotNull(queued)
        assertEquals(listOf(command), DshWebReadingContext.takeCommands("tab_1", now = 1200))
        assertTrue(DshWebReadingContext.update(DshWebReadingContext.Update("tab_1", context, listOf(
            DshWebReadingContext.CommandResult("cfg-1", true, "已保存", "{\"fontSize\":22}"),
        )), now = 1300))
        assertEquals("{\"fontSize\":22}", queued!!.result.await().value)
    }

    @Test fun `native MCP command is delivered to matching browser tab and acknowledged`() = runBlocking {
        val context = DshWebReadingContext.Context("book://web", "书名", "作者", 7, "第八章", 123)
        assertTrue(DshWebReadingContext.update(DshWebReadingContext.Update("tab_1", context), now = 1000))
        val command = DshWebReadingContext.Command("cmd-1", "navigate", "goto", 9, 0)
        val queued = DshWebReadingContext.enqueue("tab_1", command, now = 1100)
        assertNotNull(queued)
        assertNull(DshWebReadingContext.enqueue("other_tab", command, now = 1100))
        assertEquals(listOf(command), DshWebReadingContext.takeCommands("tab_1", now = 1200))
        assertTrue(DshWebReadingContext.update(
            DshWebReadingContext.Update("tab_1", context, listOf(
                DshWebReadingContext.CommandResult("cmd-1", true, "网页阅读页已跳到 [9]"),
            )),
            now = 1300,
        ))
        val result = queued!!.result.await()
        assertTrue(result.success)
        assertEquals("网页阅读页已跳到 [9]", result.message)
        assertFalse(DshWebReadingContext.takeCommands("tab_1").contains(command))
    }
    @Test fun `duplicate command id cannot replace a waiting result`() = runBlocking {
        val context = DshWebReadingContext.Context("book://first", chapterIndex = 0)
        DshWebReadingContext.update(DshWebReadingContext.Update("tab", context), now = 1000)
        val command = DshWebReadingContext.Command("same-id", "navigate", "next")
        val original = DshWebReadingContext.enqueue("tab", command, now = 1100)!!
        assertNull(DshWebReadingContext.enqueue("tab", command, now = 1200))
        DshWebReadingContext.update(DshWebReadingContext.Update("tab", context, listOf(
            DshWebReadingContext.CommandResult("same-id", true),
        )), now = 1300)
        assertTrue(original.result.await().success)
        assertTrue(DshWebReadingContext.takeCommands("tab", now = 1400).isEmpty())
    }

    @Test fun `switching books completes old commands without delivering them to new book`() = runBlocking {
        val context = DshWebReadingContext.Context("book://first", chapterIndex = 0)
        DshWebReadingContext.update(DshWebReadingContext.Update("tab", context), now = 1000)
        val queued = DshWebReadingContext.enqueue("tab",
            DshWebReadingContext.Command("old-command", "navigate", "next"), now = 1100)!!
        DshWebReadingContext.update(DshWebReadingContext.Update("tab",
            context.copy(bookUrl = "book://second")), now = 1200)
        val result = queued.result.await()
        assertEquals("old-command", result.id)
        assertFalse(result.success)
        assertTrue(DshWebReadingContext.takeCommands("tab", now = 1300).isEmpty())
    }

    @Test fun `closing a tab completes waiting commands with their original ids`() = runBlocking {
        DshWebReadingContext.update(DshWebReadingContext.Update("tab",
            DshWebReadingContext.Context("book://first", chapterIndex = 0)), now = 1000)
        val queued = DshWebReadingContext.enqueue("tab",
            DshWebReadingContext.Command("waiting", "readConfig"), now = 1100)!!
        DshWebReadingContext.update(DshWebReadingContext.Update("tab"), now = 1200)
        assertEquals("waiting", queued.result.await().id)
        assertFalse(queued.result.await().success)
    }

    @Test fun `sync requests a body after an expired lease or server restart`() {
        val full = DshWebReadingContext.Context("book://reader", chapterIndex = 0, content = "正文")
        val heartbeat = DshWebReadingContext.Update("tab", full.copy(content = null))
        assertFalse(DshWebReadingContext.sync(heartbeat.copy(context = full), now = 1000)!!.needsContent)
        assertFalse(DshWebReadingContext.sync(heartbeat, now = 2000)!!.needsContent)
        assertTrue(DshWebReadingContext.sync(heartbeat, now = 32_001)!!.needsContent)
        assertNull(DshWebReadingContext.current(now = 32_001)?.content)
        assertFalse(DshWebReadingContext.sync(heartbeat.copy(context = full), now = 33_000)!!.needsContent)
        assertEquals("正文", DshWebReadingContext.current(now = 33_000)?.content)
        DshWebReadingContext.clearForTest()
        assertTrue(DshWebReadingContext.sync(heartbeat, now = 34_000)!!.needsContent)
        assertFalse(DshWebReadingContext.sync(heartbeat.copy(context = full), now = 35_000)!!.needsContent)
    }

    @Test fun `sync body acknowledgements belong to their tab book and chapter`() {
        val full = DshWebReadingContext.Context("book://reader", chapterIndex = 0, content = "正文")
        val request = DshWebReadingContext.Update("tab", full)
        assertFalse(DshWebReadingContext.sync(request, now = 1000)!!.needsContent)
        assertTrue(DshWebReadingContext.sync(request.copy(sessionId = "other", context = full.copy(content = null)), now = 1100)!!.needsContent)
        assertTrue(DshWebReadingContext.sync(request.copy(context = full.copy(chapterIndex = 1, content = null)), now = 1200)!!.needsContent)
        assertFalse(DshWebReadingContext.sync(request.copy(context = full.copy(chapterIndex = 1)), now = 1300)!!.needsContent)
        assertTrue(DshWebReadingContext.sync(request.copy(context = full.copy(bookUrl = "book://other", content = null)), now = 1400)!!.needsContent)
    }

    @Test fun `sync accepts empty bodies and closed tabs without requesting more content`() {
        val context = DshWebReadingContext.Context("book://empty", chapterIndex = 0, content = "")
        assertFalse(DshWebReadingContext.sync(DshWebReadingContext.Update("tab", context), now = 1000)!!.needsContent)
        assertFalse(DshWebReadingContext.sync(DshWebReadingContext.Update("tab", context.copy(content = null)), now = 1100)!!.needsContent)
        assertFalse(DshWebReadingContext.sync(DshWebReadingContext.Update("tab"), now = 1200)!!.needsContent)
        assertNull(DshWebReadingContext.current(now = 1200))
        assertNull(DshWebReadingContext.sync(DshWebReadingContext.Update("invalid tab", context), now = 1300))
    }

    @Test fun `sync keeps command delivery and receipts while requesting missing content`() = runBlocking {
        val context = DshWebReadingContext.Context("book://reader", chapterIndex = 0)
        val request = DshWebReadingContext.Update("tab", context)
        DshWebReadingContext.sync(request, now = 1000)
        val command = DshWebReadingContext.Command("command", "navigate", "next")
        val queued = DshWebReadingContext.enqueue("tab", command, now = 1100)!!
        val delivered = DshWebReadingContext.sync(request, now = 1200)!!
        assertTrue(delivered.accepted)
        assertTrue(delivered.needsContent)
        assertEquals(listOf(command), delivered.commands)
        val acknowledged = DshWebReadingContext.sync(request.copy(
            context = context.copy(content = "正文"),
            results = listOf(DshWebReadingContext.CommandResult(command.id, true)),
        ), now = 1300)!!
        assertFalse(acknowledged.needsContent)
        assertTrue(acknowledged.commands.isEmpty())
        assertTrue(queued.result.await().success)
    }

    @Test fun `reader wire protocol round trips context commands and acknowledgements`() {
        val gson = Gson()
        val request = gson.fromJson(
            """{"sessionId":"tab","context":{"bookUrl":"book://reader","chapterIndex":3,"content":"正文"},"results":[]}""",
            DshWebReadingContext.Update::class.java,
        )
        assertEquals("tab", request.sessionId)
        assertEquals("正文", request.context?.content)
        assertFalse(DshWebReadingContext.sync(request, now = 1000)!!.needsContent)
        val command = DshWebReadingContext.Command("command", "navigate", "next")
        DshWebReadingContext.enqueue("tab", command, now = 1100)
        val reply = DshWebReadingContext.sync(request, now = 1200)!!
        val json = gson.toJsonTree(reply).asJsonObject
        assertTrue(json["accepted"].asBoolean)
        assertFalse(json["needsContent"].asBoolean)
        assertEquals("command", json.getAsJsonArray("commands")[0].asJsonObject["id"].asString)
        assertEquals(reply, gson.fromJson(gson.toJson(reply), DshWebReadingContext.SyncResult::class.java))
    }


    @Test fun `context text bounds never split supplementary characters`() {
        assertWholeContextPrefixes(1)
    }

    @Test fun `context text bounds retain complete supplementary characters`() {
        assertWholeContextPrefixes(2)
    }

    private fun assertWholeContextPrefixes(prefixOffset: Int) {
        fun source(limit: Int) = "x".repeat(limit - prefixOffset) + "😀tail"
        val input = DshWebReadingContext.Context(
            bookUrl = "book://unicode", chapterIndex = 0,
            name = source(256), author = source(256), origin = source(256),
            chapterTitle = source(512), content = source(50_000),
        )
        assertTrue(DshWebReadingContext.update(DshWebReadingContext.Update("tab", input), now = 1000))
        val stored = requireNotNull(DshWebReadingContext.current(now = 1100))
        for ((limit, actual) in listOf(
            256 to stored.name, 256 to stored.author, 256 to stored.origin,
            512 to stored.chapterTitle, 50_000 to stored.content,
        )) {
            val expected = "x".repeat(limit - prefixOffset) + if (prefixOffset == 2) "😀" else ""
            assertEquals(expected.length, actual?.length)
            assertEquals(expected, actual)
        }
    }

    @Test fun `command result message bounds preserve supplementary characters`() = runBlocking {
        val context = DshWebReadingContext.Context(bookUrl = "book://unicode", chapterIndex = 0)
        for (prefixOffset in 1..2) {
            assertTrue(DshWebReadingContext.update(DshWebReadingContext.Update("tab", context), now = 1000))
            val command = DshWebReadingContext.Command("cmd-$prefixOffset", "navigate", "next")
            val queued = requireNotNull(DshWebReadingContext.enqueue("tab", command, now = 1100))
            val message = "x".repeat(2000 - prefixOffset) + "😀tail"
            assertTrue(DshWebReadingContext.update(DshWebReadingContext.Update("tab", context, listOf(
                DshWebReadingContext.CommandResult(command.id, true, message),
            )), now = 1200))
            val actual = queued.result.await().message
            val expected = "x".repeat(2000 - prefixOffset) + if (prefixOffset == 2) "😀" else ""
            assertEquals(expected.length, actual.length)
            assertEquals(expected, actual)
        }
    }
}
