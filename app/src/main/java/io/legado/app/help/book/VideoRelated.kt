package io.legado.app.help.book

import android.os.Parcelable
import io.legado.app.data.entities.Book
import io.legado.app.utils.GSON
import io.legado.app.utils.NetworkUtils
import kotlinx.parcelize.Parcelize

/**
 * 相关视频条目，由书源 ruleBookInfo.related 提供。
 *
 * 书源可返回两种形态：
 *  1) JSON 数组：[{"name":"标题","url":"https://…/detail","cover":"https://…/x.jpg"}]
 *  2) 每行一条：标题|https://…/detail   （可选第二段是封面：标题|地址|封面）
 */
@Parcelize
data class VideoRelatedItem(
    var name: String = "",
    var url: String = "",
    var cover: String? = null,
) : Parcelable {

    val isValid: Boolean
        get() = name.isNotBlank() && url.isNotBlank()
}

/** book.variable 里存相关视频列表用的键 */
private const val KEY_VIDEO_RELATED = "__videoRelated"

private const val MAX_RELATED = 30

/**
 * 解析书源返回的相关视频文本，容错处理，坏数据一律丢弃。
 * 相对地址会用详情页地址补全。
 */
fun parseVideoRelated(raw: String?, baseUrl: String?): List<VideoRelatedItem> {
    if (raw.isNullOrBlank()) return emptyList()
    val text = raw.trim()
    val items = if (text.startsWith("[")) parseJsonList(text) else parseLineList(text)
    return items.asSequence()
        .mapNotNull { item ->
            val url = item.url.trim()
            if (item.name.isBlank() || url.isEmpty()) return@mapNotNull null
            item.copy(
                name = item.name.trim().take(80),
                url = runCatching { NetworkUtils.getAbsoluteURL(baseUrl, url) }.getOrDefault(url),
                cover = item.cover?.trim()?.takeIf { it.isNotEmpty() },
            )
        }
        .distinctBy { it.url }
        .take(MAX_RELATED)
        .toList()
}

private fun parseJsonList(text: String): List<VideoRelatedItem> {
    return try {
        GSON.fromJson(text, Array<VideoRelatedItem>::class.java)?.toList() ?: emptyList()
    } catch (_: Exception) {
        emptyList()
    }
}

private fun parseLineList(text: String): List<VideoRelatedItem> {
    val out = ArrayList<VideoRelatedItem>()
    text.lineSequence().forEach { line ->
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return@forEach
        val parts = trimmed.split('|')
        if (parts.size >= 2) {
            out.add(
                VideoRelatedItem(
                    name = parts[0],
                    url = parts[1],
                    cover = parts.getOrNull(2)?.takeIf { it.isNotBlank() },
                )
            )
        }
    }
    return out
}

/** 读取这本书的相关视频 */
val Book.videoRelatedItems: List<VideoRelatedItem>
    get() {
        val json = variableMap[KEY_VIDEO_RELATED] ?: return emptyList()
        return try {
            GSON.fromJson(json, Array<VideoRelatedItem>::class.java)?.toList() ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

/** 写入这本书的相关视频；传空列表等于清空 */
fun Book.saveVideoRelated(items: List<VideoRelatedItem>) {
    val map = HashMap(variableMap)
    if (items.isEmpty()) {
        map.remove(KEY_VIDEO_RELATED)
    } else {
        map[KEY_VIDEO_RELATED] = GSON.toJson(items)
    }
    variable = GSON.toJson(map)
}
