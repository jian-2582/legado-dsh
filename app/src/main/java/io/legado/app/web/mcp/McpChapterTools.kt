package io.legado.app.web.mcp

import io.legado.app.constant.BookType
import io.legado.app.constant.EventBus
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.TocLock
import io.legado.app.model.ReadBook
import io.legado.app.model.localBook.LocalBook
import io.legado.app.utils.postEvent
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * 章节正文的读写工具。
 *
 * 与 [McpToolServer] 里的书源类工具不同，这里动的是读者的书：
 * 读进来（给 AI 当上下文），改回去（把 AI 写的内容落回原处）。
 *
 * 写回的设计原则（所有格式统一）：
 * - 一律写「章节缓存」，不碰源文件：TXT/EPUB/MOBI/PDF/UMD 本地书与网络书同路。
 *   BookHelp.getContent 优先读章节缓存，因此阅读页立刻能看到改写；
 *   不重切目录、章序不变，也不会把 EPUB 这类 ZIP 二进制按字节偏移改坏。
 * - 落盘统一走 [McpWriteGuard.commit]：先校验 expectedHash（防预览后被别处改动而
 *   静默覆盖），AI 生成式整章新稿再做写入前体检（漏字/截断/串章/复读/吞标签），
 *   然后经 [McpBackup.beforeWrite] 备份、写缓存、追加 `.step_NNNN.aibak` 版本快照。
 *   `.aibak` 存首次原稿（只写一次）、`.aiprev` 存上一步、step 栈可回中间任意一版。
 *   备份放在与 book_cache 平级的 ai_backup 目录，清除缓存删不到。
 * - 写入走 [BookHelp.saveText]，与阅读器里编辑器保存走同一条路。
 *   注意：这个重载只落盘、不发事件；要阅读页立刻看到新正文，必须另发
 *   [EventBus.EXTERNAL_CONTENT_WRITTEN]（不是 SAVE_CONTENT，也不能用
 *   [EventBus.REFRESH_BOOK_CONTENT]：后者会先删缓存再重新取原文，
 *   把刚写回的改写覆盖掉）。
 * - 清缓存会清掉改写正文（因为改写就存在缓存里），但**不是永久丢稿**：v17 起
 *   .aibak/.aiprev 备份迁到 ai_backup 目录不会被删，v17.2 起还有 step 版本栈；
 *   legado_cache clear 会自动导出「原稿 + 改写稿」快照，最终稿可用
 *   revert_book to=previous 写回；要长期保存/换机才需要 materialize_book 导出固化。
 * - [ReadBook] 全局单例保存着读者「此刻在读什么」，由 get_reading_context 暴露给 AI，
 *   让 AI 不必追问书名与章号
 */
internal object McpChapterTools {

    /** 备份文件后缀。与 BookHelp 里的 `.reversed` 标记同一思路：改过，但能回退。 */
    internal const val BACKUP_SUFFIX = ".aibak"

    private val writeToolAnnotations = ToolAnnotations(
        readOnlyHint = false,
        destructiveHint = true,
        idempotentHint = false,
        openWorldHint = false,
    )

    private val readToolAnnotations = ToolAnnotations(
        readOnlyHint = true,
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

    private fun intProp(description: String) = buildJsonObject {
        put("type", "integer")
        put("description", description)
    }

    /**
     * 取字符串参数。
     *
     * 注意：JSON 里的字符串是带引号的，直接 toString() 会得到
     * `"/path/to/book.txt"`（含引号），拿去查库必然找不到。
     * 这里按 JSON 原始值取，若为字符串则去掉外围引号。
     */
    private fun strArg(arguments: kotlinx.serialization.json.JsonObject?, key: String): String? {
        val element = arguments?.get(key) ?: return null
        val primitive = element as? kotlinx.serialization.json.JsonPrimitive ?: return null
        val text = primitive.content
        return text.ifBlank { null }
    }

    /** 取整数参数。 */
    private fun intArg(arguments: kotlinx.serialization.json.JsonObject?, key: String): Int? {
        val element = arguments?.get(key) ?: return null
        val primitive = element as? kotlinx.serialization.json.JsonPrimitive ?: return null
        return primitive.content.trim().toIntOrNull()
    }

    /** 兼容 JSON 布尔 / 数字 / 字符串三种写法，避免 dryRun 传 true 被当成字符串误判。 */
    private fun boolArg(arguments: kotlinx.serialization.json.JsonObject?, key: String, default: Boolean): Boolean {
        val raw = (arguments?.get(key) as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()
            ?: return default
        return when {
            raw.equals("false", ignoreCase = true) || raw == "0" -> false
            raw.equals("true", ignoreCase = true) || raw == "1" -> true
            else -> default
        }
    }

    /** 注册全部章节工具。 */
    fun register(server: Server) {
        registerGetReadingContext(server)
        registerGetBookshelf(server)
        registerGetChapterList(server)
        registerGetBookContent(server)
        registerUpdateChapter(server)
        registerPatchChapter(server)
        registerRevertChapter(server)
        registerBatchReplace(server)
    }

    // ---------------------------------------------------------------- 读

    /**
     * 「上下文桥」：把读者此刻正在看的东西交给 AI。
     *
     * 有了它，读者说「这一章」「这本书」「刚才那段」时，AI 自己就知道指的是什么，
     * 不必追问书名、章号，也不必让用户先去书架里翻。这是「一个 App」而非「两个 App
     * 靠端口对接」的关键：阅读器与 AI 共享同一份当下状态。
     */
    private fun registerGetReadingContext(server: Server) {
        server.addTool(
            name = "get_reading_context",
            description = "读取读者此刻正在阅读的内容：当前打开的书、章节序号与标题、章内位置，以及当前章正文。" +
                "凡是涉及当前阅读内容的问题（如「这一章讲的什么」「概括一下」「续写」「改写」「刚才那段」），" +
                "必须先调用本工具取到真实正文，再据实回答；严禁凭常识或猜测编造情节、书名、章名。" +
                "不要让用户重复书名或章号。若读者不在阅读页则返回提示。" +
                "拿到 bookUrl 与 index 后即可配合 get_book_content / update_chapter 读写。" +
                "严禁绕过本 MCP 用 shell 或文件路径直接读写书籍文件：章节按字节偏移定位，" +
                "直接改文件会造成目录错位、破坏回退备份。",
            inputSchema = ToolSchema(
                properties = buildJsonObject { },
                required = emptyList(),
            ),
            toolAnnotations = readToolAnnotations,
        ) { _ ->
            try {
                val reader = McpReaderContext.current()
                    ?: return@addTool err("读者此刻不在阅读页（没有打开的书）。可改用 get_bookshelf 看书架。")
                val book = reader.book
                val index = reader.chapterIndex
                val chapter = appDb.bookChapterDao.getChapter(book.bookUrl, index)
                val content = reader.content ?: chapter?.let { BookHelp.getContent(book, it) }
                ok(
                    buildString {
                        appendLine("读者正在阅读：")
                        appendLine("书名：${book.name}")
                        appendLine("作者：${book.author}")
                        appendLine("bookUrl：${book.bookUrl}")
                        appendLine("来源：${book.origin}")
                        appendLine("当前章节序号 index：$index")
                        appendLine("当前章节标题：${reader.chapterTitle}")
                        appendLine("章内阅读位置：${reader.position}")
                        appendLine("阅读端：${if (reader.isWeb) "网页" else "手机"}")
                        appendLine("在书架中：${appDb.bookDao.getBook(book.bookUrl) != null}")
                        appendLine("正文可用：${content != null}")
                        appendLine("---- 当前章正文 ----")
                        append(
                            content?.let { McpFormat.truncate(it) }
                                ?: "（正文尚未缓存，请先在应用内打开这一章，或改用 get_book_content 读取）"
                        )
                    }
                )
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    private fun registerGetBookshelf(server: Server) {
        server.addTool(
            name = "get_bookshelf",
            description = "读取书架。返回每本书的名称、作者、bookUrl、来源与阅读进度。" +
                "本地书的 origin 是 loc_book。",
            inputSchema = ToolSchema(
                properties = buildJsonObject { },
                required = emptyList(),
            ),
            toolAnnotations = readToolAnnotations,
        ) { _ ->
            try {
                val books = appDb.bookDao.all
                if (books.isEmpty()) return@addTool err("书架还是空的")
                val list = books.map { book ->
                    mapOf(
                        "bookUrl" to book.bookUrl,
                        "name" to book.name,
                        "author" to book.author,
                        "origin" to book.origin,
                        "kind" to if (book.origin == BookType.localTag) "本地书" else "网络书",
                        "durChapterIndex" to book.durChapterIndex,
                        "durChapterTitle" to book.durChapterTitle,
                        "durChapterPos" to book.durChapterPos,
                        "chapterCount" to appDb.bookChapterDao.getChapterCount(book.bookUrl),
                    )
                }
                ok("共 ${list.size} 本\n${McpFormat.truncate(McpFormat.toPrettyJson(list))}")
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    private fun registerGetChapterList(server: Server) {
        server.addTool(
            name = "get_chapter_list",
            description = "读取一本书的章节目录。返回每章的 index 与标题。" +
                "本地书的章节边界依赖文件偏移，请勿凭标题猜测顺序，以 index 为准。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl，从 get_bookshelf 取得"))
                },
                required = listOf("bookUrl"),
            ),
            toolAnnotations = readToolAnnotations,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                // 本地书的目录是懒加载的：数据库为空时须主动解析并落库，
                // 否则重切目录后会读到 0 章。
                if (book.origin == BookType.localTag &&
                    appDb.bookChapterDao.getChapterCount(bookUrl) == 0
                ) {
                    val parsed = LocalBook.getChapterList(book)
                    appDb.bookChapterDao.insert(*parsed.toTypedArray())
                    book.totalChapterNum = parsed.size
                    appDb.bookDao.update(book)
                }
                val chapters = appDb.bookChapterDao.getChapterList(bookUrl)
                val list = chapters.map {
                    mapOf(
                        "index" to it.index,
                        "title" to it.title,
                        "url" to it.url,
                    )
                }
                ok("《${book.name}》共 ${list.size} 章\n" +
                    McpFormat.truncate(McpFormat.toPrettyJson(list)))
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    private fun registerGetBookContent(server: Server) {
        server.addTool(
            name = "get_book_content",
            description = "读取某一章的正文：返回章节缓存里的正文原文（含 AI 改写），" +
                "**不过「净化替换规则」**——净化只在阅读页渲染和 legado_api 的 /getBookContent 里生效。" +
                "返回里附 expectedHash（缓存原文指纹），写回时带上它可防止预览后正文被别处改动而静默覆盖。" +
                "本地书未缓存时按字节偏移从源文件取；patch_chapter 的锚点请取这里的正文，不要取标题头/字数/---- 分隔线，" +
                "也不要拿 /getBookContent 净化后的文本当锚点。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("index", intProp("章节序号，从 0 开始"))
                },
                required = listOf("bookUrl", "index"),
            ),
            toolAnnotations = readToolAnnotations,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val index = intArg(request.arguments, "index")
                    ?: return@addTool err("参数 index 不能为空")
                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                val chapter = appDb.bookChapterDao.getChapter(bookUrl, index)
                    ?: return@addTool err("未找到章节 index=$index")
                val webContent = McpReaderContext.current()
                    ?.takeIf { it.isWeb && it.book.bookUrl == bookUrl && it.chapterIndex == index }
                    ?.content
                val content = webContent ?: BookHelp.getContent(book, chapter)
                    ?: return@addTool err("该章正文尚未缓存，请先在网页或应用内打开这一章")
                ok(
                    buildString {
                        appendLine("《${book.name}》 ${chapter.title}")
                        appendLine("字数：${content.length}")
                        appendLine("expectedHash：${McpWriteGuard.currentHash(book, chapter) ?: "读不到缓存"}")
                        appendLine("----")
                        append(content)
                    }
                )
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 写

    private fun registerUpdateChapter(server: Server) {
        server.addTool(
            name = "update_chapter",
            description = "把【整章新正文】写回指定章节。所有格式（TXT/EPUB/MOBI/PDF/UMD 本地书与网络书）" +
                "统一写入章节缓存，源文件不动、目录与章节序号不变；原稿按章备份为 .aibak，" +
                "可用 revert_chapter 逐章回退。写回后会通知阅读页重载当前章，不必退出重进。" +
                "⚠️ 只加标记、改某段或改某句时请改用 patch_chapter（只传片段即可）；" +
                "本工具要求整章正文，逐字生成又慢又容易漏字、改词、截断。" +
                "【写入前体检】新稿会与缓存原文比对：字数骤降、末尾截断、相似度异常（串章）、" +
                "重复长行（复读）、XHTML 标签被吞，命中即整批拒绝、一个字节都不写；" +
                "确属大幅删改/翻译请显式传 force=true 强制放行。" +
                "expectedHash 传 get_book_content 返回的指纹，可防止预览后本章被别处改动而静默覆盖。" +
                "每次写入另存一份 step 版本快照，可用 revert_chapter to=step:N 回中间任意一版。" +
                "注意：清除该书缓存会清掉改写正文，但 .aiprev 留有最终稿可用 revert_book to=previous 写回；本工具不会改写源文件本身。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("index", intProp("章节序号，从 0 开始"))
                    put("content", stringProp("新的正文内容"))
                    put("expectedHash", stringProp("可选：get_book_content / dryRun 返回的缓存原文指纹；不一致则拒绝写入"))
                    put("force", stringProp("true 时强制放行写入前体检的硬伤拦截；默认 false"))
                    put(
                        "allowLocal",
                        stringProp("已废弃：为兼容旧调用保留，不再需要传；所有格式统一写章节缓存。")
                    )
                },
                required = listOf("bookUrl", "index", "content"),
            ),
            toolAnnotations = writeToolAnnotations,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val index = intArg(request.arguments, "index")
                    ?: return@addTool err("参数 index 不能为空")
                val content = strArg(request.arguments, "content")
                    ?: return@addTool err("参数 content 不能为空")
                if (content.isEmpty()) return@addTool err("参数 content 不能为空")

                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                val chapter = appDb.bookChapterDao.getChapter(bookUrl, index)
                    ?: return@addTool err("未找到章节 index=$index")
                // 所有格式统一：只写章节缓存，不碰源文件、不重切目录
                rewriteCachedChapter(
                    book, chapter, content,
                    expectedHash = strArg(request.arguments, "expectedHash"),
                    force = boolArg(request.arguments, "force", false),
                    verifyGenerated = true,
                )
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    /**
     * 局部补丁：AI 只传「哪段换成哪段」，原文由 App 自己读、自己拼。
     *
     * 解决的问题：update_chapter 是全量替换，哪怕只在章首加一行标记，
     * AI 也必须把整章几千字逐 token 复述一遍 —— 慢、烧 token，
     * 而且长文本复述会漏段、改词、被输出上限截断。
     *
     * 安全性：所有补丁先在内存里依次应用，任一步失败（锚点未命中 / 不唯一 /
     * 参数缺失）就整批拒绝，绝不落盘；只有全部成功才一次性写缓存。
     */
    private fun registerPatchChapter(server: Server) {
        server.addTool(
            name = "patch_chapter",
            description = "【局部改动首选】只传改动片段，不传整章正文。" +
                "加章首标记、改某段、改某句、删某句都用它：App 自己读原文、拼接、备份、写回，" +
                "原文不经过模型，省时间省 token 且不会漏字改词。" +
                "patches 是 JSON 数组，按顺序执行，支持三种操作：" +
                "{\"op\":\"replace\",\"from\":\"原文片段\",\"to\":\"新片段\"}（to 省略或空串即删除；" +
                "from 必须唯一命中，若命中多处请把它加长，或传 occurrence=1/2/... 指定第几处）；" +
                "{\"op\":\"prepend\",\"text\":\"...\"}（章首插入）；" +
                "{\"op\":\"append\",\"text\":\"...\"}（章末追加）。" +
                "锚点必须取章节缓存正文原文：用 get_book_content 取（它返回缓存原文，不过净化规则），" +
                "不要用标题头、字数、expectedHash、---- 分隔线，也别拿 legado_api /getBookContent " +
                "净化后的文本当锚点。任一补丁失败则整批不写入。传 dryRun=true 只预览不落盘，" +
                "预览会返回 expectedHash；执行时把它带回来，可防止这期间正文被别处改动而静默覆盖。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("index", intProp("章节序号，从 0 开始"))
                    put(
                        "patches",
                        stringProp(
                            "JSON 数组字符串，形如 " +
                                "[{\"op\":\"replace\",\"from\":\"旧句\",\"to\":\"新句\"}] 或 " +
                                "[{\"op\":\"prepend\",\"text\":\"【AI 标记】\"}]"
                        )
                    )
                    put("dryRun", stringProp("true/false；默认 false 直接写入。传 true 只预览。"))
                    put("expectedHash", stringProp("可选：dryRun / get_book_content 返回的缓存原文指纹；不一致则拒绝写入"))
                },
                required = listOf("bookUrl", "index", "patches"),
            ),
            toolAnnotations = writeToolAnnotations,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val index = intArg(request.arguments, "index")
                    ?: return@addTool err("参数 index 不能为空")
                val patchesRaw = strArg(request.arguments, "patches")
                    ?: return@addTool err("参数 patches 不能为空")
                val dryRun = boolArg(request.arguments, "dryRun", false)
                val expectedHash = strArg(request.arguments, "expectedHash")

                val patchList = try {
                    Json.parseToJsonElement(patchesRaw).jsonArray.map { it.jsonObject }
                } catch (error: Exception) {
                    return@addTool err("patches 必须是 JSON 数组：${error.localizedMessage}")
                }
                if (patchList.isEmpty()) {
                    return@addTool err("patches 不能是空数组")
                }

                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                val chapter = appDb.bookChapterDao.getChapter(bookUrl, index)
                    ?: return@addTool err("未找到章节 index=$index")
                // 锚点、备份、写入一律用缓存原文形态；BookHelp.getContent 只在没缓存时回落，
                // 避免把阅读页/legado_api 的净化后形态误当原文写进缓存。
                val original = McpBackup.cachedText(book, chapter)
                    ?: BookHelp.getContent(book, chapter)
                    ?: return@addTool err("该章正文尚未缓存，请先在应用内打开这一章")

                val (patched, report) = try {
                    applyPatches(original, patchList)
                } catch (error: IllegalArgumentException) {
                    return@addTool err("补丁未应用，整批未写入：\n${error.message}")
                }
                if (patched == original) {
                    return@addTool err("补丁没有产生任何改动，已拒绝写入（检查 to 是否与 from 相同）")
                }
                if (dryRun) {
                    return@addTool ok(
                        "【预览，未写入】原 ${original.length} 字 → 将变为 ${patched.length} 字\n" +
                            "expectedHash：${McpWriteGuard.currentHash(book, chapter) ?: "读不到缓存"}\n" +
                            report + "\n确认无误后去掉 dryRun 或传 dryRun=false 执行；" +
                            "把这串 expectedHash 一并带回可防并发覆盖。"
                    )
                }
                rewriteCachedChapter(
                    book, chapter, patched,
                    extraReport = report,
                    expectedHash = expectedHash,
                    verifyGenerated = false, // 补丁是 App 自己拼的，不是 AI 生成整章
                )
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    /**
     * 在内存里依次应用补丁；任一步不满足就抛异常，保证「整批成功才落盘」。
     *
     * @return 新正文 与 可读的改动明细
     */
    internal fun applyPatches(
        original: String,
        patches: List<JsonObject>,
    ): Pair<String, String> {
        var text = original
        val report = StringBuilder()
        patches.forEachIndexed { i, obj ->
            val step = i + 1
            val op = obj["op"]?.jsonPrimitive?.content ?: "replace"
            when (op) {
                "prepend", "append" -> {
                    val snippet = obj["text"]?.jsonPrimitive?.content
                        ?: throw IllegalArgumentException("第 $step 项缺少 text")
                    if (snippet.isEmpty()) {
                        throw IllegalArgumentException("第 $step 项 text 不能为空")
                    }
                    text = if (op == "prepend") snippet + text else text + snippet
                    report.appendLine("  [$step] $op：插入 ${snippet.length} 字")
                }
                "replace" -> {
                    val from = obj["from"]?.jsonPrimitive?.content
                        ?: throw IllegalArgumentException("第 $step 项缺少 from")
                    if (from.isEmpty()) {
                        throw IllegalArgumentException(
                            "第 $step 项 from 不能为空（要整章重写请用 update_chapter）"
                        )
                    }
                    val to = obj["to"]?.jsonPrimitive?.content ?: ""
                    val occurrence = obj["occurrence"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
                    val positions = mutableListOf<Int>()
                    var at = text.indexOf(from)
                    while (at >= 0) {
                        positions.add(at)
                        at = text.indexOf(from, at + from.length)
                    }
                    if (positions.isEmpty()) {
                        throw IllegalArgumentException(
                            "第 $step 项锚点未命中：「${from.take(30).replace('\n', ' ')}」。\n" +
                                "锚点必须取正文原文（不要用 get_book_content 的标题头/字数/----），" +
                                "换行与空格要一致；可先用 get_book_content 核对原文。"
                        )
                    }
                    if (positions.size > 1 && occurrence == 0) {
                        val contexts = positions.take(6).mapIndexed { n, pos ->
                            val a = (pos - 20).coerceAtLeast(0)
                            val b = (pos + from.length + 20).coerceAtMost(text.length)
                            "    第${n + 1}处：…" + text.substring(a, b).replace('\n', ' ') + "…"
                        }
                        throw IllegalArgumentException(
                            "第 $step 项锚点命中 ${positions.size} 处，拒绝猜测目标。\n" +
                                "请把 from 加长到唯一，或传 occurrence=1..${positions.size} 指定第几处。\n" +
                                contexts.joinToString("\n")
                        )
                    }
                    val ordinal = if (occurrence > 0) occurrence else 1
                    if (ordinal > positions.size) {
                        throw IllegalArgumentException(
                            "第 $step 项 occurrence=$ordinal 越界，共命中 ${positions.size} 处"
                        )
                    }
                    val pos = positions[ordinal - 1]
                    text = text.substring(0, pos) + to + text.substring(pos + from.length)
                    report.appendLine(
                        "  [$step] replace：命中 ${positions.size} 处，改第 $ordinal 处；" +
                            "${from.length} → ${to.length} 字"
                    )
                    report.appendLine("      旧：${from.take(60).replace('\n', ' ')}")
                    report.appendLine("      新：${to.take(60).replace('\n', ' ')}")
                }
                else -> throw IllegalArgumentException(
                    "第 $step 项 op 只能是 replace / prepend / append，收到：$op"
                )
            }
        }
        report.appendLine("字数：${original.length} → ${text.length}")
        return text to report.toString()
    }

    private fun registerRevertChapter(server: Server) {
        server.addTool(
            name = "revert_chapter",
            description = "把某章回退：to=original（默认）回到首次改写前的原稿；" +
                "to=previous 只撤销上一步写入（.aiprev）；to=step:N 回到第 N 次写入后的版本" +
                "（v17.2 起每次写入都留一份 step 快照，连改多次也能取回中间任意一版）。" +
                "先用 legado_snapshots 查有哪些 step。所有格式统一按章回退，不改源文件、不重切目录；" +
                "回退本身也会记一版，可再撤销。可用 list_changes 先查哪些章被改过，整本回退用 revert_book。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("index", intProp("章节序号，从 0 开始"))
                    put("to", stringProp("original（默认）/ previous / step:N（如 step:3）"))
                },
                required = listOf("bookUrl", "index"),
            ),
            toolAnnotations = writeToolAnnotations,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val index = intArg(request.arguments, "index")
                    ?: return@addTool err("参数 index 不能为空")
                val to = strArg(request.arguments, "to") ?: "original"
                val stepMatch = Regex("""step:(\d+)""").matchEntire(to)
                if (to != "original" && to != "previous" && stepMatch == null) {
                    return@addTool err("to 只能是 original / previous / step:N，收到：$to")
                }
                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                val chapter = appDb.bookChapterDao.getChapter(bookUrl, index)
                    ?: return@addTool err("未找到章节 index=$index")
                // 先读目标稿，再把当前正文存成上一版 —— 这样「撤销」本身也能被撤销。
                val target: String
                if (stepMatch != null) {
                    val n = stepMatch.groupValues[1].toIntOrNull()
                        ?: return@addTool err("step:N 的 N 必须是正整数，收到：$to")
                    target = McpBackup.readStep(book, chapter, n)
                        ?: return@addTool err(
                            "本章没有 step:$n 版本快照；先用 legado_snapshots 查可用版本"
                        )
                } else {
                    val suffix = if (to == "previous") McpBackup.PREVIOUS_SUFFIX else McpBackup.ORIGINAL_SUFFIX
                    target = McpBackup.readBackup(book, chapter, suffix)
                        ?: return@addTool err(
                            if (to == "previous") "本章没有「上一版」快照（.aiprev）"
                            else "本章没有原稿备份（.aibak）"
                        )
                }
                val current = McpBackup.cachedText(book, chapter)
                    ?: runCatching { BookHelp.getContent(book, chapter) }.getOrNull()
                val result = McpWriteGuard.commit(book, chapter, current, target)
                notifyExternalWrite()
                ok(
                    "已回退：${chapter.title}（${target.length} 字，to=$to）\n" +
                        "（只改章节缓存，源文件与目录未动；再调一次 to=previous 可撤销本次回退）\n" +
                        "本次回退已记为 step:${result.step}；当前 expectedHash：${result.newHash}"
                )
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- 辅助

    /**
     * 通知阅读页外部写回。除发事件外还置脏标志：阅读页被 AI 界面盖住时处于 CREATED，
     * 事件会被 lifecycle 判断丢掉，onResume 时靠标志补刷一次。
     *
     * 所有格式的改写都已落进章节缓存。绝不能发 REFRESH_BOOK_CONTENT：
     * 阅读页收到后走 refreshContentDur → delContent 删缓存 + invalidateChapters
     * → loadContent 重新取原文，改写内容当场被覆盖。
     */
    internal fun notifyExternalWrite(
        refreshToc: Boolean = false,
        tocBookUrl: String? = null,
    ) {
        BookHelp.externalContentDirty = true
        if (refreshToc) {
            BookHelp.externalTocDirty = true
            // 必须先上锁再发事件：REFRESH_BOOK_TOC 会让阅读页/详情页联网重拉目录，
            // 网络书那一步 delByBook + insert 会把刚插好的章节当场冲掉（v20 及以前
            // 的真实 bug：正文改得动，目录永远回到书源那份）。上锁后各处刷新
            // 自动降级为「从数据库重载」，不再联网覆盖。
            tocBookUrl?.let { TocLock.lock(it) }
            postEvent(EventBus.REFRESH_BOOK_TOC, true)
        }
        postEvent(EventBus.EXTERNAL_CONTENT_WRITTEN, true)
    }

    /**
     * 按章写正文缓存：所有格式统一的唯一写入口。
     *
     * TXT/EPUB/MOBI/PDF/UMD 本地书与网络书都走这里。Legado 的
     * BookHelp.getContent 优先读章节缓存（EPUB 的 repairCachedContent 也明确
     * 「用户编辑过的文本优先」），所以改写立刻生效；源文件分毫不动，
     * 目录与章节序号不变，也不会把 EPUB 这类 ZIP 二进制按字节偏移改坏。
     *
     * 原稿备份只写一次，绝不覆盖首次原稿，revert_chapter 可逐章回退。
     * 读不到原稿（多为未缓存的网络书章节）时直接拒绝写入：无备份即不可逆。
     */
    private fun rewriteCachedChapter(
        book: Book,
        chapter: BookChapter,
        content: String,
        extraReport: String = "",
        expectedHash: String? = null,
        force: Boolean = false,
        verifyGenerated: Boolean = false,
    ): CallToolResult {
        val original = McpBackup.cachedText(book, chapter) ?: BookHelp.getContent(book, chapter)
            ?: return err(
                "该章读不到原稿（多半是未缓存的网络书章节），无法备份也就无法回退，已拒绝写入。" +
                    "请先用 legado_cache download 缓存，或在应用内打开这一章。"
            )
        // 统一闸口：expectedHash → 生成式体检 → 备份 → 落盘 → step 版本快照
        val result = try {
            McpWriteGuard.commit(
                book, chapter, original, content,
                McpWriteGuard.WriteOptions(
                    expectedHash = expectedHash,
                    verifyGenerated = verifyGenerated,
                    force = force,
                ),
            )
        } catch (error: IllegalArgumentException) {
            return err(error.message ?: "写入前校验未通过")
        } catch (error: IllegalStateException) {
            return err(error.message ?: "正文在预览后被改动")
        }
        notifyExternalWrite()
        return ok(
            buildString {
                appendLine("已写回：${chapter.title}")
                appendLine("写入方式：章节缓存（源文件与目录未改动）")
                appendLine("新字数：${content.length}")
                appendLine("原字数：${original.length}")
                appendLine("版本快照：step:${result.step}；当前 expectedHash：${result.newHash}")
                appendLine("原稿已备份：${McpBackup.fileFor(book, chapter, McpBackup.ORIGINAL_SUFFIX).name}")
                appendLine("可用 revert_chapter 逐章回退（to=previous 撤销上一步 / to=step:N 回中间某版）")
                result.warnings.filter { it.isNotEmpty() }.forEach { appendLine("体检：$it") }
                if (extraReport.isNotEmpty()) {
                    appendLine("---- 补丁明细 ----")
                    append(extraReport)
                }
            }
        )
    }

    /**
     * 全书批量字面替换（所有格式统一）。
     *
     * 逐章读正文（有缓存读缓存、无缓存回落到源文件/EPUB 内部资源）、逐章替换、
     * 逐章写回缓存；不碰源文件、不重切目录，章序永远不变。按章备份 .aibak，可逐章 revert。
     * 默认 dryRun=true，必须显式传 dryRun=false 才落盘 —— 给模型和读者一道刹车。
     */
    private fun registerBatchReplace(server: Server) {
        server.addTool(
            name = "legado_batch_replace",
            description = "对整本书做一次批量字面替换（如全书人物名改名），一次调用完成，" +
                "支持 TXT/EPUB/MOBI/PDF/UMD 本地书与网络书；逐章写正文缓存，源文件不动、目录不变。" +
                "默认 dryRun=true 只预览命中数与字数变化，确认无误后必须显式传 dryRun=false 才真正写入。" +
                "可读章节的原稿按章备份为 .aibak，可用 revert_chapter 逐章回退；" +
                "正文不可读（多为未缓存的网络书章节）会跳过、不写入；写完通知阅读页刷新。" +
                "落盘为逐章写文件，中途失败会如实报出已写章号。" +
                "scope 可填 all（默认）或章节序号范围如 0-100（含两端）。" +
                "注意：清除该书缓存会清掉改写正文，但 .aiprev 留有最终稿可用 revert_book to=previous 写回。" +
                "dryRun 会返回整批 expectedHash，执行时带回可防预览后正文被别处改动；每次写入留 step 版本快照。" +
                "严禁绕过本工具用 shell 直接改书籍文件。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("bookUrl", stringProp("书籍的 bookUrl"))
                    put("replacements", stringProp("""JSON 数组，如 [{"from":"旧名","to":"新名"}]"""))
                    put("scope", stringProp("all 或章节序号范围如 0-100；默认 all"))
                    put("dryRun", stringProp("true/false；默认 true，只预览不写入"))
                    put("expectedHash", stringProp("可选：dryRun 返回的整批指纹；不一致则整批拒绝"))
                },
                required = listOf("bookUrl", "replacements"),
            ),
            toolAnnotations = writeToolAnnotations,
        ) { request ->
            try {
                val bookUrl = strArg(request.arguments, "bookUrl")
                    ?: return@addTool err("参数 bookUrl 不能为空")
                val repsRaw = strArg(request.arguments, "replacements")
                    ?: return@addTool err("参数 replacements 不能为空")
                val scope = strArg(request.arguments, "scope") ?: "all"
                val dryRun = boolArg(request.arguments, "dryRun", true)
                val expectedHash = strArg(request.arguments, "expectedHash")

                val pairs = try {
                    Json.parseToJsonElement(repsRaw).jsonArray.map { element ->
                        val obj = element.jsonObject
                        val from = obj["from"]?.jsonPrimitive?.content
                            ?: throw IllegalArgumentException("缺少 from")
                        val to = obj["to"]?.jsonPrimitive?.content
                            ?: throw IllegalArgumentException("缺少 to")
                        if (from.isEmpty()) throw IllegalArgumentException("from 不能为空")
                        from to to
                    }
                } catch (error: Exception) {
                    return@addTool err("replacements 格式错误：${error.localizedMessage}")
                }
                if (pairs.isEmpty()) return@addTool err("replacements 不能是空数组")

                val book = appDb.bookDao.getBook(bookUrl)
                    ?: return@addTool err("未找到书籍：$bookUrl")
                batchReplaceCached(book, ensureChapterList(book), pairs, scope, dryRun, expectedHash)
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    /** 本地书目录是懒加载的：为空时主动解析落库，否则批量替换会读到 0 章。 */
    private fun ensureChapterList(book: Book): List<BookChapter> {
        var chapters = appDb.bookChapterDao.getChapterList(book.bookUrl)
        if (chapters.isEmpty() && book.origin == BookType.localTag) {
            val parsed = LocalBook.getChapterList(book)
            appDb.bookChapterDao.insert(*parsed.toTypedArray())
            book.totalChapterNum = parsed.size
            appDb.bookDao.update(book)
            chapters = parsed
        }
        return chapters
    }

    /** 逐章读 → 替换 → 写章节缓存；所有格式共用，源文件与目录都不动。 */
    private fun batchReplaceCached(
        book: Book,
        chapters: List<BookChapter>,
        pairs: List<Pair<String, String>>,
        scope: String,
        dryRun: Boolean,
        expectedHash: String? = null,
    ): CallToolResult {
        val range = if (scope.equals("all", ignoreCase = true)) {
            0..(chapters.lastOrNull()?.index ?: -1)
        } else {
            val match = Regex("""(\d+)(?:-(\d+))?""").matchEntire(scope.trim())
                ?: return err("scope 只能是 all 或 0-100 这样的章节序号范围")
            val from = match.groupValues[1].toInt()
            val to = match.groupValues[2].takeIf { it.isNotEmpty() }?.toInt() ?: from
            if (from > to) return err("scope 起始章节不能大于结束章节")
            from..to
        }
        val targets = chapters.filter { it.index in range }
        if (targets.isEmpty()) {
            return err("scope=$scope 内没有章节（目录共 ${chapters.size} 章）")
        }

        val report = StringBuilder()
        var totalHits = 0
        var readable = 0
        // Triple(章节, 替换后正文, 替换前原稿)
        val pending = mutableListOf<Triple<BookChapter, String, String>>()
        for (chapter in targets) {
            val original = McpBackup.cachedText(book, chapter) ?: BookHelp.getContent(book, chapter)
            if (original.isNullOrEmpty()) {
                report.appendLine("  [${chapter.index}] ${chapter.title}：正文不可读，跳过")
                continue
            }
            readable++
            val sourceText: String = original!!
            var text: String = sourceText
            var hits = 0
            pairs.forEach { (from, to) ->
                hits += text.split(from).size - 1
                text = text.replace(from, to)
            }
            totalHits += hits
            report.appendLine("  [${chapter.index}] ${chapter.title}：命中 $hits 处，${sourceText.length} → ${text.length} 字")
            if (hits > 0) pending.add(Triple(chapter, text, sourceText))
        }
        val head = "范围：$scope（${targets.size} 章，可读 $readable 章）\n" +
            "共 ${pairs.size} 组替换，命中 $totalHits 处\n"
        if (dryRun) {
            val hash = McpWriteGuard.batchHash(book, pending.map { it.first })
            return ok("【预览，未写入】\n$head$report\n" +
                "expectedHash：$hash\n确认无误后传 dryRun=false 执行；" +
                "把这串 expectedHash 一并带回可防并发覆盖。")
        }
        try {
            McpWriteGuard.assertBatchFresh(book, pending.map { it.first }, expectedHash)
        } catch (error: IllegalStateException) {
            return err(error.message ?: "正文在预览后被改动")
        }
        val done = mutableListOf<Int>()
        var failure: String? = null
        for ((chapter, text, original) in pending) {
            try {
                McpWriteGuard.commit(book, chapter, original, text)
                done.add(chapter.index)
            } catch (error: Exception) {
                failure = "章节 index=${chapter.index} 写入失败：${error.localizedMessage}"
                break
            }
        }
        notifyExternalWrite()
        if (failure != null) {
            return ok(
                "⚠️ 落盘中途失败：只写入 ${done.size}/${pending.size} 章。\n" +
                    "$failure\n已写入章号：$done\n" +
                    "请用 list_changes 核对，或用 revert_book 回退已写入部分。\n$head$report"
            )
        }
        return ok(
            "已按章写回 ${done.size} 章（命中 $totalHits 处），源文件与目录未改动 ✅\n" +
                "可读章节的原稿已按章备份为 .aibak，可用 revert_chapter / revert_book 回退\n" +
                "注意：清除该书缓存会清掉改写正文，但 .aiprev 留有最终改写稿，" +
                    "可用 revert_book to=previous 写回（ai_backup 里的备份不会被删）\n" +
                "$head$report"
        )
    }
}
