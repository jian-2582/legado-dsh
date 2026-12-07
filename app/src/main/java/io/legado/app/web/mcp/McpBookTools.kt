package io.legado.app.web.mcp

import android.os.Environment
import io.legado.app.constant.BookType
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.BookHelp
import io.legado.app.model.localBook.LocalBook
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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import splitties.init.appCtx
import java.io.File

/**
 * 「整本书」层面的工具：批量读、全书检索、统计、导出、一次提交多章改写。
 *
 * 为什么需要它们：以前只有 get_book_content / update_chapter 这种「一章一次」的接口，
 * 一本 572 章的书要 AI 改写全书，就得几百次往返，而且本地书每次都整本重写一遍，
 * 既慢又容易中途断掉。这里让 AI 一次把范围读进来、一次把改动写回去。
 *
 * v15 起所有格式统一写章节缓存，源文件与目录都不动，不再有字节偏移重写。
 * v17 起批量改写整批先校验后落盘（任一章不合法一章不写），
 * 备份委托 McpBackup：.aibak 首次原稿、.aiprev 上一版，均放在 ai_backup 目录。
 */
internal object McpBookTools {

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

    private fun boolArg(arguments: JsonObject?, key: String, default: Boolean): Boolean {
        // 兼容 JSON 布尔 / 数字 / 字符串三种写法，避免 AI 传布尔时落回默认值。
        val raw = (arguments?.get(key) as? JsonPrimitive)?.content?.trim()
            ?: return default
        if (raw.isEmpty()) return default
        return !raw.equals("false", ignoreCase = true) && !raw.equals("0")
    }

    fun register(server: Server) {
        registerReadChapters(server)
        registerSearchBook(server)
        registerBookStats(server)
        registerExportBook(server)
        registerBatchUpdateChapters(server)
    }

    // ---------------------------------------------------------------- 通用读取

    /** 取一本书的目录；本地书目录为空时主动解析落库。 */
    private fun chaptersOf(book: Book): List<BookChapter> {
        var list = appDb.bookChapterDao.getChapterList(book.bookUrl)
        if (book.origin == BookType.localTag && list.isEmpty()) {
            val parsed = LocalBook.getChapterList(book)
            appDb.bookChapterDao.insert(*parsed.toTypedArray())
            book.totalChapterNum = parsed.size
            appDb.bookDao.update(book)
            list = parsed
        }
        return list
    }

    /**
     * 把 scope 解析成章节序号列表。
     * all=全书；0-100=含两端的范围；1,3,5=逗号分隔的指定章。
     */
    private fun parseScope(scope: String?, chapters: List<BookChapter>): List<Int>? {
        val raw = scope?.trim()?.ifEmpty { "all" } ?: "all"
        if (raw == "all") return chapters.map { it.index }
        val range = Regex("""(\d+)-(\d+)""").matchEntire(raw)
        if (range != null) {
            val from = range.groupValues[1].toInt()
            val to = range.groupValues[2].toInt()
            if (from > to) return null
            return (from..to).toList()
        }
        if (raw.contains(',')) {
            return raw.split(',').mapNotNull { it.trim().toIntOrNull() }
                .takeIf { it.isNotEmpty() }
        }
        return raw.toIntOrNull()?.let { listOf(it) }
    }

    /** 逐章读正文；未缓存的章会记下来，不静默当成空章。 */
    private fun readTexts(
        book: Book,
        chapters: List<BookChapter>,
    ): Pair<Map<Int, String>, MutableList<Int>> {
        val texts = LinkedHashMap<Int, String>()
        val missing = mutableListOf<Int>()
        chapters.forEach { chapter ->
            val text = BookHelp.getContent(book, chapter)
            if (text == null) missing.add(chapter.index) else texts[chapter.index] = text
        }
        return texts to missing
    }

    private fun missingHint(missing: List<Int>): String {
        if (missing.isEmpty()) return ""
        val preview = missing.take(20).joinToString(",")
        return "\n（${missing.size} 章正文未缓存，序号预览：$preview" +
            "${if (missing.size > 20) "…" else ""}。" +
            "网络书可先用 legado_api 的 /getBookContent 触发下载，或请读者在应用内翻一遍。）"
    }

    // ---------------------------------------------------------------- 1. 批量读

    private fun registerReadChapters(server: Server) {
        server.addTool(
            name = "legado_read_chapters",
            description = "一次读取一本书的多章正文（带章节标题分隔），避免逐章调用几百次。" +
                "scope 支持 all（默认）、0-100、或 1,3,5 这样的序号列表；maxChars 控制返回总长。" +
                "要让 AI 通读全书、写人物表/大纲/摘要、做校对时优先用本工具。" +
                "但重新分段、去广告行、统一标点这类机械排版变换**不要读回正文**：" +
                "改用 legado_paragraph_stats / legado_reflow_paragraphs / legado_regex_transform，" +
                "只传规则、不传正文，App 自己算，省 token 也不会漏字。" +
                "正文未缓存的章会被明确列出，不会伪装成空内容。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl，从 get_bookshelf 取得"))
                    put("scope", stringProp("all / 0-100 / 1,3,5；默认 all"))
                    put("maxChars", stringProp("返回文本上限，默认 120000"))
                },
                required = listOf("bookUrl"),
            ),
            toolAnnotations = readToolAnnotations,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val scope = strArg(request.arguments, "scope") ?: "all"
                val maxChars = (intArg(request.arguments, "maxChars") ?: 120000).coerceIn(1000, 400000)
                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                val chapters = chaptersOf(book)
                val indexes = parseScope(scope, chapters)
                    ?: return@addTool err("scope 格式不对：只支持 all / 0-100 / 1,3,5")
                val wanted = chapters.filter { it.index in indexes.toSet() }
                if (wanted.isEmpty()) return@addTool err("scope 没有匹配到任何章节")
                val (texts, missing) = readTexts(book, wanted)
                val body = buildString {
                    appendLine("《${book.name}》 scope=$scope 请求 ${wanted.size} 章，读到 ${texts.size} 章")
                    wanted.forEach { chapter ->
                        val text = texts[chapter.index] ?: return@forEach
                        appendLine()
                        appendLine("===== [index=${chapter.index}] ${chapter.title} =====")
                        appendLine(text)
                    }
                }
                ok(McpFormat.truncate(body, maxChars) + missingHint(missing))
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 2. 全书检索

    private fun registerSearchBook(server: Server) {
        server.addTool(
            name = "legado_search_book",
            description = "在整本书里检索关键词或正则，返回命中的章节序号、标题与前后文片段。" +
                "适合「某人物在哪几章出现」「找出所有含错别字的段落」「查某句话出处」。" +
                "regex=true 时 query 按正则解释；contextChars 控制每条命中带多少上下文；" +
                "maxHits 限制返回条数（默认 60）。也可只搜某个范围 scope。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("query", stringProp("关键词，或 regex=true 时的正则表达式"))
                    put("regex", stringProp("true/false；默认 false，按字面包含匹配"))
                    put("scope", stringProp("all / 0-100 / 1,3,5；默认 all"))
                    put("contextChars", stringProp("每条命中前后各带多少字，默认 60"))
                    put("maxHits", stringProp("最多返回多少条命中，默认 60"))
                },
                required = listOf("bookUrl", "query"),
            ),
            toolAnnotations = readToolAnnotations,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val query = strArg(request.arguments, "query")
                    ?: return@addTool err("参数 query 不能为空")
                val useRegex = boolArg(request.arguments, "regex", false)
                val scope = strArg(request.arguments, "scope") ?: "all"
                val contextChars = (intArg(request.arguments, "contextChars") ?: 60).coerceIn(0, 500)
                val maxHits = (intArg(request.arguments, "maxHits") ?: 60).coerceIn(1, 500)
                val matcher = if (useRegex) {
                    runCatching { Regex(query) }.getOrElse {
                        return@addTool err("正则表达式不合法：${it.localizedMessage}")
                    }
                } else null

                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                val chapters = chaptersOf(book)
                val indexes = parseScope(scope, chapters)
                    ?: return@addTool err("scope 格式不对：只支持 all / 0-100 / 1,3,5")
                val wanted = chapters.filter { it.index in indexes.toSet() }
                val (texts, missing) = readTexts(book, wanted)

                val lines = mutableListOf<String>()
                var totalHits = 0
                for (chapter in wanted) {
                    val text = texts[chapter.index] ?: continue
                    val ranges = if (matcher != null) {
                        matcher.findAll(text).map { it.range }.toList()
                    } else {
                        val found = mutableListOf<IntRange>()
                        var from = 0
                        while (found.size < 1000) {
                            val at = text.indexOf(query, from, ignoreCase = false)
                            if (at < 0) break
                            found.add(at until (at + query.length))
                            from = at + query.length.coerceAtLeast(1)
                        }
                        found
                    }
                    totalHits += ranges.size
                    ranges.take(maxHits - lines.size).forEach { range ->
                        val start = (range.first - contextChars).coerceAtLeast(0)
                        val end = (range.last + 1 + contextChars).coerceAtMost(text.length)
                        val snippet = text.substring(start, end).replace('\n', ' ')
                        lines.add("[${chapter.index}] ${chapter.title} @${range.first}：…$snippet…")
                    }
                    if (lines.size >= maxHits) break
                }
                val report = buildString {
                    appendLine("《${book.name}》检索「$query」" + if (useRegex) "（正则）" else "")
                    appendLine("范围：$scope，扫描 ${texts.size} 章，共命中 $totalHits 处，下列最多 $maxHits 条：")
                    if (lines.isEmpty()) appendLine("（无命中）") else lines.forEach { appendLine(it) }
                }
                ok(McpFormat.truncate(report, 60000) + missingHint(missing))
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 3. 全书统计

    private fun registerBookStats(server: Server) {
        server.addTool(
            name = "legado_book_stats",
            description = "统计一本书的章节数、总字数、各章字数分布、空章/超短章、最长与最短章，" +
                "可选统计高频词。适合「这本书多长」「哪一章异常短」「有没有空章」「某名字出现多少次」。" +
                "topWords>0 时额外返回全书高频 2~4 字词（粗略中文切分，仅供参考）。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("scope", stringProp("all / 0-100 / 1,3,5；默认 all"))
                    put("topWords", stringProp("返回多少个高频词；0 表示不统计，默认 0"))
                },
                required = listOf("bookUrl"),
            ),
            toolAnnotations = readToolAnnotations,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val scope = strArg(request.arguments, "scope") ?: "all"
                val topWords = (intArg(request.arguments, "topWords") ?: 0).coerceIn(0, 100)
                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                val chapters = chaptersOf(book)
                val indexes = parseScope(scope, chapters)
                    ?: return@addTool err("scope 格式不对：只支持 all / 0-100 / 1,3,5")
                val wanted = chapters.filter { it.index in indexes.toSet() }
                val (texts, missing) = readTexts(book, wanted)
                val lengths = wanted.mapNotNull { chapter ->
                    texts[chapter.index]?.let { chapter to it.length }
                }
                val total = lengths.sumOf { it.second }
                val empty = lengths.filter { it.second < 20 }
                val sorted = lengths.sortedByDescending { it.second }
                val wordCounts = if (topWords > 0) countWords(texts.values) else emptyList()

                val report = buildString {
                    appendLine("《${book.name}》统计（scope=$scope）")
                    appendLine("目录中章节数：${chapters.size}；本次统计：${lengths.size} 章")
                    appendLine("总字数：$total；平均 ${if (lengths.isEmpty()) 0 else total / lengths.size} 字/章")
                    appendLine("最长章：${sorted.firstOrNull()?.let { "[${it.first.index}] ${it.first.title} ${it.second} 字" } ?: "—"}")
                    appendLine("最短章：${sorted.lastOrNull()?.let { "[${it.first.index}] ${it.first.title} ${it.second} 字" } ?: "—"}")
                    appendLine("异常短章(<20字)：${empty.size} 个" +
                        if (empty.isEmpty()) "" else "，" + empty.take(30).joinToString { "[${it.first.index}]" } +
                            if (empty.size > 30) "…" else "")
                    if (topWords > 0) {
                        appendLine("高频词 Top${topWords}：")
                        wordCounts.take(topWords).forEach { (w, n) -> appendLine("  $w  ×$n") }
                    }
                }
                ok(report + missingHint(missing))
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    /** 粗中文切分：连续汉字里取 2~4 字滑窗，只统计出现 2 次以上的词。 */
    private fun countWords(texts: Collection<String>): List<Pair<String, Int>> {
        val counts = HashMap<String, Int>()
        texts.forEach { text ->
            val han = StringBuilder()
            fun flush() {
                val s = han.toString()
                for (n in 2..4) {
                    for (i in 0..(s.length - n)) {
                        val w = s.substring(i, i + n)
                        counts[w] = (counts[w] ?: 0) + 1
                    }
                }
                han.clear()
            }
            text.forEach { c ->
                if (c in '\u4e00'..'\u9fa5') han.append(c) else flush()
            }
            flush()
        }
        return counts.entries.filter { it.value >= 2 }
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }
                .thenByDescending { it.key.length })
            .map { it.key to it.value }
    }

    // ---------------------------------------------------------------- 4. 导出

    private fun registerExportBook(server: Server) {
        server.addTool(
            name = "legado_export_book",
            description = "把整本书（或指定范围）导出成一个 UTF-8 的 .txt 文件，返回文件绝对路径与字数。" +
                "文件落在 App 的外部私有目录（无需系统权限），可用文件管理器或 adb 取走。" +
                "也可传 returnText=true 直接把正文随结果返回（受长度截断限制）。" +
                "这是只读导出，不会改动原书。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("scope", stringProp("all / 0-100 / 1,3,5；默认 all"))
                    put("fileName", stringProp("导出文件名，不含路径；默认按书名生成"))
                    put("returnText", stringProp("true 时同时把正文放进返回结果；默认 false"))
                },
                required = listOf("bookUrl"),
            ),
            toolAnnotations = readToolAnnotations,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val scope = strArg(request.arguments, "scope") ?: "all"
                val returnText = boolArg(request.arguments, "returnText", false)
                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                val chapters = chaptersOf(book)
                val indexes = parseScope(scope, chapters)
                    ?: return@addTool err("scope 格式不对：只支持 all / 0-100 / 1,3,5")
                val wanted = chapters.filter { it.index in indexes.toSet() }
                val (texts, missing) = readTexts(book, wanted)
                val body = buildString {
                    appendLine("《${book.name}》  ${book.author}")
                    wanted.forEach { chapter ->
                        val text = texts[chapter.index] ?: return@forEach
                        appendLine()
                        appendLine(chapter.title)
                        appendLine(text)
                    }
                }
                val safe = (strArg(request.arguments, "fileName") ?: "${book.name}.txt")
                    .replace(Regex("""[/\\:*?"<>|]"""), "_")
                    .take(80)
                    .ifBlank { "export.txt" }
                val dir = appCtx.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
                    ?: appCtx.filesDir
                val target = File(dir, safe)
                target.writeText(body, Charsets.UTF_8)
                val summary = buildString {
                    appendLine("已导出：${target.absolutePath}")
                    appendLine("章节：${texts.size}/${wanted.size}；总字数：${body.length}")
                    appendLine("文件大小：${target.length()} 字节")
                }
                val withText = if (returnText) {
                    summary.toString() + "\n---- 正文（可能截断）----\n" +
                        McpFormat.truncate(body, 60000)
                } else summary.toString()
                ok(withText + missingHint(missing))
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 5. 多章一次改写

    private fun registerBatchUpdateChapters(server: Server) {
        server.addTool(
            name = "legado_batch_update_chapters",
            description = "一次把多章的新正文写回同一本书（AI 生成式改写全书、批量润色）。" +
                "chapters 传 JSON 数组 [{\"index\":1,\"content\":\"新正文\"}]；" +
                "content 不能为空串（空串会被拒绝，整批不写入）。" +
                "本工具只改正文，不改目录：要真删章 / 插章 / 改章名 / 拆章请用 legado_edit_toc。" +
                "所有格式统一按章写正文缓存，源文件不动、目录与章序不变；" +
                "有原稿的章节按章备份 .aibak / .aiprev，可用 revert_chapter / revert_book 回退；" +
                "读不到原稿的章节（多为未缓存的网络书）会整批拒绝，请先 legado_cache download。" +
                "整批先校验后落盘，任一章不合法一章都不写；落盘为逐章写文件，中途失败会如实报出已写章号。" +
                "默认 dryRun=true 只预览影响范围，确认后必须显式传 dryRun=false。" +
                "【写入前体检】每章新稿与缓存原文比对：字数骤降、末尾截断、相似度异常（串章）、" +
                "重复长行（复读）、XHTML 标签被吞，任一章命中即整批拒绝、一个字节都不写；" +
                "确属大幅删改/翻译请显式传 force=true。dryRun 返回整批 expectedHash，执行时带回" +
                "可防预览后正文被别处改动；每次写入另存 step 版本快照，可 revert 到 step:N。" +
                "局部改动优先用 patch_chapters / patch_chapter，别整章复述。" +
                "严禁绕过本工具用 shell 或文件路径直接改书籍文件。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("chapters", stringProp("""JSON 数组：[{"index":1,"content":"新正文"}]"""))
                    put("dryRun", stringProp("true/false；默认 true，只预览不写入"))
                    put("expectedHash", stringProp("可选：dryRun 返回的整批指纹；不一致则整批拒绝"))
                    put("force", stringProp("true 时强制放行写入前体检的硬伤拦截；默认 false"))
                },
                required = listOf("bookUrl", "chapters"),
            ),
            toolAnnotations = writeToolAnnotations,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val raw = strArg(request.arguments, "chapters")
                    ?: return@addTool err("参数 chapters 不能为空")
                val dryRun = boolArg(request.arguments, "dryRun", true)
                val expectedHash = strArg(request.arguments, "expectedHash")
                val force = boolArg(request.arguments, "force", false)
                val changes = try {
                    Json.parseToJsonElement(raw).jsonArray.map { element ->
                        val obj = element.jsonObject
                        val index = obj["index"]?.jsonPrimitive?.intOrNull
                            ?: throw IllegalArgumentException("缺少或非法 index")
                        val content = obj["content"]?.jsonPrimitive?.contentOrNull
                            ?: throw IllegalArgumentException("index=$index 缺少 content")
                        index to content
                    }.toMap()
                } catch (error: Exception) {
                    return@addTool err("chapters 格式错误：${error.localizedMessage}")
                }
                if (changes.isEmpty()) return@addTool err("chapters 不能是空数组")

                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                val chapters = chaptersOf(book)
                val byIndex = chapters.associateBy { it.index }
                changes.keys.firstOrNull { it !in byIndex }?.let {
                    return@addTool err(
                        "章节 index=$it 不在目录里（目录共 ${chapters.size} 章）。" +
                            "只改正文的工具不能凭空新增章节：要把一章扩写成 N 章、" +
                            "或整本重构目录，请用 legado_expand_book（一次重建目录 + 逐章写正文）；" +
                            "只插一两章才用 legado_edit_toc action=insert。"
                    )
                }
                val report = buildString {
                    appendLine("将改写 ${changes.size} 章：")
                    changes.entries.sortedBy { it.key }.forEach { (index, text) ->
                        val old = byIndex[index]?.let { BookHelp.getContent(book, it)?.length }
                        appendLine("  [$index] ${byIndex[index]?.title ?: ""}：" +
                            "${old ?: "未缓存"} → ${text.length} 字" +
                            if (text.isEmpty()) "（删除）" else "")
                    }
                }
                if (dryRun) {
                    val hash = McpWriteGuard.batchHash(
                        book, changes.keys.mapNotNull { byIndex[it] }
                    )
                    return@addTool ok("【预览，未写入】\n$report\n" +
                        "expectedHash：$hash\n确认无误后传 dryRun=false 执行；" +
                        "把这串 expectedHash 一并带回可防并发覆盖。")
                }

                // 所有格式统一按章写正文缓存：源文件不动、目录不变。
                val result = rewriteNetworkBatch(book, changes, expectedHash, force)
                ok(result + "\n" + report)
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    /**
     * 所有格式统一：正文按章缓存，不动源文件、不动目录。
     * 校验阶段整批通过才落盘；落盘仍是逐章写文件，中途失败会如实报出已写章号，
     * 不假装「整批原子」。备份委托 McpBackup。
     */
    private fun rewriteNetworkBatch(
        book: Book,
        changes: Map<Int, String>,
        expectedHash: String? = null,
        force: Boolean = false,
    ): String {
        val prepared = mutableListOf<Triple<BookChapter, String, String>>()
        changes.entries.sortedBy { it.key }.forEach { (index, text) ->
            if (text.isEmpty()) {
                throw IllegalArgumentException(
                    "章节 index=$index 的 content 不能为空（saveText 会忽略空串；要删章请用 legado_edit_toc）"
                )
            }
            val chapter = appDb.bookChapterDao.getChapter(book.bookUrl, index)
                ?: throw IllegalArgumentException("章节 index=$index 不在目录里")
            val current = McpBackup.cachedText(book, chapter) ?: BookHelp.getContent(book, chapter)
                ?: throw IllegalArgumentException(
                    "章节 index=$index 读不到原稿（多半是未缓存的网络书章节）。" +
                        "没有原稿就无法备份、也无法回退，为防改写不可逆，整批已拒绝。" +
                        "请先用 legado_cache download 缓存这些章节，或在应用内打开一次。"
                )
            prepared.add(Triple(chapter, text, current))
        }
        // ① 并发防覆盖：预览后正文被别处改过就整批拒绝
        McpWriteGuard.assertBatchFresh(book, prepared.map { it.first }, expectedHash)
        // ② 写入前体检整批做：不能等落到第 3 章才拦，那就已经写了前 2 章
        val checked = prepared.map { (chapter, text, current) ->
            chapter.index to McpWriteGuard.verifyGenerated(current, text)
        }
        val bad = checked.filter { it.second.blocked.isNotEmpty() }
        if (bad.isNotEmpty() && !force) {
            throw IllegalArgumentException(
                "生成式改写未通过写入前体检，整批拒绝（一个字节都没写）：\n" +
                    bad.joinToString("\n") { (idx, outcome) ->
                        "  [$idx] ${outcome.stats}；" + outcome.blocked.joinToString("；")
                    } +
                    "\n确属大幅删改 / 翻译 / 换稿请显式传 force=true；否则改用 patch_chapters 只传改动片段。"
            )
        }
        val done = mutableListOf<Int>()
        var failure: String? = null
        for ((chapter, text, current) in prepared) {
            try {
                // 体检已在上面整批做过，这里关掉单章复检，避免重复算相似度
                McpWriteGuard.commit(
                    book, chapter, current, text,
                    McpWriteGuard.WriteOptions(verifyGenerated = false),
                )
                done.add(chapter.index)
            } catch (error: Exception) {
                failure = "章节 index=${chapter.index} 写入失败：${error.localizedMessage}"
                break
            }
        }
        McpChapterTools.notifyExternalWrite()
        if (failure != null) {
            return "⚠️ 整批校验通过，但落盘中途失败：只写入 ${done.size}/${prepared.size} 章。\n" +
                "$failure\n已写入章号：$done\n" +
                "请用 list_changes 核对，或用 revert_book 回退已写入部分；未写入章节保持原样。"
        }
        return "已写回 ${prepared.size} 章（整批校验通过、逐章落盘），目录与章序不变，已通知阅读页刷新；" +
            "写入前体检：${checked.size} 章，命中硬伤 ${bad.size} 章" +
            (if (bad.isNotEmpty() && force) "（force=true 已强制放行）" else "") +
            "；原稿与每一版已按章备份，可用 revert_chapter / revert_book 回退（含 to=step:N）。"
    }
}
