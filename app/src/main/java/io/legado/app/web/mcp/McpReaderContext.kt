package io.legado.app.web.mcp

import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.model.ReadBook
import io.legado.app.web.dsh.DshWebReadingContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** Resolves whichever reader was most recently active: browser reader first, native reader second. */
internal object McpReaderContext {
    data class Snapshot(
        val book: Book,
        val chapterIndex: Int,
        val position: Int,
        val chapter: BookChapter?,
        val webSessionId: String? = null,
        val content: String? = null,
        val webChapterTitle: String? = null,
        val webCatalogCount: Int? = null,
    ) {
        val chapterTitle: String get() = chapter?.title ?: webChapterTitle ?: book.durChapterTitle.orEmpty()
        val isWeb: Boolean get() = webSessionId != null
    }

    fun current(): Snapshot? {
        val web = DshWebReadingContext.active()
        if (web != null) {
            val context = web.context
            val bookUrl = context.bookUrl
            val index = context.chapterIndex
            if (bookUrl != null && index != null) {
                val book = appDb.bookDao.getBook(bookUrl) ?: Book(
                    bookUrl = bookUrl,
                    origin = context.origin.orEmpty(),
                    name = context.name.orEmpty(),
                    author = context.author.orEmpty(),
                    durChapterTitle = context.chapterTitle,
                )
                return Snapshot(
                        book = book,
                        chapterIndex = index,
                        position = context.position ?: 0,
                        chapter = appDb.bookChapterDao.getChapter(bookUrl, index),
                        webSessionId = web.sessionId,
                        content = context.content,
                        webChapterTitle = context.chapterTitle,
                        webCatalogCount = context.catalogCount,
                    )
            }
        }
        val book = ReadBook.book ?: return null
        val index = ReadBook.durChapterIndex
        return Snapshot(
            book = book,
            chapterIndex = index,
            position = ReadBook.durChapterPos,
            chapter = appDb.bookChapterDao.getChapter(book.bookUrl, index),
        )
    }

    suspend fun command(
        snapshot: Snapshot,
        type: String,
        action: String? = null,
        index: Int? = null,
        position: Int? = null,
        minute: Int? = null,
        rate: Int? = null,
        payload: String? = null,
        maxWidth: Int? = null,
    ): DshWebReadingContext.CommandResult? {
        val sessionId = snapshot.webSessionId ?: return null
        val commandId = UUID.randomUUID().toString()
        val queued = DshWebReadingContext.enqueue(
            sessionId,
            DshWebReadingContext.Command(
                id = commandId,
                type = type,
                action = action,
                index = index,
                position = position,
                minute = minute,
                rate = rate,
                payload = payload,
                maxWidth = maxWidth?.coerceIn(160, 1200),
            )
        ) ?: return null
        if (queued.sessionId != sessionId) return null
        return withTimeoutOrNull(COMMAND_TIMEOUT_MS) { queued.result.await() }
            ?: run {
                DshWebReadingContext.cancel(sessionId, commandId)
                null
            }
    }

    private const val COMMAND_TIMEOUT_MS = 8_000L
}
