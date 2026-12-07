package io.legado.app.ui.book.read

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import io.legado.app.R
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ContentSaveToken
import io.legado.app.help.book.isLocal
import io.legado.app.model.CacheBook
import io.legado.app.model.ReadBook
import io.legado.app.model.localBook.LocalBook
import io.legado.app.model.webBook.WebBook
import io.legado.app.utils.MD5Utils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class ChapterEditViewModel(private val app: Application) : AndroidViewModel(app) {
    enum class Operation { LOAD, RESTORE, SAVE }
    private data class OpenChapter(
        val book: Book, val chapter: BookChapter, val token: ContentSaveToken, val hadCache: Boolean,
    )
    private var recoveredTitle: String? = null
    private var staleRecovery = false
    var baselineId: String? = null
        private set

    val changes = MutableLiveData(Unit)
    val history = ChapterEditHistory()
    private val draft = ContentDraftState()
    private var opened: OpenChapter? = null
    var title = ""
        private set
    var operation: Operation? = null
        private set
    var error: String? = null
        private set
    var saved = false
        private set
    val draftText get() = draft.text
    val hasDraft get() = draft.hasDraft
    val titleChanged get() = opened?.let { title != it.chapter.title } ?: (recoveredTitle != null)
    val needsLoad get() = opened == null && operation == null
    val hasChanges get() = draft.hasChanges || titleChanged
    val bodyChanged get() = draft.hasChanges
    val ready get() = opened != null && operation == null && !saved

    fun open(
        target: ContentEditTarget,
        restoredTitle: String?,
        restoredBaseline: String?,
        readDraft: () -> String?,
    ) {
        if (!needsLoad) return
        recoveredTitle = restoredTitle
        if (restoredTitle != null) title = restoredTitle
        baselineId = restoredBaseline
        run(Operation.LOAD, R.string.chapter_edit_load_error) {
            // Even if the source went away, show the recovered text so it can still be copied.
            val recovered = draft.text ?: withContext(IO) { readDraft() }
            recovered?.let { draft.restore(it, hasChanges = true) }
            val (source, raw, currentId) = withContext(IO) {
                val book = ReadBook.book?.takeIf { it.bookUrl == target.bookUrl }
                    ?: appDb.bookDao.getBook(target.bookUrl) ?: unavailable()
                val chapter = appDb.bookChapterDao.getChapter(book.bookUrl, target.chapterIndex) ?: unavailable()
                val (token, cached) = BookHelp.chapterEditCache(book, chapter)
                val source = OpenChapter(book, chapter, token, hadCache = cached != null)
                // Reading filters (conversion, replacements, reflow) are presentation, not source text.
                val raw = cached ?: fetchOriginal(source)
                Triple(source, raw, MD5Utils.md5Encode(chapter.url + "\u0000" + chapter.title + "\u0000" + raw))
            }
            opened = source
            staleRecovery = restoredBaseline != null && restoredBaseline != currentId
            baselineId = restoredBaseline ?: currentId
            draft.applyLoaded(draft.newRequest(), raw)
            recovered?.let(draft::update)
            title = restoredTitle ?: source.chapter.title
            if (staleRecovery) error = app.getString(R.string.chapter_edit_conflict)
        }
    }

    fun updateDraft(text: String, before: EditorSelection = EditorSelection(0), after: EditorSelection = before) {
        if (!ready) return
        val old = draft.text ?: return
        if (!draft.update(text)) return
        history.record(old, text, before, after)
        error = null
        changes.value = Unit
    }

    fun rename(value: String) {
        if (!ready) return
        if (value.isBlank()) error = app.getString(R.string.chapter_edit_empty_title)
        else { title = value.trim(); error = null }
        changes.value = Unit
    }

    fun step(backwards: Boolean): EditorSelection? {
        if (!ready) return null
        val (text, selection) = history.step(draft.text ?: return null, backwards) ?: return null
        draft.update(text)
        error = null
        changes.value = Unit
        return selection
    }

    fun restoreOriginal(selection: EditorSelection) {
        val source = opened ?: return
        if (!ready) return
        run(Operation.RESTORE, R.string.chapter_edit_restore_error) {
            val original = withContext(IO) { fetchOriginal(source) }
            val old = checkNotNull(draft.text)
            if (draft.update(original)) history.record(old, original, selection, selection)
        }
    }

    private suspend fun fetchOriginal(source: OpenChapter): String {
        val book = source.book
        // Source rules can mutate their chapter argument. Do not publish metadata from a preview.
        val chapter = source.chapter.copy().apply { deferUpdates = true }
        val content = if (book.isLocal) LocalBook.getContent(book, chapter, throwOnError = true) else {
            val rule = appDb.bookSourceDao.getBookSource(book.origin) ?: unavailable()
            WebBook.getContentAwait(rule, book, chapter, needSave = false)
        }
        return content?.takeIf { it.isNotBlank() } ?: unavailable()
    }

    fun save(target: ContentEditTarget) {
        val source = opened ?: return
        if (!ready || !hasChanges) return
        val text = draft.text ?: return
        if (staleRecovery) {
            error = app.getString(R.string.chapter_edit_conflict)
            changes.value = Unit
            return
        }
        if (draft.hasChanges && text.isBlank()) {
            error = app.getString(R.string.chapter_edit_empty)
            changes.value = Unit
            return
        }
        val body = text.takeIf { draft.hasChanges }
        val name = title
        run(Operation.SAVE, R.string.chapter_edit_save_error) {
            withContext(IO) {
                BookHelp.saveChapterEdit(source.book, source.chapter, source.token, name, body,
                    checkNotNull(draft.baseline), source.hadCache)
            }
            saved = true
            val indexes = target.chapterIndex..target.chapterIndex
            CacheBook.invalidateChapters(target.bookUrl, indexes)
            // A download or layout already in flight must not block the reload of the saved text.
            val index = ReadBook.durChapterIndex
            if ((index - 1..index + 1).any { target.matches(ReadBook.book?.bookUrl, it) }) {
                ReadBook.clearResourceChapters(indexes)
                ReadBook.loadContent(target.chapterIndex, resetPageOffset = false)
            }
        }
    }

    private fun unavailable(): Nothing = error(app.getString(R.string.chapter_edit_unavailable))

    private fun run(op: Operation, failure: Int, block: suspend () -> Unit) {
        operation = op
        error = null
        changes.value = Unit
        viewModelScope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = app.getString(failure, e.localizedMessage ?: e.javaClass.simpleName) }
            finally { operation = null; changes.value = Unit }
        }
    }
}
