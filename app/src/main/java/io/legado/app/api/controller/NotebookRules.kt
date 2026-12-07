package io.legado.app.api.controller

import com.google.gson.JsonParser
import io.legado.app.data.entities.Bookmark
import java.security.MessageDigest

internal const val NOTEBOOK_QUOTE_LIMIT = 20_000
internal const val NOTEBOOK_CONTENT_LIMIT = 50_000

internal data class NotebookQuery(val url: String?, val query: String, val offset: Int, val limit: Int)
internal data class NotebookWrite(
    val time: Long?, val revision: String, val url: String,
    val chapterIndex: Int, val chapterPos: Int, val bookText: String, val content: String,
)

internal fun notebookQuery(parameters: Map<String, List<String>>): NotebookQuery {
    val url = parameters["url"]?.firstOrNull()?.takeIf { it.isNotBlank() }
    require(url == null || url.length <= 20_000) { "书籍地址过长" }
    val query = parameters["query"]?.firstOrNull().orEmpty().trim()
    require(query.length <= 200) { "搜索词最多 200 字" }
    fun number(key: String, default: Int, bounds: IntRange): Int {
        val raw = parameters[key]?.firstOrNull() ?: return default
        val value = raw.takeIf { it.matches(Regex("[0-9]+")) }?.toIntOrNull()
        require(value != null && value in bounds) { "$key 参数无效" }
        return value
    }
    return NotebookQuery(url, query, number("offset", 0, 0..1_000_000), number("limit", 40, 1..100))
}

internal fun notebookWrite(json: String?, deleting: Boolean = false): NotebookWrite {
    require(!json.isNullOrBlank() && json.length <= 150_000) { "笔记数据为空或过大" }
    val objectValue = try { JsonParser.parseString(json).asJsonObject }
        catch (_: Exception) { throw IllegalArgumentException("笔记数据格式错误") }
    fun text(key: String, max: Int): String {
        val element = objectValue.get(key) ?: return ""
        require(element.isJsonPrimitive && element.asJsonPrimitive.isString) { "$key 必须是文本" }
        return element.asString.also { require(it.length <= max) { "$key 超出长度限制" } }
    }
    fun number(key: String): Long? {
        val element = objectValue.get(key)?.takeUnless { it.isJsonNull } ?: return null
        require(element.isJsonPrimitive && element.asJsonPrimitive.isNumber) { "$key 必须是整数" }
        val value = element.asString.takeIf { it.matches(Regex("[0-9]+")) }?.toLongOrNull()
        require(value != null && value <= 9_007_199_254_740_991L) { "$key 超出有效整数范围" }
        return value
    }
    val time = number("time")
    require(time == null || time > 0) { "笔记标识无效" }
    val revision = text("revision", 64)
    if (time != null) require(revision.matches(Regex("[a-f0-9]{64}"))) { "请刷新笔记后再操作" }
    if (deleting) require(time != null) { "请指定要删除的笔记" }
    val url = text("bookUrl", 20_000)
    val chapterIndex = number("chapterIndex") ?: 0
    val chapterPos = number("chapterPos") ?: 0
    require(chapterIndex <= Int.MAX_VALUE && chapterPos <= Int.MAX_VALUE) { "章节位置超出范围" }
    val quote = text("bookText", NOTEBOOK_QUOTE_LIMIT)
    val content = text("content", NOTEBOOK_CONTENT_LIMIT)
    if (!deleting) {
        require(quote.isNotBlank() || content.isNotBlank()) { "摘录和笔记不能同时为空" }
        if (time == null) require(url.isNotBlank()) { "请指定笔记所属书籍" }
    }
    return NotebookWrite(time, revision, url, chapterIndex.toInt(), chapterPos.toInt(), quote, content)
}

/** Includes every persisted field, so a phone-side edit cannot be silently overwritten. */
internal fun notebookRevision(note: Bookmark): String {
    val fields = listOf(note.time.toString(), note.bookName, note.bookAuthor,
        note.chapterIndex.toString(), note.chapterPos.toString(), note.chapterName, note.bookText, note.content)
    val source = fields.joinToString("") { "${it.length}:$it" }
    return MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

internal fun requireNotebookRevision(note: Bookmark?, revision: String): Bookmark {
    require(note != null) { "笔记已被删除，请刷新列表" }
    require(notebookRevision(note) == revision) { "笔记已在手机或其他页面修改，请刷新列表后再编辑；当前草稿仍保留" }
    return note
}
