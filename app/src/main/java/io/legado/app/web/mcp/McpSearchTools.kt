package io.legado.app.web.mcp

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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「博览」类工具：把全书建成检索索引，按需取证，而不是把正文全塞进上下文。
 *
 * 场景：书架上有一整套二十四史（3223 章 / 2900 万字），
 * AI 要把其中某一篇讲成口语稿，还需要旁征博引 —— 但全量读不现实。
 *
 * 做法：
 *   1. legado_index_book 把全书切块建 FTS 索引（一次性，之后的查询是毫秒级）
 *   2. legado_evidence   按实体/主题取证，返回分散在多处的原文片段
 *   3. legado_history_comments 取「太史公曰/赞曰/论曰」等史评，这是「史识」的来源
 *   4. legado_evidence_pack  把上面几样装配成可直接喂给模型写讲稿的原料包
 *
 * 全部是纯读操作（除建索引本身，它只写 ai_index 目录，不碰正文）。
 */
internal object McpSearchTools {

    private val readTools = ToolAnnotations(
        readOnlyHint = true,
        openWorldHint = false,
    )
    private val buildTools = ToolAnnotations(
        readOnlyHint = false,
        destructiveHint = false,
        idempotentHint = true,
        openWorldHint = false,
    )

    fun register(server: Server) {
        registerIndexBook(server)
        registerIndexStatus(server)
        registerEvidence(server)
        registerComments(server)
        registerEvidencePack(server)
        registerIndexDrop(server)
    }

    // ---------------------------------------------------------------- 工具

    private fun registerIndexBook(server: Server) {
        server.addTool(
            name = "legado_index_book",
            description = "给一本书建全文检索索引（切块 + FTS5 倒排 + 实体统计 + 史评抽取）。" +
                "建一次即可，之后 legado_evidence / legado_history_comments 都是毫秒级。" +
                "**这是「博览全书」的正确做法**：3200 章的书全量读进上下文不可能，" +
                "但建成索引后可以按需取证，上下文占用恒定在 1 万字级。" +
                "索引放在与 book_cache 平级的 ai_index 目录，不碰原书、不碰章节缓存、清缓存也删不到。" +
                "只索引已缓存正文的章节，未缓存的会被如实列出（先用 legado_cache download 或让读者翻一遍）。" +
                "正文未缓存的网络书请先缓存。force=false 时若已有索引则直接返回现状。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("scope", stringProp("all / 0-100 / 1,3,5；默认 all"))
                    put("force", stringProp("true 重建；默认 false，已有索引则跳过"))
                },
                required = listOf("bookUrl"),
            ),
            toolAnnotations = buildTools,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val scope = strArg(request.arguments, "scope") ?: "all"
                val force = boolArg(request.arguments, "force", false)
                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")

                if (!force && McpSearchIndex.hasIndex(book)) {
                    val st = McpSearchIndex.stats(book)
                    return@addTool ok(
                        "《${book.name}》已有索引，未重建（要重建传 force=true）。\n" + formatStats(st)
                    )
                }

                val chapters = chaptersOf(book)
                val indexes = parseScope(scope, chapters)
                    ?: return@addTool err("scope 格式不对：只支持 all / 0-100 / 1,3,5")
                val wanted = chapters.filter { it.index in indexes.toSet() }

                // 长任务：立即返回，后台继续跑。二十四史 2900 万字远超 MCP 客户端 20 秒超时，
                // 同步执行会让客户端先 abort、App 仍在写，留下半成品索引。
                val job = McpSearchIndex.startRebuild(book, wanted) { chapter ->
                    runCatching { BookHelp.getContent(book, chapter) }.getOrNull()
                }
                ok(
                    buildString {
                        appendLine("《${book.name}》索引已开始后台构建（共 ${wanted.size} 章）。")
                        appendLine("立刻返回是刻意的：2900 万字全量切块要几分钟，")
                        appendLine("MCP 客户端默认 20 秒超时，同步做会被中途掐断且留下半成品。")
                        appendLine()
                        appendLine("请每隔 30~60 秒调 legado_index_status 看进度（done/total）。")
                        appendLine("当前状态：" + job.message)
                        appendLine()
                        appendLine("建完后：legado_evidence 取证 → legado_history_comments 取史评 →")
                        appendLine("legado_evidence_pack 一次装配讲稿原料。")
                    }
                )
            } catch (error: Exception) {
                val where = error.stackTrace.take(4).joinToString(" < ") { st ->
                    st.fileName + ":" + st.lineNumber
                }
                err("建索引失败：" + (error.localizedMessage ?: error.toString()) +
                    System.lineSeparator() + "@ " + where)
            }
        }
    }

    private fun registerIndexStatus(server: Server) {
        server.addTool(
            name = "legado_index_status",
            description = "查看索引状态，兼作**建索引的进度条**。" +
                "若后台正在建，返回 running=true 与 done/total、已切块数、已收字数；" +
                "建完后返回块数、字数、史评数、实体数、建立时间、占用空间。" +
                "大书（如二十四史 2900 万字）建索引要几分钟，务必靠它轮询，不要反复重建。" +
                "topEntities>0 时顺带列全书实体热度榜，用来判断「谁值得讲」。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("topEntities", stringProp("列多少个高频实体；0 表示不列，默认 0"))
                },
                required = listOf("bookUrl"),
            ),
            toolAnnotations = readTools,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val topN = (intArg(request.arguments, "topEntities") ?: 0).coerceIn(0, 100)
                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                val job = McpSearchIndex.jobOf(book.bookUrl)
                val st = McpSearchIndex.stats(book)

                val sb = StringBuilder()
                sb.appendLine("《${book.name}》索引状态")

                if (job != null && job.running) {
                    val pct = if (job.total > 0) job.done * 100L / job.total else 0L
                    sb.appendLine("⏳ 正在后台构建：$pct%（${job.done}/${job.total} 章）")
                    sb.appendLine("   " + job.message)
                    sb.appendLine("   已建 ${job.chunks} 块、" +
                        "%.1f".format(job.chars / 10000.0) + " 万字")
                    if (job.done > 0 && job.chars > 0) {
                        val spent = System.currentTimeMillis() - job.startedAt
                        val eta = (job.total - job.done).toLong() * spent / job.done / 1000
                        sb.appendLine("   预计还需约 " + (eta / 60) + " 分 " + (eta % 60) + " 秒")
                    }
                    sb.appendLine("   建完后本工具会自动切换成正式统计。期间可做别的事，不要重复调 legado_index_book。")
                    return@addTool ok(sb.toString())
                }

                if (job?.error != null) sb.appendLine("❌ 上次构建失败：" + job.error)
                if (st == null) {
                    sb.appendLine("（无可用索引）调 legado_index_book 建立。")
                    return@addTool ok(sb.toString())
                }
                sb.appendLine(formatStats(st))
                if (topN > 0) {
                    sb.appendLine()
                    sb.appendLine("实体热度前 $topN（取自全书篇名，已剔除官职/地名/干支；只当话题线索；")
                    sb.appendLine("查具体某人请直接把姓名传给 legado_evidence）：")
                    McpSearchIndex.topEntities(book, topN).forEach { pair ->
                        sb.appendLine("  " + pair.first + "  " + pair.second)
                    }
                }
                ok(McpFormat.truncate(sb.toString(), 40000))
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    private fun registerEvidence(server: Server) {
        server.addTool(
            name = "legado_evidence",
            description = "从索引里按关键词/实体取证，返回**分散在多处**的原文片段（不是整章）。" +
                "这是「旁征博引」的取料口：问「项羽」不只是他本传，而是全书 20 部史书里提到的 182 处，" +
                "按「命中密度 ÷ √篇幅」排序、同章只留 1 条，逼出跨篇跨书的散布。" +
                "返回片段带章号、篇名、命中次数、得分，可直接作为讲稿的引文。" +
                "同一本书请先 legado_index_book 建索引，否则会提示。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("query", stringProp("关键词或人名，如「项羽」「范增」「鸿门」"))
                    put("limit", stringProp("返回几条，默认 12（建议 8~20）"))
                    put("perChapter", stringProp("同一章最多取几块，默认 1；宁可分散不要集中"))
                    put("contextChars", stringProp("每条命中前后带多少字，默认 260"))
                    put("scope", stringProp("限定章节范围：all / 0-100 / 1,3,5；默认 all"))
                },
                required = listOf("bookUrl", "query"),
            ),
            toolAnnotations = readTools,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val query = strArg(request.arguments, "query")
                    ?: return@addTool err("参数 query 不能为空")
                val limit = (intArg(request.arguments, "limit") ?: 12).coerceIn(1, 60)
                val perChapter = (intArg(request.arguments, "perChapter") ?: 1).coerceIn(1, 5)
                val ctx = (intArg(request.arguments, "contextChars") ?: 260).coerceIn(40, 1200)
                val scope = strArg(request.arguments, "scope") ?: "all"

                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                if (!McpSearchIndex.hasIndex(book)) {
                    return@addTool err(
                        "《${book.name}》还没有索引。先调 legado_index_book（一次即可，" +
                            "建完后每次检索都是毫秒级）。"
                    )
                }

                val range = scopeRange(scope)
                val hits = McpSearchIndex.search(book, query, limit, perChapter, ctx, range)
                if (hits.isEmpty()) {
                    return@addTool ok("《${book.name}》索引中未命中「$query」。可以换词试试。")
                }
                ok(
                    buildString {
                        appendLine("《${book.name}》取证「$query」：${hits.size} 条（已按密度排序、同章去重）")
                        appendLine("----")
                        hits.forEachIndexed { i, h ->
                            appendLine("〔${i + 1}〕[${h.cindex}] ${h.title}  " +
                                "命中 ${h.hits} 次 · 得分 ${"%.2f".format(h.score)}")
                            appendLine(h.snippet)
                            appendLine()
                        }
                    }
                )
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    private fun registerComments(server: Server) {
        server.addTool(
            name = "legado_history_comments",
            description = "取索引里的**史评段**：太史公曰 / 史臣曰 / 赞曰 / 论曰 / 评曰 / 臣光曰 / 臣按。" +
                "这是「教授的史识」来源——历代史家对同一人同一事的判断，讲稿的立意和收尾全靠它。" +
                "既可按章节范围取（某篇自己的赞语），也可按关键词过滤（谁被后人评过）。" +
                "只返回议论段本身，不含叙事正文，省上下文。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("scope", stringProp("章节范围：all / 0-100 / 1,3,5；默认 all"))
                    put("contains", stringProp("可选：只取议论里含此词的（如「项羽」）"))
                    put("limit", stringProp("最多几段，默认 20"))
                },
                required = listOf("bookUrl"),
            ),
            toolAnnotations = readTools,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val scope = strArg(request.arguments, "scope") ?: "all"
                val contains = strArg(request.arguments, "contains")
                val limit = (intArg(request.arguments, "limit") ?: 20).coerceIn(1, 100)
                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                if (!McpSearchIndex.hasIndex(book)) {
                    return@addTool err("《${book.name}》还没有索引。先调 legado_index_book。")
                }
                val range = scopeRange(scope)
                    ?: return@addTool err("scope 格式不对：只支持 all / 0-100 / 1,3,5")
                var list = McpSearchIndex.comments(book, range.first, range.second, limit * 3)
                if (!contains.isNullOrBlank()) {
                    list = list.filter { it.text.contains(contains) }
                }
                if (list.isEmpty()) {
                    return@addTool ok("没有符合条件的史评段。")
                }
                ok(
                    buildString {
                        appendLine("《${book.name}》史评 ${list.size.coerceAtMost(limit)} 段" +
                            (if (!contains.isNullOrBlank()) "（含「$contains」）" else ""))
                        appendLine("----")
                        list.take(limit).forEach {
                            appendLine("〔${it.title}〕${it.marker}：${it.text}")
                            appendLine()
                        }
                    }
                )
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    /**
     * 证据包：一次把「讲稿所需的一切原料」装配好，避免多次往返。
     * 这是给「某一篇 → 百家讲坛式口语稿」这个具体任务用的。
     */
    private fun registerEvidencePack(server: Server) {
        server.addTool(
            name = "legado_evidence_pack",
            description = "【讲稿专用】为一篇正文装配「证据包」：把散落全书的材料一次收齐，供模型直接写讲稿。" +
                "包含五段：① 本体骨架（该章首尾 + 篇幅）② 本篇人物（篇名给出的篇主 + 正文候选）" +
                "③ 互文（同一实体在**别的篇/别的史书**里怎么记，差异即学问）" +
                "④ 史评（太史公曰/赞曰等）⑤ 回响（后人拿他打比方处）。" +
                "返回的是**素材**不是成稿；把它连同写作要求一起给模型即可。" +
                "上下文占用恒定在 1~1.5 万字，与全书 2900 万字无关。" +
                "要求：该书已建索引（legado_index_book）。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("index", stringProp("本章章节序号，从 0 开始（用 get_chapter_list 查）"))
                    put("entities", stringProp("最多分析几个关键人物，默认 8"))
                    put("intertext", stringProp("最多几条互文，默认 12"))
                    put("comments", stringProp("最多几段史评，默认 6"))
                    put("contextChars", stringProp("每条材料带多少字，默认 240"))
                },
                required = listOf("bookUrl", "index"),
            ),
            toolAnnotations = readTools,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val index = intArg(request.arguments, "index")
                    ?: return@addTool err("参数 index 不能为空")
                val maxEnt = (intArg(request.arguments, "entities") ?: 8).coerceIn(1, 20)
                val maxInter = (intArg(request.arguments, "intertext") ?: 12).coerceIn(1, 40)
                val maxCmt = (intArg(request.arguments, "comments") ?: 6).coerceIn(0, 20)
                val ctx = (intArg(request.arguments, "contextChars") ?: 240).coerceIn(60, 600)

                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                if (!McpSearchIndex.hasIndex(book)) {
                    return@addTool err("《${book.name}》还没有索引。先调 legado_index_book。")
                }
                val chapter = appDb.bookChapterDao.getChapter(bookUrl, index)
                    ?: return@addTool err("未找到章节 index=$index")
                val content = BookHelp.getContent(book, chapter)
                    ?: return@addTool err("本章正文未缓存，先在应用内打开这一章或 legado_cache download。")

                val body = content.replace(Regex("<[^>]+>"), "")
                // 篇主取自篇名，是全书唯一可靠的人名来源（列传篇名本身就是人名）。
                // 正文候选改为「只查索引词典里出现的词」，不再按姓氏启发式自造——
                // 文言里官职/地名与人名字面重叠，字面启发式必然切出「史大夫」「于朝」这类伪词。
                val chapTitle = McpSearchIndex.titleOf(chapter.title, body)
                val topics = McpSearchIndex.topicWords(chapTitle)
                val ents = McpSearchIndex.namesIn(body, book).filter { it !in topics }.take(maxEnt)

                val inter = ArrayList<Triple<String, String, String>>() // entity, title, snippet
                val seen = HashSet<String>()
                // 互文检索词：篇主优先，再补正文候补
                for (e in (topics + ents).distinct().take(6)) {
                    val hits = McpSearchIndex.search(book, e, 8, 1, ctx, null)
                    for (h in hits) {
                        if (h.cindex == index) continue // 本传以外的才有互文价值
                        val key = "${h.cindex}/${h.seq}"
                        if (!seen.add(key)) continue
                        inter.add(Triple(e, "${h.title}（第${h.cindex}章）", h.snippet))
                        if (inter.size >= maxInter) break
                    }
                    if (inter.size >= maxInter) break
                }

                val cmts = if (maxCmt > 0) {
                    val all = McpSearchIndex.comments(book, index, index, 6)
                    if (all.isNotEmpty()) all
                    else (topics + ents).distinct().take(3).flatMap { e ->
                        McpSearchIndex.comments(book, 0, Int.MAX_VALUE, 200)
                            .filter { it.text.contains(e) }
                    }.distinctBy { it.title + it.text.take(30) }.take(maxCmt)
                } else emptyList()

                val pack = buildString {
                    appendLine("【本讲主题】《${book.name}》$chapTitle")
                    appendLine("【本章正文 ${fmtNum(body.length)} 字；下列材料为取证，非全文】")
                    appendLine()
                    appendLine("## ① 本体骨架（首尾各一段，中间需自行贯通）")
                    appendLine(body.take(700).trim())
                    if (body.length > 1100) {
                        appendLine("……（中略）……")
                        appendLine(body.takeLast(400).trim())
                    }
                    appendLine()
                    appendLine("## ② 本篇人物")
                    if (topics.isNotEmpty()) {
                        appendLine("- 篇主（据篇名，可靠）：${topics.joinToString("、")}")
                    }
                    if (ents.isEmpty()) {
                        appendLine("（正文未识别到明显人物，请按正文人工判断）")
                    }
                    ents.forEach { e ->
                        val hits = McpSearchIndex.search(book, e, 40, 2, 0, null)
                        val spans = hits.map { it.cindex }.distinct().size
                        appendLine("- $e：本章出现 ${countOf(body, e)} 次，索引内 ${spans} 章提及")
                    }
                    appendLine("（「篇主」取自篇名，可信；下列正文候选只认篇名建立的词典，已剔除官职/地名。")
                    appendLine("  要查具体某人，直接把姓名传给 legado_evidence，不要依赖候选。）")
                    appendLine()
                    appendLine("## ③ 互文（同一人/事在别的篇章怎么记 —— 差异即学问）")
                    if (inter.isEmpty()) appendLine("（无）")
                    inter.forEach { (e, where, snip) ->
                        appendLine("〔关于 $e〕$where：")
                        appendLine(snip)
                        appendLine()
                    }
                    appendLine("## ④ 史评（太史公曰 / 赞曰 / 论曰 —— 讲「史识」用）")
                    if (cmts.isEmpty()) appendLine("（本篇无史评段；可换个关键词从全书史评里找）")
                    cmts.forEach { appendLine("〔${it.title}〕${it.marker}：${it.text}"); appendLine() }
                    appendLine("## ⑤ 使用要求")
                    appendLine("1. 引文必须来自上面材料，不许编造原文；引原文后翻译成白话。")
                    appendLine("2. 至少用三处互文对照，明确指出「这里怎么记、那里怎么记、差在哪」。")
                    appendLine("3. 结构：悬念开场 → 三层递进 → 一句能被记住的判断。")
                    appendLine("4. 讲「为什么必然发生」，不讲「发生了什么」。")
                    appendLine("5. 口语，不用小标题；结尾落到具体画面上，不说教。")
                }
                ok(McpFormat.truncate(pack, 60000))
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    private fun registerIndexDrop(server: Server) {
        server.addTool(
            name = "legado_index_drop",
            description = "删除一本书的检索索引（只删 ai_index 目录，不动原书、不动章节缓存、不动改写备份）。" +
                "换版本、索引损坏、或想腾空间时用。删后需重新 legado_index_book 才能检索。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                },
                required = listOf("bookUrl"),
            ),
            toolAnnotations = buildTools,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                val okDel = McpSearchIndex.drop(book)
                ok(
                    if (okDel) "已删除《${book.name}》的索引。原书与章节缓存未受影响。"
                    else "删除失败（或本来就没有索引）。"
                )
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 助手

    private fun formatStats(st: McpSearchIndex.Stats?): String {
        if (st == null) return "（无索引）"
        val time = if (st.builtAt > 0) {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(st.builtAt))
        } else "未知"
        return "块数 ${st.chunks} / 字数 ${fmtNum(st.chars)} / 史评 ${st.comments} 段 / " +
            "实体 ${st.entities} 个 / 建索引时间 $time / 占用 ${"%.1f".format(st.bytes / 1048576.0)} MiB"
    }

    private fun fmtNum(n: Int): String =
        if (n >= 10000) "${"%.1f".format(n / 10000.0)} 万" else n.toString()

    private fun countOf(text: String, needle: String): Int {
        var from = 0
        var n = 0
        while (n < 9999) {
            val at = text.indexOf(needle, from)
            if (at < 0) break
            n++
            from = at + needle.length
        }
        return n
    }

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

    private fun parseScope(scope: String?, chapters: List<BookChapter>): List<Int>? {
        val raw = scope?.trim()?.ifEmpty { "all" } ?: "all"
        if (raw == "all") return chapters.map { it.index }
        val range = Regex("""(\d+)-(\d+)""").matchEntire(raw)
        if (range != null) {
            val a = range.groupValues[1].toIntOrNull() ?: return null
            val b = range.groupValues[2].toIntOrNull() ?: return null
            return (minOf(a, b)..maxOf(a, b)).toList()
        }
        val parts = raw.split(",").mapNotNull { it.trim().toIntOrNull() }
        return parts.ifEmpty { null }
    }

    /** scope 转成 [from,to]；all 返回全书范围。 */
    private fun scopeRange(scope: String?): Pair<Int, Int>? {
        val raw = scope?.trim()?.ifEmpty { "all" } ?: "all"
        if (raw == "all") return 0 to Int.MAX_VALUE
        val range = Regex("""(\d+)-(\d+)""").matchEntire(raw)
        if (range != null) {
            val a = range.groupValues[1].toIntOrNull() ?: return null
            val b = range.groupValues[2].toIntOrNull() ?: return null
            return minOf(a, b) to maxOf(a, b)
        }
        val parts = raw.split(",").mapNotNull { it.trim().toIntOrNull() }
        if (parts.isEmpty()) return null
        return parts.min() to parts.max()
    }

    private fun strArg(arguments: JsonObject?, key: String): String? =
        arguments?.get(key)?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }

    private fun intArg(arguments: JsonObject?, key: String): Int? =
        arguments?.get(key)?.jsonPrimitive?.intOrNull

    private fun boolArg(arguments: JsonObject?, key: String, default: Boolean): Boolean {
        val p = arguments?.get(key)?.jsonPrimitive ?: return default
        val s = p.content.trim()
        return when {
            s.equals("true", true) -> true
            s.equals("false", true) -> false
            s == "1" -> true
            s == "0" -> false
            else -> default
        }
    }

    private fun stringProp(desc: String) = buildJsonObject {
        put("type", "string")
        put("description", desc)
    }

    private fun ok(text: String): CallToolResult =
        CallToolResult(content = listOf(TextContent(text)))

    private fun err(message: String): CallToolResult =
        CallToolResult(content = listOf(TextContent(message)), isError = true)
}