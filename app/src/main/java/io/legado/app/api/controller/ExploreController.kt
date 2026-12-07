package io.legado.app.api.controller

import io.legado.app.api.ReturnData
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSource
import io.legado.app.help.source.exploreKinds
import io.legado.app.model.webBook.WebBook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Semaphore

/** Uses the same categories and rule/JS engine as native discovery, never browser-side JS. */
object ExploreController {
    private val requests = ExploreRequestLimiter()

    fun sources(): ReturnData = requests.run {
        // Read the lightweight view: do not send scripts, cookies or login configuration.
        appDb.bookSourceDao.allPart
            .filter { it.enabledExplore && it.hasExploreUrl }
            .map { source ->
                mapOf(
                    "bookSourceUrl" to source.bookSourceUrl,
                    "bookSourceName" to source.bookSourceName,
                    "bookSourceGroup" to source.bookSourceGroup,
                )
            }
    }

    fun kinds(parameters: Map<String, List<String>>): ReturnData = requests.run {
        val kinds = source(parameters).exploreKinds()
        kinds.firstOrNull { it.title.startsWith("ERROR:") }?.let {
            error(it.title.removePrefix("ERROR:"))
        }
        kinds
    }

    fun books(parameters: Map<String, List<String>>): ReturnData {
        val page = parseExplorePage(parameters["page"]?.firstOrNull())
            ?: return ReturnData().setErrorMsg("page 必须为 1 至 100000 的整数")
        val url = parameters["url"]?.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: return ReturnData().setErrorMsg("请选择发现分类")
        if (url.length > 65536) return ReturnData().setErrorMsg("发现分类地址过长")
        return requests.run {
            val source = source(parameters)
            val books = WebBook.exploreBookAwait(source, url, page)
            // Match native discovery, preserving rule variables for book details/chapters.
            val visible = books.distinctBy { it.bookUrl }.take(500)
            if (visible.isNotEmpty()) appDb.searchBookDao.insert(*visible.toTypedArray())
            mapOf(
                "books" to visible,
                "page" to page,
                // Sources have different page sizes. Only an empty page proves exhaustion.
                "hasMore" to books.isNotEmpty(),
                "truncated" to (books.distinctBy { it.bookUrl }.size > visible.size),
            )
        }
    }

    private fun source(parameters: Map<String, List<String>>): BookSource {
        val url = parameters["sourceUrl"]?.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: error("请选择书源")
        val source = appDb.bookSourceDao.getBookSource(url) ?: error("书源已被删除，请刷新书源列表")
        check(source.enabledExplore && !source.exploreUrl.isNullOrBlank()) {
            "此书源未启用发现或没有发现分类"
        }
        return source
    }
}

internal fun parseExplorePage(value: String?): Int? {
    if (value == null) return 1
    if (value.isEmpty() || value.length > 6 || value.any { it !in '0'..'9' }) return null
    return value.toIntOrNull()?.takeIf { it in 1..100000 }
}

/** Fail fast instead of accumulating work when a source is slow or the user switches rapidly. */
internal class ExploreRequestLimiter(
    maxConcurrent: Int = 2,
    private val timeoutMillis: Long = 45_000,
    private val actionName: String = "发现",
) {
    private val permits = Semaphore(maxConcurrent)

    fun run(block: suspend () -> Any): ReturnData {
        if (!permits.tryAcquire()) return ReturnData().setErrorMsg("${actionName}请求较多，请稍后重试")
        return try {
            val data = runBlocking(Dispatchers.IO) { withTimeout(timeoutMillis) { block() } }
            ReturnData().setData(data)
        } catch (_: TimeoutCancellationException) {
            ReturnData().setErrorMsg("${actionName}加载超时，请重试或切换书源")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            ReturnData().setErrorMsg(error.localizedMessage ?: "${actionName}加载失败")
        } finally {
            permits.release()
        }
    }
}
