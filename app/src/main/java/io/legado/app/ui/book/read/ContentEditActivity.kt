package io.legado.app.ui.book.read

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import io.legado.app.base.BaseActivity
import io.legado.app.databinding.ActivityContentEditBinding
import io.legado.app.model.ReadBook
import io.legado.app.utils.viewbindingdelegate.viewBinding

/** A regular, opaque activity: Android reserves space for system bars and resizes it for the IME. */
class ContentEditActivity : BaseActivity<ActivityContentEditBinding>(fullScreen = false, imageBg = false) {
    override val binding by viewBinding(ActivityContentEditBinding::inflate)

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        if (savedInstanceState != null) return // FragmentManager restores the existing draft and caret.
        val args = intent.extras
        if (args == null || args.getString("bookUrl").isNullOrEmpty() || !args.containsKey("chapterIndex")) {
            finish()
            return
        }
        supportFragmentManager.beginTransaction()
            .add(binding.root.id, ContentEditFragment::class.java, args)
            .commit()
    }

    companion object {
        fun open(reader: Activity) {
            val book = ReadBook.book ?: return
            val index = ReadBook.durChapterIndex
            val pos = ReadBook.durChapterPos
            val chapter = ReadBook.curTextChapter?.takeIf { it.chapter.bookUrl == book.bookUrl && it.chapter.index == index }
            val line = chapter?.getPageByReadPos(pos)?.lines?.firstOrNull {
                !it.isTitle && !it.isImage && pos >= it.chapterPosition && pos < it.chapterPosition + it.text.length
            }
            val target = ContentEditTarget(book.bookUrl, index, (pos - (chapter?.layoutTitleLength ?: 0).coerceAtLeast(0)).coerceAtLeast(0))
            val anchor = line?.text?.drop((pos - line.chapterPosition).coerceAtLeast(0))?.take(48)
            val title = chapter?.title ?: book.durChapterTitle?.takeIf { book.durChapterIndex == index }
            reader.startActivity(createIntent(reader, target, title, anchor))
        }

        internal fun createIntent(context: Context, target: ContentEditTarget, title: String?, anchor: String? = null) =
            Intent(context, ContentEditActivity::class.java).apply {
                putExtra("bookUrl", target.bookUrl)
                putExtra("chapterIndex", target.chapterIndex)
                putExtra("chapterPos", target.chapterPos)
                putExtra("title", title)
                putExtra("anchor", anchor)
            }
    }
}
