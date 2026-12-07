package io.legado.app.api.controller

import androidx.annotation.Keep
import io.legado.app.api.ReturnData
import io.legado.app.data.appDb
import io.legado.app.data.entities.Bookmark
import java.util.concurrent.Callable

/** The web notebook is a view of the phone's existing bookmarks, not a second database. */
object NotebookController {
    fun list(parameters: Map<String, List<String>>): ReturnData = safely {
        val query = notebookQuery(parameters)
        appDb.runInTransaction(Callable {
            val book = query.url?.let { url ->
                requireNotNull(appDb.bookDao.getBook(url)) { "未找到书籍，请返回书架刷新" }
            }
            val items = appDb.bookmarkDao.notebookPage(book != null, book?.name.orEmpty(),
                book?.author.orEmpty(), query.query, query.limit, query.offset).map { entry(it, query.url) }
            val total = appDb.bookmarkDao.notebookCount(book != null, book?.name.orEmpty(),
                book?.author.orEmpty(), query.query)
            ReturnData().setData(Page(items, total, query.offset, query.limit))
        })
    }

    fun save(postData: String?): ReturnData = safely {
        val input = notebookWrite(postData)
        appDb.runInTransaction(Callable {
            val dao = appDb.bookmarkDao
            val note = if (input.time == null) {
                val book = requireNotNull(appDb.bookDao.getBook(input.url)) { "未找到书籍，请返回书架刷新" }
                val chapter = requireNotNull(appDb.bookChapterDao.getChapter(input.url, input.chapterIndex)) {
                    "章节不存在，请刷新目录后重试"
                }
                var time = System.currentTimeMillis()
                while (dao.getByTime(time) != null) time++
                Bookmark(time = time, bookName = book.name, bookAuthor = book.author,
                    chapterIndex = chapter.index, chapterPos = input.chapterPos, chapterName = chapter.title,
                    bookText = input.bookText, content = input.content).also { dao.insertNotebook(it) }
            } else {
                requireNotebookRevision(dao.getByTime(input.time), input.revision).also {
                    // Ownership and location are server-owned and survive native book/source changes.
                    it.bookText = input.bookText
                    it.content = input.content
                    dao.update(it)
                }
            }
            ReturnData().setData(entry(note))
        })
    }

    fun delete(postData: String?): ReturnData = safely {
        val input = notebookWrite(postData, deleting = true)
        appDb.runInTransaction(Callable {
            val note = requireNotebookRevision(appDb.bookmarkDao.getByTime(requireNotNull(input.time)), input.revision)
            appDb.bookmarkDao.delete(note)
            ReturnData().setData(true)
        })
    }

    private fun entry(note: Bookmark, scopedUrl: String? = null): Entry = Entry(
        note.time, note.bookName, note.bookAuthor, note.chapterIndex, note.chapterPos,
        note.chapterName, note.bookText, note.content,
        scopedUrl ?: appDb.bookDao.getBook(note.bookName, note.bookAuthor)?.bookUrl,
        notebookRevision(note),
    )

    private inline fun safely(action: () -> ReturnData): ReturnData = try { action() }
        catch (error: IllegalArgumentException) { ReturnData().setErrorMsg(error.message ?: "笔记参数无效") }
        catch (_: Exception) { ReturnData().setErrorMsg("笔记操作失败，请检查手机连接后重试") }

    @Keep
    private data class Page(val items: List<Entry>, val total: Int, val offset: Int, val limit: Int)
    @Keep
    private data class Entry(
        val time: Long, val bookName: String, val bookAuthor: String,
        val chapterIndex: Int, val chapterPos: Int, val chapterName: String,
        val bookText: String, val content: String, val bookUrl: String?, val revision: String,
    )
}
