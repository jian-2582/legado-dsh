package io.legado.app.api.controller

import androidx.annotation.Keep
import io.legado.app.api.ReturnData
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.SearchBook
import io.legado.app.model.webBook.WebBook

/** Single-source search deliberately bypasses the global search scope, not native source rules. */
object SourceSearchController {
    private val service = SourceSearchService(
        loadSource = { appDb.bookSourceDao.getBookSource(it) },
        search = { source, key, page -> WebBook.searchBookAwait(source, key, page) },
        saveResults = { appDb.searchBookDao.insert(*it.toTypedArray()) },
    )

    fun books(parameters: Map<String, List<String>>): ReturnData = service.books(parameters)
}

@Keep
internal data class SourceSearchPage(
    val books: List<SearchBook>,
    val page: Int,
    val hasMore: Boolean,
    val truncated: Boolean,
    val sourceName: String,
)

internal class SourceSearchService(
    private val loadSource: (String) -> BookSource?,
    private val search: suspend (BookSource, String, Int) -> List<SearchBook>,
    private val saveResults: suspend (List<SearchBook>) -> Unit,
    private val requests: ExploreRequestLimiter = ExploreRequestLimiter(actionName = "书源搜索"),
) {
    fun books(parameters: Map<String, List<String>>): ReturnData {
        val sourceUrl = parameters["sourceUrl"]?.singleOrNull()?.takeIf { it.isNotBlank() }
            ?: return ReturnData().setErrorMsg("请选择要搜索的书源")
        if (sourceUrl.length > 65536) return ReturnData().setErrorMsg("书源地址过长")
        val key = parameters["key"]?.singleOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ReturnData().setErrorMsg("请输入书名或作者")
        if (key.length > 512) return ReturnData().setErrorMsg("搜索关键词不能超过 512 个字符")
        val pages = parameters["page"]
        val page = if (pages == null) 1 else pages.singleOrNull()?.let(::parseExplorePage)
        if (page == null) return ReturnData().setErrorMsg("page 必须为 1 至 100000 的整数")
        return requests.run {
            val source = loadSource(sourceUrl) ?: error("书源已被删除或尚未保存，请先保存书源")
            // An explicitly selected source may be excluded from aggregate search/discovery.
            // Pure JS sources need no searchUrl; WebBook dispatches to their search function.
            check(source.isJsSource() || !source.searchUrl.isNullOrBlank()) {
                "此书源未配置搜索规则"
            }
            val found = search(source, key, page)
            val distinct = found.filter { it.bookUrl.isNotBlank() }.distinctBy { it.bookUrl }
            val visible = distinct.take(500)
            // Preserve rule variables and HTML needed by book details and subsequent chapters.
            if (visible.isNotEmpty()) saveResults(visible)
            SourceSearchPage(
                books = visible,
                page = page,
                hasMore = visible.isNotEmpty() && page < 100000,
                truncated = distinct.size > visible.size,
                sourceName = source.bookSourceName,
            )
        }
    }
}
