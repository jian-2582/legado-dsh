package io.legado.app.api.controller

import androidx.annotation.Keep
import io.legado.app.api.ReturnData
import io.legado.app.constant.EventBus
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ContentSaveToken
import io.legado.app.help.book.isLocal
import io.legado.app.model.CacheBook
import io.legado.app.model.localBook.LocalBook
import io.legado.app.model.webBook.WebBook
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.postEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.util.UUID

/** Web inline editor sessions are bound to one chapter and reuse the native editor's write fence. */
object ChapterEditController {
    private const val SESSION_TTL_MS = 30 * 60 * 1000L
    private const val MAX_SESSIONS = 4
    internal const val MAX_CHAPTER_CHARS = 2_000_000

    private data class EditSession(
        val id: String,
        val book: Book,
        val chapter: BookChapter,
        var token: ContentSaveToken,
        var baseline: String,
        var hadCache: Boolean,
        var touchedAt: Long = System.currentTimeMillis(),
    )

    private val sessions = linkedMapOf<String, EditSession>()

    fun open(parameters: Map<String, List<String>>): ReturnData {
        val bookUrl = parameters["url"]?.firstOrNull()?.takeIf(String::isNotBlank)
            ?: return ReturnData().setErrorMsg("请指定书籍")
        val index = parameters["index"]?.firstOrNull()?.toIntOrNull()?.takeIf { it >= 0 }
            ?: return ReturnData().setErrorMsg("章节序号无效")
        return try {
            val book = appDb.bookDao.getBook(bookUrl)
                ?: return ReturnData().setErrorMsg("未找到书籍")
            val chapter = appDb.bookChapterDao.getChapter(bookUrl, index)
                ?: return ReturnData().setErrorMsg("未找到章节")
            require(readerMediaKind(book.type) == "text" && !chapter.isVolume) { "仅支持编辑文本章节" }

            val (token, cached) = BookHelp.chapterEditCache(book, chapter)
            val raw = cached ?: loadOriginal(book, chapter)
            require(raw.isNotBlank()) { "章节正文为空，无法进入编辑" }
            require(raw.length <= MAX_CHAPTER_CHARS) { "章节正文超过网页编辑上限" }

            val id = UUID.randomUUID().toString()
            val session = EditSession(id, book, chapter, token, raw, cached != null)
            synchronized(sessions) {
                pruneSessions()
                while (sessions.size >= MAX_SESSIONS) {
                    sessions.remove(sessions.entries.first().key)
                }
                sessions[id] = session
            }
            ReturnData().setData(EditSnapshot(id, chapter.title, raw))
        } catch (error: Exception) {
            ReturnData().setErrorMsg(error.localizedMessage ?: "读取章节正文失败")
        }
    }

    fun save(postData: String?): ReturnData {
        val input = parseChapterEditWrite(postData)
            ?: return ReturnData().setErrorMsg("编辑内容无效或超过网页编辑上限")
        val session = synchronized(sessions) {
            pruneSessions()
            sessions[input.editId]?.also { it.touchedAt = System.currentTimeMillis() }
        } ?: return ReturnData().setErrorMsg("网页编辑会话已过期，请重新进入编辑")

        return try {
            synchronized(session) {
                require(input.content.isNotBlank()) { "正文不能为空" }
                BookHelp.saveChapterEdit(
                    session.book,
                    session.chapter,
                    session.token,
                    session.chapter.title,
                    input.content,
                    session.baseline,
                    session.hadCache,
                )

                // Rotate the baseline/token after each commit so autosaves in this session remain
                // ordered, while every other editor still detects a stale write.
                val (nextToken, nextContent) = BookHelp.chapterEditCache(session.book, session.chapter)
                check(nextContent == input.content) { "正文保存校验失败，请重试" }
                session.token = nextToken
                session.baseline = nextContent
                session.hadCache = true
                session.touchedAt = System.currentTimeMillis()
            }

            CacheBook.invalidateChapters(session.book.bookUrl, session.chapter.index..session.chapter.index)
            // The web server and Android reader share this cache. Refresh an already-open native
            // reader too, and retain a dirty flag for the case where it is currently backgrounded.
            BookHelp.externalContentDirty = true
            postEvent(EventBus.EXTERNAL_CONTENT_WRITTEN, true)
            ReturnData().setData(true)
        } catch (error: Exception) {
            ReturnData().setErrorMsg(error.localizedMessage ?: "保存正文失败")
        }
    }

    private fun loadOriginal(book: Book, chapter: BookChapter): String = runBlocking(Dispatchers.IO) {
        val safeChapter = chapter.copy().apply { deferUpdates = true }
        val content = if (book.isLocal) {
            LocalBook.getContent(book, safeChapter, throwOnError = true)
        } else {
            val source = appDb.bookSourceDao.getBookSource(book.origin)
                ?: error("未找到书源")
            WebBook.getContentAwait(source, book, safeChapter, needSave = false)
        }
        content?.takeIf(String::isNotBlank) ?: error("章节正文为空")
    }

    private fun pruneSessions(now: Long = System.currentTimeMillis()) {
        sessions.entries.removeAll { now - it.value.touchedAt > SESSION_TTL_MS }
    }

    @Keep
    private data class EditSnapshot(val editId: String, val title: String, val content: String)
}

@Keep
internal data class ChapterEditWrite(val editId: String, val content: String)

@Keep
private data class ChapterEditWritePayload(val editId: String? = null, val content: String? = null)

internal fun parseChapterEditWrite(postData: String?): ChapterEditWrite? {
    if (postData.isNullOrBlank() || postData.length > ChapterEditController.MAX_CHAPTER_CHARS * 2 + 256) {
        return null
    }
    val payload = GSON.fromJsonObject<ChapterEditWritePayload>(postData).getOrNull() ?: return null
    val editId = payload.editId?.takeIf { it.length == 36 } ?: return null
    val content = payload.content?.takeIf { it.length <= ChapterEditController.MAX_CHAPTER_CHARS } ?: return null
    return ChapterEditWrite(editId, content)
}
