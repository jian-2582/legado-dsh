package io.legado.app.web.mcp

import androidx.annotation.Keep
import com.google.gson.annotations.SerializedName
import io.legado.app.constant.BookType
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.TocLock
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File

/**
 * v21：把「一章扩写成 N 章」做成一次调用。
 *
 * 背景（v20 及以前的真实 bug）：网络书只有 1 章时，AI 想扩写成 20 章，
 * - legado_batch_update_chapters 前置校验 `index !in byIndex`，写 index=1..19 会被整批拒绝；
 * - legado_edit_toc insert 一次只插一章，要调 19 次；
 * - 每次目录编辑发 REFRESH_BOOK_TOC，阅读页联网重拉目录并 delByBook 覆盖，
 *   刚插的章当场被书源那份 1 章冲掉。
 * 三者叠加的观感就是「正文改得动，目录永远是一章」。
 *
 * 本工具一次做完：备份原目录+原第 0 章原稿 → 重建整本目录 → 逐章写正文缓存 →
 * 更新 totalChapterNum/进度 → 给目录上锁（TocLock）→ 通知阅读页重载。
 * 上锁后各处自动目录刷新只从数据库重载；网络书不再联网覆盖，本地 TXT 也不再反复解析旧目录。
 * 要恢复原书目录，用 action=revert 或 legado_toc_lock action=unlock 再手动刷新。
 */
internal object McpExpandTools {

    private val writeTools = ToolAnnotations(
        readOnlyHint = false,
        destructiveHint = true,
        idempotentHint = false,
        openWorldHint = false,
    )

    private fun ok(text: String) = CallToolResult(content = listOf(TextContent(text)))
    private fun err(text: String) = CallToolResult(
        content = listOf(TextContent(text)), isError = true,
    )

    private fun stringProp(description: String) = buildJsonObject {
        put("type", "string")
        put("description", description)
    }

    private fun strArg(arguments: JsonObject?, key: String): String? {
        val primitive = arguments?.get(key) as? JsonPrimitive ?: return null
        return primitive.contentOrNull?.ifBlank { null }
    }

    private fun boolArg(arguments: JsonObject?, key: String, default: Boolean): Boolean {
        val raw = (arguments?.get(key) as? JsonPrimitive)?.content?.trim() ?: return default
        if (raw.isEmpty()) return default
        return !raw.equals("false", ignoreCase = true) && !raw.equals("0")
    }

    private data class Note(val title: String, val content: String)

    /** 只保留最近一次扩写前的样子；不追求多级版本栈，避免把整本正文复制多份。 */
    @Keep
    data class TocBackup(
        // Keep persisted keys stable and accept the short keys emitted by earlier R8 builds.
        @SerializedName(value = "time", alternate = ["a"])
        val time: Long = System.currentTimeMillis(),
        @SerializedName(value = "chapters", alternate = ["b"])
        val chapters: List<BookChapter> = emptyList(),
        @SerializedName(value = "totalChapterNum", alternate = ["c"])
        val totalChapterNum: Int = 0,
        @SerializedName(value = "durChapterIndex", alternate = ["d"])
        val durChapterIndex: Int = 0,
        @SerializedName(value = "durChapterPos", alternate = ["e"])
        val durChapterPos: Int = 0,
        @SerializedName(value = "firstChapterText", alternate = ["f"])
        val firstChapterText: String? = null,
    )

    private fun backupFile(book: Book): File =
        File(McpBackup.dirFor(book), "expand_backup.json")

    private fun readBackup(book: Book): TocBackup? = runCatching {
        val file = backupFile(book)
        if (!file.isFile) return null
        GSON.fromJsonObject<TocBackup>(file.readText()).getOrNull()
    }.getOrNull()

    fun register(server: Server) {
        registerExpandBook(server)
        registerTocLock(server)
    }

    // ---------------------------------------------------------------- 1. 扩写整本

    private fun registerExpandBook(server: Server) {
        server.addTool(
            name = "legado_expand_book",
            description = "把一本书一次性扩写/重构成 N 章：传入 [{title,content}] 数组，" +
                "一次完成「重建目录 + 逐章写正文」，专治原来只有 1 章想扩成 20 章的场景。" +
                "⚠️ 这是整本目录替换：原目录会被新数组完全取代（不是追加），" +
                "但会先把原目录与原第 0 章原稿备份到 ai_backup/…/expand_backup.json，" +
                "可用 action=revert 完整回退。" +
                "执行后自动给这本书的目录上锁：网络书不会被书源目录覆盖，本地 TXT 也不会被自动重新解析覆盖。" +
                "默认 dryRun=true 只预览；真正执行必须 dryRun=false 且 confirm=true。" +
                "不要再用 legado_batch_update_chapters 先写 index=1..19（目录只有 1 章时它整批拒绝），" +
                "也不要用 legado_edit_toc insert 插 19 次 —— 本工具一次搞定。" +
                "其它 action：status（只读，看章节数/锁定/备份）、revert（恢复扩写前的目录与正文，需 confirm=true）。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("action", stringProp("expand（默认）/ status / revert"))
                    put("chapters", stringProp(
                        "expand 必填，JSON 数组字符串：[{\"title\":\"第一章 …\",\"content\":\"正文…\"}]；" +
                            "title 与 content 都不能为空，最多 500 章，总字数上限 2000 万字"
                    ))
                    put("dryRun", stringProp("true/false；默认 true 只预览"))
                    put("confirm", stringProp("非 dryRun / revert 执行时必须传 true"))
                },
                required = listOf("bookUrl"),
            ),
            toolAnnotations = writeTools,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val action = strArg(request.arguments, "action") ?: "expand"
                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                when (action) {
                    "status" -> status(book)
                    "revert" -> revert(book, request.arguments)
                    "expand" -> expand(book, request.arguments)
                    else -> err("action 只能是 expand / status / revert，收到：$action")
                }
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    private fun status(book: Book): CallToolResult {
        val list = appDb.bookChapterDao.getChapterList(book.bookUrl)
        val backup = readBackup(book)
        return ok(buildString {
            appendLine("《${book.name}》目录状态")
            appendLine("bookUrl：${book.bookUrl}")
            appendLine("origin：${book.origin}（${if (book.origin == BookType.localTag) "本地书" else "网络书"}）")
            appendLine("数据库目录：${list.size} 章；book.totalChapterNum=${book.totalChapterNum}")
            appendLine("目录锁定：${if (TocLock.isLocked(book.bookUrl)) "已上锁（自动刷新不再联网/重解析覆盖）" else "未上锁"}")
            appendLine("扩写备份：${if (backup == null) "无" else "有，${backup.chapters.size} 章，可用 action=revert 回退"}")
            appendLine("前 5 章：")
            list.take(5).forEach { appendLine("  [${it.index}] ${it.title}") }
        })
    }

    private fun parseChapters(raw: String?): List<Note> {
        if (raw.isNullOrBlank()) throw IllegalArgumentException("expand 需要 chapters（JSON 数组字符串）")
        val arr = Json.parseToJsonElement(raw).jsonArray
        if (arr.isEmpty()) throw IllegalArgumentException("chapters 不能是空数组")
        if (arr.size > 500) throw IllegalArgumentException("一次最多 500 章，收到 ${arr.size} 章")
        var total = 0L
        val notes = arr.mapIndexed { i, element ->
            val obj = element.jsonObject
            val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val content = obj["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (title.isEmpty()) throw IllegalArgumentException("第 $i 章 title 为空")
            if (content.isEmpty()) throw IllegalArgumentException("第 $i 章「$title」content 为空（saveText 会忽略空串）")
            total += content.length
            Note(title, content)
        }
        if (total > 20_000_000) {
            throw IllegalArgumentException("总字数 $total 超过 2000 万上限，请分批或压缩")
        }
        return notes
    }

    private fun expand(book: Book, arguments: JsonObject?): CallToolResult {
        val notes = try {
            parseChapters(strArg(arguments, "chapters"))
        } catch (error: Exception) {
            return err("chapters 不合法：${error.localizedMessage}")
        }
        val oldList = appDb.bookChapterDao.getChapterList(book.bookUrl)
        val dup = notes.groupingBy { it.title }.eachCount().filter { it.value > 1 }.keys
        val dupHint = if (dup.isEmpty()) ""
        else "\n⚠️ 有重名章标题：${dup.take(5).joinToString("、")}" +
            if (dup.size > 5) " 等 ${dup.size} 个" else ""
        val preview = buildString {
            appendLine("《${book.name}》整本扩写预览")
            appendLine("目录：${oldList.size} 章 → ${notes.size} 章（整本替换，不是追加）")
            appendLine("总字数：${notes.sumOf { it.content.length }}")
            appendLine("章目：")
            notes.take(30).forEachIndexed { i, n ->
                appendLine("  [$i] ${n.title}（${n.content.length} 字）")
            }
            if (notes.size > 30) appendLine("  … 其余 ${notes.size - 30} 章略")
            appendLine("执行后会：备份原目录+原第 0 章原稿 → 重建目录 → 逐章写章节缓存 → 目录上锁")
            append(dupHint)
        }
        if (boolArg(arguments, "dryRun", true)) {
            return ok("【预览，未写入】\n$preview\n\n确认后传 dryRun=false 且 confirm=true 执行。")
        }
        if (!boolArg(arguments, "confirm", false)) {
            return err("整本目录替换是破坏性操作，非 dryRun 执行必须显式传 confirm=true")
        }

        // ① 备份：原目录全字段 + 原第 0 章正文。旧章节缓存文件按 index-titleMD5
        //    命名，与新章不同名，不会被覆盖；但新旧第 0 章标题可能相同，
        //    所以原稿再单独存一份，回退时显式写回。
        val oldFirst = oldList.firstOrNull()
        val oldFirstText = oldFirst?.let {
            McpBackup.cachedText(book, it) ?: BookHelp.getContent(book, it)
        }
        val backup = TocBackup(
            chapters = oldList,
            totalChapterNum = book.totalChapterNum,
            durChapterIndex = book.durChapterIndex,
            durChapterPos = book.durChapterPos,
            firstChapterText = oldFirstText,
        )
        val file = backupFile(book)
        file.parentFile?.mkdirs()
        file.writeText(GSON.toJson(backup))
        if (oldFirst != null && !oldFirstText.isNullOrEmpty()) {
            McpBackup.beforeWrite(book, oldFirst, oldFirstText)
        }

        // ② 新目录：url 取稳定值，重复 expand 不会产生孤儿主键。
        val seed = (book.bookUrl.hashCode().toLong() and 0xffff_ffffL).toString(16)
        val newList = notes.mapIndexed { i, note ->
            BookChapter().apply {
                this.bookUrl = book.bookUrl
                url = "mcp://expand/$seed/$i"
                title = note.title
                baseUrl = ""
                index = i
                isVolume = false
                wordCount = note.content.length.toString()
            }
        }

        // ③ 落库 + 逐章写正文缓存（源文件分毫不动）。
        appDb.bookChapterDao.delByBook(book.bookUrl)
        appDb.bookChapterDao.insert(*newList.toTypedArray())
        newList.forEachIndexed { i, chapter ->
            BookHelp.saveText(book, chapter, notes[i].content)
        }
        val oldDur = book.durChapterIndex
        book.totalChapterNum = newList.size
        book.durChapterIndex = oldDur.coerceIn(0, newList.size - 1)
        book.durChapterPos = 0
        appDb.bookDao.update(book)

        // ④ 上锁 + 通知。notifyExternalWrite 会先 TocLock.lock 再发事件，
        //    阅读页/详情页收到后走「从数据库重载」分支，不再联网覆盖。
        McpChapterTools.notifyExternalWrite(refreshToc = true, tocBookUrl = book.bookUrl)
        return ok(
            "整本扩写完成 ✅\n$preview\n\n" +
                "目录已上锁：自动刷新只读数据库目录，网络书不会被书源覆盖，本地 TXT 不会被重新解析覆盖。\n" +
                "备份：${file.absolutePath}\n" +
                "回退：legado_expand_book action=revert confirm=true（仍保持上锁，防止刚恢复又被覆盖）\n" +
                "若要恢复「联网刷新目录」：legado_toc_lock action=unlock 后再手动刷新。"
        )
    }

    private fun revert(book: Book, arguments: JsonObject?): CallToolResult {
        val backup = readBackup(book)
            ?: return err("没有找到扩写备份（${backupFile(book).absolutePath}），无法回退")
        if (!boolArg(arguments, "confirm", false)) {
            return err("revert 会替换整本目录并写回原第 0 章正文，必须显式传 confirm=true")
        }
        if (backup.chapters.isEmpty()) {
            return err("备份里的目录为空，拒绝回退（避免把书变成 0 章）")
        }
        appDb.bookChapterDao.delByBook(book.bookUrl)
        appDb.bookChapterDao.insert(*backup.chapters.toTypedArray())
        if (!backup.firstChapterText.isNullOrEmpty()) {
            BookHelp.saveText(book, backup.chapters.first(), backup.firstChapterText)
        }
        book.totalChapterNum = backup.chapters.size
        book.durChapterIndex = backup.durChapterIndex.coerceIn(0, backup.chapters.size - 1)
        book.durChapterPos = backup.durChapterPos
        appDb.bookDao.update(book)
        // 保持上锁：否则回退后第一次自动刷新又会联网覆盖。
        McpChapterTools.notifyExternalWrite(refreshToc = true, tocBookUrl = book.bookUrl)
        return ok(
            "已回退到扩写前的目录 ✅ 共 ${backup.chapters.size} 章，阅读进度 [${book.durChapterIndex}]。\n" +
                "原第 0 章正文${if (backup.firstChapterText.isNullOrEmpty()) "无备份，未写回" else "已写回"}。\n" +
                "目录仍保持上锁；若要恢复源目录：先 legado_toc_lock action=unlock，再手动刷新目录。"
        )
    }

    // ---------------------------------------------------------------- 2. 目录锁管理

    private fun registerTocLock(server: Server) {
        server.addTool(
            name = "legado_toc_lock",
            description = "管理「目录被 DSH 接管」的锁定。锁定后自动目录刷新" +
                "（打开阅读页/详情页、REFRESH_BOOK_TOC、预下载检查新章、/refreshToc）" +
                "只从数据库重载：网络书不再联网覆盖，本地 TXT 不再重新解析旧目录。" +
                "action：list（列出所有已锁 bookUrl）/ lock / unlock。" +
                "想恢复书源原目录：先 unlock 该书，再刷新目录（或 legado_api /refreshToc）。" +
                "legado_expand_book / legado_edit_toc / legado_batch_edit_toc 改完目录会自动上锁，一般不用手动 lock。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("action", stringProp("list / lock / unlock，默认 list"))
                    put("bookUrl", stringProp("lock / unlock 时必填的 bookUrl"))
                },
                required = emptyList(),
            ),
            toolAnnotations = writeTools,
        ) { request ->
            try {
                when (strArg(request.arguments, "action") ?: "list") {
                    "list" -> {
                        val all = TocLock.all()
                        ok(if (all.isEmpty()) "当前没有上锁的目录" else buildString {
                            appendLine("已上锁目录 ${all.size} 本：")
                            all.forEach { appendLine("  $it") }
                        })
                    }
                    "lock" -> {
                        val url = strArg(request.arguments, "bookUrl")
                            ?: return@addTool err("lock 需要 bookUrl")
                        TocLock.lock(url)
                        ok("已上锁：$url\n自动目录刷新将只从数据库重载；本地 TXT 也不会被重新解析覆盖。")
                    }
                    "unlock" -> {
                        val url = strArg(request.arguments, "bookUrl")
                            ?: return@addTool err("unlock 需要 bookUrl")
                        val changed = TocLock.unlock(url)
                        ok("${if (changed) "已解锁" else "本来就没上锁"}：$url\n" +
                            "现在刷新目录会重新联网拉取书源目录，可能覆盖 AI 改过的章名/章数。")
                    }
                    else -> err("action 只能是 list / lock / unlock")
                }
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }
}
