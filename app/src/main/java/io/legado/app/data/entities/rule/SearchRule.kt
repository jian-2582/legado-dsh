package io.legado.app.data.entities.rule

import android.os.Parcelable
import com.google.gson.JsonDeserializer
import io.legado.app.utils.INITIAL_GSON
import kotlinx.parcelize.Parcelize

/**
 * 搜索结果处理规则
 */
@Parcelize
data class SearchRule(
    /**校验关键字**/
    var checkKeyWord: String? = null,
    override var bookList: String? = null,
    override var name: String? = null,
    override var author: String? = null,
    override var intro: String? = null,
    override var kind: String? = null,
    override var lastChapter: String? = null,
    override var updateTime: String? = null,
    override var bookUrl: String? = null,
    override var coverUrl: String? = null,
    override var wordCount: String? = null,
    /**
     * 搜索排序入口（选填）。每行一条 `名称=值`，例如：
     *   最新=new
     *   最热=hot
     * 搜索时会把 searchUrl 里的 {{sort}} 换成选中的值；
     * 书源没有声明 sort、或 searchUrl 里没有 {{sort}} 时，这排入口不会出现。
     */
    var sort: String? = null
) : BookListRule, Parcelable {

    companion object {

        val jsonDeserializer = JsonDeserializer<SearchRule?> { json, _, _ ->
            when {
                json.isJsonObject -> INITIAL_GSON.fromJson(json, SearchRule::class.java)
                json.isJsonPrimitive -> INITIAL_GSON.fromJson(json.asString, SearchRule::class.java)
                else -> null
            }
        }

    }

}