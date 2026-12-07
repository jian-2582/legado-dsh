package io.legado.app.data.entities.rule

import android.os.Parcelable
import com.google.gson.JsonDeserializer
import io.legado.app.utils.INITIAL_GSON
import kotlinx.parcelize.Parcelize

/**
 * 书籍详情页规则
 */
@Parcelize
data class BookInfoRule(
    var init: String? = null,
    var name: String? = null,
    var author: String? = null,
    var intro: String? = null,
    var kind: String? = null,
    var lastChapter: String? = null,
    var updateTime: String? = null,
    var coverUrl: String? = null,
    var tocUrl: String? = null,
    var wordCount: String? = null,
    var canReName: String? = null,
    var downloadUrls: String? = null,
    /**
     * 相关视频（视频书源专用，选填）。
     * 返回 JSON 数组 [{"name":"标题","url":"详情页地址","cover":"封面(选填)"}]，
     * 或每行一条 `标题|地址`。解析结果存进 book.variable 的 videoRelated 键，
     * 播放页目录里会显示并可跳转播放。留空则不显示相关视频入口。
     */
    var related: String? = null
) : Parcelable {

    companion object {

        val jsonDeserializer = JsonDeserializer<BookInfoRule?> { json, _, _ ->
            when {
                json.isJsonObject -> INITIAL_GSON.fromJson(json, BookInfoRule::class.java)
                json.isJsonPrimitive -> INITIAL_GSON.fromJson(
                    json.asString,
                    BookInfoRule::class.java
                )
                else -> null
            }
        }

    }

}