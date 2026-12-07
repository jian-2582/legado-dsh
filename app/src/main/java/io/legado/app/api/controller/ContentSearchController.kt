package io.legado.app.api.controller

import io.legado.app.api.ReturnData
import io.legado.app.data.appDb
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ContentProcessor
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** Cached/local content only. Searching must never download an entire online book. */
object ContentSearchController {
    private val permit = Semaphore(1)
    private const val MAX_CHAPTER_CHARS = 1_000_000

    fun getContent(parameters: Map<String, List<String>>): ReturnData {
        val result = ReturnData()
        val bookUrl = parameters["url"]?.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: return result.setErrorMsg("请指定书籍地址")
        val indexes = parseContentSearchIndexes(parameters["indexes"]?.firstOrNull())
            ?: return result.setErrorMsg("每批需要 1 至 4 个非负章节序号")
        val replace = when (parameters["replace"]?.firstOrNull()) {
            null, "true" -> true
            "false" -> false
            else -> return result.setErrorMsg("replace 参数必须为 true 或 false")
        }
        if (!permit.tryAcquire(2, TimeUnit.SECONDS)) return result.setErrorMsg("正在读取搜索正文，请稍后重试")
        return try {
            val book = appDb.bookDao.getBook(bookUrl)
                ?: return result.setErrorMsg("未找到书籍")
            val processor = ContentProcessor.get(book.name, book.origin)
            val chapters = indexes.map { index ->
                val chapter = appDb.bookChapterDao.getChapter(bookUrl, index)
                if (chapter == null) {
                    SearchChapter(index, error = "目录已变化，请刷新后重试")
                } else try {
                    val raw = BookHelp.getContent(book, chapter)
                    when {
                        raw == null -> SearchChapter(index, chapter.title)
                        raw.length > MAX_CHAPTER_CHARS ->
                            SearchChapter(index, chapter.title, error = "章节超过搜索大小限制")
                        else -> {
                            val content = processor.getContent(
                                book, chapter, raw, includeTitle = false, useReplace = replace,
                            ).toString()
                            if (content.length > MAX_CHAPTER_CHARS) {
                                SearchChapter(index, chapter.title, error = "处理后的章节超过搜索大小限制")
                            } else SearchChapter(index, chapter.title, content)
                        }
                    }
                } catch (_: Exception) {
                    SearchChapter(index, chapter.title, error = "章节读取失败")
                }
            }
            result.setData(chapters)
        } catch (_: Exception) {
            result.setErrorMsg("读取搜索正文失败")
        } finally {
            permit.release()
        }
    }

    private data class SearchChapter(
        val index: Int,
        val title: String = "",
        val content: String? = null,
        val error: String? = null,
    )
}

internal fun parseContentSearchIndexes(value: String?): List<Int>? {
    if (value == null || value.length > 43) return null
    val parts = value.split(',')
    if (parts.size !in 1..4) return null
    val indexes = parts.map { part ->
        if (part.isEmpty() || part.any { it !in '0'..'9' }) return null
        part.toIntOrNull()?.takeIf { it >= 0 } ?: return null
    }
    return indexes.takeIf { it.distinct().size == it.size }
}
