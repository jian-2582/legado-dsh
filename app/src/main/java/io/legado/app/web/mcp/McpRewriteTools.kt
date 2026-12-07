package io.legado.app.web.mcp

import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.BookHelp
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * v17 补齐的改写治理工具：改动清单、整本回退、多章原子补丁、目录编辑、固化导出。
 *
 * 设计原则：
 * - 破坏性操作默认 dryRun / 需要 confirm，且绝不覆盖原书文件。
 * - 多章写入一律「先整批校验、后统一落盘」；落盘仍是逐章写文件，
 *   不声称事务级原子，失败时如实报出已写章号供核对。
 * - 目录一旦变动，缓存文件名（index-titleMD5）随之变化，必须经
 *   [McpBackup.migrateCacheFiles] 迁移，否则 AI 改写会整片读不到。
 */
internal object McpRewriteTools {

    private val writeTools = ToolAnnotations(
        readOnlyHint = false,
        destructiveHint = true,
        idempotentHint = false,
        openWorldHint = false,
    )
    private val readTools = ToolAnnotations(readOnlyHint = true, openWorldHint = false)

    private fun ok(text: String) = CallToolResult(content = listOf(TextContent(text)))
    private fun err(text: String) = CallToolResult(
        content = listOf(TextContent(text)), isError = true,
    )

    private fun stringProp(description: String) = buildJsonObject {
        put("type", "string")
        put("description", description)
    }

    private fun intProp(description: String) = buildJsonObject {
        put("type", "integer")
        put("description", description)
    }

    private fun strArg(arguments: JsonObject?, key: String): String? {
        val primitive = arguments?.get(key) as? JsonPrimitive ?: return null
        val text = primitive.contentOrNull ?: return null
        return if (text.isBlank()) null else text
    }

    private fun intArg(arguments: JsonObject?, key: String): Int? {
        val primitive = arguments?.get(key) as? JsonPrimitive ?: return null
        return primitive.content.trim().toIntOrNull()
    }

    private fun boolArg(arguments: JsonObject?, key: String, default: Boolean): Boolean {
        // 兼容 JSON 布尔 / 数字 / 字符串三种写法：content 对 JsonBoolean 返回
        // "true"/"false"，对数字返回 "1"/"0"，对字符串返回原文本。
        val raw = (arguments?.get(key) as? JsonPrimitive)?.content?.trim()
            ?: return default
        return when {
            raw.equals("false", ignoreCase = true) || raw == "0" -> false
            raw.equals("true", ignoreCase = true) || raw == "1" -> true
            else -> default
        }
    }

    private data class PendingPatch(
        val chapter: BookChapter,
        val original: String,
        val patched: String,
        val report: String,
    )

    fun register(server: Server) {
        registerListChanges(server)
        registerRevertBook(server)
        registerPatchChapters(server)
        registerEditToc(server)
        registerMaterializeBook(server)
        registerBatchEditToc(server)
        registerDiffChapters(server)
        registerSnapshots(server)
    }

    // ---------------------------------------------------------------- 1. 改动清单

    private fun registerListChanges(server: Server) {
        server.addTool(
            name = "list_changes",
            description = "列出某本书里被 AI 改写过的章节（依据 .aibak 原稿备份），" +
                "返回章号、标题、原稿字数、当前字数、是否有「上一版」快照。" +
                "改完想回退、或清缓存前想盘点，先调它。scope 支持 all / 0-100 / 1,3,5。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("scope", stringProp("all / 0-100 / 1,3,5；默认 all"))
                },
                required = listOf("bookUrl"),
            ),
            toolAnnotations = readTools,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                val chapters = appDb.bookChapterDao.getChapterList(bookUrl)
                val indexes = parseScope(strArg(request.arguments, "scope") ?: "all", chapters)
                    ?: return@addTool err("scope 格式不对：只支持 all / 0-100 / 1,3,5")
                val changes = McpBackup.listChanges(book, chapters).filter { it.index in indexes }
                ok(buildString {
                    appendLine("《${book.name}》共 ${chapters.size} 章，其中 ${changes.size} 章有 AI 改写备份：")
                    if (changes.isEmpty()) appendLine("（无）")
                    changes.forEach {
                        val current = if (it.currentLen < 0) "缓存已清" else "${it.currentLen} 字"
                        appendLine(
                            "  [${it.index}] ${it.title}：原稿 ${it.originalLen} 字 → 当前 $current，" +
                                "上一版快照${if (it.hasPrevious) "有" else "无"}，" +
                                "版本栈 ${it.stepCount} 版"
                        )
                    }
                    appendLine()
                    appendLine("备份目录：${McpBackup.dirFor(book).absolutePath}")
                    appendLine("（备份放在 ai_backup，与 book_cache 平级，清除缓存删不到）")
                    appendLine("缓存已清的章节可用 revert_book to=previous 把改写写回")
                    appendLine("要回中间某版：先调 legado_snapshots 查 step，再 revert_* 传 to=step:N")
                })
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 2. 整本回退

    private fun registerRevertBook(server: Server) {
        server.addTool(
            name = "revert_book",
            description = "把一本书里所有被 AI 改写过的章节一次回退。" +
                "to=original（默认）回到首次改写前的原稿；to=previous 只撤销每章的上一步写入；" +
                "to=step:N 回到每章第 N 次写入后的版本（先用 legado_snapshots 查有哪些 step）。" +
                "默认 dryRun=true 只预览，确认后必须显式传 dryRun=false。" +
                "只改章节缓存，源文件与目录不动；可用 list_changes 先看范围。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("to", stringProp("original（默认）/ previous / step:N（如 step:3）"))
                    put("scope", stringProp("all / 0-100 / 1,3,5；默认 all"))
                    put("dryRun", stringProp("true/false；默认 true 只预览"))
                },
                required = listOf("bookUrl"),
            ),
            toolAnnotations = writeTools,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val to = strArg(request.arguments, "to") ?: "original"
                val stepMatch = Regex("""step:(\d+)""").matchEntire(to)
                if (to != "original" && to != "previous" && stepMatch == null) {
                    return@addTool err("to 只能是 original / previous / step:N，收到：$to")
                }
                val stepNo = stepMatch?.groupValues?.get(1)?.toIntOrNull()
                if (stepMatch != null && stepNo == null) {
                    return@addTool err("step:N 的 N 必须是正整数，收到：$to")
                }
                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                val chapters = appDb.bookChapterDao.getChapterList(bookUrl)
                val indexes = parseScope(strArg(request.arguments, "scope") ?: "all", chapters)
                    ?: return@addTool err("scope 格式不对：只支持 all / 0-100 / 1,3,5")
                val suffix = if (to == "previous") McpBackup.PREVIOUS_SUFFIX else McpBackup.ORIGINAL_SUFFIX
                val targets = chapters.filter { it.index in indexes }.mapNotNull { chapter ->
                    val text = if (stepNo != null) McpBackup.readStep(book, chapter, stepNo)
                    else McpBackup.readBackup(book, chapter, suffix)
                    if (text == null) return@mapNotNull null
                    chapter to text
                }
                val report = buildString {
                    appendLine("《${book.name}》将回退 ${targets.size} 章（to=$to）：")
                    targets.forEach { (chapter, text) ->
                        appendLine("  [${chapter.index}] ${chapter.title} → ${text.length} 字")
                    }
                    if (targets.isEmpty()) appendLine("（没有可回退的备份）")
                    if (stepNo != null) {
                        appendLine("提示：step:$stepNo 只在该章确实写到第 $stepNo 次时存在，缺失的章已跳过。")
                    }
                }
                if (boolArg(request.arguments, "dryRun", true)) {
                    return@addTool ok("【预览，未写入】\n$report\n确认无误后传 dryRun=false 执行。")
                }
                // 先把全部目标稿读进内存，再统一落盘，避免中途异常写出半本书。
                var lastStep = 0
                targets.forEach { (chapter, text) ->
                    val current = McpBackup.cachedText(book, chapter)
                        ?: runCatching { BookHelp.getContent(book, chapter) }.getOrNull()
                    lastStep = McpWriteGuard.commit(book, chapter, current, text).step
                }
                McpChapterTools.notifyExternalWrite()
                ok("已回退 ${targets.size} 章 ✅\n$report" +
                    "（回退本身已记为 step:$lastStep，可用 to=previous 再撤销）")
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 3. 多章原子补丁

    private fun registerPatchChapters(server: Server) {
        server.addTool(
            name = "patch_chapters",
            description = "一次对多章各做一组局部补丁：AI 只传「哪段换成哪段」，原文由 App 自己读并拼接。" +
                "chapters 传 JSON 数组 [{\"index\":1,\"patches\":[{\"op\":\"replace\",\"from\":\"旧句\",\"to\":\"新句\"}]}]；" +
                "每章的 patches 与单章 patch_chapter 完全一样（replace / prepend / append、occurrence）。" +
                "整批先在内存里全部校验，任一章锚点未命中或不唯一则一章都不写。" +
                "锚点取章节缓存原文（get_book_content 的正文，别用净化后的 /getBookContent）。" +
                "传 dryRun=true 只预览（默认 false 直接写入），预览返回整批 expectedHash；" +
                "执行时带回可防这期间正文被别处改动而静默覆盖。每次写入留 step 版本快照。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("chapters", stringProp("JSON 数组字符串，每项含 index 与 patches 数组"))
                    put("dryRun", stringProp("true/false；默认 false 直接写入"))
                    put("expectedHash", stringProp("可选：dryRun 返回的整批指纹；不一致则整批拒绝"))
                },
                required = listOf("bookUrl", "chapters"),
            ),
            toolAnnotations = writeTools,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val raw = strArg(request.arguments, "chapters")
                    ?: return@addTool err("参数 chapters 不能为空")
                val items = try {
                    Json.parseToJsonElement(raw).jsonArray.map { it.jsonObject }
                } catch (error: Exception) {
                    return@addTool err("chapters 必须是 JSON 数组：${error.localizedMessage}")
                }
                if (items.isEmpty()) return@addTool err("chapters 不能是空数组")
                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")

                val pending = mutableListOf<PendingPatch>()
                items.forEach { item ->
                    val index = item["index"]?.jsonPrimitive?.intOrNull
                        ?: throw IllegalArgumentException("某项缺少合法 index")
                    val patches = item["patches"]?.jsonArray?.map { it.jsonObject }
                        ?: throw IllegalArgumentException("章节 index=$index 缺少 patches 数组")
                    if (patches.isEmpty()) {
                        throw IllegalArgumentException("章节 index=$index 的 patches 不能为空")
                    }
                    val chapter = appDb.bookChapterDao.getChapter(bookUrl, index)
                        ?: throw IllegalArgumentException("未找到章节 index=$index")
                    val original = McpBackup.cachedText(book, chapter)
                        ?: BookHelp.getContent(book, chapter)
                        ?: throw IllegalArgumentException("章节 index=$index 正文尚未缓存，请先在应用内打开这一章")
                    val (patched, report) = try {
                        McpChapterTools.applyPatches(original, patches)
                    } catch (error: IllegalArgumentException) {
                        throw IllegalArgumentException("章节 index=$index 补丁未应用：${error.message}")
                    }
                    if (patched == original) {
                        throw IllegalArgumentException("章节 index=$index 的补丁没有产生改动，整批已拒绝")
                    }
                    pending.add(PendingPatch(chapter, original, patched, report))
                }
                val preview = buildString {
                    appendLine("将补丁 ${pending.size} 章：")
                    pending.forEach { p ->
                        appendLine("  [${p.chapter.index}] ${p.chapter.title}：${p.original.length} → ${p.patched.length} 字")
                        append(p.report)
                    }
                }
                if (boolArg(request.arguments, "dryRun", false)) {
                    val hash = McpWriteGuard.batchHash(book, pending.map { it.chapter })
                    return@addTool ok("【预览，未写入】\n$preview\n" +
                        "expectedHash：$hash\n确认无误后去掉 dryRun 或传 dryRun=false 执行；" +
                        "把这串 expectedHash 一并带回可防并发覆盖。")
                }
                try {
                    McpWriteGuard.assertBatchFresh(
                        book, pending.map { it.chapter },
                        strArg(request.arguments, "expectedHash"),
                    )
                } catch (error: IllegalStateException) {
                    return@addTool err(error.message ?: "正文在预览后被改动")
                }
                val done = mutableListOf<Int>()
                var failure: String? = null
                for (p in pending) {
                    try {
                        McpWriteGuard.commit(book, p.chapter, p.original, p.patched)
                        done.add(p.chapter.index)
                    } catch (error: Exception) {
                        failure = "章节 index=${p.chapter.index} 写入失败：${error.localizedMessage}"
                        break
                    }
                }
                McpChapterTools.notifyExternalWrite()
                if (failure != null) {
                    return@addTool ok("⚠️ 逐章落盘中途失败：只写入 ${done.size}/${pending.size} 章。\n" +
                        "$failure\n已写入章号：$done\n请用 list_changes 核对或 revert_book 回退。\n$preview")
                }
                ok("已逐章写回 ${pending.size} 章 ✅（整批校验通过、逐章落盘，源文件与目录未改动）\n$preview")
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 4. 目录编辑

    private fun registerEditToc(server: Server) {
        server.addTool(
            name = "legado_edit_toc",
            description = "编辑 App 内的章节目录：rename（改标题）/ delete（真删章）/ " +
                "insert（在 index 处插新章）/ split（按 anchor 把某章拆成两章）。" +
                "只改 App 数据库目录，不改源文件；章序变化时会同步迁移章节缓存与 AI 改写备份，避免改写丢失。" +
                "默认 dryRun=true 只预览，真正执行必须显式传 dryRun=false 且 confirm=true。" +
                "改完会自动给目录上锁：网络书不再被书源目录覆盖，本地 TXT 也不会被自动重新解析覆盖；" +
                "要恢复原目录须先 legado_toc_lock action=unlock，再手动刷新或重新导入。" +
                "split 需要 anchor（章内唯一的原文片段），insert 需要 title 与 content。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("action", stringProp("rename / delete / insert / split"))
                    put("index", intProp("目标章节序号，从 0 开始"))
                    put("title", stringProp("rename 的新标题 / insert 的标题 / split 下半章标题（可选）"))
                    put("content", stringProp("insert 时新章的正文"))
                    put("anchor", stringProp("split 时用于切分的章内唯一原文片段"))
                    put("dryRun", stringProp("true/false；默认 true 只预览"))
                    put("confirm", stringProp("非 dryRun 时必须传 true"))
                },
                required = listOf("bookUrl", "action", "index"),
            ),
            toolAnnotations = writeTools,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val action = strArg(request.arguments, "action")
                    ?: return@addTool err("参数 action 不能为空")
                if (action !in listOf("rename", "delete", "insert", "split")) {
                    return@addTool err("action 只能是 rename / delete / insert / split，收到：$action")
                }
                val index = intArg(request.arguments, "index")
                    ?: return@addTool err("参数 index 不能为空")
                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                val oldList = appDb.bookChapterDao.getChapterList(bookUrl)
                if (oldList.isEmpty()) return@addTool err("目录为空")
                if (index < 0 || index >= oldList.size) {
                    return@addTool err("index=$index 越界，目录共 ${oldList.size} 章")
                }
                val newList = oldList.map { it.copy() }.toMutableList()
                val writes = mutableListOf<Pair<BookChapter, String>>()
                var note = ""

                when (action) {
                    "rename" -> {
                        val newTitle = strArg(request.arguments, "title")
                            ?: return@addTool err("rename 需要 title")
                        newList[index] = oldList[index].copy(title = newTitle).apply { titleMD5 = null }
                        note = "标题「${oldList[index].title}」→「$newTitle」"
                    }
                    "delete" -> {
                        note = "删除 [${oldList[index].index}] ${oldList[index].title}"
                        newList.removeAt(index)
                    }
                    "insert" -> {
                        val newTitle = strArg(request.arguments, "title")
                            ?: return@addTool err("insert 需要 title")
                        val content = strArg(request.arguments, "content") ?: ""
                        val chapter = BookChapter().apply {
                            this.bookUrl = book.bookUrl
                            url = "mcp://insert/${UUID.randomUUID()}"
                            title = newTitle
                            baseUrl = ""
                        }
                        newList.add(index, chapter)
                        if (content.isNotEmpty()) writes.add(chapter to content)
                        note = "在 [$index] 前插入「$newTitle」（${content.length} 字）"
                    }
                    "split" -> {
                        val anchor = strArg(request.arguments, "anchor")
                            ?: return@addTool err("split 需要 anchor（章内唯一的原文片段）")
                        val body = McpBackup.cachedText(book, oldList[index])
                            ?: BookHelp.getContent(book, oldList[index])
                            ?: return@addTool err("该章正文不可读，无法拆章")
                        val first = body.indexOf(anchor)
                        if (first < 0) return@addTool err("anchor 未命中，请从正文原文取一段")
                        val second = body.indexOf(anchor, first + anchor.length)
                        if (second >= 0) return@addTool err("anchor 在本章命中多处，请加长到唯一")
                        val upper = body.substring(0, first)
                        val lower = body.substring(first)
                        if (upper.isBlank() || lower.isBlank()) {
                            return@addTool err("切分后有一半为空，拒绝拆章")
                        }
                        val upperChapter = oldList[index].copy().apply { titleMD5 = null }
                        val lowerTitle = strArg(request.arguments, "title")
                            ?: (oldList[index].title + "（下）")
                        val lowerChapter = BookChapter().apply {
                            this.bookUrl = book.bookUrl
                            url = "mcp://split/${UUID.randomUUID()}"
                            title = lowerTitle
                            baseUrl = ""
                        }
                        newList[index] = upperChapter
                        newList.add(index + 1, lowerChapter)
                        writes.add(upperChapter to upper)
                        writes.add(lowerChapter to lower)
                        note = "把 [${oldList[index].index}] 拆成两段（${upper.length} / ${lower.length} 字）"
                    }
                }
                newList.forEachIndexed { i, chapter -> chapter.index = i }

                val preview = buildString {
                    appendLine("《${book.name}》目录 $action：$note")
                    appendLine("章节数：${oldList.size} → ${newList.size}")
                    appendLine("变更点前后：")
                    val from = (index - 1).coerceAtLeast(0)
                    val to = (index + 2).coerceAtMost(newList.size - 1)
                    if (from <= to) {
                        (from..to).forEach { i ->
                            appendLine("  [$i] ${newList[i].title}")
                        }
                    }
                    appendLine("（章序变化会同步迁移缓存文件与 .aibak/.aiprev/step 版本栈备份）")
                }
                if (boolArg(request.arguments, "dryRun", true)) {
                    return@addTool ok("【预览，未写入】\n$preview\n确认后传 dryRun=false 且 confirm=true 执行。")
                }
                if (!boolArg(request.arguments, "confirm", false)) {
                    return@addTool err("目录编辑会重排章序，非 dryRun 执行必须显式传 confirm=true")
                }

                val (moved, kept) = McpBackup.migrateCacheFiles(book, oldList, newList)
                appDb.bookChapterDao.delByBook(book.bookUrl)
                appDb.bookChapterDao.insert(*newList.toTypedArray())
                writes.forEach { (chapter, text) ->
                    BookHelp.saveText(book, chapter, text)
                }
                book.totalChapterNum = newList.size
                val oldDur = book.durChapterIndex
                book.durChapterIndex = when (action) {
                    "delete" -> if (oldDur > index) (oldDur - 1).coerceAtLeast(0) else oldDur
                    "insert", "split" -> if (oldDur >= index) oldDur + 1 else oldDur
                    else -> oldDur
                }
                appDb.bookDao.update(book)
                McpChapterTools.notifyExternalWrite(refreshToc = true, tocBookUrl = book.bookUrl)
                ok(
                    "目录 $action 完成 ✅\n$preview" +
                        "已迁移 $moved 个缓存/备份文件" +
                        (if (kept > 0) "，另有 $kept 个因目标同名另存为 .mig_keep_*（未删除，请人工核对）" else "") +
                        "，阅读进度 [$oldDur] → [${book.durChapterIndex}]。\n" +
                        "目录已上锁：自动刷新不会覆盖 DSH 目录；需恢复源目录时先解锁再手动刷新/重新导入。"
                )
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 6. 目录批量治理

    private val CHAPTER_NO_RE = Regex("""第\s*([0-9]+)\s*[章节回]""")

    private fun registerBatchEditToc(server: Server) {
        server.addTool(
            name = "legado_batch_edit_toc",
            description = "批量治理 App 内章节目录。action：diagnose（纯读体检：章序跳号 / index 错位、" +
                "标题重名 / 空标题 / 超长标题 / 标题内章号跳号 / 疑似广告乱码 / 缓存缺失）/ " +
                "rename_regex（按正则批量改标题，replacement 支持 \$1 捕获组）/ " +
                "split_by_length（把超过 threshold 字的长章按 targetLen 自动拆成多章，切点优先落在句末）。" +
                "⚠️ 只改 App 数据库目录，不改源文件；章序变化会同步迁移章节缓存与 .aibak/.aiprev 备份。" +
                "rename_regex / split_by_length 默认 dryRun=true，真正执行必须显式 dryRun=false 且 confirm=true。" +
                "改完会自动给目录上锁，自动刷新不再覆盖 DSH 目录（本地 TXT 也不会重新解析）；拆章前的 .aibak 是整章原稿，" +
                "逐章 revert 可能写回整章内容，请先用 legado_diff_chapters 核对。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("action", stringProp("diagnose / rename_regex / split_by_length"))
                    put("scope", stringProp("all / 0-100 / 1,3,5；默认 all"))
                    put("pattern", stringProp("rename_regex 的正则"))
                    put("replacement", stringProp("rename_regex 的替换串，支持 \$1"))
                    put("threshold", stringProp("split_by_length：超过多少字才拆，默认 8000"))
                    put("targetLen", stringProp("split_by_length：每段目标字数，默认 3000"))
                    put("minChunkLen", stringProp("split_by_length：末段短于多少字并入上一段，默认 500"))
                    put("maxChunks", stringProp("split_by_length：单章最多拆成几段，默认 12"))
                    put("checkCache", stringProp("diagnose 是否统计缓存缺失章，默认 false（大书更慢）"))
                    put("dryRun", stringProp("true/false；默认 true 只预览"))
                    put("confirm", stringProp("非 dryRun 执行时必须传 true"))
                },
                required = listOf("bookUrl", "action"),
            ),
            toolAnnotations = writeTools,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val action = strArg(request.arguments, "action")
                    ?: return@addTool err("参数 action 不能为空")
                if (action !in listOf("diagnose", "rename_regex", "split_by_length")) {
                    return@addTool err("action 只能是 diagnose / rename_regex / split_by_length")
                }
                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                val oldList = appDb.bookChapterDao.getChapterList(bookUrl)
                if (oldList.isEmpty()) return@addTool err("目录为空")
                val scope = strArg(request.arguments, "scope") ?: "all"
                val indexes = parseScope(scope, oldList)
                    ?: return@addTool err("scope 只能是 all、0-100 或 1,3,5 这样的序号列表")

                if (action == "diagnose") {
                    return@addTool ok(
                        diagnoseToc(book, oldList, boolArg(request.arguments, "checkCache", false))
                    )
                }

                val dryRun = boolArg(request.arguments, "dryRun", true)
                val newList = oldList.map { it.copy() }.toMutableList()
                val writes = mutableListOf<Pair<BookChapter, String>>()
                val splitPoints = mutableListOf<Int>()
                val report = StringBuilder()

                when (action) {
                    "rename_regex" -> {
                        val pattern = strArg(request.arguments, "pattern")
                            ?: return@addTool err("rename_regex 需要 pattern")
                        if (pattern.length > 400) return@addTool err("pattern 过长（上限 400 字）")
                        val replacement = strArg(request.arguments, "replacement") ?: ""
                        val regex = try {
                            Regex(pattern)
                        } catch (error: Exception) {
                            return@addTool err("pattern 不是合法正则：${error.localizedMessage}")
                        }
                        var hits = 0
                        for (pos in oldList.indices) {
                            val chapter = oldList[pos]
                            if (chapter.index !in indexes) continue
                            val newTitle = try {
                                regex.replace(chapter.title, replacement)
                            } catch (error: Exception) {
                                return@addTool err("替换标题失败 [${chapter.index}]：${error.localizedMessage}")
                            }
                            if (newTitle.isBlank()) {
                                return@addTool err("章节 [${chapter.index}] 替换后标题为空，整批拒绝")
                            }
                            if (newTitle != chapter.title) {
                                newList[pos] = chapter.copy(title = newTitle).apply { titleMD5 = null }
                                hits++
                                if (hits <= 10) {
                                    report.appendLine("  [${chapter.index}] ${chapter.title} → $newTitle")
                                }
                            }
                        }
                        if (hits == 0) return@addTool ok("正则没有命中任何标题，未改动目录。")
                        report.insert(0, "rename_regex：命中 $hits 章\n")
                        if (hits > 10) report.appendLine("  …… 其余 ${hits - 10} 章略")
                    }
                    "split_by_length" -> {
                        val threshold = (intArg(request.arguments, "threshold") ?: 8000)
                            .coerceIn(500, 2_000_000)
                        val targetLen = (intArg(request.arguments, "targetLen") ?: 3000)
                            .coerceIn(200, 2_000_000)
                        val minChunkLen = (intArg(request.arguments, "minChunkLen") ?: 500)
                            .coerceIn(50, 2_000_000)
                        val maxChunks = (intArg(request.arguments, "maxChunks") ?: 12).coerceIn(2, 40)
                        if (targetLen >= threshold) {
                            return@addTool err("targetLen 必须小于 threshold，否则不会拆章")
                        }
                        var partsTotal = 0
                        var chaptersHit = 0
                        // 从后往前拆，避免插入新章后后面待处理章的 index 失效
                        val descending = oldList.filter { it.index in indexes }
                            .sortedByDescending { it.index }
                        for (chapter in descending) {
                            val body = McpBackup.cachedText(book, chapter)
                                ?: runCatching { BookHelp.getContent(book, chapter) }.getOrNull()
                            if (body.isNullOrEmpty()) {
                                report.appendLine("  [${chapter.index}] 正文不可读，跳过")
                                continue
                            }
                            if (body.length <= threshold) continue
                            val chunks = splitBody(body, targetLen, minChunkLen, maxChunks)
                            if (chunks.size < 2) continue
                            val pos = newList.indexOfFirst { it.url == chapter.url }
                            if (pos < 0) continue
                            val baseTitle = chapter.title
                            val generated = mutableListOf<BookChapter>()
                            for (n in chunks.indices) {
                                val ch = if (n == 0) {
                                    chapter.copy(title = "$baseTitle（1）").apply { titleMD5 = null }
                                } else {
                                    BookChapter().apply {
                                        this.bookUrl = book.bookUrl
                                        url = "mcp://split/${UUID.randomUUID()}"
                                        title = "$baseTitle（${n + 1}）"
                                        baseUrl = ""
                                    }
                                }
                                generated.add(ch)
                                writes.add(ch to chunks[n])
                            }
                            newList[pos] = generated.first()
                            var cursor = pos + 1
                            for (n in 1 until generated.size) {
                                newList.add(cursor++, generated[n])
                            }
                            splitPoints.add(chapter.index)
                            partsTotal += chunks.size - 1
                            chaptersHit++
                            report.appendLine(
                                "  [${chapter.index}] ${chapter.title}：${body.length} 字 → " +
                                    "${chunks.size} 段（${chunks.joinToString("/") { it.length.toString() }} 字）"
                            )
                        }
                        if (chaptersHit == 0) {
                            return@addTool ok(
                                "范围内没有超过 threshold 字且可拆的长章，未改动目录。\n$report"
                            )
                        }
                        report.insert(0, "split_by_length：拆 $chaptersHit 章，新增 $partsTotal 章\n")
                    }
                }

                newList.forEachIndexed { i, chapter -> chapter.index = i }
                val preview = "《${book.name}》目录批量 $action\n" +
                    "章节数：${oldList.size} → ${newList.size}\n$report" +
                    "（章序变化会同步迁移缓存文件与 .aibak/.aiprev/step 版本栈备份）\n"
                if (dryRun) {
                    return@addTool ok("【预览，未写入】\n$preview\n确认后传 dryRun=false 且 confirm=true 执行。")
                }
                if (!boolArg(request.arguments, "confirm", false)) {
                    return@addTool err("目录批量编辑会重排章序，执行必须显式传 confirm=true")
                }
                val (moved, kept) = McpBackup.migrateCacheFiles(book, oldList, newList)
                appDb.bookChapterDao.delByBook(book.bookUrl)
                appDb.bookChapterDao.insert(*newList.toTypedArray())
                writes.forEach { (chapter, text) ->
                    BookHelp.saveText(book, chapter, text)
                }
                book.totalChapterNum = newList.size
                val oldDur = book.durChapterIndex
                val addedBefore = splitPoints.count { it < oldDur }
                book.durChapterIndex = oldDur + addedBefore
                appDb.bookDao.update(book)
                McpChapterTools.notifyExternalWrite(refreshToc = true, tocBookUrl = book.bookUrl)
                ok(
                    "目录批量 $action 完成 ✅\n$preview" +
                        "已迁移 $moved 个缓存/备份文件" +
                        (if (kept > 0) "，另有 $kept 个因目标同名另存为 .mig_keep_*（未删除，请人工核对）" else "") +
                        "，阅读进度 [$oldDur] → [${book.durChapterIndex}]。\n" +
                        "⚠️ 拆章前的 .aibak 是整章原稿，逐章 revert 可能写回整章内容，请先 diff；" +
                        "目录已上锁，自动刷新不再覆盖 DSH 目录；需恢复源目录时先解锁再手动刷新/重新导入。"
                )
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    /** 目录层体检，纯读，不触发本地书回落（除非显式 checkCache）。 */
    private fun diagnoseToc(book: Book, chapters: List<BookChapter>, checkCache: Boolean): String {
        val issues = mutableListOf<String>()
        for (pos in chapters.indices) {
            val ch = chapters[pos]
            if (ch.index != pos) {
                issues.add("章序错位：位置 $pos 的 index=${ch.index}（${ch.title}）")
            }
            if (ch.title.isBlank()) issues.add("[$pos] 空标题")
            if (ch.title.length > 80) {
                issues.add("[$pos] 标题超长（${ch.title.length} 字），疑似把正文切进目录")
            }
        }
        chapters.groupBy { it.title.trim() }.forEach { (title, list) ->
            if (title.isNotEmpty() && list.size > 1) {
                issues.add(
                    "标题重名 ${list.size} 次：「${title.take(40)}」，章号 " +
                        list.take(8).joinToString(",") { it.index.toString() }
                )
            }
        }
        val nums = mutableListOf<Pair<Int, Int>>()
        for (ch in chapters) {
            val m = CHAPTER_NO_RE.find(ch.title) ?: continue
            val n = m.groupValues[1].toIntOrNull() ?: continue
            nums.add(n to ch.index)
        }
        for (i in 1 until nums.size) {
            val gap = nums[i].first - nums[i - 1].first
            when {
                gap > 1 -> issues.add(
                    "章号跳号：第 ${nums[i - 1].first} → ${nums[i].first} 章" +
                        "（目录位置 ${nums[i - 1].second} → ${nums[i].second}），疑似缺 ${gap - 1} 章"
                )
                gap == 0 -> issues.add(
                    "章号重复：第 ${nums[i].first} 章出现两次" +
                        "（位置 ${nums[i - 1].second} / ${nums[i].second}）"
                )
                gap < 0 -> issues.add(
                    "章号倒序：第 ${nums[i - 1].first} → ${nums[i].first} 章（位置 ${nums[i].second}）"
                )
            }
        }
        val adWords = listOf("最新网址", "请收藏", "求月票", "本章未完", "QQ群", "首发", "锟斤拷")
        for (ch in chapters) {
            val hit = adWords.firstOrNull { ch.title.contains(it) }
            if (hit != null) {
                issues.add("[${ch.index}] 标题疑似广告/乱码：「${ch.title.take(40)}」命中 $hit")
            }
        }
        var missingCache = 0
        if (checkCache) {
            for (ch in chapters) {
                if (McpBackup.cachedText(book, ch) == null) missingCache++
            }
        }
        return buildString {
            appendLine("《${book.name}》目录体检：共 ${chapters.size} 章，发现 ${issues.size} 处可疑")
            if (issues.isEmpty()) {
                appendLine("目录层未发现明显问题（不代表正文无缺页）。")
            } else {
                issues.take(40).forEach { appendLine("  · $it") }
                if (issues.size > 40) appendLine("  …… 其余 ${issues.size - 40} 处略")
            }
            appendLine(
                if (checkCache) "缓存缺失：$missingCache 章（未缓存 / 正文不可读）"
                else "缓存缺失未统计（传 checkCache=true 可查，大书会慢）"
            )
            appendLine("这是纯读体检，不改任何文件；要修章序请用 legado_batch_edit_toc 的写动作。")
        }
    }

    /** 按目标字数切章，切点优先落在窗口内离目标最近的句末标点或换行。 */
    private fun splitBody(
        body: String,
        targetLen: Int,
        minChunkLen: Int,
        maxChunks: Int,
    ): List<String> {
        val chunks = mutableListOf<String>()
        var pos = 0
        while (pos < body.length && chunks.size < maxChunks) {
            val remaining = body.length - pos
            if (remaining <= targetLen + minChunkLen) {
                chunks.add(body.substring(pos))
                pos = body.length
                break
            }
            val ideal = pos + targetLen
            val from = (ideal - 300).coerceAtLeast(pos + 1)
            val to = (ideal + 300).coerceAtMost(body.length - 1)
            var cut = -1
            var best = Int.MAX_VALUE
            if (from <= to) {
                for (k in from..to) {
                    val c = body[k]
                    if (c == '\n' || c == '。' || c == '！' || c == '？' || c == '；') {
                        val d = kotlin.math.abs(k - ideal)
                        if (d < best) {
                            best = d
                            cut = k + 1
                        }
                    }
                }
            }
            if (cut <= pos) cut = ideal
            if ((body.length - cut) in (1 until minChunkLen)) cut = ideal
            if (chunks.size == maxChunks - 1) cut = body.length
            chunks.add(body.substring(pos, cut))
            pos = cut
        }
        if (pos < body.length && chunks.isNotEmpty()) {
            chunks[chunks.size - 1] = chunks.last() + body.substring(pos)
        }
        if (chunks.size >= 2 && chunks.last().length < minChunkLen) {
            val tail = chunks.removeAt(chunks.size - 1)
            chunks[chunks.size - 1] = chunks.last() + tail
        }
        return chunks
    }

    // ---------------------------------------------------------------- 7. 改写差异对照

    private data class DiffHunk(val minus: String, val plus: String)

    private fun registerDiffChapters(server: Server) {
        server.addTool(
            name = "legado_diff_chapters",
            description = "【纯读】对照 AI 改写前后的差异：只回差异片段与统计，绝不回传整章正文。" +
                "compare=original（默认，拿 .aibak 首次原稿比当前缓存）/ previous（拿 .aiprev 上一步比当前缓存）" +
                "/ step:N（拿第 N 次写入后的版本快照比当前缓存，先用 legado_snapshots 查 step）。" +
                "按行比对，返回最多 maxHunks 个差异块，每块截 contextChars 字。" +
                "适合「抽查 AI 到底改了什么」「改写后核对有没有漏字」，配合 list_changes / revert_book。" +
                "章节缓存已清时退回用 .aiprev 当当前稿并如实注明。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("scope", stringProp("all / 0-100 / 1,3,5；默认 all"))
                    put("compare", stringProp("original / previous / step:N；默认 original"))
                    put("maxChapters", stringProp("最多展示几章，默认 20"))
                    put("maxHunks", stringProp("每章最多几个差异块，默认 8"))
                    put("contextChars", stringProp("每个差异片段最多几字，默认 120"))
                },
                required = listOf("bookUrl"),
            ),
            toolAnnotations = readTools,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                val compare = strArg(request.arguments, "compare") ?: "original"
                val stepNo = Regex("""step:(\d+)""").matchEntire(compare)
                    ?.groupValues?.get(1)?.toIntOrNull()
                val suffix: String? = when (compare) {
                    "original" -> McpBackup.ORIGINAL_SUFFIX
                    "previous" -> McpBackup.PREVIOUS_SUFFIX
                    else -> null
                }
                if (suffix == null && stepNo == null) {
                    return@addTool err("compare 只能是 original / previous / step:N")
                }
                val scope = strArg(request.arguments, "scope") ?: "all"
                val chapters = appDb.bookChapterDao.getChapterList(bookUrl)
                val indexes = parseScope(scope, chapters)
                    ?: return@addTool err("scope 只能是 all、0-100 或 1,3,5 这样的序号列表")
                val targets = chapters.filter { it.index in indexes }
                val maxChapters = (intArg(request.arguments, "maxChapters") ?: 20).coerceIn(1, 100)
                val maxHunks = (intArg(request.arguments, "maxHunks") ?: 8).coerceIn(1, 40)
                val contextChars = (intArg(request.arguments, "contextChars") ?: 120)
                    .coerceIn(20, 400)
                var shown = 0
                var same = 0
                var noBackup = 0
                var noCurrent = 0
                val sb = StringBuilder()
                sb.appendLine("对照基准：$compare（${suffix ?: "版本栈"}）；范围 $scope；目标 ${targets.size} 章")
                for (ch in targets) {
                    if (shown >= maxChapters) break
                    val base = if (stepNo != null) McpBackup.readStep(book, ch, stepNo)
                    else McpBackup.readBackup(book, ch, suffix ?: McpBackup.ORIGINAL_SUFFIX)
                    if (base == null) {
                        noBackup++
                        continue
                    }
                    val cur = McpBackup.cachedText(book, ch)
                        ?: McpBackup.readBackup(book, ch, McpBackup.PREVIOUS_SUFFIX)
                    if (cur == null) {
                        noCurrent++
                        continue
                    }
                    if (base == cur) {
                        same++
                        continue
                    }
                    shown++
                    val hunks = diffHunks(base, cur, maxHunks)
                    sb.appendLine(
                        "  [${ch.index}] ${ch.title}：基准 ${base.length} 字 → 当前 ${cur.length} 字，" +
                            "差异 ${hunks.size} 块"
                    )
                    hunks.forEach { hunk ->
                        if (hunk.minus.isNotEmpty()) {
                            sb.appendLine("    - ${clip(hunk.minus, contextChars)}")
                        }
                        if (hunk.plus.isNotEmpty()) {
                            sb.appendLine("    + ${clip(hunk.plus, contextChars)}")
                        }
                    }
                }
                sb.appendLine(
                    "汇总：展示 $shown 章，无差异 $same 章，无基准备份 $noBackup 章，" +
                        "当前稿不可读 $noCurrent 章"
                )
                if (shown == 0 && noBackup == targets.size) {
                    sb.appendLine("提示：这本书还没有 .aibak 备份（可能从未改写，或备份被清过）。")
                }
                sb.appendLine("这是纯读对照，不改任何文件；要回退请用 revert_chapter / revert_book。")
                ok(sb.toString())
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    private fun clip(s: String, max: Int): String {
        val flat = s.replace("\n", "⏎").replace("\r", "").replace("\t", " ")
        return if (flat.length <= max) flat else flat.take(max) + "…"
    }

    /** 行级贪心对齐：只找差异块，不做完整 LCS，避免大章 O(n*m) 卡死。 */
    private fun diffHunks(a: String, b: String, maxHunks: Int): List<DiffHunk> {
        val la = a.lines()
        val lb = b.lines()
        val out = mutableListOf<DiffHunk>()
        var i = 0
        var j = 0
        var guard = 0
        while ((i < la.size || j < lb.size) && out.size < maxHunks && guard < 200_000) {
            guard++
            if (i < la.size && j < lb.size && la[i] == lb[j]) {
                i++
                j++
                continue
            }
            var synced = false
            for (step in 1..6) {
                if (i + step < la.size && j < lb.size && la[i + step] == lb[j]) {
                    out.add(DiffHunk(la.subList(i, i + step).joinToString("\n"), ""))
                    i += step
                    synced = true
                    break
                }
                if (j + step < lb.size && i < la.size && la[i] == lb[j + step]) {
                    out.add(DiffHunk("", lb.subList(j, j + step).joinToString("\n")))
                    j += step
                    synced = true
                    break
                }
            }
            if (synced) continue
            when {
                i < la.size && j < lb.size -> {
                    out.add(DiffHunk(la[i], lb[j]))
                    i++
                    j++
                }
                i < la.size -> {
                    out.add(DiffHunk(la[i], ""))
                    i++
                }
                else -> {
                    out.add(DiffHunk("", lb[j]))
                    j++
                }
            }
        }
        return out
    }

    // ---------------------------------------------------------------- 8. 版本栈（纯读）

    /**
     * v17.2：每次写入后 McpWriteGuard 都会追加一份 step 快照。
     * 这个工具只列元数据（step / 字数 / 指纹 / 时间），绝不回传正文。
     */
    private fun registerSnapshots(server: Server) {
        server.addTool(
            name = "legado_snapshots",
            description = "【纯读】列出某本书每章的 AI 改写版本栈（每次写入后自动留一份 step 快照）。" +
                "返回 step 号、字数、指纹、时间，绝不回传正文；查到想要的版本后用 " +
                "revert_chapter / revert_book 传 to=step:N 回退到中间任意一版，" +
                "也可用 legado_diff_chapters compare=step:N 看那一版与当前稿的差异。" +
                "scope 支持 all / 0-100 / 1,3,5；maxChapters 控制最多列几章，maxSteps 控制每章列几版。" +
                "v17.1 及更早写入的章节只有 .aibak/.aiprev 两级，没有 step 栈。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("scope", stringProp("all / 0-100 / 1,3,5；默认 all"))
                    put("maxChapters", stringProp("最多列几章，默认 30"))
                    put("maxSteps", stringProp("每章最多列几个版本，默认 20（列最新 N 版）"))
                },
                required = listOf("bookUrl"),
            ),
            toolAnnotations = readTools,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                val chapters = appDb.bookChapterDao.getChapterList(bookUrl)
                val indexes = parseScope(strArg(request.arguments, "scope") ?: "all", chapters)
                    ?: return@addTool err("scope 格式不对：只支持 all / 0-100 / 1,3,5")
                val maxChapters = (intArg(request.arguments, "maxChapters") ?: 30).coerceIn(1, 200)
                val maxSteps = (intArg(request.arguments, "maxSteps") ?: 20).coerceIn(1, 100)
                val targets = chapters.filter { it.index in indexes }
                val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())
                // 先按文件名盘点：绝不为了一个总数把几千章的快照全文都读一遍
                val stepIndex = mutableMapOf<Int, MutableList<Int>>()
                val nameRe = Regex("""^(\d+)-.*\.step_(\d{4,})\.aibak${'$'}""")
                McpBackup.dirFor(book).listFiles()?.forEach { f ->
                    val m = nameRe.find(f.name) ?: return@forEach
                    val idx = m.groupValues[1].toIntOrNull() ?: return@forEach
                    val step = m.groupValues[2].toIntOrNull() ?: return@forEach
                    stepIndex.getOrPut(idx) { mutableListOf() }.add(step)
                }
                var shown = 0
                var withSteps = 0
                var totalSteps = 0
                val sb = StringBuilder()
                sb.appendLine("《${book.name}》版本栈目录：${McpBackup.dirFor(book).absolutePath}")
                for (ch in targets) {
                    val nums = stepIndex[ch.index] ?: continue
                    if (nums.isEmpty()) continue
                    withSteps++
                    totalSteps += nums.size
                    if (shown >= maxChapters) continue
                    shown++
                    val steps = McpBackup.listSteps(book, ch)
                    val originalLen = McpBackup.readBackup(book, ch, McpBackup.ORIGINAL_SUFFIX)?.length
                    val hasPrev = McpBackup.findBackup(book, ch, McpBackup.PREVIOUS_SUFFIX) != null
                    sb.appendLine(
                        "  [${ch.index}] ${ch.title}：${steps.size} 版；" +
                            "原稿 ${if (originalLen == null) "无" else "$originalLen 字"}；" +
                            "上一版${if (hasPrev) "有" else "无"}"
                    )
                    steps.takeLast(maxSteps).forEach { s ->
                        sb.appendLine(
                            "    step:${s.step}  ${s.length} 字  hash=${s.hash}  " +
                                fmt.format(Date(s.timeMillis))
                        )
                    }
                    if (steps.size > maxSteps) {
                        sb.appendLine("    （另有 ${steps.size - maxSteps} 版未列）")
                    }
                }
                sb.appendLine("汇总：${targets.size} 章中 $withSteps 章有版本栈，共 $totalSteps 版；展示 $shown 章。")
                if (withSteps == 0) {
                    sb.appendLine("（无版本快照：可能从未改写，或是 v17.1 及更早写入的章节）")
                }
                sb.appendLine("回退：revert_chapter / revert_book 传 to=step:N；差异：legado_diff_chapters compare=step:N")
                sb.appendLine("注意：版本快照只增不减，反复改写会占空间；要长期保存请先用 materialize_book 固化导出。")
                sb.appendLine("这是纯读盘点，不改任何文件。")
                ok(sb.toString())
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 5. 固化导出

    private fun registerMaterializeBook(server: Server) {
        server.addTool(
            name = "materialize_book",
            description = "把 AI 改写固化成独立文件带走：正文取自章节缓存（含全部改写），" +
                "未缓存章节回落到原稿。format=txt（默认，UTF-8 文本）/ epub（新建纯文本 EPUB）。" +
                "文件落在 App 外部私有 Documents 目录，绝不覆盖原书、也不覆盖同名旧导出。" +
                "⚠️ 备份 zip 不含章节缓存、清缓存会清掉改写正文，要长期保存或换机，请先调本工具。" +
                "epub 是按改写正文新建的纯文本包，不含原书封面/图片/样式，适合重新导入书架。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("format", stringProp("txt（默认）/ epub"))
                    put("fileName", stringProp("导出文件名，不含路径与扩展名；默认按书名生成"))
                    put("scope", stringProp("all / 0-100 / 1,3,5；默认 all"))
                },
                required = listOf("bookUrl"),
            ),
            toolAnnotations = writeTools,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                val chapters = appDb.bookChapterDao.getChapterList(bookUrl)
                val indexes = parseScope(strArg(request.arguments, "scope") ?: "all", chapters)
                    ?: return@addTool err("scope 格式不对：只支持 all / 0-100 / 1,3,5")
                val wanted = chapters.filter { it.index in indexes }
                if (wanted.isEmpty()) return@addTool err("scope 没有匹配到任何章节")
                ok(
                    McpBackup.materialize(
                        book,
                        wanted,
                        strArg(request.arguments, "format") ?: "txt",
                        strArg(request.arguments, "fileName") ?: "",
                    )
                )
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 辅助

    private fun parseScope(scope: String, chapters: List<BookChapter>): Set<Int>? {
        val all = chapters.map { it.index }.toSet()
        if (scope == "all") return all
        val range = Regex("""(\d+)-(\d+)""").matchEntire(scope.trim())
        if (range != null) {
            val a = range.groupValues[1].toInt()
            val b = range.groupValues[2].toInt()
            if (a > b) return null
            return (a..b).toSet()
        }
        return runCatching {
            scope.split(',').map { it.trim().toInt() }.toSet()
        }.getOrNull()
    }
}
