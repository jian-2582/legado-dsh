package io.legado.app.ui.book.read

internal data class ContentDraftRequest(val generation: Long, val revision: Long)

internal data class ContentEditTarget(
    val bookUrl: String,
    val chapterIndex: Int,
    val chapterPos: Int,
) {
    fun matches(bookUrl: String?, chapterIndex: Int): Boolean {
        return this.bookUrl == bookUrl && this.chapterIndex == chapterIndex
    }
}

internal class ContentDraftState {
    var text: String? = null
        private set
    var baseline: String? = null
        private set
    private var restoredChanges = false
    private var revision = 0L
    private var requestGeneration = 0L

    val hasDraft: Boolean
        get() = text != null

    val hasChanges: Boolean
        get() = restoredChanges || (text != null && text != baseline)

    fun restore(text: String, hasChanges: Boolean = false): Boolean {
        if (this.text != null) return false
        this.text = text
        baseline = text
        restoredChanges = hasChanges
        return true
    }

    fun update(text: String): Boolean {
        if (this.text == text) return false
        this.text = text
        revision++
        return true
    }

    fun newRequest(): ContentDraftRequest {
        return ContentDraftRequest(++requestGeneration, revision)
    }

    fun applyLoaded(request: ContentDraftRequest, text: String): String? {
        if (request.generation != requestGeneration || request.revision != revision) return null
        if (this.text != text) revision++
        this.text = text
        baseline = text
        restoredChanges = false
        return text
    }
}

internal data class EditorSelection(val start: Int, val end: Int = start)

/** One command per edit (including replace-all). Retain changed ranges, not 80 whole chapters. */
internal class ChapterEditHistory {
    private data class Change(val at: Int, val removed: String, val inserted: String,
                              val before: EditorSelection, val after: EditorSelection) {
        val size get() = removed.length + inserted.length
    }
    private val undo = ArrayDeque<Change>()
    private val redo = ArrayDeque<Change>()
    private var size = 0
    val canUndo get() = undo.isNotEmpty()
    val canRedo get() = redo.isNotEmpty()

    fun record(old: String, new: String, before: EditorSelection, after: EditorSelection) {
        if (old == new) return
        var left = 0
        val common = minOf(old.length, new.length)
        while (left < common && old[left] == new[left]) left++
        var suffix = 0
        while (suffix < common - left && old[old.lastIndex - suffix] == new[new.lastIndex - suffix]) suffix++
        val edit = Change(left, old.substring(left, old.length - suffix),
            new.substring(left, new.length - suffix), before, after)
        redo.clear()
        undo.addLast(edit)
        size += edit.size
        while (undo.size > 1 && (undo.size > 80 || size > 1_000_000)) size -= undo.removeFirst().size
    }

    fun step(text: String, backwards: Boolean): Pair<String, EditorSelection>? {
        val edit = (if (backwards) undo else redo).removeLastOrNull() ?: return null
        return if (backwards) {
            redo.addLast(edit)
            size -= edit.size
            text.replaceRange(edit.at, edit.at + edit.inserted.length, edit.removed) to edit.before
        } else {
            undo.addLast(edit)
            size += edit.size
            text.replaceRange(edit.at, edit.at + edit.removed.length, edit.inserted) to edit.after
        }
    }
}
