package io.legado.app.model.localBook

import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.constant.BookType
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.TocLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class LocalBookTocLockInstrumentedTest {

    @Test
    fun repeatedLocalTxtTocReadsKeepDshManagedChapterOrder() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val id = UUID.randomUUID().toString()
        val file = File.createTempFile("dsh-toc-lock-", ".txt", context.cacheDir)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileProvider", file)
        val book = Book(
            bookUrl = uri.toString(),
            originName = file.name,
            name = "TOC lock fixture $id",
            author = "Instrumented test",
            charset = "UTF-8",
            type = BookType.local or BookType.text,
            canUpdate = false,
        )
        val txtTitles = listOf("第1章 TXT旧目录甲", "第2章 TXT旧目录乙", "第3章 TXT旧目录丙")
        val dshTitles = listOf("DSH 新目录甲", "DSH 插入章节", "DSH 新目录乙")
        val dshChapters = dshTitles.mapIndexed { index, title ->
            BookChapter(
                url = "dsh-toc-lock-$id-$index",
                title = title,
                bookUrl = book.bookUrl,
                index = index,
            )
        }

        file.writeText("\n" + txtTitles.joinToString("\n") { title ->
            "$title\n${"这是合成测试正文，用于让 TXT 解析器识别章节边界。\n".repeat(80)}"
        }, Charsets.UTF_8)

        try {
            appDb.bookDao.insert(book)
            appDb.bookChapterDao.insert(*dshChapters.toTypedArray())
            TocLock.lock(book.bookUrl)

            repeat(3) {
                val actual = LocalBook.getChapterList(book).map { it.title }
                assertEquals(dshTitles, actual)
                assertEquals(dshTitles, appDb.bookChapterDao.getChapterList(book.bookUrl).map { it.title })
            }

            val forcedTxtParse = LocalBook.getChapterList(book, forceParse = true).map { it.title }
            assertTrue("强制解析应仍能读到原 TXT 目录：$forcedTxtParse", forcedTxtParse.any { it.contains("TXT旧目录甲") })
            assertEquals(dshTitles, appDb.bookChapterDao.getChapterList(book.bookUrl).map { it.title })
        } finally {
            TocLock.unlock(book.bookUrl)
            appDb.bookChapterDao.delByBook(book.bookUrl)
            appDb.bookDao.delete(book)
            file.delete()
            TextFile.clear()
        }
    }
}
