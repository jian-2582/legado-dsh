package io.legado.app.web.mcp

import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.BookHelp
import java.security.MessageDigest

/**
 * v17.2 写入安全闸口：所有 AI 正文写入的唯一入口。
 *
 * 补的是 v17 留下的三处裸奔：
 * 1. **生成式改写无质量门禁**：`update_chapter` / `legado_batch_update_chapters`
 *    以前只读原稿、备份、直接落盘，漏字、截断、串章、复读全靠人眼。这里在写入前
 *    做体检，命中硬伤默认整批拒绝，`force=true` 才放行。机械变换与补丁是 App 自己
 *    拼出来的正文，另有逐字校验，不套这层门禁。
 * 2. **dryRun 与执行无绑定**：预览后正文被别处（另一个会话、另一个工具、阅读页编辑）
 *    改过，执行时仍会静默覆盖。这里用 `expectedHash` 把「预览时的磁盘现状」带到
 *    执行时重算比对，不一致就拒绝。指纹取自章节缓存原文，与读工具口径一致。
 * 3. **备份只有两级**：`.aibak` 首稿 + `.aiprev` 上一版，连改 5 次回不到中间某版。
 *    每次写入后由 [McpBackup.recordStep] 追加一份 step 快照，可 revert 到 step:N。
 *
 * 失败一律抛异常，由各工具的 `err(...)` 变成 isError=true 的工具结果；
 * 绝不返回「看起来成功」的文本，也绝不在校验失败时碰磁盘。
 */
internal object McpWriteGuard {

    private const val HEX = "0123456789abcdef"

    /** 正文指纹：SHA-256 前 16 位十六进制。只用于比对，不作安全用途。 */
    fun hash(text: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return buildString(16) {
            for (i in 0 until 8) {
                val v = bytes[i].toInt() and 0xff
                append(HEX[v ushr 4])
                append(HEX[v and 0x0f])
            }
        }
    }

    /** 磁盘现状的指纹：优先直读缓存文件，读不到才回落到 BookHelp.getContent。 */
    fun currentHash(book: Book, chapter: BookChapter): String? {
        val cached = McpBackup.cachedText(book, chapter)
        if (cached != null) return hash(cached)
        val fallback = runCatching { BookHelp.getContent(book, chapter) }.getOrNull()
        return fallback?.let { hash(it) }
    }

    /**
     * 整批指纹：章号 + 各章当前正文指纹，按章号排序后一起摘要。
     * 单章工具直接把 [currentHash] 当 expectedHash 用；多章工具用这个。
     */
    fun batchHash(book: Book, chapters: List<BookChapter>): String {
        val payload = chapters.distinctBy { it.index }.sortedBy { it.index }
            .joinToString("\n") { "${it.index}:${currentHash(book, it) ?: "-"}" }
        return hash(payload)
    }

    /** dryRun 之后、落盘之前调用；不匹配就整批拒绝，绝不写一部分。 */
    fun assertBatchFresh(book: Book, chapters: List<BookChapter>, expected: String?) {
        if (expected.isNullOrBlank()) return
        val now = batchHash(book, chapters)
        if (!now.equals(expected.trim(), ignoreCase = true)) {
            throw IllegalStateException(
                "正文在预览之后已被改动（或章节列表变了），为防止静默覆盖，本次写入整批拒绝。\n" +
                    "预览时 expectedHash=$expected，当前 expectedHash=$now。\n" +
                    "请重新 dryRun 复核，再把新的 expectedHash 带回执行；也可不带 expectedHash 直接写" +
                    "（那就等于明确放弃这道防覆盖校验）。"
            )
        }
    }

    data class WriteOptions(
        val expectedHash: String? = null,
        /** 只有 AI 生成式整章新稿才体检；补丁 / 机械变换 / 回退都不体检。 */
        val verifyGenerated: Boolean = false,
        val force: Boolean = false,
    )

    data class CommitResult(
        val step: Int,
        val newHash: String,
        val warnings: List<String>,
    )

    /** 统一写入：指纹校验 → 质量门禁 → 备份 → 落盘 → 记版本。 */
    fun commit(
        book: Book,
        chapter: BookChapter,
        current: String?,
        next: String,
        options: WriteOptions = WriteOptions(),
    ): CommitResult {
        if (next.isEmpty()) {
            throw IllegalArgumentException("新正文为空，已拒绝写入（saveText 会忽略空串）")
        }
        if (!options.expectedHash.isNullOrBlank()) {
            val now = currentHash(book, chapter)
            if (now == null || !now.equals(options.expectedHash.trim(), ignoreCase = true)) {
                throw IllegalStateException(
                    "本章正文在预览之后已被改动，为防止静默覆盖，已拒绝写入。\n" +
                        "预览时 expectedHash=${options.expectedHash}，当前 expectedHash=${now ?: "读不到缓存"}。\n" +
                        "请重新读章 / dryRun 复核，再带新的 expectedHash 执行。"
                )
            }
        }
        val original = current ?: McpBackup.cachedText(book, chapter)
            ?: runCatching { BookHelp.getContent(book, chapter) }.getOrNull()
        val warnings = mutableListOf<String>()
        if (options.verifyGenerated) {
            if (original == null) {
                throw IllegalArgumentException(
                    "读不到本章原稿，无法做写入前体检也无法备份，已拒绝写入。" +
                        "请先 legado_cache download 或在应用内打开这一章。"
                )
            }
            val outcome = verifyGenerated(original, next)
            if (outcome.blocked.isNotEmpty() && !options.force) {
                throw IllegalArgumentException(
                    "生成式改写未通过写入前体检，已拒绝落盘（一个字节都没写）：\n" +
                        outcome.blocked.joinToString("\n") { "  ⛔ $it" } + "\n" +
                        "统计：${outcome.stats}\n" +
                        "若确认新稿本就该这样（大幅删改 / 翻译 / 换稿），显式传 force=true 强制放行；" +
                        "否则请改用 patch_chapter 只传改动片段，别整章复述。"
                )
            }
            if (options.force && outcome.blocked.isNotEmpty()) {
                warnings += "force=true 已放行 ${outcome.blocked.size} 项体检硬伤：" +
                    outcome.blocked.joinToString("；") { it.take(60) }
            }
            warnings += "写入前体检：${outcome.stats}，拦截项 ${outcome.blocked.size}、提示 ${outcome.warnings.size}"
            warnings += outcome.warnings
        }
        McpBackup.beforeWrite(book, chapter, original)
        // beforeWrite 内部吞了 IO 异常；备份没落成还继续写就等于不可逆，必须在落盘前挡住。
        if (original != null &&
            McpBackup.findBackup(book, chapter, McpBackup.ORIGINAL_SUFFIX) == null
        ) {
            throw IllegalStateException(
                "写前原稿备份未生成（磁盘满或 ai_backup 目录不可写），为防不可逆已拒绝落盘；一个字节都没写。"
            )
        }
        BookHelp.saveText(book, chapter, next)
        // 版本快照失败不该把已经成功的写入报成失败，如实降级为告警。
        val step = try {
            McpBackup.recordStep(book, chapter, next)
        } catch (error: Exception) {
            warnings += "版本快照写入失败：${error.localizedMessage}（正文已写回，.aibak/.aiprev 仍在）"
            0
        }
        return CommitResult(step, hash(next), warnings)
    }

    data class VerifyOutcome(
        val blocked: List<String>,
        val warnings: List<String>,
        val stats: String,
    )

    /**
     * 生成式改写体检：只拦「明显写坏了」，不评判文笔。
     * 阈值一律偏宽松，宁可漏拦也不误伤正常润色；真要大幅改稿有 force 兜底。
     */
    fun verifyGenerated(original: String, next: String): VerifyOutcome {
        val blocked = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val o = original.length
        val n = next.length
        val sim = similarity(original, next)
        val stats = "原 $o 字 → 新 $n 字，3-gram 相似度 ${(sim * 100).toInt()}%"

        // 1) 字数骤降：漏段、漏章、被输出上限砍掉
        if (o >= 200 && n < o * 0.75 && o - n > 200) {
            blocked += "字数骤降：少了 ${o - n} 字（-${((o - n) * 100 / o)}%），疑似漏段或被截断"
        }
        // 2) 末尾截断：原稿收尾完整，新稿却停在半句
        if (o >= 80 && endsLikeSentence(original) && !endsLikeSentence(next)) {
            blocked += "新稿末尾不是句末标点／闭合符号（原稿是），疑似输出被截断；末尾：「${tail(next)}」"
        }
        // 3) 相似度异常：整章换稿、串章、把别的书内容贴进来
        if (o >= 300 && sim < 0.30) {
            blocked += "与原文相似度仅 ${(sim * 100).toInt()}%，疑似整章换稿或串章"
        }
        // 4) 模型复读：同一长行重复出现，或相邻两行一模一样
        val dup = duplicatedLine(next)
        if (dup != null) {
            blocked += "疑似模型复读：有 ${dup.first} 字以上的行重复出现 ${dup.second} 次"
        }
        // 5) EPUB 缓存正文里的 XHTML 标签被吞 / 未闭合
        val oTags = tagCount(original)
        val nTags = tagCount(next)
        if (oTags >= 4 && nTags * 2 < oTags) {
            blocked += "XHTML 标签疑似被吞：原稿 $oTags 个标签，新稿只剩 $nTags 个"
        }
        if (next.count { it == '<' } > next.count { it == '>' }) {
            blocked += "新稿里 < 多于 >，标签疑似未闭合"
        }

        // 只提示、不拦截
        if (o >= 200 && n > o * 1.25) {
            warnings += "字数增加 ${n - o} 字（+${((n - o) * 100 / o)}%），请确认不是重复生成"
        }
        if (o >= 200 && sim > 0.995) {
            warnings += "与原文几乎一致（相似度 >99.5%），这次生成可能白跑了"
        }
        return VerifyOutcome(blocked, warnings, stats)
    }

    /** 采样 3-gram Jaccard：大章跳采，避免 O(n*m) 卡死；只看字符，不判语义。 */
    private fun similarity(a: String, b: String): Double {
        if (a.length < 3 || b.length < 3) return 0.0
        val ga = grams(a)
        val gb = grams(b)
        if (ga.isEmpty() || gb.isEmpty()) return 0.0
        val inter = ga.count { it in gb }
        return inter.toDouble() / minOf(ga.size, gb.size)
    }

    private fun grams(text: String): Set<String> {
        val out = HashSet<String>(6000)
        val step = if (text.length > 20000) 3 else 1
        var i = 0
        while (i + 2 < text.length && out.size < 6000) {
            if (!text[i].isWhitespace()) out.add(text.substring(i, i + 3))
            i += step
        }
        return out
    }

    private val END_CHARS = "。！？!?；;…」』”\"')）》】〕." + "\n\r>"

    /** 末尾是否像一句完整的话；跳过尾部的 XHTML 闭合标签与空白。 */
    private fun endsLikeSentence(text: String): Boolean {
        val t = text.trimEnd()
        if (t.isEmpty()) return false
        var i = t.length - 1
        while (i >= 0 && t[i] == '>') {
            val open = t.lastIndexOf('<', i)
            if (open < 0) break
            i = open - 1
            while (i >= 0 && t[i].isWhitespace()) i--
        }
        if (i < 0) return true
        return t[i] in END_CHARS
    }

    private fun tail(text: String): String = text.trimEnd()
        .takeLast(24).replace('\n', ' ').replace('\r', ' ')

    private fun duplicatedLine(text: String): Pair<Int, Int>? {
        val counts = HashMap<String, Int>()
        var prev: String? = null
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.length >= 30) {
                val c = (counts[line] ?: 0) + 1
                counts[line] = c
                if (c >= 3) return line.length to c
                if (prev == line) return line.length to 2
                prev = line
            } else {
                prev = null
            }
        }
        return null
    }

    private val TAG_RE = Regex("""<[/!]?[A-Za-z][^>]*>""")

    private fun tagCount(text: String): Int = TAG_RE.findAll(text).count()
}
