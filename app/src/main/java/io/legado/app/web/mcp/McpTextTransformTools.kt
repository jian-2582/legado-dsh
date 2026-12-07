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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * v17 的「机械正文变换」工具：重新分段、规范化排版、正则批量变换、段落诊断。
 *
 * 立这些工具的缘由：像「史书一大段不适合手机阅读，帮我重新分段」这类活儿，
 * 正文本身一个字都不用改，只需要在句末插换行。若让模型把整章读回来、
 * 逐字重写、再用 update_chapter 传回去，既烧 token 又必然漏字、改词、截断。
 * 正确做法是**AI 只描述规则，正文永远不进模型上下文**：
 * App 自己读缓存、自己按规则变换、自己备份并写回，工具结果只回统计与短样例。
 *
 * 三条硬纪律：
 * - 除空白字符外，变换前后必须逐字相同（[sameExceptWhitespace]），
 *   sentence / length / normalize 三种模式一旦不满足就整批拒绝，绝不落盘。
 *   custom / 正则变换允许改文字，不适用此校验，靠 dryRun 兜着。
 * - EPUB 缓存正文里夹着 XHTML 标签，变换只作用于标签外的文本片段
 *   （[protectSplit]），绝不把换行插进标签内部。
 * - 所有写入统一走 [McpWriteGuard.commit]：expectedHash 防并发覆盖 → 备份 → 落盘 →
 *   step 版本快照，与 patch_chapter / batch_replace 共用同一份 .aibak / .aiprev 契约。
 *   机械变换不套「生成式改写体检」，另由 [sameExceptWhitespace] 逐字把关。
 */
internal object McpTextTransformTools {

    private val writeTools = ToolAnnotations(
        readOnlyHint = false,
        destructiveHint = true,
        idempotentHint = false,
        openWorldHint = false,
    )
    private val readTools = ToolAnnotations(readOnlyHint = true, openWorldHint = false)

    private const val MAX_CHAPTER_CHARS = 2_000_000
    private const val MAX_PATTERN_CHARS = 400
    private const val SAMPLE_CHARS = 80
    private const val DETAIL_LIMIT = 10

    private val DEFAULT_SEPARATORS = "。！？；…!?;"
    private val OPENING = "「『（《〔【〈“‘([{"
    private val CLOSING = "」』）》〕】〉”’)]}"
    private val TRAILING_PUNCT = "，。、；：！？…,.;:!?）」』》〕】〉”’)]}"

    fun register(server: Server) {
        registerParagraphStats(server)
        registerReflow(server)
        registerRegexTransform(server)
        registerJoinBrokenLines(server)
    }

    // ---------------------------------------------------------------- 1. 段落诊断（纯读）

    private fun registerParagraphStats(server: Server) {
        server.addTool(
            name = "legado_paragraph_stats",
            description = "纯读诊断：统计一本书（或指定章节范围）的段落形态——段落数、平均段长、" +
                "最长段字数、超长段数量、超长段集中在哪些章，并给出建议的分段参数。" +
                "**不回传正文**，只回统计数字与最长段的一小截摘录（默认 60 字）。" +
                "给「这本书要不要重新分段」「怎么分段」做判断用；分段前调一次、" +
                "分段后再调一次对比效果。不要为了判断排版而把整章正文读回模型上下文。" +
                "scope 支持 all（默认）、0-100、1,3,5。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("scope", stringProp("all / 0-100 / 1,3,5；默认 all"))
                    put("maxLong", intProp("超过多少字算「超长段」，默认 300"))
                    put("topN", intProp("列出超长段最多的前几章，默认 5"))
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
                val chapters = chapterList(book)
                val scope = strArg(request.arguments, "scope") ?: "all"
                val indexes = parseScope(scope, chapters)
                    ?: return@addTool err("scope 只能是 all、0-100 或 1,3,5 这样的序号列表")
                val maxLong = (intArg(request.arguments, "maxLong") ?: 300).coerceIn(20, 10000)
                val topN = (intArg(request.arguments, "topN") ?: 5).coerceIn(1, 30)

                val targets = chapters.filter { it.index in indexes }
                if (targets.isEmpty()) return@addTool err("scope=$scope 内没有章节（目录共 ${chapters.size} 章）")
                var readable = 0
                var totalChars = 0L
                var totalParas = 0L
                var overLong = 0L
                var longest = 0
                var longestSample = ""
                var longestChapter = ""
                val perChapter = mutableListOf<Triple<Int, String, Int>>()
                for (chapter in targets) {
                    val text = BookHelp.getContent(book, chapter)
                    if (text.isNullOrEmpty()) continue
                    readable++
                    val stat = paragraphStat(text, maxLong)
                    totalChars += stat.chars
                    totalParas += stat.paras
                    overLong += stat.overLong
                    if (stat.longest > longest) {
                        longest = stat.longest
                        longestSample = stat.longestSample
                        longestChapter = "[${chapter.index}] ${chapter.title}"
                    }
                    if (stat.overLong > 0) {
                        perChapter.add(Triple(stat.overLong.toInt(), chapter.title, chapter.index))
                    }
                }
                if (readable == 0) {
                    return@addTool err("范围内没有可读正文（多为未缓存的网络书章节），先用 legado_cache download 缓存")
                }
                val avg = if (totalParas > 0) (totalChars / totalParas).toInt() else 0
                val suggestMin = when {
                    avg >= 400 -> 80
                    avg >= 200 -> 60
                    else -> 40
                }
                val suggestMax = when {
                    avg >= 600 -> 200
                    avg >= 300 -> 180
                    else -> 150
                }
                val sb = StringBuilder()
                sb.appendLine("范围：$scope（${targets.size} 章，可读 $readable 章）")
                sb.appendLine("总字数：$totalChars，段落数：$totalParas，平均段长：$avg 字")
                sb.appendLine("最长段：$longest 字（$longestChapter）")
                sb.appendLine("超长段（>$maxLong 字）：$overLong 段")
                sb.appendLine("最长段摘录：${display(longestSample, 60)}")
                if (perChapter.isEmpty()) {
                    sb.appendLine("没有超长段：这本书的段落已适合手机阅读，无需重新分段。")
                } else {
                    val top = perChapter.sortedByDescending { it.first }.take(topN)
                    sb.appendLine("超长段最多的章（前 ${top.size}）：")
                    top.forEach { (n, title, idx) ->
                        sb.appendLine("  [$idx] $title：$n 段超长")
                    }
                }
                sb.appendLine()
                sb.appendLine("建议：需要分段就调 legado_reflow_paragraphs，")
                sb.appendLine("  mode=sentence，minLen=$suggestMin，maxLen=$suggestMax，先 dryRun 预览。")
                sb.appendLine("  想更碎可用 mode=length targetLen=120。")
                ok(sb.toString())
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 2. 重新分段（核心）

    private fun registerReflow(server: Server) {
        server.addTool(
            name = "legado_reflow_paragraphs",
            description = "【重新分段首选】把超长段落（史书、古籍、无换行 TXT）按句末标点重新断行，" +
                "让手机阅读不再是一整屏大段。**AI 只传规则参数，不传正文、不必读回正文**；" +
                "App 自己读章节缓存、按规则插换行、备份并写回，结果只回统计数字与极短样例，不浪费 token。\n" +
                "mode：sentence（默认，在句末标点后断行，攒够 minLen 字才断，超过 maxLen 硬断）／" +
                "length（按目标字数 targetLen 断）／normalize（只整理现有换行：统一 CRLF、去行首尾空格、合并多余空行）／" +
                "custom（自己写正则，pattern + replacement，支持 \$1 捕获组与 \\n）。\n" +
                "严格保证：sentence / length / normalize 三种模式**除空白字符外一个字都不改**，" +
                "变换前后逐字比对，不相等就整批拒绝；EPUB 正文里的 XHTML 标签整块保护，换行绝不插进标签内部。\n" +
                "幂等：标点后已有换行就不再插，重复执行不会叠加空行。默认 dryRun=true 只预览，" +
                "确认后必须显式传 dryRun=false。scope 支持 all / 0-100 / 1,3,5，可只改一章。\n" +
                "与全量改写的区别：不要为了分段去调 legado_read_chapters 读正文、更不要" +
                "update_chapter / legado_batch_update_chapters 把整章新正文传回来——那既慢又必然漏字。" +
                "写入仍落在章节缓存，源文件与目录不动，.aibak/.aiprev 备份齐全，可用 revert_book 回退。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("scope", stringProp("all / 0-100 / 1,3,5；默认 all"))
                    put("mode", stringProp("sentence(默认) / length / normalize / custom"))
                    put("minLen", intProp("sentence 模式：攒够多少字才允许断行，默认 40"))
                    put("maxLen", intProp("sentence 模式：超过多少字强制断行，默认 200"))
                    put("targetLen", intProp("length 模式：目标段长，默认 120"))
                    put("separators", stringProp("句末标点集合，默认 。！？；…!?;"))
                    put("blankLine", stringProp("true 时断行插两个换行（段间空行），默认 false"))
                    put("pattern", stringProp("custom 模式正则"))
                    put("replacement", stringProp("custom 模式替换串，支持 \$1 与 \\n"))
                    put("protectTags", stringProp("auto(默认，检测到 XHTML 标签自动保护) / on / off"))
                    put("requireComplete", stringProp("true 时遇到不可读章节整批拒绝；默认 false 跳过并如实列出"))
                    put("dryRun", stringProp("true/false；默认 true 只预览不写入"))
                    put("expectedHash", stringProp("可选：dryRun 返回的整批指纹；不一致则整批拒绝"))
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
                val mode = (strArg(request.arguments, "mode") ?: "sentence").lowercase()
                if (mode !in setOf("sentence", "length", "normalize", "custom")) {
                    return@addTool err("mode 只能是 sentence / length / normalize / custom")
                }
                val targetLen = (intArg(request.arguments, "targetLen") ?: 120).coerceIn(10, 5000)
                val minLen = if (mode == "length") targetLen
                else (intArg(request.arguments, "minLen") ?: 40).coerceIn(0, 5000)
                val maxLen = if (mode == "length") (targetLen * 1.5).toInt()
                else (intArg(request.arguments, "maxLen") ?: 200).coerceIn(minLen.coerceAtLeast(1), 10000)
                val separators = strArg(request.arguments, "separators") ?: DEFAULT_SEPARATORS
                if (separators.isEmpty()) return@addTool err("separators 不能为空")
                val breakStr = if (boolArg(request.arguments, "blankLine", false)) "\n\n" else "\n"
                val protectMode = (strArg(request.arguments, "protectTags") ?: "auto").lowercase()
                if (protectMode !in setOf("auto", "on", "off")) {
                    return@addTool err("protectTags 只能是 auto / on / off")
                }

                var regex: Regex? = null
                var replacement = ""
                if (mode == "custom") {
                    val pattern = strArg(request.arguments, "pattern")
                        ?: return@addTool err("custom 模式必须传 pattern")
                    replacement = strArg(request.arguments, "replacement") ?: ""
                    if (pattern.length > MAX_PATTERN_CHARS) {
                        return@addTool err("pattern 不能超过 $MAX_PATTERN_CHARS 字符")
                    }
                    regex = runCatching { Regex(pattern) }.getOrNull()
                        ?: return@addTool err("pattern 不是合法正则：$pattern")
                }

                val cfg = ReflowConfig(
                    mode = mode,
                    minLen = minLen,
                    maxLen = maxLen,
                    separators = separators,
                    breakStr = breakStr,
                    regex = regex,
                    replacement = replacement,
                )
                val breakLabel = if (breakStr.length == 2) "\\n\\n" else "\\n"
                val ruleText = when (mode) {
                    "sentence" -> "sentence：句末标点 [$separators] 后断行，minLen=$minLen，maxLen=$maxLen"
                    "length" -> "length：目标段长 $targetLen 字（minLen=$minLen，maxLen=$maxLen）"
                    "normalize" -> "normalize：整理现有换行与行首尾空白"
                    else -> "custom：正则 ${regex.toString().take(60)} → ${display(replacement, 40)}"
                } + "，断行符 $breakLabel"
                val verifyText = mode != "custom"
                runTransform(
                    book = book,
                    scope = strArg(request.arguments, "scope") ?: "all",
                    dryRun = boolArg(request.arguments, "dryRun", true),
                    requireComplete = boolArg(request.arguments, "requireComplete", false),
                    protectMode = protectMode,
                    ruleText = ruleText,
                    verifyText = verifyText,
                    expectedHash = strArg(request.arguments, "expectedHash"),
                ) { text, protect ->
                    transformReflow(text, cfg, protect)
                }
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 3. 通用正则变换

    private fun registerRegexTransform(server: Server) {
        server.addTool(
            name = "legado_regex_transform",
            description = "【通用机械变换】把一条正则规则应用到整本书／指定章节的正文上，" +
                "**AI 只传规则，不传正文、不读回正文**。适合一切「不需要语义判断」的批量排版与清洗：" +
                "按句断行、去广告/水印行、删多余空行、统一全半角标点、去行首缩进、删重复标题行、" +
                "给每段加标记、批量插入分隔符等。凡是要用 update_chapter 全量重写才能做的机械活，先想本工具。\n" +
                "replacement 支持 \$1 / ${'$'}{name} 捕获组、\\n \\t \\r 转义、字面 \$ 用 \$\$；空串等于删除匹配。\n" +
                "lineMode=true 时逐行应用（删整行、去行首空格用这个）；limit 限制每章替换次数（0=不限）。\n" +
                "默认 dryRun=true 只预览，确认后必须显式传 dryRun=false。EPUB 的 XHTML 标签默认自动保护，" +
                "标签块整块跳过、不参与匹配（protectTags=off 可关掉保护，但别把换行插进标签里）。" +
                "**规则是否幂等由调用方负责**：执行前先 dryRun，必要时再 dryRun 一次看第二次是否还有变化。\n" +
                "写入落在章节缓存，源文件与目录不动，.aibak/.aiprev 备份齐全，可用 revert_book 回退。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("pattern", stringProp("正则表达式（Java/Kotlin 语法）"))
                    put("replacement", stringProp("替换串，支持 \$1、${'$'}{name}、\\n、\\t；空串=删除"))
                    put("scope", stringProp("all / 0-100 / 1,3,5；默认 all"))
                    put("ignoreCase", stringProp("true/false，默认 false"))
                    put("dotAll", stringProp("true 时 . 匹配换行，默认 false"))
                    put("lineMode", stringProp("true 时逐行应用，默认 false"))
                    put("limit", intProp("每章最多替换几次，0=不限，默认 0"))
                    put("protectTags", stringProp("auto(默认) / on / off"))
                    put("requireComplete", stringProp("true 时遇到不可读章节整批拒绝；默认 false"))
                    put("dryRun", stringProp("true/false；默认 true 只预览不写入"))
                    put("expectedHash", stringProp("可选：dryRun 返回的整批指纹；不一致则整批拒绝"))
                },
                required = listOf("bookUrl", "pattern"),
            ),
            toolAnnotations = writeTools,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                val pattern = strArg(request.arguments, "pattern")
                    ?: return@addTool err("参数 pattern 不能为空")
                if (pattern.length > MAX_PATTERN_CHARS) {
                    return@addTool err("pattern 不能超过 $MAX_PATTERN_CHARS 字符")
                }
                val replacement = strArg(request.arguments, "replacement") ?: ""
                val options = mutableSetOf<RegexOption>()
                if (boolArg(request.arguments, "ignoreCase", false)) options.add(RegexOption.IGNORE_CASE)
                if (boolArg(request.arguments, "dotAll", false)) options.add(RegexOption.DOT_MATCHES_ALL)
                val regex = runCatching { Regex(pattern, options) }.getOrNull()
                    ?: return@addTool err("pattern 不是合法正则：$pattern")
                val lineMode = boolArg(request.arguments, "lineMode", false)
                val limit = (intArg(request.arguments, "limit") ?: 0).coerceIn(0, 1_000_000)
                val protectMode = (strArg(request.arguments, "protectTags") ?: "auto").lowercase()
                if (protectMode !in setOf("auto", "on", "off")) {
                    return@addTool err("protectTags 只能是 auto / on / off")
                }
                val cfg = RegexConfig(regex, replacement, lineMode, limit)
                val ruleText = "正则 ${display(pattern, 80)} → ${display(replacement, 40)}" +
                    "，lineMode=$lineMode，limit=$limit，ignoreCase=${options.contains(RegexOption.IGNORE_CASE)}"
                runTransform(
                    book = book,
                    scope = strArg(request.arguments, "scope") ?: "all",
                    dryRun = boolArg(request.arguments, "dryRun", true),
                    requireComplete = boolArg(request.arguments, "requireComplete", false),
                    protectMode = protectMode,
                    ruleText = ruleText,
                    verifyText = false,
                    expectedHash = strArg(request.arguments, "expectedHash"),
                ) { text, protect ->
                    transformRegex(text, cfg, protect)
                }
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 共用执行骨架

    private data class ChapterJob(
        val chapter: BookChapter,
        val before: String,
        val after: String,
        val inserts: Int,
        val sampleBefore: String,
        val sampleAfter: String,
    )

    private data class Outcome(
        val after: String,
        val inserts: Int,
    )

    /**
     * 收集 → 校验 → 预览／落盘。所有变换工具的唯一执行骨架。
     * 变换结果里绝不回传正文，报告只含统计数字与极短样例。
     */
    private fun runTransform(
        book: Book,
        scope: String,
        dryRun: Boolean,
        requireComplete: Boolean,
        protectMode: String,
        ruleText: String,
        verifyText: Boolean,
        expectedHash: String? = null,
        transform: (String, Boolean) -> Outcome,
    ): CallToolResult {
        val chapters = chapterList(book)
        val indexes = parseScope(scope, chapters)
            ?: return err("scope 只能是 all、0-100 或 1,3,5 这样的序号列表")
        val targets = chapters.filter { it.index in indexes }
        if (targets.isEmpty()) return err("scope=$scope 内没有章节（目录共 ${chapters.size} 章）")

        val skipped = mutableListOf<String>()
        val jobs = mutableListOf<ChapterJob>()
        var totalInserts = 0L
        for (chapter in targets) {
            // 一律用缓存原文形态：净化的显示层处理不在这里，EPUB 也不先跑 repair 再写回
            val text = McpBackup.cachedText(book, chapter) ?: BookHelp.getContent(book, chapter)
            if (text.isNullOrEmpty()) {
                skipped.add("${chapter.index}:不可读")
                continue
            }
            if (text.length > MAX_CHAPTER_CHARS) {
                skipped.add("${chapter.index}:超长($MAX_CHAPTER_CHARS 字上限)")
                continue
            }
            val protect = when (protectMode) {
                "on" -> true
                "off" -> false
                else -> looksLikeHtml(text)
            }
            val outcome = try {
                transform(text, protect)
            } catch (error: Exception) {
                return err("章节 index=${chapter.index} 变换失败，整批拒绝：${error.localizedMessage}")
            }
            if (outcome.after == text) continue
            if (verifyText && !sameExceptWhitespace(text, outcome.after)) {
                return err("安全校验失败：章节 index=${chapter.index} 的变换改动了非空白字符，整批拒绝写入。" +
                    "（sentence/length/normalize 只允许增删空白；要改文字请用 custom 或 legado_regex_transform）")
            }
            val pos = firstDiff(text, outcome.after)
            val from = (pos - 20).coerceAtLeast(0)
            jobs.add(
                ChapterJob(
                    chapter = chapter,
                    before = text,
                    after = outcome.after,
                    inserts = outcome.inserts,
                    sampleBefore = text.substring(from, (from + SAMPLE_CHARS).coerceAtMost(text.length)),
                    sampleAfter = outcome.after.substring(
                        from.coerceAtMost(outcome.after.length),
                        (from + SAMPLE_CHARS).coerceAtMost(outcome.after.length),
                    ),
                )
            )
            totalInserts += outcome.inserts
        }
        if (requireComplete && skipped.isNotEmpty()) {
            return err("requireComplete=true：有 ${skipped.size} 章不可读，整批拒绝。\n已跳过：$skipped")
        }

        // 大书（几千章）不做第二次全书扫描：最长段只对前 100 个变动章抽样即可
        val sampled = jobs.take(100)
        val beforeLongest = sampled.maxOfOrNull { paragraphStat(it.before, 300).longest } ?: 0
        val afterLongest = sampled.maxOfOrNull { paragraphStat(it.after, 300).longest } ?: 0
        val skipText = if (skipped.isEmpty()) {
            "无跳过章节"
        } else {
            val shown = skipped.take(20).joinToString()
            val more = if (skipped.size > 20) " …" else ""
            "⚠️ 跳过 ${skipped.size} 章（未缓存或超长，未改动）：$shown$more"
        }
        val head = "范围：$scope（${targets.size} 章，可读 ${targets.size - skipped.size} 章）\n" +
            "规则：$ruleText\n" +
            "将影响 ${jobs.size} 章，共插入/替换 $totalInserts 处\n" +
            "最长段（抽样前 ${sampled.size} 个变动章）：$beforeLongest 字 → $afterLongest 字\n" +
            "$skipText\n"
        val sb = StringBuilder()
        sb.append(if (dryRun) "【预览，未写入】\n" else "【已写入】\n")
        sb.append(head)
        sb.appendLine()
        sb.appendLine("逐章明细（最多列 $DETAIL_LIMIT 章，其余汇总）：")
        jobs.take(DETAIL_LIMIT).forEach { job ->
            sb.appendLine(
                "  [${job.chapter.index}] ${job.chapter.title}：${job.before.length} → ${job.after.length} 字，" +
                    "变动 ${job.inserts} 处"
            )
        }
        if (jobs.size > DETAIL_LIMIT) {
            sb.appendLine("  …… 其余 ${jobs.size - DETAIL_LIMIT} 章合计变动 " +
                "${jobs.drop(DETAIL_LIMIT).sumOf { it.inserts }} 处")
        }
        if (jobs.isEmpty()) {
            sb.appendLine("没有章节需要变动：规则对当前正文无效，或这本书已经分好段（幂等）。")
        } else {
            sb.appendLine()
            sb.appendLine("改动样例（截 $SAMPLE_CHARS 字，⏎ 表示换行，仅供判断规则是否合适）：")
            jobs.take(3).forEach { job ->
                sb.appendLine("  [${job.chapter.index}] 前：${display(job.sampleBefore, SAMPLE_CHARS)}")
                sb.appendLine("           后：${display(job.sampleAfter, SAMPLE_CHARS)}")
            }
        }
        if (dryRun) {
            sb.appendLine()
            sb.appendLine("expectedHash：${McpWriteGuard.batchHash(book, jobs.map { it.chapter })}")
            sb.appendLine("确认无误后传 dryRun=false 执行；把这串 expectedHash 一并带回可防并发覆盖。" +
                "想换规则直接改参数重新预览。")
            return ok(sb.toString())
        }
        try {
            McpWriteGuard.assertBatchFresh(book, jobs.map { it.chapter }, expectedHash)
        } catch (error: IllegalStateException) {
            return err(error.message ?: "正文在预览后被改动")
        }

        val done = mutableListOf<Int>()
        var failure: String? = null
        for (job in jobs) {
            try {
                // 机械变换另有逐字校验，不套生成式体检；统一闸口负责备份与 step 快照
                McpWriteGuard.commit(book, job.chapter, job.before, job.after)
                done.add(job.chapter.index)
            } catch (error: Exception) {
                failure = "章节 index=${job.chapter.index} 写入失败：${error.localizedMessage}"
                break
            }
        }
        McpChapterTools.notifyExternalWrite()
        if (failure != null) {
            sb.insert(0, "⚠️ 落盘中途失败：只写入 ${done.size}/${jobs.size} 章。\n$failure\n" +
                "已写入章号：$done\n请用 list_changes 核对，或 revert_book 回退已写入部分。\n\n")
            return ok(sb.toString())
        }
        val backupChars = jobs.sumOf { it.before.length.toLong() }
        sb.appendLine()
        sb.appendLine("已写回 ${done.size} 章并通知阅读页刷新。源文件与目录未改动。")
        sb.appendLine("原稿、上一版与本次 step 版本快照已按章备份（约 ${backupChars / 1024} K 字符 ×3 份），" +
            "可用 revert_chapter / revert_book 回退（含 to=step:N，先 legado_snapshots 查版本）。")
        sb.appendLine("提示：若 App 的「净化替换规则」里有处理换行的规则，可能盖过本次分段；" +
            "调 legado_paragraph_stats 复查，必要时检查 legado_rules 的 replace 规则。")
        return ok(sb.toString())
    }

    // ---------------------------------------------------------------- 4. 合并误断行

    /**
     * 重新分段的反操作：PDF / 扫描书 / 某些 EPUB 会把一句话按版心宽度硬切成两行，
     * 阅读器却把每个换行当成一个段落。判据刻意保守——只有上一行去掉首尾空白后
     * 以「汉字 / 字母 / 数字」收尾（也就是句末连标点都没有，明显被截断）才接回，
     * 逗号、句号、右引号结尾一律不动，空行永远是段落分隔。
     * 因此变换只删空白，可以复用 [sameExceptWhitespace] 的逐字校验。
     */
    private fun registerJoinBrokenLines(server: Server) {
        server.addTool(
            name = "legado_join_broken_lines",
            description = "【合并误断行】把 PDF/EPUB 里被硬换行切断的句子接回一行（重新分段的反操作）。" +
                "判据：上一行去掉首尾空白后以汉字/字母/数字结尾（句末没有标点，明显被截断）、" +
                "长度不小于 minPrevLen，下一行不是空行也不是章节标题 → 删掉中间那个换行接回去。" +
                "空行永远保留为段落分隔；逗号/句号/右引号结尾的行不动，避免把正常分段粘成一团。" +
                "只删空白、不改动任何一个非空白字符，变换前后逐字校验，不满足就整批拒绝；" +
                "EPUB 的 XHTML 标签整块保护，幂等。默认 dryRun=true 只回统计与短样例，" +
                "AI 只传规则、正文永不进上下文。写入落章节缓存并备份 .aibak/.aiprev，可 revert_book 回退。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("scope", stringProp("all / 0-100 / 1,3,5；默认 all"))
                    put("dryRun", stringProp("true/false；默认 true 只预览"))
                    put("requireComplete", stringProp("true 时任一章不可读就整批拒绝，默认 false"))
                    put("protectTags", stringProp("auto / on / off；默认 auto，EPUB 标签整块保护"))
                    put("minPrevLen", stringProp("上一行至少多少字才合并，默认 12（避开短标题）"))
                    put("joinWith", stringProp("接回时插入的连接符，默认空串；只许空白字符"))
                    put("expectedHash", stringProp("可选：dryRun 返回的整批指纹；不一致则整批拒绝"))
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
                val scope = strArg(request.arguments, "scope") ?: "all"
                val protectMode = strArg(request.arguments, "protectTags") ?: "auto"
                if (protectMode !in listOf("auto", "on", "off")) {
                    return@addTool err("protectTags 只能是 auto / on / off")
                }
                val minPrevLen = (intArg(request.arguments, "minPrevLen") ?: 12).coerceIn(1, 500)
                val joinWith = (strArg(request.arguments, "joinWith") ?: "")
                    .replace("\\n", "\n").replace("\\t", "\t").replace("\\r", "\r")
                if (joinWith.any { !it.isWhitespace() && it != '　' }) {
                    return@addTool err("joinWith 只许空白字符（默认空串），不许塞进任何文字")
                }
                val cfg = JoinConfig(minPrevLen, joinWith)
                val rule = "join：上行末为汉字/字母/数字且无句末标点 → 接回下一行；" +
                    "minPrevLen=$minPrevLen，joinWith=[${display(joinWith, 12)}]，空行/标题行不合并"
                runTransform(
                    book = book,
                    scope = scope,
                    dryRun = boolArg(request.arguments, "dryRun", true),
                    requireComplete = boolArg(request.arguments, "requireComplete", false),
                    protectMode = protectMode,
                    ruleText = rule,
                    verifyText = true,
                    expectedHash = strArg(request.arguments, "expectedHash"),
                ) { text, protect -> transformJoin(text, cfg, protect) }
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    private data class JoinConfig(
        val minPrevLen: Int,
        val joinWith: String,
    )

    private val TITLE_RE = Regex(
        """^\s*(第[0-9一二三四五六七八九十百千零〇两]+[章节回卷部篇集]|Chapter\s+\d+|卷[0-9一二三四五六七八九十]+|序章|楔子|引子|尾声|番外|后记|附录)"""
    )

    private fun looksLikeChapterTitle(s: String): Boolean =
        s.length <= 40 && TITLE_RE.containsMatchIn(s)

    private fun transformJoin(text: String, cfg: JoinConfig, protect: Boolean): Outcome {
        if (!protect) return joinLines(text, cfg)
        val out = StringBuilder(text.length)
        var joins = 0
        protectSplit(text).forEach { (isTag, chunk) ->
            if (isTag) {
                out.append(chunk)
            } else {
                val part = joinLines(chunk, cfg)
                joins += part.inserts
                out.append(part.after)
            }
        }
        return Outcome(out.toString(), joins)
    }

    private fun joinLines(text: String, cfg: JoinConfig): Outcome {
        val unified = text.replace("\r\n", "\n").replace('\r', '\n')
        val lines = unified.split('\n').map {
            it.trim { c -> c.isWhitespace() || c == '　' }
        }
        val out = StringBuilder(unified.length)
        var joins = 0
        for (i in lines.indices) {
            if (i > 0) {
                val prev = lines[i - 1]
                val cur = lines[i]
                val canJoin = prev.isNotEmpty() && cur.isNotEmpty()
                    && prev.length >= cfg.minPrevLen
                    && prev.last().isLetterOrDigit()
                    && !looksLikeChapterTitle(prev)
                    && !looksLikeChapterTitle(cur)
                if (canJoin) {
                    out.append(cfg.joinWith)
                    joins++
                } else {
                    out.append('\n')
                }
            }
            out.append(lines[i])
        }
        return Outcome(out.toString(), joins)
    }

    // ---------------------------------------------------------------- 变换引擎

    private data class ReflowConfig(
        val mode: String,
        val minLen: Int,
        val maxLen: Int,
        val separators: String,
        val breakStr: String,
        val regex: Regex?,
        val replacement: String,
    )

    private data class RegexConfig(
        val regex: Regex,
        val replacement: String,
        val lineMode: Boolean,
        val limit: Int,
    )

    private data class ParaStat(
        val paras: Long,
        val chars: Long,
        val longest: Int,
        val overLong: Long,
        val longestSample: String,
    )

    private fun paragraphStat(text: String, maxLong: Int): ParaStat {
        var paras = 0L
        var chars = 0L
        var longest = 0
        var overLong = 0L
        var longestSample = ""
        text.lineSequence().forEach { line ->
            val s = line.trim { it.isWhitespace() || it == '　' }
            if (s.isEmpty()) return@forEach
            paras++
            chars += s.length
            if (s.length > longest) {
                longest = s.length
                longestSample = s.take(120)
            }
            if (s.length > maxLong) overLong++
        }
        return ParaStat(paras, chars, longest, overLong, longestSample)
    }

    /** 只允许增删空白：把所有空白剥掉后逐字比对。 */
    private fun sameExceptWhitespace(a: String, b: String): Boolean {
        if (a.length == b.length && a == b) return true
        val sa = StringBuilder(a.length)
        val sb = StringBuilder(b.length)
        for (c in a) if (!c.isWhitespace() && c != '　') sa.append(c)
        for (c in b) if (!c.isWhitespace() && c != '　') sb.append(c)
        return sa.length == sb.length && sa.toString() == sb.toString()
    }

    private fun firstDiff(a: String, b: String): Int {
        val n = minOf(a.length, b.length)
        for (i in 0 until n) if (a[i] != b[i]) return i
        return n
    }

    /** 正文里是否像含 XHTML 标签（TXT 里普通的 `<` 不会误判）。 */
    private fun looksLikeHtml(text: String): Boolean {
        var from = 0
        while (from < text.length) {
            val lt = text.indexOf('<', from)
            if (lt < 0) return false
            val next = if (lt + 1 < text.length) text[lt + 1] else ' '
            if (next.isLetter() || next == '/' || next == '!' || next == '?') {
                val gt = text.indexOf('>', lt)
                if (gt > lt && gt - lt <= 300) return true
            }
            from = lt + 1
        }
        return false
    }

    /** 把正文切成「标签块 / 文本块」，变换只作用于文本块。 */
    private fun protectSplit(text: String): List<Pair<Boolean, String>> {
        val out = mutableListOf<Pair<Boolean, String>>()
        val buf = StringBuilder()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '<') {
                val next = if (i + 1 < text.length) text[i + 1] else ' '
                if (next.isLetter() || next == '/' || next == '!' || next == '?') {
                    val gt = text.indexOf('>', i)
                    if (gt > i && gt - i <= 300) {
                        if (buf.isNotEmpty()) {
                            out.add(false to buf.toString())
                            buf.setLength(0)
                        }
                        out.add(true to text.substring(i, gt + 1))
                        i = gt + 1
                        continue
                    }
                }
            }
            buf.append(c)
            i++
        }
        if (buf.isNotEmpty()) out.add(false to buf.toString())
        return out
    }

    /** 逐字符的分段状态机：跨 XHTML 标签保持字数累计与引号/括号深度。 */
    private class ReflowEngine(private val cfg: ReflowConfig) {
        private val out = StringBuilder()
        private var since = 0
        private var pending = false
        private var depth = 0
        var inserts = 0
            private set

        fun tag(s: String) {
            out.append(s)
        }

        fun text(s: String) {
            for (c in s) consume(c)
        }

        fun result(): String = out.toString()

        private fun consume(c: Char) {
            if (c == '\n' || c == '\r') {
                pending = false
                since = 0
                depth = 0
                out.append(c)
                return
            }
            // 硬上限：一直遇不到句末标点时也不能留下一整屏大段。
            // v17.1 修复：断行不再受引号/括号深度门控。古籍常见「帝曰：“……（数百字）……”」，
            // 一个开引号会让 depth 长期 >0 且跨段累积，导致整章超长段完全不被分段
            // （真机《永乐大典》562 字大段实测：sentence 只插 7 处、最长段纹丝不动）。
            // 断行只插入空白、不改任何一个非空白字符，落在引号内部同样安全；
            // 换行处重置 depth，避免未闭合的开引号污染后续所有段落。
            if (since >= cfg.maxLen && !c.isWhitespace() &&
                !CLOSING.contains(c) && !TRAILING_PUNCT.contains(c)
            ) {
                out.append(cfg.breakStr)
                inserts++
                since = 0
                pending = false
            }
            if (pending && !CLOSING.contains(c) && !TRAILING_PUNCT.contains(c) && !c.isWhitespace()) {
                if (since >= cfg.minLen) {
                    out.append(cfg.breakStr)
                    inserts++
                    since = 0
                }
                pending = false
            }
            out.append(c)
            when {
                OPENING.contains(c) -> { depth++ }
                CLOSING.contains(c) -> { if (depth > 0) depth-- }
                cfg.separators.contains(c) -> { pending = true }
                c.isWhitespace() -> { }
                else -> { since++ }
            }
        }
    }

    private fun normalizeText(text: String, breakStr: String): String {
        val unified = text.replace("\r\n", "\n").replace('\r', '\n')
        val lines = unified.lines().map { it.trim { c -> c.isWhitespace() || c == '　' } }
        val joined = lines.joinToString("\n")
        val collapsed = if (breakStr.length >= 2) {
            joined.replace(Regex("""\n{3,}"""), "\n\n")
        } else {
            joined.replace(Regex("""\n{2,}"""), "\n")
        }
        return collapsed.trim('\n')
    }

    private fun transformReflow(text: String, cfg: ReflowConfig, protect: Boolean): Outcome {
        if (cfg.mode == "normalize") {
            val after = normalizeText(text, cfg.breakStr)
            val delta = after.count { it == '\n' } - text.count { it == '\n' }
            return Outcome(after, kotlin.math.abs(delta))
        }
        if (cfg.mode == "custom") {
            val regex = cfg.regex ?: return Outcome(text, 0)
            val rc = RegexConfig(regex, cfg.replacement, false, 0)
            return transformRegex(text, rc, protect)
        }
        if (!protect) {
            val engine = ReflowEngine(cfg)
            engine.text(text)
            return Outcome(engine.result(), engine.inserts)
        }
        val engine = ReflowEngine(cfg)
        protectSplit(text).forEach { (isTag, chunk) ->
            if (isTag) engine.tag(chunk) else engine.text(chunk)
        }
        return Outcome(engine.result(), engine.inserts)
    }

    private fun transformRegex(text: String, cfg: RegexConfig, protect: Boolean): Outcome {
        // limit 是「每章」上限，计数必须跨标签片段共享，不能每段各数各的
        val counter = Counter()
        if (!protect) return replaceRange(text, cfg, counter)
        val out = StringBuilder(text.length)
        protectSplit(text).forEach { (isTag, chunk) ->
            if (isTag) {
                out.append(chunk)
            } else {
                val r = replaceRange(chunk, cfg, counter)
                out.append(r.after)
            }
        }
        return Outcome(out.toString(), counter.value)
    }

    private class Counter(var value: Int = 0)

    private fun replaceRange(text: String, cfg: RegexConfig, counter: Counter): Outcome {
        val body: (String) -> String = { part ->
            cfg.regex.replace(part) { match ->
                if (cfg.limit > 0 && counter.value >= cfg.limit) {
                    match.value
                } else {
                    counter.value++
                    expandReplacement(match, cfg.replacement)
                }
            }
        }
        val after = if (cfg.lineMode) {
            text.lines().joinToString("\n") { body(it) }
        } else {
            body(text)
        }
        return Outcome(after, counter.value)
    }

    /** 手工展开 $1 / 命名捕获组 / $$，并把字面 \n \t \r 转成真字符。 */
    private fun expandReplacement(match: MatchResult, template: String): String {
        val t = template
            .replace("\\n", "\n")
            .replace("\\t", "\t")
            .replace("\\r", "\r")
        val out = StringBuilder()
        var i = 0
        while (i < t.length) {
            val c = t[i]
            if (c == '$' && i + 1 < t.length) {
                val n = t[i + 1]
                if (n == '$') {
                    out.append('$')
                    i += 2
                    continue
                }
                if (n == '{') {
                    val end = t.indexOf('}', i + 2)
                    if (end > i + 2) {
                        val name = t.substring(i + 2, end)
                        val value = if (name.all { it.isDigit() }) {
                            match.groupValues.getOrElse(name.toIntOrNull() ?: 0) { "" }
                        } else {
                            runCatching { match.groups[name]?.value }.getOrNull().orEmpty()
                        }
                        out.append(value)
                        i = end + 1
                        continue
                    }
                }
                if (n.isDigit()) {
                    var j = i + 1
                    while (j < t.length && t[j].isDigit()) j++
                    val idx = t.substring(i + 1, j).toIntOrNull() ?: 0
                    out.append(match.groupValues.getOrElse(idx) { "" })
                    i = j
                    continue
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    // ---------------------------------------------------------------- 基础辅助

    private fun chapterList(book: Book): List<BookChapter> {
        var list = appDb.bookChapterDao.getChapterList(book.bookUrl)
        if (list.isEmpty() && book.origin == BookType.localTag) {
            val parsed = LocalBook.getChapterList(book)
            appDb.bookChapterDao.insert(*parsed.toTypedArray())
            book.totalChapterNum = parsed.size
            appDb.bookDao.update(book)
            list = parsed
        }
        return list
    }

    private fun parseScope(scope: String, chapters: List<BookChapter>): Set<Int>? {
        if (scope.equals("all", ignoreCase = true)) return chapters.map { it.index }.toSet()
        val range = Regex("""(\d+)-(\d+)""").matchEntire(scope.trim())
        if (range != null) {
            val a = range.groupValues[1].toIntOrNull() ?: return null
            val b = range.groupValues[2].toIntOrNull() ?: return null
            if (a > b) return null
            return (a..b).toSet()
        }
        val parts = runCatching { scope.split(',').map { it.trim().toInt() }.toSet() }.getOrNull()
            ?: return null
        return parts.ifEmpty { null }
    }

    private fun display(s: String, max: Int): String {
        val flat = s.replace("\n", "⏎").replace("\r", "").replace("\t", " ")
        return if (flat.length <= max) flat else flat.take(max) + "…"
    }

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
        val text = (arguments?.get(key) as? JsonPrimitive)?.content ?: return null
        return if (text.isBlank()) null else text
    }

    private fun intArg(arguments: JsonObject?, key: String): Int? =
        (arguments?.get(key) as? JsonPrimitive)?.content?.trim()?.toIntOrNull()

    private fun boolArg(arguments: JsonObject?, key: String, default: Boolean): Boolean {
        val raw = (arguments?.get(key) as? JsonPrimitive)?.content?.trim() ?: return default
        return when {
            raw.equals("false", ignoreCase = true) || raw == "0" -> false
            raw.equals("true", ignoreCase = true) || raw == "1" -> true
            else -> default
        }
    }
}
