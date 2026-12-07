package io.legado.app.api.controller

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ExploreControllerTest {
    @Test
    fun `page parser accepts default and bounded positive integers`() {
        assertEquals(1, parseExplorePage(null))
        assertEquals(1, parseExplorePage("1"))
        assertEquals(100000, parseExplorePage("100000"))
        listOf("", "0", "-1", "1.5", " 1", "1 ", "100001", "2147483648", "1,2", "0000001").forEach {
            assertNull(it, parseExplorePage(it))
        }
    }

    @Test
    fun `invalid book requests fail before accessing sources or starting work`() {
        assertFalse(ExploreController.books(mapOf("page" to listOf("0"))).isSuccess)
        assertFalse(ExploreController.books(emptyMap()).isSuccess)
        assertFalse(ExploreController.books(mapOf("url" to listOf("x".repeat(65537)))).isSuccess)
    }

    @Test
    fun `exceptions release permits and return a visible error`() {
        val limiter = ExploreRequestLimiter(maxConcurrent = 1)
        val failed = limiter.run { error("bad rule") }
        assertFalse(failed.isSuccess)
        assertEquals("bad rule", failed.errorMsg)
        assertEquals("next", limiter.run { "next" }.data)
    }

    @Test
    fun `timeouts release permits for a later request`() {
        val limiter = ExploreRequestLimiter(maxConcurrent = 1, timeoutMillis = 50)
        val failed = limiter.run { delay(5000); "too late" }
        assertFalse(failed.isSuccess)
        assertTrue(failed.errorMsg.contains("超时"))
        assertEquals("next", limiter.run { "next" }.data)
    }

    @Test
    fun `concurrency overflow is rejected without queueing and releases on completion`() = runBlocking {
        val limiter = ExploreRequestLimiter(maxConcurrent = 1)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = async(Dispatchers.IO) { limiter.run { entered.complete(Unit); release.await(); "first" } }
        entered.await()
        try {
            val overflow = limiter.run { error("must not execute") }
            assertFalse(overflow.isSuccess)
            assertTrue(overflow.errorMsg.contains("稍后重试"))
        } finally { release.complete(Unit) }
        assertEquals("first", first.await().data)
        assertTrue(limiter.run { "next" }.isSuccess)
    }
}
