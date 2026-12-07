package io.legado.app.ui.video

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import io.legado.app.R
import io.legado.app.base.BaseActivity
import io.legado.app.data.appDb
import io.legado.app.databinding.ActivityVideoRelatedBinding
import io.legado.app.help.book.VideoRelatedItem
import io.legado.app.help.book.videoRelatedItems
import io.legado.app.help.glide.ImageLoader
import io.legado.app.ui.book.info.BookInfoActivity
import io.legado.app.utils.startActivity
import io.legado.app.utils.viewbindingdelegate.viewBinding
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 视频书的「相关」页（书架式网格）。
 *
 * 视频源不需要目录，所以播放页的「目录」按钮对视频书指向这里：
 * 数据来自书源 ruleBookInfo.related，详情解析时写进 book.variable，
 * 每条点开是对应作品的详情页。书源没提供 related 时显示空态。
 */
class VideoRelatedActivity : BaseActivity<ActivityVideoRelatedBinding>() {

    companion object {
        const val EXTRA_BOOK_URL = "bookUrl"
    }

    override val binding by viewBinding(ActivityVideoRelatedBinding::inflate)
    private val adapter = RelatedAdapter()

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        binding.titleBar.title = getString(R.string.video_related)
        binding.recycler.adapter = adapter
        val bookUrl = intent.getStringExtra(EXTRA_BOOK_URL).orEmpty()
        lifecycleScope.launch {
            val items = withContext(IO) {
                appDb.bookDao.getBook(bookUrl)?.videoRelatedItems ?: emptyList()
            }
            adapter.submit(items)
            binding.tvEmpty.isVisible = items.isEmpty()
            binding.recycler.isVisible = items.isNotEmpty()
        }
    }

    private fun openBook(item: VideoRelatedItem) {
        startActivity<BookInfoActivity> {
            putExtra("name", item.name)
            putExtra("bookUrl", item.url)
        }
    }

    private inner class RelatedAdapter : RecyclerView.Adapter<RelatedAdapter.Holder>() {

        private val data = arrayListOf<VideoRelatedItem>()

        fun submit(list: List<VideoRelatedItem>) {
            data.clear()
            data.addAll(list)
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = data.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(layoutInflater.inflate(R.layout.item_video_related_grid, parent, false))

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.bind(data[position])
        }

        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            private val coverView: ImageView = view.findViewById(R.id.iv_cover)
            private val nameView: TextView = view.findViewById(R.id.tv_name)

            fun bind(item: VideoRelatedItem) {
                nameView.text = item.name
                ImageLoader.load(this@VideoRelatedActivity, item.cover)
                    .placeholder(R.drawable.image_cover_default)
                    .error(R.drawable.image_cover_default)
                    .into(coverView)
                itemView.setOnClickListener { openBook(item) }
            }
        }
    }
}
