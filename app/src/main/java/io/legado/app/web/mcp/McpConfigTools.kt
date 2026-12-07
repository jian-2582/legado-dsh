package io.legado.app.web.mcp

import android.net.Uri
import io.legado.app.constant.BookType
import io.legado.app.constant.EventBus
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.help.book.BookHelp
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.config.ThemeConfig
import io.legado.app.model.CacheBook
import io.legado.app.model.localBook.LocalBook
import io.legado.app.model.webBook.WebBook
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.getPrefInt
import io.legado.app.utils.getPrefString
import io.legado.app.utils.postEvent
import io.legado.app.utils.putPrefBoolean
import io.legado.app.utils.putPrefString
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import splitties.init.appCtx
import java.io.File

/**
 * 最后一层：原生阅读排版、章节缓存/离线下载、全网搜书与加书架、本地书批量导入。
 *
 * 关键坑（已踩过）：
 * - /getReadConfig、/saveReadConfig 操作的是 Web 阅读页的 `webReadConfig` 缓存字符串，
 *   **不是** App 原生排版。原生排版在 [ReadBookConfig] 的 Config 里，存 readConfig.json。
 * - [ReadBookConfig.save] 只把配置异步写进文件，不会重绘阅读页；
 *   改完必须 postEvent(EventBus.UP_CONFIG, ...) 才立刻生效。
 * - 缓存下载走 [CacheBook]，不是 DownloadService（后者只负责 APK 下载）。
 * - WebBook.searchBookAwait 是 suspend 且不需要 Activity，可在 MCP 线程直接搜全网。
 * - LocalBook.importFile 接受 Uri；用 Uri.fromFile 传绝对路径可以绕开 SAF 文件选择器。
 */
internal object McpConfigTools {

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

    fun register(server: Server) {
        registerReadConfig(server)
        registerCache(server)
        registerSearchBooks(server)
        registerAddLocalBooks(server)
    }

    // ---------------------------------------------------------------- 1. 原生排版

    /**
     * keep_light 上游是 EditTextPreference，值以 **String** 存在 SharedPreferences
     * （见 ReadBookActivity：`getPrefString(PreferKey.keepLight)?.toInt() ?: 0`）。
     * 早先这里用 getPrefInt 读，真机上会抛
     * `java.lang.String cannot be cast to java.lang.Integer`，让 action=get 整个失败。
     * 同时兼容 String / Int 两种历史写法，绝不因类型不符让整份配置读取崩掉。
     */
    private fun keepLightMinutes(): Int = runCatching {
        appCtx.getPrefString(PreferKey.keepLight)?.trim()?.toIntOrNull() ?: 0
    }.getOrElse {
        runCatching { appCtx.getPrefInt(PreferKey.keepLight, 0) }.getOrElse { 0 }
    }

    private fun currentConfig() = mapOf(
        "textSize" to ReadBookConfig.textSize,
        "letterSpacing" to ReadBookConfig.letterSpacing,
        "lineSpacingExtra" to ReadBookConfig.lineSpacingExtra,
        "paragraphSpacing" to ReadBookConfig.paragraphSpacing,
        "titleSize" to ReadBookConfig.titleSize,
        "titleMode" to ReadBookConfig.titleMode,
        "titleLineSpacingExtra" to ReadBookConfig.titleLineSpacingExtra,
        "textBold" to ReadBookConfig.textBold,
        "titleBold" to ReadBookConfig.titleBold,
        "textFont" to ReadBookConfig.textFont,
        "titleFont" to ReadBookConfig.titleFont,
        "paragraphIndent" to ReadBookConfig.paragraphIndent,
        "pageAnim" to ReadBookConfig.pageAnim,
        "bgAlpha" to ReadBookConfig.bgAlpha,
        "paddingLeft" to ReadBookConfig.paddingLeft,
        "paddingRight" to ReadBookConfig.paddingRight,
        "paddingTop" to ReadBookConfig.paddingTop,
        "paddingBottom" to ReadBookConfig.paddingBottom,
        "showHeaderLine" to ReadBookConfig.showHeaderLine,
        "showFooterLine" to ReadBookConfig.showFooterLine,
        "splitChapterTitle" to ReadBookConfig.splitChapterTitle,
        "brightness" to AppConfig.readBrightness,
        "nightMode" to AppConfig.isNightTheme,
        "keepLightMinutes" to keepLightMinutes(),
        "volumeKeyPage" to appCtx.getPrefBoolean(PreferKey.volumeKeyPage, true),
        "autoRefresh" to appCtx.getPrefBoolean(PreferKey.autoRefresh, false),
        "preDownloadNum" to AppConfig.preDownloadNum,
        "ttsSpeechRate" to AppConfig.ttsSpeechRate,
    )

    private fun registerReadConfig(server: Server) {
        server.addTool(
            name = "legado_read_config",
            description = "读取或修改当前阅读端配置：手机阅读页使用原生配置，网页阅读页使用 Web 阅读配置（theme/font/fontSize/readWidth/infiniteLoading/customFontName/jumpDuration/spacing，以及 textSize、paragraphSpacing、letterSpacing、nightMode、textFont 映射）。原生专属字段在网页端不适用，会明确提示。" +
                "action：get（列出当前全部值）/ set（用 fields JSON 批量改）。" +
                "可用键：textSize 字号、letterSpacing 字距、lineSpacingExtra 行距、" +
                "paragraphSpacing 段距、paddingLeft/Right/Top/Bottom 边距、" +
                "titleSize/titleMode/titleBold/textBold 标题与字重、textFont/titleFont 字体名、" +
                "paragraphIndent 首行缩进、pageAnim 翻页动画、bgAlpha 背景透明度、" +
                "brightness 亮度、nightMode 夜间模式、keepLightMinutes 屏幕常亮分钟、" +
                "volumeKeyPage 音量键翻页、autoRefresh 自动刷新、preDownloadNum 预下载章数、" +
                "ttsSpeechRate 朗读语速。改完会落盘并通知阅读页立刻重绘。" +
                "适合「字号调大点」「换成护眼夜间模式」「行距松一点」。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("action", stringProp("get / set；默认 get"))
                    put("fields", stringProp("""set 时的 JSON，如 {"textSize":22,"nightMode":true}"""))
                },
                required = emptyList(),
            ),
            toolAnnotations = writeToolAnnotations,
        ) { request ->
            try {
                val action = strArg(request.arguments, "action") ?: "get"
                val reader = McpReaderContext.current()
                if (reader?.isWeb == true) {
                    if (action == "get") {
                        val result = McpReaderContext.command(reader, "readConfig", "get")
                            ?: return@addTool err("网页阅读设置暂未响应，请确认网页阅读页与 DSH 仍保持连接。")
                        if (!result.success) return@addTool err(result.message)
                        return@addTool ok(result.value.orEmpty())
                    }
                    if (action != "set") return@addTool err("action 只能是 get / set")
                    val webFields = strArg(request.arguments, "fields")
                        ?: return@addTool err("set 需要 fields")
                    val result = McpReaderContext.command(reader, "readConfig", "set", payload = webFields)
                        ?: return@addTool err("网页阅读设置暂未响应，请确认网页阅读页与 DSH 仍保持连接。")
                    if (!result.success) return@addTool err(result.message)
                    return@addTool ok(result.message)
                }
                if (action == "get") {
                    return@addTool ok(McpFormat.toPrettyJson(currentConfig()))
                }
                if (action != "set") return@addTool err("action 只能是 get / set")
                val raw = strArg(request.arguments, "fields")
                    ?: return@addTool err("set 需要 fields")
                val obj = runCatching { Json.parseToJsonElement(raw).jsonObject }
                    .getOrElse { return@addTool err("fields 不是合法 JSON 对象：${it.localizedMessage}") }
                val changed = mutableListOf<String>()
                val num = { key: String -> obj[key]?.jsonPrimitive?.intOrNull }
                val floatNum = { key: String -> obj[key]?.jsonPrimitive?.contentOrNull?.toFloatOrNull() }
                val text = { key: String -> obj[key]?.jsonPrimitive?.contentOrNull }
                val flag = { key: String -> obj[key]?.jsonPrimitive?.contentOrNull?.equals("true", true) }

                num("textSize")?.let { ReadBookConfig.textSize = it; changed += "textSize=$it" }
                floatNum("letterSpacing")?.let { ReadBookConfig.letterSpacing = it; changed += "letterSpacing=$it" }
                num("lineSpacingExtra")?.let { ReadBookConfig.lineSpacingExtra = it; changed += "lineSpacingExtra=$it" }
                num("paragraphSpacing")?.let { ReadBookConfig.paragraphSpacing = it; changed += "paragraphSpacing=$it" }
                num("titleSize")?.let { ReadBookConfig.titleSize = it; changed += "titleSize=$it" }
                num("titleMode")?.let { ReadBookConfig.titleMode = it; changed += "titleMode=$it" }
                num("titleLineSpacingExtra")?.let {
                    ReadBookConfig.titleLineSpacingExtra = it; changed += "titleLineSpacingExtra=$it"
                }
                num("textBold")?.let { ReadBookConfig.textBold = it; changed += "textBold=$it" }
                num("titleBold")?.let { ReadBookConfig.titleBold = it; changed += "titleBold=$it" }
                text("textFont")?.let { ReadBookConfig.textFont = it; changed += "textFont=$it" }
                text("titleFont")?.let { ReadBookConfig.titleFont = it; changed += "titleFont=$it" }
                text("paragraphIndent")?.let {
                    ReadBookConfig.paragraphIndent = it; changed += "paragraphIndent=$it"
                }
                num("pageAnim")?.let { ReadBookConfig.pageAnim = it; changed += "pageAnim=$it" }
                num("bgAlpha")?.let { ReadBookConfig.bgAlpha = it; changed += "bgAlpha=$it" }
                num("paddingLeft")?.let { ReadBookConfig.paddingLeft = it; changed += "paddingLeft=$it" }
                num("paddingRight")?.let { ReadBookConfig.paddingRight = it; changed += "paddingRight=$it" }
                num("paddingTop")?.let { ReadBookConfig.paddingTop = it; changed += "paddingTop=$it" }
                num("paddingBottom")?.let { ReadBookConfig.paddingBottom = it; changed += "paddingBottom=$it" }
                flag("showHeaderLine")?.let { ReadBookConfig.showHeaderLine = it; changed += "showHeaderLine=$it" }
                flag("showFooterLine")?.let { ReadBookConfig.showFooterLine = it; changed += "showFooterLine=$it" }
                flag("splitChapterTitle")?.let {
                    ReadBookConfig.splitChapterTitle = it; changed += "splitChapterTitle=$it"
                }
                num("brightness")?.let {
                    AppConfig.readBrightness = it.coerceIn(1, 100); changed += "brightness=$it"
                }
                num("keepLightMinutes")?.let {
                    appCtx.putPrefString(PreferKey.keepLight, it.toString())
                    postEvent(PreferKey.keepLight, true)
                    changed += "keepLightMinutes=$it"
                }
                flag("volumeKeyPage")?.let {
                    appCtx.putPrefBoolean(PreferKey.volumeKeyPage, it); changed += "volumeKeyPage=$it"
                }
                flag("autoRefresh")?.let {
                    appCtx.putPrefBoolean(PreferKey.autoRefresh, it); changed += "autoRefresh=$it"
                }
                num("preDownloadNum")?.let {
                    AppConfig.preDownloadNum = it.coerceIn(0, 100); changed += "preDownloadNum=$it"
                }
                num("ttsSpeechRate")?.let {
                    AppConfig.ttsSpeechRate = it; changed += "ttsSpeechRate=$it"
                }
                flag("nightMode")?.let { night ->
                    AppConfig.isNightTheme = night
                    withContext(Dispatchers.Main) { ThemeConfig.applyDayNight(appCtx) }
                    changed += "nightMode=$night"
                }
                if (changed.isEmpty()) return@addTool err("fields 里没有可识别的键；先 action=get 看可用键。")

                // save() 只异步写文件；必须发 UP_CONFIG 才会让阅读页立即重绘
                ReadBookConfig.save()
                postEvent(EventBus.UP_CONFIG, arrayListOf(1, 2, 5))
                ok("已应用并通知阅读页重绘：${changed.joinToString(", ")}")
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 2. 缓存 / 离线下载

    private fun registerCache(server: Server) {
        server.addTool(
            name = "legado_cache",
            description = "查看并管理章节正文缓存（离线下载）。action：status（某本/全部书的已缓存章数与体积）、" +
                "download（下载某书的章节范围）、clear（清某书缓存）、stop（停止当前下载任务）。" +
                "scope 支持 all 或 0-100。适合「把这本书缓存下来离线看」「清掉缓存腾空间」。" +
                "⚠️ 重大警告：AI 改写正文就存在章节缓存里，clear 会清掉缓存里的改写正文。" +
                "清前的最终改写稿已自动存入 ai_backup 的 .aiprev，可用 revert_book to=previous 写回，" +
                "并非不可逆；但仍建议先 materialize_book 导出固化，或至少用 list_changes 盘点。" +
                "本工具在 clear 时会自动导出一份「原稿 + 改写稿」快照到 Documents，" +
                ".aibak/.aiprev 与 step 版本栈都放在 ai_backup 目录不会被删；" +
                "to=original 才是回最初原稿，to=step:N 可回中间某版（先 legado_snapshots 查）。" +
                "注意：下载是后台任务，download 只是发起，可用 status 复查进度。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("action", stringProp("status / download / clear / stop；默认 status"))
                    put("bookUrl", stringProp("书籍的 bookUrl；不传则 status 统计全部书"))
                    put("scope", stringProp("download 时的章节范围 all 或 0-100；默认 all"))
                },
                required = emptyList(),
            ),
            toolAnnotations = writeToolAnnotations,
        ) { request ->
            try {
                val action = strArg(request.arguments, "action") ?: "status"
                val bookUrl = strArg(request.arguments, "bookUrl")
                val books = if (bookUrl != null) {
                    listOf(appDb.bookDao.getBook(bookUrl)
                        ?: return@addTool err("未找到书籍：$bookUrl"))
                } else appDb.bookDao.all
                when (action) {
                    "status" -> {
                        val rows = books.take(200).map { book ->
                            val chapters = appDb.bookChapterDao.getChapterList(book.bookUrl)
                            val cached = chapters.count { BookHelp.hasContent(book, it) }
                            mapOf(
                                "name" to book.name,
                                "bookUrl" to book.bookUrl,
                                "chapters" to chapters.size,
                                "cached" to cached,
                                "origin" to book.origin,
                            )
                        }
                        val totalCached = rows.sumOf { it["cached"] as Int }
                        val cacheBytes = runCatching {
                            File(BookHelp.cachePath).walkTopDown()
                                .filter { it.isFile }.sumOf { it.length() }
                        }.getOrDefault(0L)
                        ok("共 ${rows.size} 本，已缓存 $totalCached 章，缓存目录约 ${cacheBytes / 1024 / 1024} MiB\n" +
                            McpFormat.truncate(McpFormat.toPrettyJson(rows), 30000))
                    }

                    "download" -> {
                        if (books.size != 1) return@addTool err("download 需要指定 bookUrl")
                        val book = books.first()
                        val chapters = appDb.bookChapterDao.getChapterList(book.bookUrl)
                        if (chapters.isEmpty()) return@addTool err("目录为空，先刷新目录再下载")
                        val scope = strArg(request.arguments, "scope") ?: "all"
                        val match = Regex("""(\d+)-(\d+)""").matchEntire(scope)
                        val start = if (scope == "all") 0 else match?.groupValues?.get(1)?.toIntOrNull()
                            ?: return@addTool err("scope 只能是 all 或 0-100")
                        val end = if (scope == "all") chapters.last().index
                        else match!!.groupValues[2].toIntOrNull()
                            ?: return@addTool err("scope 只能是 all 或 0-100")
                        CacheBook.start(appCtx, book, start, end.coerceAtMost(chapters.last().index))
                        postEvent(EventBus.UP_DOWNLOAD, book.bookUrl)
                        ok("已发起离线下载：《${book.name}》章节 $start..$end（共 ${end - start + 1} 章）。" +
                            "后台进行中，可用 legado_cache status 复查。")
                    }

                    "clear" -> {
                        if (books.size != 1) return@addTool err("clear 需要指定 bookUrl")
                        val book = books.first()
                        // AI 改写正文就在这份缓存里。删之前必须留下可恢复的证据：
                        // ① 原稿/改写稿快照导出到 Documents（清缓存碰不到）
                        // ② .aibak/.aiprev 备份已在 ai_backup 目录，不会被本次删除波及
                        val chapters = appDb.bookChapterDao.getChapterList(book.bookUrl)
                        val snapshot = McpBackup.snapshotBeforeClear(book, chapters)
                        val changed = McpBackup.listChanges(book, chapters).size
                        CacheBook.remove(appCtx, book.bookUrl)
                        BookHelp.clearCache(book)
                        postEvent(EventBus.UP_DOWNLOAD, book.bookUrl)
                        ok(
                            "已清除《${book.name}》的章节缓存\n" +
                                "$snapshot\n" +
                                "⚠️ 本次清掉的 AI 改写章节：$changed 章，缓存已清（不是书空了）。\n" +
                                "原稿、最终改写稿与全部 step 版本快照仍在 ${McpBackup.dirFor(book).absolutePath}；" +
                                "要恢复改写请显式传 revert_book to=previous（或 revert_chapter to=previous），" +
                                "to=original 回最初原稿、to=step:N 回中间某版（先 legado_snapshots 查）；" +
                                "快照可人工比对恢复。\n" +
                                "以后要清缓存前，建议先调 materialize_book 导出固化。"
                        )
                    }

                    "stop" -> {
                        CacheBook.stop(appCtx)
                        ok("已请求停止缓存下载任务")
                    }

                    else -> err("action 只能是 status / download / clear / stop")
                }
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 3. 全网搜书 / 加书架

    private fun registerSearchBooks(server: Server) {
        server.addTool(
            name = "legado_search_books",
            description = "在书源里搜书并加入书架。action：search（按关键词搜）/ add（把搜索结果加进书架）。" +
                "search 可用 sources 指定书源 bookSourceUrl 列表（不传则用前几个启用书源）、" +
                "maxSources 控制源数、limit 控制每源结果数；返回每本书的 name/author/bookUrl/origin 等。" +
                "add 用 items 传 JSON 数组（直接用 search 返回的对象即可），至少要有 bookUrl、name、author、origin。" +
                "适合「帮我找《XXX》并加到书架」。注意：加书架只写记录，正文要读者打开书时才拉取。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("action", stringProp("search / add"))
                    put("key", stringProp("search 时的书名或作者关键词"))
                    put("sources", stringProp("可选，书源 bookSourceUrl 的 JSON 数组"))
                    put("maxSources", stringProp("最多用几个书源，默认 3"))
                    put("limit", stringProp("每个书源最多返回几条，默认 20"))
                    put("items", stringProp("add 时的书籍对象 JSON 数组"))
                },
                required = listOf("action"),
            ),
            toolAnnotations = writeToolAnnotations,
        ) { request ->
            try {
                val action = strArg(request.arguments, "action") ?: "search"
                when (action) {
                    "search" -> {
                        val key = strArg(request.arguments, "key")
                            ?: return@addTool err("search 需要 key")
                        val maxSources = (intArg(request.arguments, "maxSources") ?: 3).coerceIn(1, 10)
                        val limit = (intArg(request.arguments, "limit") ?: 20).coerceIn(1, 100)
                        val picked = strArg(request.arguments, "sources")?.let { raw ->
                            val urls = runCatching {
                                Json.parseToJsonElement(raw).jsonArray.mapNotNull {
                                    runCatching { it.jsonPrimitive.contentOrNull }.getOrNull()
                                }
                            }.getOrDefault(emptyList())
                            urls.mapNotNull { appDb.bookSourceDao.getBookSource(it) }
                        } ?: appDb.bookSourceDao.all.filter { it.enabled }.take(maxSources)
                        if (picked.isEmpty()) {
                            return@addTool err("没有可用的书源。请先启用书源或传 sources。")
                        }
                        val rows = mutableListOf<Map<String, Any?>>()
                        val errors = mutableListOf<String>()
                        picked.take(maxSources).forEach { source ->
                            val result = runCatching { WebBook.searchBookAwait(source, key) }
                            result.onSuccess { list ->
                                list.take(limit).forEach { sb ->
                                    rows.add(
                                        mapOf(
                                            "name" to sb.name,
                                            "author" to sb.author,
                                            "bookUrl" to sb.bookUrl,
                                            "origin" to sb.origin,
                                            "originName" to sb.originName,
                                            "kind" to sb.kind,
                                            "wordCount" to sb.wordCount,
                                            "latestChapterTitle" to sb.latestChapterTitle,
                                            "coverUrl" to sb.coverUrl,
                                            "intro" to sb.intro,
                                            "tocUrl" to sb.tocUrl,
                                        )
                                    )
                                }
                            }.onFailure { errors += "${source.bookSourceName}: ${it.localizedMessage}" }
                        }
                        ok(
                            buildString {
                                appendLine("搜索「$key」，用了 ${picked.take(maxSources).size} 个书源，得到 ${rows.size} 条结果")
                                if (errors.isNotEmpty()) appendLine("部分书源失败：${errors.joinToString(" | ")}")
                                append(McpFormat.truncate(McpFormat.toPrettyJson(rows), 40000))
                            }
                        )
                    }

                    "add" -> {
                        val raw = strArg(request.arguments, "items")
                            ?: return@addTool err("add 需要 items（JSON 数组）")
                        val items = runCatching { Json.parseToJsonElement(raw).jsonArray }
                            .getOrElse { return@addTool err("items 不是合法 JSON 数组：${it.localizedMessage}") }
                        val added = mutableListOf<String>()
                        val skipped = mutableListOf<String>()
                        items.forEach { element ->
                            val obj = runCatching { element.jsonObject }.getOrNull() ?: return@forEach
                            val url = obj["bookUrl"]?.jsonPrimitive?.contentOrNull
                            val name = obj["name"]?.jsonPrimitive?.contentOrNull
                            if (url.isNullOrBlank() || name.isNullOrBlank()) {
                                skipped += "（缺少 bookUrl/name）"; return@forEach
                            }
                            if (appDb.bookDao.getBook(url) != null) {
                                skipped += name; return@forEach
                            }
                            val book = Book(
                                bookUrl = url,
                                name = name,
                                author = obj["author"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                                origin = obj["origin"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                                originName = obj["originName"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                                tocUrl = obj["tocUrl"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                                coverUrl = obj["coverUrl"]?.jsonPrimitive?.contentOrNull,
                                intro = obj["intro"]?.jsonPrimitive?.contentOrNull,
                                kind = obj["kind"]?.jsonPrimitive?.contentOrNull,
                                wordCount = obj["wordCount"]?.jsonPrimitive?.contentOrNull,
                                latestChapterTitle = obj["latestChapterTitle"]?.jsonPrimitive?.contentOrNull,
                                type = BookType.text,
                            )
                            book.save()
                            added += name
                            postEvent(EventBus.UP_BOOKSHELF, url)
                        }
                        postEvent(EventBus.BOOKSHELF_REFRESH, "")
                        ok("已加入书架 ${added.size} 本：${added.joinToString("、").ifEmpty { "（无）" }}\n" +
                            "跳过 ${skipped.size} 本（已在书架或数据不全）：${skipped.joinToString("、")}")
                    }

                    else -> err("action 只能是 search / add")
                }
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 4. 批量导入本地书

    private fun registerAddLocalBooks(server: Server) {
        server.addTool(
            name = "legado_add_local_books",
            description = "按绝对路径批量导入本地 TXT/EPUB 到书架，无需系统文件选择器。" +
                "paths 传 JSON 数组，如 [\"/storage/emulated/0/Download/a.txt\"]。也可传目录路径，会导入该目录下的书籍文件。" +
                "只导入书架记录，不删除、不移动原文件。适合「把下载目录里的书都加进来」。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("paths", stringProp("文件或目录绝对路径的 JSON 数组"))
                },
                required = listOf("paths"),
            ),
            toolAnnotations = writeToolAnnotations,
        ) { request ->
            try {
                val raw = strArg(request.arguments, "paths")
                    ?: return@addTool err("参数 paths 不能为空")
                val paths = runCatching {
                    Json.parseToJsonElement(raw).jsonArray.mapNotNull {
                        runCatching { it.jsonPrimitive.contentOrNull }.getOrNull()
                    }
                }.getOrElse { return@addTool err("paths 不是合法 JSON 数组：${it.localizedMessage}") }
                if (paths.isEmpty()) return@addTool err("paths 不能是空数组")
                val allowedExt = setOf("txt", "epub", "umd", "md", "text", "html", "htm", "mobi", "azw3", "pdf")
                val files = mutableListOf<File>()
                paths.forEach { path ->
                    val file = File(path)
                    when {
                        file.isDirectory -> file.listFiles()
                            ?.filter { it.isFile && it.extension.lowercase() in allowedExt }
                            ?.let { files.addAll(it) }
                        file.isFile && file.extension.lowercase() in allowedExt -> files.add(file)
                        !file.exists() -> return@addTool err("路径不存在：$path")
                        else -> Unit
                    }
                }
                if (files.isEmpty()) return@addTool err("没有找到可导入的书籍文件")
                val added = mutableListOf<String>()
                val failed = mutableListOf<String>()
                files.distinctBy { it.absolutePath }.forEach { file ->
                    runCatching { LocalBook.importFile(Uri.fromFile(file)) }
                        .onSuccess { added += "${it.name}（${file.name}）" }
                        .onFailure { failed += "${file.name}: ${it.localizedMessage}" }
                }
                postEvent(EventBus.BOOKSHELF_REFRESH, "")
                ok(
                    buildString {
                        appendLine("已导入 ${added.size} 本：${added.joinToString("、").ifEmpty { "（无）" }}")
                        if (failed.isNotEmpty()) appendLine("失败 ${failed.size} 本：${failed.joinToString(" | ")}")
                        append("原文件未移动或删除")
                    }
                )
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }
}
