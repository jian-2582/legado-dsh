package io.legado.app.api.controller

import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.SearchBook
import kotlinx.coroutines.delay
import org.junit.Assert.*
import org.junit.Test

class SourceSearchControllerTest {
    private fun parameters(key: String = "测试", page: String = "1") = mapOf(
        "sourceUrl" to listOf("js-source:chosen?x=1&y=2#fragment"),
        "key" to listOf(key), "page" to listOf(page),
    )

    @Test
    fun `search invokes exactly the selected saved source once and preserves native variables`() {
        val source = BookSource(bookSourceUrl = parameters().getValue("sourceUrl").single(),
            bookSourceName = "指定书源", searchUrl = "/search?q={{key}}", enabledExplore = false)
        val expected = SearchBook(bookUrl = "book:1", origin = source.bookSourceUrl, variable = "signed-state")
        var loads = 0
        var searches = 0
        var saved = emptyList<SearchBook>()
        val service = SourceSearchService(
            loadSource = { assertEquals(source.bookSourceUrl, it); loads++; source },
            search = { selected, key, page ->
                assertSame(source, selected)
                assertEquals("中文 & 作者", key)
                assertEquals(3, page)
                searches++
                listOf(expected)
            },
            saveResults = { saved = it },
        )
        val result = service.books(parameters("  中文 & 作者  ", "3"))
        assertTrue(result.errorMsg, result.isSuccess)
        val data = result.data as SourceSearchPage
        assertEquals(1, loads)
        assertEquals(1, searches)
        assertSame(expected, data.books.single())
        assertSame(expected, saved.single())
        assertEquals("signed-state", data.books.single().variable)
        assertEquals("指定书源", data.sourceName)
        assertEquals(3, data.page)
        assertTrue(data.hasMore)
    }

    @Test
    fun `pure JS source searches without a legacy search URL or discovery settings`() {
        val source = BookSource(mainJs = "function search(key, page) { return [] }", enabledExplore = false)
        val service = SourceSearchService({ source }, { _, _, _ -> emptyList() }, { fail("empty results must not be persisted") })
        val result = service.books(parameters())
        assertTrue(result.errorMsg, result.isSuccess)
        assertFalse((result.data as SourceSearchPage).hasMore)
    }

    @Test
    fun `malformed and excessive requests never load or execute a source`() {
        val service = SourceSearchService({ fail("must not load"); null }, { _, _, _ -> fail("must not execute"); emptyList() }, {})
        val invalid = listOf(
            emptyMap(), parameters("").toMap(), parameters("   "), parameters("x".repeat(513)),
            parameters() + ("sourceUrl" to listOf("x".repeat(65537))),
            parameters() + ("sourceUrl" to listOf("one", "two")),
            parameters() + ("key" to listOf("one", "two")),
            parameters() + ("page" to listOf("1", "2")),
            parameters() + ("page" to emptyList()),
        ) + listOf("", "0", "-1", "1.5", " 1", "100001", "2147483648").map { parameters(page = it) }
        invalid.forEach { assertFalse(it.toString(), service.books(it).isSuccess) }
    }

    @Test
    fun `deleted sources missing search rules and rule failures return readable errors`() {
        assertTrue(SourceSearchService({ null }, { _, _, _ -> emptyList() }, {}).books(parameters()).errorMsg.contains("保存"))
        assertTrue(SourceSearchService({ BookSource() }, { _, _, _ -> fail("no rules"); emptyList() }, {}).books(parameters()).errorMsg.contains("搜索规则"))
        val service = SourceSearchService({ BookSource(searchUrl = "/search") }, { _, _, _ -> error("source error") }, {})
        assertEquals("source error", service.books(parameters()).errorMsg)
    }

    @Test
    fun `duplicates blank URLs and very large result pages are bounded before persistence`() {
        val found = listOf(SearchBook(bookUrl = ""), SearchBook(bookUrl = " ")) +
            List(510) { SearchBook(bookUrl = "book:$it", variable = "v$it") } + listOf(SearchBook(bookUrl = "book:0"))
        var saved = emptyList<SearchBook>()
        val service = SourceSearchService({ BookSource(searchUrl = "/search") }, { _, _, _ -> found }, { saved = it })
        val result = service.books(parameters())
        assertTrue(result.errorMsg, result.isSuccess)
        val data = result.data as SourceSearchPage
        assertEquals(500, data.books.size)
        assertEquals(data.books, saved)
        assertEquals("v0", saved.first().variable)
        assertTrue(data.truncated)
        assertTrue(data.hasMore)
        assertFalse((service.books(parameters(page = "100000")).data as SourceSearchPage).hasMore)
    }

    @Test
    fun `omitted page defaults to one and empty results end pagination`() {
        val service = SourceSearchService({ BookSource(searchUrl = "/search") }, { _, _, page -> assertEquals(1, page); emptyList() }, {})
        val result = service.books(parameters() - "page")
        assertTrue(result.errorMsg, result.isSuccess)
        assertFalse((result.data as SourceSearchPage).hasMore)
        assertFalse((result.data as SourceSearchPage).truncated)
    }

    @Test
    fun `search timeout releases the permit and identifies the failing operation`() {
        val limiter = ExploreRequestLimiter(maxConcurrent = 1, timeoutMillis = 50, actionName = "书源搜索")
        val service = SourceSearchService({ BookSource(searchUrl = "/search") }, { _, _, _ -> delay(5000); emptyList() }, {}, limiter)
        val result = service.books(parameters())
        assertFalse(result.isSuccess)
        assertTrue(result.errorMsg.contains("书源搜索加载超时"))
        assertTrue(limiter.run { "next" }.isSuccess)
    }
}
