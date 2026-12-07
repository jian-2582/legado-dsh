package io.legado.app.web.mcp

import android.net.Uri
import io.legado.app.constant.EventBus
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookGroup
import io.legado.app.data.entities.BookHighlight
import io.legado.app.data.entities.Bookmark
import io.legado.app.help.book.BookHelp
import io.legado.app.help.config.AppConfig
import io.legado.app.help.storage.Backup
import io.legado.app.help.storage.Restore
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import io.legado.app.service.BaseReadAloudService
import io.legado.app.service.McpService
import io.legado.app.service.WebService
import io.legado.app.utils.postEvent
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import splitties.init.appCtx
import java.io.File

/**
 * 「App 本身」的控制工具：书签/笔记、书单分组、书籍元数据与进度、
 * 阅读导航、朗读、备份、App 状态总览。
 *
 * 这一层直接走 App 内部 DAO 与单例，不经过 Web 服务，因此用户一句指令就能生效；
 * 每个写操作都补发对应的 EventBus 事件，让书架/阅读页即时看到变化
 * （后台被 AI 界面盖住时由 BookHelp 的脏标志在 onResume 补刷）。
 */
internal object McpAppTools {

    private val readToolAnnotations = ToolAnnotations(
        readOnlyHint = true,
        openWorldHint = false,
    )
    private val writeToolAnnotations = ToolAnnotations(
        readOnlyHint = false,
        destructiveHint = true,
        idempotentHint = false,
        openWorldHint = false,
    )

    private fun ok(text: String) = CallToolResult(content = listOf(TextContent(text)))

    private fun err(text: String) = CallToolResult(
        content = listOf(TextContent(text)),
        isError = true,
    )

    private fun stringProp(description: String) = buildJsonObject {
        put("type", "string")
        put("description", description)
    }

    private fun strArg(arguments: JsonObject?, key: String): String? {
        val primitive = arguments?.get(key) as? JsonPrimitive ?: return null
        return primitive.contentOrNull?.ifBlank { null }
    }

    private fun intArg(arguments: JsonObject?, key: String): Int? {
        val primitive = arguments?.get(key) as? JsonPrimitive ?: return null
        return primitive.content.trim().toIntOrNull()
    }

    private fun longArg(arguments: JsonObject?, key: String): Long? {
        val primitive = arguments?.get(key) as? JsonPrimitive ?: return null
        return primitive.content.trim().toLongOrNull()
    }

    private fun boolArg(arguments: JsonObject?, key: String, default: Boolean): Boolean {
        // 直接读 JsonPrimitive.content：JSON 布尔 true/false、数字 1/0、字符串
        // "true"/"false" 都能识别。strArg 的 contentOrNull 只认字符串，AI 若传
        // 布尔会被静默忽略并落回默认值，可能造成「以为预览、其实写入」。
        val raw = (arguments?.get(key) as? JsonPrimitive)?.content?.trim()
            ?: return default
        if (raw.isEmpty()) return default
        return !raw.equals("false", ignoreCase = true) && !raw.equals("0")
    }

    private fun requireBook(bookUrl: String?): Book? =
        bookUrl?.let { appDb.bookDao.getBook(it) }

    private fun refreshBookshelf() {
        postEvent(EventBus.BOOKSHELF_REFRESH, "")
        postEvent(EventBus.REFRESH_BOOK_INFO, true)
    }

    fun register(server: Server) {
        registerBookmarks(server)
        registerNotes(server)
        registerGroups(server)
        registerBookInfo(server)
        registerNavigate(server)
        registerReadAloud(server)
        registerBackup(server)
        registerAppStatus(server)
    }

    // ---------------------------------------------------------------- 1. 书签 / 笔记

    private fun registerBookmarks(server: Server) {
        server.addTool(
            name = "legado_bookmarks",
            description = "管理书签与读书笔记。action：list（列出某书全部书签）、search（按关键词找笔记）、" +
                "add（在指定章加书签/写笔记）、delete（按 time 删除）。" +
                "书签按「书名+作者」关联，不是 bookUrl；add 时会自动填好书名、作者、章名与正文片段，" +
                "content 可写 AI 生成的批注或摘要。适合「给这一章加个书签」「把全书摘要存成笔记」。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("action", stringProp("list / search / add / delete"))
                    put("bookUrl", stringProp("书籍的 bookUrl；list/search/add 必填"))
                    put("index", stringProp("章节序号；add 时默认取当前阅读章"))
                    put("pos", stringProp("章内字符位置；add 时默认当前阅读位置"))
                    put("content", stringProp("笔记内容；add 时可选"))
                    put("key", stringProp("search 时的关键词"))
                    put("time", stringProp("delete 时书签的 time 主键，从 list 取得"))
                },
                required = listOf("action"),
            ),
            toolAnnotations = writeToolAnnotations,
        ) { request ->
            try {
                val action = strArg(request.arguments, "action") ?: "list"
                val bookUrl = strArg(request.arguments, "bookUrl")
                when (action) {
                    "list", "search" -> {
                        val book = requireBook(bookUrl)
                            ?: return@addTool err("list/search 需要正确的 bookUrl")
                        val key = strArg(request.arguments, "key")
                        val list = if (action == "search" && key != null) {
                            appDb.bookmarkDao.search(book.name, book.author, key)
                        } else {
                            appDb.bookmarkDao.getByBook(book.name, book.author)
                        }
                        if (list.isEmpty()) return@addTool ok("《${book.name}》没有匹配的书签")
                        val rows = list.map {
                            mapOf(
                                "time" to it.time,
                                "chapterIndex" to it.chapterIndex,
                                "chapterName" to it.chapterName,
                                "chapterPos" to it.chapterPos,
                                "content" to it.content,
                                "bookText" to it.bookText.take(120),
                            )
                        }
                        ok("《${book.name}》共 ${rows.size} 条\n" +
                            McpFormat.truncate(McpFormat.toPrettyJson(rows)))
                    }

                    "add" -> {
                        val book = requireBook(bookUrl)
                            ?: return@addTool err("add 需要正确的 bookUrl")
                        val reader = McpReaderContext.current()?.takeIf { it.book.bookUrl == book.bookUrl }
                        val index = intArg(request.arguments, "index") ?: reader?.chapterIndex ?: book.durChapterIndex
                        val pos = intArg(request.arguments, "pos") ?: reader?.position ?: book.durChapterPos
                        val chapter = appDb.bookChapterDao.getChapter(book.bookUrl, index)
                        val content = strArg(request.arguments, "content").orEmpty()
                        val full = chapter?.let { BookHelp.getContent(book, it) }
                        val excerpt = full?.let {
                            val from = (pos - 40).coerceAtLeast(0).coerceAtMost(it.length)
                            val to = (pos + 80).coerceAtMost(it.length)
                            if (from < to) it.substring(from, to).replace('\n', ' ') else ""
                        }.orEmpty()
                        val mark = Bookmark(
                            time = System.currentTimeMillis(),
                            bookName = book.name,
                            bookAuthor = book.author,
                            chapterIndex = index,
                            chapterPos = pos,
                            chapterName = chapter?.title ?: book.durChapterTitle.orEmpty(),
                            bookText = excerpt,
                            content = content,
                        )
                        appDb.bookmarkDao.insert(mark)
                        ok("已加书签：${book.name} [$index] ${mark.chapterName} @$pos\n" +
                            "time=${mark.time}" + if (content.isEmpty()) "" else "\n笔记：$content")
                    }

                    "delete" -> {
                        val time = longArg(request.arguments, "time")
                            ?: return@addTool err("delete 需要 time 主键")
                        val target = appDb.bookmarkDao.all.firstOrNull { it.time == time }
                            ?: return@addTool err("没找到 time=$time 的书签")
                        appDb.bookmarkDao.delete(target)
                        ok("已删除书签 time=$time（${target.bookName} [${target.chapterIndex}]）")
                    }

                    else -> err("action 只能是 list / search / add / delete")
                }
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 1b. 章末笔记 / 划线

    private fun registerNotes(server: Server) {
        server.addTool(
            name = "legado_notes",
            description = "管理「整本书的备忘」与「正文划线」。action：memo_get / memo_set（整本书一段笔记）、" +
                "highlight_list / highlight_add / highlight_delete（划线与划线批注）。" +
                "适合「把全书人物表记到这本书的备忘里」「给这一段划线并写上批注」。" +
                "与 legado_bookmarks 的区别：书签是「读到哪一页」，笔记与划线是「读到什么内容」。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("action", stringProp("memo_get / memo_set / highlight_list / highlight_add / highlight_delete"))
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("content", stringProp("memo_set 的笔记全文；传空串等于清空"))
                    put("index", stringProp("highlight_add：章节序号"))
                    put("pos", stringProp("highlight_add：划线起始字符位置"))
                    put("posEnd", stringProp("highlight_add：划线结束字符位置；不传则取 text 长度"))
                    put("text", stringProp("highlight_add：被划线的原文片段"))
                    put("note", stringProp("highlight_add：划线批注"))
                    put("time", stringProp("highlight_delete：划线的 time 主键，从 list 取得"))
                },
                required = listOf("action", "bookUrl"),
            ),
            toolAnnotations = writeToolAnnotations,
        ) { request ->
            try {
                val action = strArg(request.arguments, "action") ?: "memo_get"
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                when (action) {
                    "memo_get" -> {
                        val memo = appDb.bookMemoDao.get(bookUrl)
                        ok(if (memo == null) "《${book.name}》还没有备忘" else
                            "《${book.name}》备忘（更新于 ${memo.updatedAt}）：\n${memo.content}")
                    }

                    "memo_set" -> {
                        // 允许空串：传 "" 就是清空备忘，不能走 strArg 的 ifBlank 过滤
                        val content = (request.arguments?.get("content") as? JsonPrimitive)
                            ?.contentOrNull
                            ?: return@addTool err("memo_set 需要 content（清空请传空串 \"\"）")
                        appDb.bookMemoDao.save(bookUrl, content)
                        ok("《${book.name}》备忘已保存（${content.length} 字）")
                    }

                    "highlight_list" -> {
                        val list = appDb.bookHighlightDao.getByBook(bookUrl)
                        if (list.isEmpty()) return@addTool ok("《${book.name}》没有划线")
                        val rows = list.map {
                            mapOf(
                                "time" to it.time,
                                "chapterIndex" to it.chapterIndex,
                                "chapterName" to it.chapterName,
                                "pos" to "${it.chapterPos}..${it.chapterPosEnd}",
                                "text" to it.bookText.take(120),
                                "note" to it.note,
                            )
                        }
                        ok("《${book.name}》共 ${rows.size} 条划线\n" +
                            McpFormat.truncate(McpFormat.toPrettyJson(rows)))
                    }

                    "highlight_add" -> {
                        val index = intArg(request.arguments, "index")
                            ?: return@addTool err("highlight_add 需要 index")
                        val pos = intArg(request.arguments, "pos")
                            ?: return@addTool err("highlight_add 需要 pos")
                        val text = strArg(request.arguments, "text")
                            ?: return@addTool err("highlight_add 需要 text（被划线的原文）")
                        val posEnd = intArg(request.arguments, "posEnd") ?: (pos + text.length)
                        val chapter = appDb.bookChapterDao.getChapter(bookUrl, index)
                        val highlight = BookHighlight(
                            time = System.currentTimeMillis(),
                            bookUrl = bookUrl,
                            chapterUrl = chapter?.url.orEmpty(),
                            bookName = book.name,
                            bookAuthor = book.author,
                            chapterIndex = index,
                            chapterPos = pos,
                            chapterPosEnd = posEnd,
                            chapterName = chapter?.title.orEmpty(),
                            bookText = text,
                            note = strArg(request.arguments, "note").orEmpty(),
                        )
                        appDb.bookHighlightDao.insert(highlight)
                        refreshBookshelf()
                        ok("已加划线：[$index] ${highlight.chapterName} @$pos..$posEnd\n" +
                            "time=${highlight.time}")
                    }

                    "highlight_delete" -> {
                        val time = longArg(request.arguments, "time")
                            ?: return@addTool err("highlight_delete 需要 time")
                        val target = appDb.bookHighlightDao.all.firstOrNull { it.time == time }
                            ?: return@addTool err("没找到 time=$time 的划线")
                        appDb.bookHighlightDao.delete(target)
                        refreshBookshelf()
                        ok("已删除划线 time=$time")
                    }

                    else -> err("action 只能是 memo_get / memo_set / highlight_list / highlight_add / highlight_delete")
                }
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 2. 书单分组

    private fun registerGroups(server: Server) {
        server.addTool(
            name = "legado_groups",
            description = "管理书架分组并把书归入分组。action：list（列分组及各组书数）、" +
                "create / rename / delete（分组增删改）、set_book（把某书加入/移出/替换分组）、" +
                "set_sort（改书架排序方式）、list_books（列某组下的书）。" +
                "注意：group 是位掩码，用户分组 id 必须是 2 的幂；create 会自动分配合法 id。" +
                "适合「把所有本地书归到『已下载』组」「给这几本书建个分组」。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("action", stringProp("list / create / rename / delete / set_book / set_sort / list_books"))
                    put("groupId", stringProp("分组 id（Long）"))
                    put("name", stringProp("分组名称；create/rename 用"))
                    put("bookUrl", stringProp("set_book 时的 bookUrl"))
                    put("mode", stringProp("set_book：add / remove / replace；默认 add"))
                    put("sort", stringProp("set_sort：0 按阅读时间 / 1 按更新时间 / 2 按书名 / 3 手动排序"))
                },
                required = listOf("action"),
            ),
            toolAnnotations = writeToolAnnotations,
        ) { request ->
            try {
                val action = strArg(request.arguments, "action") ?: "list"
                when (action) {
                    "list", "list_books" -> {
                        val groups = appDb.bookGroupDao.all.sortedBy { it.order }
                        val books = appDb.bookDao.all
                        if (action == "list_books") {
                            val id = longArg(request.arguments, "groupId")
                                ?: return@addTool err("list_books 需要 groupId")
                            val hit = books.filter { it.group and id > 0 }
                            val rows = hit.map {
                                mapOf("name" to it.name, "author" to it.author, "bookUrl" to it.bookUrl)
                            }
                            return@addTool ok(
                                "${groups.firstOrNull { it.groupId == id }?.groupName ?: id} 下 ${rows.size} 本\n" +
                                    McpFormat.truncate(McpFormat.toPrettyJson(rows))
                            )
                        }
                        val rows = groups.map { g ->
                            mapOf(
                                "groupId" to g.groupId,
                                "groupName" to g.groupName,
                                "order" to g.order,
                                "show" to g.show,
                                "bookCount" to if (g.groupId > 0) {
                                    books.count { it.group and g.groupId > 0 }
                                } else -1,
                            )
                        }
                        ok("共 ${rows.size} 个分组（bookCount=-1 表示系统虚拟分组）\n" +
                            McpFormat.truncate(McpFormat.toPrettyJson(rows)))
                    }

                    "create" -> {
                        val name = strArg(request.arguments, "name")
                            ?: return@addTool err("create 需要 name")
                        if (appDb.bookGroupDao.getByName(name) != null) {
                            return@addTool err("分组「$name」已存在")
                        }
                        if (!appDb.bookGroupDao.canAddGroup) {
                            return@addTool err("分组数量已达上限（Legado 最多 63 个自定义分组）")
                        }
                        val id = appDb.bookGroupDao.getUnusedId()
                        val group = BookGroup(
                            groupId = id,
                            groupName = name,
                            order = appDb.bookGroupDao.maxOrder + 1,
                        )
                        appDb.bookGroupDao.insert(group)
                        refreshBookshelf()
                        ok("已建分组：$name（groupId=$id）")
                    }

                    "rename" -> {
                        val id = longArg(request.arguments, "groupId")
                            ?: return@addTool err("rename 需要 groupId")
                        val name = strArg(request.arguments, "name")
                            ?: return@addTool err("rename 需要 name")
                        val group = appDb.bookGroupDao.getByID(id)
                            ?: return@addTool err("没找到 groupId=$id 的分组")
                        if (id <= 0) return@addTool err("系统虚拟分组不能改名")
                        group.groupName = name
                        appDb.bookGroupDao.update(group)
                        refreshBookshelf()
                        ok("分组已改名：$name（groupId=$id）")
                    }

                    "delete" -> {
                        val id = longArg(request.arguments, "groupId")
                            ?: return@addTool err("delete 需要 groupId")
                        if (id <= 0) return@addTool err("系统虚拟分组不能删除")
                        val group = appDb.bookGroupDao.getByID(id)
                            ?: return@addTool err("没找到 groupId=$id 的分组")
                        appDb.bookGroupDao.delete(group)
                        // 把仍带这个位掩码的书清掉该位，避免留下悬空分组
                        appDb.bookDao.all.filter { it.group and id > 0 }.forEach {
                            it.group = it.group and id.inv()
                            appDb.bookDao.update(it)
                        }
                        refreshBookshelf()
                        ok("已删除分组 ${group.groupName}（groupId=$id），并从相关书籍上移除该标记")
                    }

                    "set_book" -> {
                        val id = longArg(request.arguments, "groupId")
                            ?: return@addTool err("set_book 需要 groupId")
                        if (id <= 0 || (id and (id - 1)) != 0L) {
                            return@addTool err("groupId=$id 不是合法的自定义分组（必须是正的 2 的幂）")
                        }
                        val bookUrl = strArg(request.arguments, "bookUrl")
                            ?: return@addTool err("set_book 需要 bookUrl")
                        val book = appDb.bookDao.getBook(bookUrl)
                            ?: return@addTool err("未找到书籍：$bookUrl")
                        val mode = strArg(request.arguments, "mode") ?: "add"
                        book.group = when (mode) {
                            "add" -> book.group or id
                            "remove" -> book.group and id.inv()
                            "replace" -> id
                            else -> return@addTool err("mode 只能是 add / remove / replace")
                        }
                        appDb.bookDao.update(book)
                        refreshBookshelf()
                        ok("《${book.name}》分组已更新：group=${book.group}（$mode $id）")
                    }

                    "set_sort" -> {
                        val sort = intArg(request.arguments, "sort")
                            ?: return@addTool err("set_sort 需要 sort（0..3）")
                        if (sort !in 0..3) return@addTool err("sort 只能是 0..3")
                        AppConfig.bookshelfSort = sort
                        refreshBookshelf()
                        ok("书架排序已设为 $sort（0 阅读时间 / 1 更新时间 / 2 书名 / 3 手动）")
                    }

                    else -> err("action 只能是 list / create / rename / delete / set_book / set_sort / list_books")
                }
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 3. 书籍元数据 / 进度

    private fun registerBookInfo(server: Server) {
        server.addTool(
            name = "legado_book_info",
            description = "查看或修改书籍信息、阅读进度，以及移出书架。action：get / update / progress / delete。" +
                "update 用 fields 传 JSON，可改 name、author、cover、intro、tag、canUpdate、order、group；" +
                "progress 用 index / pos 设置读到第几章第几字；delete 必须显式传 confirm=true 才执行。" +
                "适合「把这本书作者改成 X」「给书换封面简介」「把这几本移出书架」「跳到上次进度」。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("action", stringProp("get / update / progress / delete"))
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("fields", stringProp("""update 用的 JSON，如 {"name":"新名","intro":"新简介"}"""))
                    put("index", stringProp("progress：章节序号"))
                    put("pos", stringProp("progress：章内字符位置"))
                    put("confirm", stringProp("delete 时必须为 true"))
                },
                required = listOf("action", "bookUrl"),
            ),
            toolAnnotations = writeToolAnnotations,
        ) { request ->
            try {
                val action = strArg(request.arguments, "action") ?: "get"
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                when (action) {
                    "get" -> {
                        val row = mapOf(
                            "bookUrl" to book.bookUrl,
                            "name" to book.name,
                            "author" to book.author,
                            "origin" to book.origin,
                            "kind" to book.kind,
                            "customTag" to book.customTag,
                            "coverUrl" to book.coverUrl,
                            "customCoverUrl" to book.customCoverUrl,
                            "intro" to book.intro,
                            "customIntro" to book.customIntro,
                            "group" to book.group,
                            "order" to book.order,
                            "canUpdate" to book.canUpdate,
                            "totalChapterNum" to book.totalChapterNum,
                            "durChapterIndex" to book.durChapterIndex,
                            "durChapterTitle" to book.durChapterTitle,
                            "durChapterPos" to book.durChapterPos,
                            "latestChapterTitle" to book.latestChapterTitle,
                        )
                        ok(McpFormat.toPrettyJson(row))
                    }

                    "update" -> {
                        val raw = strArg(request.arguments, "fields")
                            ?: return@addTool err("update 需要 fields")
                        val obj = runCatching { Json.parseToJsonElement(raw).jsonObject }
                            .getOrElse { return@addTool err("fields 不是合法 JSON 对象：${it.localizedMessage}") }
                        val changed = mutableListOf<String>()
                        obj["name"]?.jsonPrimitive?.contentOrNull?.let { book.name = it; changed += "name" }
                        obj["author"]?.jsonPrimitive?.contentOrNull?.let { book.author = it; changed += "author" }
                        obj["cover"]?.jsonPrimitive?.contentOrNull?.let {
                            book.customCoverUrl = it; changed += "cover"
                        }
                        obj["intro"]?.jsonPrimitive?.contentOrNull?.let {
                            book.customIntro = it; changed += "intro"
                        }
                        obj["tag"]?.jsonPrimitive?.contentOrNull?.let {
                            book.customTag = it; changed += "tag"
                        }
                        obj["canUpdate"]?.jsonPrimitive?.contentOrNull?.let {
                            book.canUpdate = it.equals("true", ignoreCase = true)
                            changed += "canUpdate"
                        }
                        obj["order"]?.jsonPrimitive?.intOrNull?.let {
                            book.order = it; changed += "order"
                        }
                        obj["group"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()?.let {
                            book.group = it; changed += "group"
                        }
                        if (changed.isEmpty()) return@addTool err("fields 里没有可识别的字段")
                        appDb.bookDao.update(book)
                        refreshBookshelf()
                        ok("《${book.name}》已更新：${changed.joinToString(", ")}")
                    }

                    "progress" -> {
                        val index = intArg(request.arguments, "index")
                            ?: return@addTool err("progress 需要 index")
                        val pos = intArg(request.arguments, "pos") ?: 0
                        val activeReader = McpReaderContext.current()
                            ?.takeIf { it.book.bookUrl == book.bookUrl }
                        val count = activeReader?.webCatalogCount
                            ?: appDb.bookChapterDao.getChapterCount(book.bookUrl)
                        if (index < 0 || (count > 0 && index >= count)) {
                            return@addTool err("index=$index 越界（目录 $count 章）")
                        }
                        if (activeReader?.isWeb == true) {
                            val command = McpReaderContext.command(activeReader, "navigate", "goto", index, pos)
                                ?: return@addTool err("网页阅读器暂未响应进度跳转，请确认网页阅读页与 DSH 仍保持连接。")
                            if (!command.success) return@addTool err(command.message)
                        }
                        book.durChapterIndex = index
                        book.durChapterPos = pos
                        book.durChapterTitle =
                            appDb.bookChapterDao.getChapter(book.bookUrl, index)?.title
                                ?: book.durChapterTitle
                        book.durChapterTime = System.currentTimeMillis()
                        appDb.bookDao.update(book)
                        refreshBookshelf()
                        ok("进度已设为 [$index] ${book.durChapterTitle} @$pos" +
                            if (activeReader?.book?.bookUrl == book.bookUrl) "\n（当前阅读页已同步跳转）" else "")
                    }

                    "delete" -> {
                        if (!boolArg(request.arguments, "confirm", false)) {
                            return@addTool err(
                                "移出书架是破坏性操作。确认要删除《${book.name}》请显式传 confirm=true。" +
                                    "这只会从书架移除记录，不会删除本地源文件。"
                            )
                        }
                        book.delete()
                        refreshBookshelf()
                        ok("《${book.name}》已移出书架（本地源文件仍在）")
                    }

                    else -> err("action 只能是 get / update / progress / delete")
                }
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 4. 阅读导航

    private fun registerNavigate(server: Server) {
        server.addTool(
            name = "legado_navigate",
            description = "控制读者当前所在的阅读页：跳到指定章、上一章/下一章、跳到章内某位置、查看当前状态。" +
                "action：status / goto / next / prev / set_pos。只在读者已经打开阅读页时有效；" +
                "若不在阅读页会明确提示，不会偷偷改数据库里的进度而不告知。" +
                "适合「跳到第 100 章」「下一章」「回到这段开头」。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("action", stringProp("status / goto / next / prev / set_pos"))
                    put("index", stringProp("goto：目标章节序号"))
                    put("pos", stringProp("goto / set_pos：章内字符位置"))
                },
                required = listOf("action"),
            ),
            toolAnnotations = writeToolAnnotations,
        ) { request ->
            try {
                val action = strArg(request.arguments, "action") ?: "status"
                val reader = McpReaderContext.current()
                    ?: return@addTool err(
                        "读者现在不在阅读页。请先在手机或网页端打开一本书；" +
                            "只改书架里的进度请用 legado_book_info progress。"
                    )
                val book = reader.book
                val count = reader.webCatalogCount ?: appDb.bookChapterDao.getChapterCount(book.bookUrl)
                val current = reader.chapterIndex
                when (action) {
                    "status" -> {
                        val webSpeech = if (reader.isWeb) McpReaderContext.command(reader, "readAloud", "status") else null
                        ok(buildString {
                            appendLine("书名：${book.name}")
                            appendLine("bookUrl：${book.bookUrl}")
                            appendLine("当前章：$current / 目录 $count 章")
                            appendLine("章标题：${reader.chapterTitle}")
                            appendLine("章内位置：${reader.position}")
                            appendLine("阅读端：${if (reader.isWeb) "网页" else "手机"}")
                            appendLine("在书架：${appDb.bookDao.getBook(book.bookUrl) != null}")
                            if (reader.isWeb) appendLine("网页朗读状态：${webSpeech?.value ?: "暂不可用"}")
                            else appendLine("朗读中：${BaseReadAloudService.isRun && !BaseReadAloudService.pause}")
                        })
                    }

                    "goto", "next", "prev", "set_pos" -> {
                        val target = when (action) {
                            "goto" -> intArg(request.arguments, "index")
                                ?: return@addTool err("goto 需要 index")
                            "next" -> current + 1
                            "prev" -> (current - 1).coerceAtLeast(0)
                            else -> current
                        }
                        if (target < 0 || (count > 0 && target >= count)) {
                            return@addTool err("目标章节 index=$target 越界（目录 $count 章）")
                        }
                        val pos = intArg(request.arguments, "pos")
                            ?: if (action == "set_pos") return@addTool err("set_pos 需要 pos") else 0
                        if (reader.isWeb) {
                            val result = McpReaderContext.command(reader, "navigate", action, target, pos)
                                ?: return@addTool err("网页阅读器暂未响应导航命令，请确认网页阅读页与 DSH 仍保持连接。")
                            if (!result.success) return@addTool err(result.message)
                            ok(result.message.ifBlank { "网页阅读页已跳到 [$target] pos=$pos" })
                        } else {
                            ReadBook.openChapter(target, pos)
                            ok("阅读页已跳到 [$target] pos=$pos" +
                                if (count == 0) "（目录为空，可能尚未加载）" else "")
                        }
                    }

                    else -> err("action 只能是 status / goto / next / prev / set_pos")
                }
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 5. 朗读

    private fun registerReadAloud(server: Server) {
        server.addTool(
            name = "legado_read_aloud",
            description = "控制朗读：开始/暂停/继续/停止、上一段下一段、上下章、定时停止、语速、查看状态。" +
                "action：start / pause / resume / stop / next_paragraph / prev_paragraph / " +
                "next_chapter / prev_chapter / timer / speed / status。" +
                "start 需要读者已在阅读页且当前章正文加载完成。适合「读这一章」「停」「20 分钟后停」" +
                "「语速调到 1.5 倍」。系统 TTS 引擎的安装不在本工具能力内。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("action", stringProp("start / pause / resume / stop / next_paragraph / " +
                        "prev_paragraph / next_chapter / prev_chapter / timer / speed / status"))
                    put("minute", stringProp("timer：多少分钟后自动停止"))
                    put("rate", stringProp("speed：语速整数值，Legado 内部单位，默认设置请先看 status"))
                },
                required = listOf("action"),
            ),
            toolAnnotations = writeToolAnnotations,
        ) { request ->
            try {
                val action = strArg(request.arguments, "action") ?: "status"
                val reader = McpReaderContext.current()
                if (reader?.isWeb == true) {
                    val minute = intArg(request.arguments, "minute")
                    val rate = intArg(request.arguments, "rate")
                    val result = McpReaderContext.command(reader, "readAloud", action, minute = minute, rate = rate)
                        ?: return@addTool err("网页朗读命令未送达，请确认网页阅读页与 DSH 仍保持连接。")
                    if (!result.success) return@addTool err(result.message)
                    return@addTool ok(listOf(result.message, result.value).filterNot { it.isNullOrBlank() }.joinToString("\n"))
                }
                when (action) {
                    "status" -> ok(
                        buildString {
                            appendLine("朗读服务运行：${BaseReadAloudService.isRun}")
                            appendLine("已暂停：${BaseReadAloudService.pause}")
                            appendLine("朗读章序号：${ReadAloud.readAloudChapterIndex}")
                            appendLine("TTS 引擎：${ReadAloud.getEngineName(appCtx)}")
                            appendLine("语速设置：${AppConfig.ttsSpeechRate}")
                            appendLine("当前阅读章：${ReadBook.book?.let { "${it.name} [${ReadBook.durChapterIndex}]" } ?: "（未打开）"}")
                        }
                    )

                    "start" -> {
                        if (ReadBook.book == null || ReadBook.curTextChapter == null) {
                            return@addTool err("需要先在应用内打开一本书、并等当前章正文加载完成才能开始朗读。")
                        }
                        ReadBook.readAloud(true)
                        ok("已请求开始朗读当前章")
                    }

                    "pause" -> { ReadAloud.pause(appCtx); ok("已暂停朗读") }
                    "resume" -> { ReadAloud.resume(appCtx); ok("已继续朗读") }
                    "stop" -> { ReadAloud.stop(appCtx); ok("已停止朗读") }
                    "next_paragraph" -> { ReadAloud.nextParagraph(appCtx); ok("已跳到下一段") }
                    "prev_paragraph" -> { ReadAloud.prevParagraph(appCtx); ok("已跳到上一段") }
                    "next_chapter" -> { ReadAloud.nextChapter(appCtx); ok("已跳到下一章") }
                    "prev_chapter" -> { ReadAloud.prevChapter(appCtx); ok("已跳到上一章") }

                    "timer" -> {
                        val minute = intArg(request.arguments, "minute")
                            ?: return@addTool err("timer 需要 minute")
                        if (minute < 0) return@addTool err("minute 不能为负")
                        ReadAloud.setTimer(appCtx, minute)
                        ok(if (minute == 0) "已取消定时停止" else "已设置 $minute 分钟后停止朗读")
                    }

                    "speed" -> {
                        val rate = intArg(request.arguments, "rate")
                            ?: return@addTool err("speed 需要 rate")
                        AppConfig.ttsSpeechRate = rate
                        ReadAloud.upTtsSpeechRate(appCtx)
                        ok("语速设置已改为 $rate（正在播放时可能要重开朗读才完全生效）")
                    }

                    else -> err("action 不识别，请先查 status 或看工具说明")
                }
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 6. 备份

    private fun registerBackup(server: Server) {
        server.addTool(
            name = "legado_backup",
            description = "导出或恢复完整备份 zip（书架、书源、规则、设置等）。" +
                "action：export（生成备份并返回路径）/ restore（从指定 zip 恢复）/ status（看备份目录）。" +
                "restore 是覆盖式的破坏性操作：必须显式传 confirm=true，且本工具会先自动生成一份" +
                "「恢复前保险备份」并返回其路径，出事可用它再恢复回来。" +
                "App 可以用 file:// Uri 直接读 zip，不需要用户去点系统文件选择器。" +
                "适合「先备份一下再动书」「把上次那份备份恢复回来」。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("action", stringProp("export / restore / status；默认 export"))
                    put("path", stringProp("restore 时备份 zip 的绝对路径"))
                    put("confirm", stringProp("restore 时必须为 true"))
                },
                required = emptyList(),
            ),
            toolAnnotations = writeToolAnnotations,
        ) { request ->
            try {
                val action = strArg(request.arguments, "action") ?: "export"
                when (action) {
                    "status" -> ok(
                        buildString {
                            appendLine("备份目录：${Backup.backupPath}")
                            appendLine("备份目录文件数：${runCatching { File(Backup.backupPath).listFiles()?.size ?: 0 }.getOrDefault(0)}")
                            appendLine("自动备份开启：${AppConfig.autoBackup}")
                        }
                    )

                    "export" -> {
                        val file = Backup.backupForLanTransferLocked(appCtx)
                        ok(
                            buildString {
                                appendLine("备份已生成：${file.absolutePath}")
                                appendLine("大小：${file.length()} 字节")
                                append("可用 legado_backup restore 配 path 恢复它。")
                            }
                        )
                    }

                    "restore" -> {
                        if (!boolArg(request.arguments, "confirm", false)) {
                            return@addTool err(
                                "恢复备份会覆盖当前书架、书源与设置，是破坏性操作。" +
                                    "确认要继续请显式传 confirm=true（本工具会先自动存一份保险备份）。"
                            )
                        }
                        val path = strArg(request.arguments, "path")
                            ?: return@addTool err("restore 需要 path（备份 zip 绝对路径）")
                        val zip = File(path)
                        if (!zip.isFile) return@addTool err("备份文件不存在或不是文件：$path")
                        // 覆盖前先留一份可回头的快照；Backup 与 Restore 共用同一把 mutex，
                        // 但这里是两次独立调用，两次各自加锁，不会死锁。
                        val insurance = Backup.backupForLanTransferLocked(appCtx)
                        val outcome = runCatching {
                            Restore.restoreOrThrow(appCtx, Uri.fromFile(zip))
                        }
                        postEvent(EventBus.BOOKSHELF_REFRESH, "")
                        if (outcome.isFailure) {
                            return@addTool err(
                                "恢复失败：${outcome.exceptionOrNull()?.localizedMessage}\n" +
                                    "恢复前的保险备份仍在：${insurance.absolutePath}"
                            )
                        }
                        ok(
                            buildString {
                                appendLine("备份已恢复：$path")
                                appendLine("恢复前的保险备份：${insurance.absolutePath}")
                                append("如恢复结果不对，可用这个保险备份再 restore 回来。")
                            }
                        )
                    }

                    else -> err("action 只能是 export / restore / status")
                }
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 7. App 状态

    private fun registerAppStatus(server: Server) {
        server.addTool(
            name = "legado_app_status",
            description = "一眼看清这个阅读 App 当前的状态：书架本数、正在读的书与章节、MCP/Web 服务、" +
                "朗读状态、正文缓存占用、书架排序、主题模式。适合用户问「现在什么情况」「服务开着吗」。",
            inputSchema = ToolSchema(
                properties = buildJsonObject { },
                required = emptyList(),
            ),
            toolAnnotations = readToolAnnotations,
        ) { _ ->
            try {
                val books = appDb.bookDao.all
                val cacheBytes = runCatching {
                    File(BookHelp.cachePath).listFiles()
                        ?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
                }.getOrDefault(0L)
                ok(
                    buildString {
                        appendLine("书架：${books.size} 本（本地 ${books.count { it.origin == "loc_book" }} 本）")
                        val reader = McpReaderContext.current()
                        appendLine("正在读：${reader?.let { "${it.book.name} [${it.chapterIndex}] ${it.chapter?.title ?: ""}（${if (it.isWeb) "网页" else "手机"}）" } ?: "（未打开阅读页）"}")
                        appendLine("MCP 服务：${McpService.isServing()}  端口 ${AppConfig.mcpPort}")
                        appendLine("Web 服务：${WebService.isServing(appCtx)}  端口 ${AppConfig.webPort}")
                        appendLine(if (reader?.isWeb == true) "朗读：由网页浏览器控制（使用 legado_read_aloud status 查询）" else "朗读：运行=${BaseReadAloudService.isRun} 暂停=${BaseReadAloudService.pause}")
                        appendLine("书源：${appDb.bookSourceDao.all.size} 个；替换规则：${appDb.replaceRuleDao.all.size} 条；分组：${appDb.bookGroupDao.all.size} 个")
                        appendLine("书签：${appDb.bookmarkDao.all.size} 条")
                        appendLine("正文缓存（顶层文件）：${cacheBytes / 1024} KiB")
                        appendLine("书架排序：${AppConfig.bookshelfSort}；主题模式：${AppConfig.themeMode}")
                    }
                )
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }
}
