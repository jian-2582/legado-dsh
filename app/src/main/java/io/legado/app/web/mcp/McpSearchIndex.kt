package io.legado.app.web.mcp

import android.database.sqlite.SQLiteDatabase
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.BookHelp
import splitties.init.appCtx
import java.io.File

/**
 * 书籍全文检索索引 —— 让 AI「博览全书」而不爆上下文。
 *
 * 为什么不用逐章线性扫描：一本 3000 章的书每次查询都要读一遍全部缓存，
 * 单次几十秒且越查越慢。这里把正文切块建成 SQLite FTS5 索引，查询走倒排，
 * 毫秒级返回。索引库是**独立文件**，不与 Room 主库（legado.db）混在一起，
 * 因此不涉及数据库版本迁移，删掉重建也无损原书。
 *
 * 中文不依赖分词器：正文按「重叠二元组」存成 token（项项 项羽 羽本 …），
 * FTS5 用 unicode61 当普通 token；查询同样拆二元组用 AND 连接，
 * 再用原文 `contains` 复核，避免「项」「羽」分开命中造成的误召回。
 *
 * 存放位置：与 book_cache 平级的 ai_index/，清除章节缓存删不到它。
 */
internal object McpSearchIndex {

    /** 中文数字 + 阿拉伯数字，用于剥卷次与序号。 */
    private const val NUM_CN = "一二三四五六七八九十百千零〇0-9"

    /**
     * 纪传体体裁标记。顺序有讲究：长的放前面，同起点时才能取到「列传」而不是「传」。
     * 「纪」放最后，避免它在「本纪」里抢先命中。
     */
    private val GENRE_MARKS = listOf(
        "列传", "本纪", "世家", "载记", "杂传", "内传", "外传", "自序", "叙传",
        "传", "志", "书", "表", "纪",
    )

    /** 志/书/表 是制度、地理、年表，不是人物篇，切出来全是「以来」「诸侯」这类碎片。 */
    private val NON_PERSON_GENRE = setOf("志", "书", "表")

    /**
     * 篇名分段符。多人合传常用全角空格/顿号隔开：
     * 「列传第二　昭明太子　哀太子　愍怀太子」——必须先拆段，否则三段汉字连写后再两字切，
     * 会切出「太子」这种伪人名（实测曾污染 2190 章）。
     */
    private val SEGMENT_SPLIT = Regex("[\\s\u3000，、。；：·・/|（）()]+")

    /** 每块目标字数。太小则碎片化，太大则一段凑数占满上下文。 */
    private const val CHUNK_MIN = 400
    private const val CHUNK_MAX = 900

    private const val ORIGIN_SUFFIX = ".aibak"
    private const val PREV_SUFFIX = ".aiprev"

    /** 史评标记：历代史书议论段的固定开头。 */
    private val COMMENT_RE = Regex(
        "太史公曰|史臣曰|臣光曰|班固曰|赞曰|论曰|评曰|臣按|按[:：]"
    )

    private val indexRoot: File
        get() {
            val cacheDir = File(BookHelp.cachePath)
            val parent = cacheDir.parentFile ?: cacheDir
            return File(parent, "ai_index")
        }

    fun indexFile(book: Book): File {
        val dir = File(indexRoot, book.getFolderName())
        dir.mkdirs()
        return File(dir, "index.db")
    }

    /** 有文件还不够：建索引中途失败会留下空库，必须确认表在且非空。 */
    fun hasIndex(book: Book): Boolean = runCatching {
        val f = indexFile(book)
        if (!f.isFile || f.length() < 8192) return false
        open(f).use { db ->
            val has = db.rawQuery(
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='idx_chunk'", null
            ).use { if (it.moveToFirst()) it.getInt(0) > 0 else false }
            if (!has) return false
            val n = db.rawQuery("SELECT COUNT(*) FROM idx_chunk", null)
                .use { if (it.moveToFirst()) it.getInt(0) else 0 }
            n > 0
        }
    }.getOrDefault(false)

    private fun open(file: File): SQLiteDatabase =
        SQLiteDatabase.openOrCreateDatabase(file, null)

    // ---------------------------------------------------------------- 建索

    private fun createSchema(db: SQLiteDatabase) {
        // journal_mode / synchronous 会返回结果行，execSQL 拒收，必须走 rawQuery
        runCatching { db.rawQuery("PRAGMA journal_mode=WAL", null).use { it.moveToFirst() } }
        runCatching { db.rawQuery("PRAGMA synchronous=NORMAL", null).use { it.moveToFirst() } }
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS idx_meta(
              k TEXT PRIMARY KEY, v TEXT
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS idx_chunk(
              id INTEGER PRIMARY KEY,
              cindex INTEGER NOT NULL,
              seq INTEGER NOT NULL,
              title TEXT NOT NULL,
              text TEXT NOT NULL,
              cchar INTEGER NOT NULL,
              bg TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS ix_chunk_ci ON idx_chunk(cindex, seq)")
        // 不建全库 bigram 倒排：二十四史 2912 万字 → 约 1900 万行，
        // 实测索引库冲到 1.1 GB 且写入卡死、MCP 端口无响应。
        // 改为「实体倒排」：只记人名 → 章号，几千行，足够回答「谁在哪几篇」。
        // 任意字词检索退回 idx_chunk.bg 的 LIKE（38112 行，手机 1~2 秒可扫完）。
        db.execSQL("CREATE INDEX IF NOT EXISTS ix_chunk_bg ON idx_chunk(seq)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS idx_comment(
              id INTEGER PRIMARY KEY,
              cindex INTEGER NOT NULL,
              title TEXT NOT NULL,
              marker TEXT NOT NULL,
              text TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS ix_cmt_ci ON idx_comment(cindex)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS idx_ent(
              name TEXT NOT NULL,
              cindex INTEGER NOT NULL,
              PRIMARY KEY(name, cindex)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS ix_ent_cindex ON idx_ent(cindex)")
    }

    /**
     * 中文重叠二元组：去掉标点空白后，每相邻两字一个 token。
     * 「項羽本紀」→「項項 項羽 羽本 本紀」。
     */
    private fun bigrams(s: String): String {
        val sb = StringBuilder(s.length * 3)
        var prev: Char? = null
        for (ch in s) {
            if (!isCjk(ch) && !ch.isLetterOrDigit()) {
                prev = null
                continue
            }
            if (prev != null) {
                sb.append(prev).append(ch).append(' ')
            }
            prev = ch
        }
        return sb.toString()
    }

    private fun isCjk(ch: Char): Boolean {
        val c = ch.code
        return c in 0x3400..0x4DBF || c in 0x4E00..0x9FFF || c in 0xF900..0xFAFF
    }

    private fun cleanText(s: String): String = s
        .replace("\ufeff", "")
        .replace("\r\n", "\n")
        .replace('\r', '\n')
        .replace(Regex("[ \t\u3000]+\n"), "\n")
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()

    /** 按段落累积切块，段落不切断；单段过长按句切。 */
    private fun splitChunks(text: String, cindex: Int, title: String): List<Chunk> {
        val paras = text.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        val out = ArrayList<Chunk>()
        val buf = StringBuilder()
        var size = 0
        var seq = 0

        fun flush() {
            if (buf.isEmpty()) return
            val body = buf.toString().trim()
            if (body.isNotEmpty() && body.any { it.isLetterOrDigit() }) {
                out.add(Chunk(cindex, seq, title, body, body.length))
                seq++
            }
            buf.setLength(0)
            size = 0
        }

        for (p in paras) {
            if (p.length > CHUNK_MAX * 2) {
                for (sent in p.split(Regex("(?<=[。！？；])"))) {
                    if (sent.isBlank()) continue
                    if (size + sent.length > CHUNK_MAX) flush()
                    buf.append(sent)
                    size += sent.length
                }
                continue
            }
            if (size + p.length > CHUNK_MAX && size >= CHUNK_MIN) flush()
            if (buf.isNotEmpty()) buf.append('\n')
            buf.append(p)
            size += p.length
        }
        flush()
        return out
    }

    private data class Chunk(
        val cindex: Int,
        val seq: Int,
        val title: String,
        val text: String,
        val cchar: Int,
    )

    /** 史评段：行内出现标记词即截取该行标记之后的部分。 */
    private fun extractComments(text: String, cindex: Int, title: String): List<Comment> {
        val out = ArrayList<Comment>()
        for (line in text.split("\n")) {
            val m = COMMENT_RE.find(line) ?: continue
            var frag = line.substring(m.range.first).trim()
            // 去掉重复的「太史公曰：太史公曰：」
            val marker = m.value
            val dup = Regex("^" + Regex.escape(marker) + "[:：]?")
            val stripped = frag.replaceFirst(dup, "").trimStart('：', ':').trim()
            if (stripped.length >= 10) frag = stripped
            if (frag.length >= 10) {
                out.add(Comment(cindex, title, marker, frag.take(800)))
            }
        }
        return out
    }

    data class Comment(
        val cindex: Int,
        val title: String,
        val marker: String,
        val text: String,
    )

    data class RebuildResult(
        val chunks: Int,
        val comments: Int,
        val entities: Int,
        val chars: Int,
        val skipped: List<Int>,
        val millis: Long,
        val indexBytes: Long,
    )

    /**
     * 重建一本书的索引。chapters/texts 由调用方给（正文最好从章节缓存读，
     * 这样索引里就是「AI 改写后」的当前正文，与 patch_chapter 的锚点一致）。
     */
    /**
     * 流式重建索引：逐章取正文、逐章写库、立即释放，绝不把整本正文读进内存。
     *
     * 为什么必须流式：二十四史 2927 万字，一次性 Map<Int,String> 会在真机上
     * 分配 60MB+ 直接 OOM（实测 "Failed to allocate a 67371016 byte allocation"）。
     * 这里每章读完即写、每 50 章提交一次事务，峰值内存只与单章大小相关。
     *
     * @param read 按章节序号取正文；返回 null/空视为未缓存，记入 skipped
     */
    fun rebuild(
        book: Book,
        chapters: List<BookChapter>,
        read: (BookChapter) -> String?,
        onProgress: ((done: Int, total: Int, chunks: Int, chars: Int) -> Unit)? = null,
    ): RebuildResult {
        val started = System.currentTimeMillis()
        val file = indexFile(book)
        if (file.exists()) {
            file.delete()
            File(file.path + "-wal").delete()
            File(file.path + "-shm").delete()
        }
        val db = open(file)
        createSchema(db)

        var chunks = 0
        var comments = 0
        var chars = 0
        var done = 0
        val skipped = ArrayList<Int>()
        val distinctEntities = HashSet<String>()

        // 第 0 遍：用全书**篇名**自建人名词典。
        // 二十四史是纪传体，列传篇名本身就是人名（「项羽本纪」→ 项羽，「张耳陈馀列传」→ 张耳/陈馀），
        // 这是编者给的现成答案，零噪声。
        // 反过来说，从正文按「姓字 + 后字」抽名字在文言里必然失败——「御史大夫」会切出「史大夫」，
        // 「于是朝」会切出「于朝」，且这些伪词频次极高，任何黑名单都追不上。
        // 所以正文阶段**只认词典**，不自造新词。
        // 先看 TOC 有多少章自带标题；自带比例够高就直接用，不为那点空标题再去读全书正文。
        val titled = chapters.count { !it.title.isNullOrBlank() }
        val dictionary = HashSet<String>()
        chapters.forEach { chapter ->
            chapter.title?.takeIf { it.isNotBlank() }?.let { t ->
                topicWords(t).forEach { w -> if (w.length in 2..4) dictionary.add(w) }
            }
        }
        // TOC 缺失过半时，才用正文首行补（二十四史实测 1159/3128 章 TOC 为空）
        if (titled * 2 < chapters.size) {
            chapters.forEach { chapter ->
                if (!chapter.title.isNullOrBlank()) return@forEach
                runCatching { read(chapter) }.getOrNull()?.let { raw ->
                    val head = cleanText(stripHtmlIfNeeded(raw)).lineSequence()
                        .map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
                    if (head.length in 2..24 && head.any { isCjk(it) }) {
                        topicWords(head).forEach { w -> if (w.length in 2..4) dictionary.add(w) }
                    }
                }
            }
        }

        db.beginTransaction()
        try {
            db.execSQL("DELETE FROM idx_chunk")
            db.execSQL("DELETE FROM idx_comment")
            db.execSQL("DELETE FROM idx_ent")
        } finally {
            db.setTransactionSuccessful()
            db.endTransaction()
        }

        for (chapter in chapters) {
            val raw = read(chapter)
            if (raw.isNullOrBlank()) {
                skipped.add(chapter.index)
                continue
            }
            val text = cleanText(stripHtmlIfNeeded(raw))
            if (text.length < 40) {
                skipped.add(chapter.index)
                continue
            }
            chars += text.length
            val title = titleOf(chapter.title, text)

            db.beginTransaction()
            try {
                for (c in splitChunks(text, chapter.index, title)) {
                    val bg = bigrams(c.text)
                    // insert() 直接返回新行 id，避免再查 last_insert_rowid
                    val rowId = db.insert(
                        "idx_chunk", null,
                        android.content.ContentValues().apply {
                            put("cindex", c.cindex)
                            put("seq", c.seq)
                            put("title", c.title)
                            put("text", c.text)
                            put("cchar", c.cchar)
                            put("bg", bg)
                        }
                    )
                    // 实体倒排：本块里出现的人名 → 章号。
                    // 只认第 0 遍由篇名建立的词典，正文不再自造新词，噪声从根上断掉。
                    for (name in matchDictionary(c.text, dictionary)) {
                        distinctEntities.add(name)
                        db.execSQL(
                            "INSERT OR IGNORE INTO idx_ent(name,cindex) VALUES(?,?)",
                            arrayOf(name, c.cindex.toString())
                        )
                    }
                    chunks++
                }
                for (cm in extractComments(text, chapter.index, title)) {
                    db.execSQL(
                        "INSERT INTO idx_comment(cindex,title,marker,text) VALUES(?,?,?,?)",
                        arrayOf(cm.cindex.toString(), cm.title, cm.marker, cm.text)
                    )
                    comments++
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            done++
            if (done % 50 == 0) {
                runCatching { onProgress?.invoke(done, chapters.size, chunks, chars) }
                // 定期把 WAL 落盘，避免长时间大事务堆积
                if (done % 200 == 0) {
                    runCatching {
                        db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
                    }
                }
            }
        }

        // 收敛：覆盖超过全书 60% 章数的"实体"，按定义就不是人名。
        // 为什么会漏进来：篇名本身会含官职地名词——「卫将军骠骑列传」产出「将军」、
        // 「列传第四十 芮芮虏 河南 氐 羌」产出「河南」、「崔毛徐何邢鲍司马传」产出「司马」。
        // 这些词确实出现在篇名里，但拿它去 2900 万字正文里做全局匹配，必然命中上千章。
        // 这里按"覆盖章数"一刀切掉：一个人名不可能出现在全书过半的章节里。
        // 切掉之后要查这些人，交给 legado_evidence 走原文 LIKE，与词典无关。
        runCatching {
            val cap = (chapters.size * 6 / 10).coerceAtLeast(20)
            // 注意：阈值必须直接拼进 SQL。execSQL 的绑定参数在 HAVING 聚合里不生效，
            // 实测绑参版本静默返回、一条也没删（将军覆盖仍是 2126 章）。cap 是 Int，无注入风险。
            db.execSQL(
                "DELETE FROM idx_ent WHERE name IN (" +
                    "SELECT name FROM idx_ent GROUP BY name HAVING COUNT(*) > $cap)"
            )
        }

        db.beginTransaction()
        try {
            db.execSQL("INSERT OR REPLACE INTO idx_meta(k,v) VALUES('bookUrl',?)", arrayOf(book.bookUrl))
            db.execSQL("INSERT OR REPLACE INTO idx_meta(k,v) VALUES('name',?)", arrayOf(book.name))
            db.execSQL(
                "INSERT OR REPLACE INTO idx_meta(k,v) VALUES('builtAt',?)",
                arrayOf(System.currentTimeMillis().toString())
            )
            db.execSQL(
                "INSERT OR REPLACE INTO idx_meta(k,v) VALUES('chapters',?)",
                arrayOf(chapters.size.toString())
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }

        runCatching { db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() } }
        db.close()

        return RebuildResult(
            chunks = chunks,
            comments = comments,
            entities = distinctEntities.size,
            chars = chars,
            skipped = skipped,
            millis = System.currentTimeMillis() - started,
            indexBytes = file.length(),
        )
    }

    /** EPUB 正文缓存里可能带 XHTML 标签，索引前剥掉，锚点才对得上。 */
    private fun stripHtmlIfNeeded(s: String): String =
        if (s.contains('<') && s.contains('>')) s.replace(Regex("<[^>]+>"), "") else s

    /**
     * 在给定正文里，找出**索引词典中出现过的**人物词，按出现次数排序。
     *
     * 关键词是「词典中出现过的」：候选词全部来自第 0 遍由篇名建立的词典，
     * 正文只负责计数，不负责造词。这样官职、地名、干支这些同形异物自然被挡在外面，
     * 不再需要黑名单去打补丁。
     */
    fun namesIn(text: String, book: Book, limit: Int = 12): List<String> {
        if (text.isEmpty()) return emptyList()
        val dict = dictionaryOf(book)
        if (dict.isEmpty()) return emptyList()
        val count = HashMap<String, Int>()
        var i = 0
        while (i < text.length) {
            var hit = 0
            for (len in 4 downTo 2) {
                if (i + len <= text.length && dict.contains(text.substring(i, i + len))) {
                    val w = text.substring(i, i + len)
                    count[w] = (count[w] ?: 0) + 1
                    hit = len
                    break
                }
            }
            i += if (hit > 0) hit else 1
        }
        return count.entries
            .sortedByDescending { it.value }
            .take(limit)
            .map { it.key }
    }

    /** 读索引里的全部实体名，就是第 0 遍建立的词典。 */
    private fun dictionaryOf(book: Book): Set<String> = runCatching {
        val file = indexFile(book)
        if (!file.isFile) return emptySet<String>()
        open(file).use { db ->
            val out = HashSet<String>()
            db.rawQuery("SELECT DISTINCT name FROM idx_ent", null).use { cur ->
                while (cur.moveToNext()) cur.getString(0)?.let { out.add(it) }
            }
            out
        }
    }.getOrDefault(emptySet())

    /**
     * 词典匹配：只从**篇名建立的词典**里认人，不再从正文自造候选。
     *
     * 这是 v19p 的核心修正。此前按「姓字 + 断句字」从正文抽，在文言里必败：
     * 「御史大夫」切出「史大夫」、「于是朝」切出「于朝」，伪词频次还高，
     * 黑名单永远追不上。现在正文只负责「词典里的名字在不在这一块」，判据单一，噪声归零。
     */
    private fun matchDictionary(text: String, dictionary: Set<String>): Set<String> {
        if (dictionary.isEmpty() || text.isEmpty()) return emptySet()
        val out = HashSet<String>()
        // 单遍扫描、长度优先（4→2）：同一位置上先试长词，
        // 命中就整体跳过，保证「诸葛亮」不会被再切成「诸葛」+「亮某」。
        // 分长度多遍扫描是错的：短词那一遍会把长词吞掉的字重新切一遍，造成重复计数。
        var i = 0
        while (i < text.length) {
            var hit = 0
            for (len in 4 downTo 2) {
                if (i + len <= text.length && dictionary.contains(text.substring(i, i + len))) {
                    out.add(text.substring(i, i + len))
                    hit = len
                    break
                }
            }
            i += if (hit > 0) hit else 1
        }
        return out
    }

    // ---------------------------------------------------------------- 查询

    data class Hit(
        val chunkId: Long,
        val cindex: Int,
        val seq: Int,
        val title: String,
        val snippet: String,
        val score: Double,
        val hits: Int,
    )

    /**
     * 检索。limit 控制返回条数；同一章最多取 perChapter 块，保证结果分散，
     * 而不是被一章霸占（旁征博引要的是「散见诸处」）。
     */
    /**
     * 章标题。EPUB 里大量章节没有 TOC 标题（二十四史实测 1159/3128 空），
     * 但正文首行往往就是「卷一 高帝纪第一」——拿它兜底，篇主才提取得到。
     */
    fun titleOf(rawTitle: String?, body: String): String {
        val t = rawTitle?.trim().orEmpty()
        if (t.isNotEmpty()) return t
        val line = body.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
        return if (line.length in 2..24 && line.any { isCjk(it) }) line else ""
    }

    /**
     * 篇名 → 篇主词。这是全书**唯一可靠**的人名来源：
     * 「项羽本纪第七」→ 项羽；「张耳陈馀列传」→ 张耳、陈馀。
     *
     * 为什么不靠正文形态判人：文言里官职、地名、年号、干支与人名字面完全重叠
     * （「御史大夫」会切出「史大夫」，「于是朝」会切出「于朝」），
     * 实测三版启发式后榜首仍是「都督/东宫/国史/祖宗」，
     * 而「刘邦」「岳飞」这类真名反被漏掉——形态判据在文言上不可行。
     * 列传篇名却是编者给的现成答案，零成本、零噪声。
     */
    /**
     * 篇名 → 篇主词。这是全书**唯一可靠**的人名来源。
     *
     * 二十四史是纪传体，列传篇名本身就是人名。但标题格式在不同史书里差别很大：
     *   史记  「项羽本纪第七」      → 剥尾序号 → 项羽本纪 → 取「本纪」前 → 项羽
     *   汉书  「卷三十二 张耳陈馀传第二」→ 剥尾序号 → 剥行首卷 → 张耳陈馀传 → 张耳/陈馀
     *   宋书  「志第四礼一」        → 志类不是人物篇，弃
     *   金史  「列传第一列传第一」  → 剥离后为空，弃
     *
     * 判据要按顺序来，顺序错了全盘皆错：
     * 1) 先剥**尾部**序号（「第X」「X」）—— 否则「列传第一」的标记位置会落在末尾
     * 2) 再剥**行首**卷次（「卷三十二」「卷一」）
     * 3) 最后找**最早**出现的体裁标记；同一起点取更长标记（「列传」优先于「传」）
     * 4) 志/书/表 不是人物篇，一律弃
     */
    fun topicWords(title: String): List<String> {
        var raw = title.trim()
        if (raw.isEmpty()) return emptyList()
        // 整段目录文本会被当成标题（实测明史有一条 1500 字的「历代纪事年表一百卷…」），
        // 超过 40 字的一律不是篇名，直接弃，别去切它。
        if (raw.length > 40) return emptyList()
        // ① 丢掉括号注释。「卷四十上 班彪列传第三十上（自东都主人以下分为下卷）」——
        //    括号里是编者的说明文字，不是人名；留着会被切成「以下」「人以」「下卷」。
        raw = raw.replace(Regex("[（(][^）)]*[）)]"), "").trim()
        if (raw.isEmpty()) return emptyList()
        // ② 整条先判体裁：以「志/书/表」开头 = 制度/地理/年表，不是人物篇，整条弃。
        //    这一步必须在分段之前做，否则「志第十八 地理一」的第二段「地理一」会被当人名。
        val head = stripSerial(raw)
        if (head.startsWith("志") || head.startsWith("书") || head.startsWith("表")) return emptyList()
        // ③ 按空白/标点分段，每段独立解析。
        //    为什么要分段：标题里常见「列传第二　昭明太子　哀太子　愍怀太子」这种多人合传，
        //    不分段就会把三段汉字连成一串再两字切，切出「太子」这种看似人名的伪词
        //    （实测「太子」一度覆盖 2190 章，就是这个原因）。
        val words = LinkedHashSet<String>()
        for (seg in raw.split(SEGMENT_SPLIT)) {
            if (seg.isBlank()) continue
            val t = stripSerial(seg)
            if (t.isEmpty()) continue
            // 段内最早的体裁标记，同起点取更长
            var bestIdx = -1
            var bestMark = ""
            for (s in GENRE_MARKS) {
                val idx = t.indexOf(s)
                if (idx < 0) continue
                if (bestIdx < 0 || idx < bestIdx || (idx == bestIdx && s.length > bestMark.length)) {
                    bestIdx = idx
                    bestMark = s
                }
            }
            if (bestIdx < 0) {
                addNameWords(t, words)
                continue
            }
            if (bestMark in NON_PERSON_GENRE) continue
            if (bestIdx == 0) {
                val rest = t.substring(bestMark.length)
                // 「列传第一列传第一」重复拼接：标记后还有体裁标记，整段不是人名
                if (GENRE_MARKS.any { rest.contains(it) }) continue
                addNameWords(rest, words)
            } else {
                addNameWords(t.substring(0, bestIdx), words)
            }
        }
        return words.toList()
    }

    /**
     * 把一段篇主文字切成词条，滤掉两类噪声：
     *   - 纯数字（「二十」「十一」）
     *   - 连接性虚词碎片（「及诸」「人以」）：「宋宗室及诸王上」这类**类传名**本就不是人名，
     *     按两字切全是这类碎片，一律挡掉
     */
    private fun addNameWords(seg: String, out: MutableSet<String>) {
        for (w in splitNames(seg)) {
            if (isNumberWord(w)) continue
            if (w.any { it in GLUE_CHARS }) continue
            // 词首是虚词 → 这是「于是朝」切成「于朝」这类碎片。
            // 用规则一次挡住，比往黑名单里逐个补「于朝/于家/于世/于官…」更彻底：
            // 文言里没有以「于/以/及/而/则/之/其/所/为/与/自/从/在/至」开头的人名。
            if (w.first() in LEAD_STOP) continue
            if (w in NOT_A_PERSON) continue
            out.add(w)
        }
    }

    /** 词首虚词：出现即说明是从长句里切出来的碎片，不是人名。 */
    private val LEAD_STOP = "于於以及而则之其所为与自从在至由因故乃遂即皆尽".toSet()

    /** 连接词/虚词：出现在词里说明这是「…及诸…」「…人等…」这类叙述短语，不是人名。 */
    private val GLUE_CHARS = "及诸以等之人众辈属类为与并同和共各每".toSet()

    /**
     * 篇名里合法出现、但**不是人名**的词，一律不进倒排。
     *
     * 为什么不用"覆盖章数阈值"：实测切不干净。全书 3223 章，阈值取 60%（1933）
     * 只能删掉「将军」（2126 章），而「河南」1760、「司马」1578 都在阈值以下，照样留榜。
     * 官职名、地名覆盖几百章是**正常现象**，任何频次阈值都拦不住。
     *
     * 所以回到最朴素的办法：这类词是可枚举的，直接列出来。
     * 只收「确定不是人」的：官职、地名、泛称、书名自指。
     * 皇帝庙号（孝武/宣帝/宪宗）与复姓（公孙/宇文/长孙）**不在此列**——它们作为话题线索有价值。
     */
    private val NOT_A_PERSON = setOf(
        "将军", "骠骑", "卫将", "司马", "刺史", "太守", "都尉", "校尉", "尚书", "侍郎",
        "御史", "中丞", "太尉", "丞相", "令尹", "仆射", "都督", "节度", "大夫", "博士",
        "中郎", "常侍", "给事", "主簿", "参军", "从事", "仪同", "开府", "宗室", "外戚",
        "宦官", "宦者", "奸臣", "佞幸", "酷吏", "循吏", "儒林", "文苑", "忠义", "孝义",
        "孝友", "列女", "隐逸", "道学", "文学", "儒学", "独行", "死节", "死事", "良吏",
        "幸臣", "土司", "外国", "五行", "职官", "舆服", "刑法", "河南", "河北", "河东",
        "河西", "山东", "山西", "关中", "陇西", "淮南", "淮北", "江东", "江西", "江南",
        "荆襄", "巴蜀", "西南", "西域", "南越", "东越", "朝鲜", "南蛮", "东夷", "西羌",
        "南夷", "北狄", "匈奴", "突厥", "回纥", "鲜卑", "吐谷", "蠕蠕", "契丹", "高昌",
        "高丽", "大理", "西夏", "吐蕃", "皇帝", "天子", "皇后", "公主", "太子", "诸王",
        "诸子", "诸将", "子孙", "家人", "二子", "一子", "兄子", "弟子", "门人", "父兄",
        "从子", "从弟", "从父", "族弟", "宗子", "王子", "王公", "太后", "太弟", "三王",
        "二王", "五王", "史记", "汉书", "三国志", "晋书", "宋书", "南齐书", "梁书",
        "魏书", "周书", "隋书", "南史", "北史", "宋史", "辽史", "金史", "元史", "明史",
        // 干支与日月：篇名/正文里的纪年用字，不是人
        "甲子", "甲午", "甲寅", "甲辰", "甲申", "甲戌", "乙丑", "丙寅", "丁卯", "戊辰",
        "己巳", "庚午", "辛未", "壬申", "癸酉", "日月", "星见", "盈缩", "大衍", "正德",
        "南面", "行营", "质实", "新安", "西平", "始兴", "任城", "安定", "南康", "濮阳",
        "衡阳", "济北", "广平", "河间", "平原", "豫章", "武安", "成安", "文成",
        // 「X王/X陵王」是谥号+封国，不是具体某人；拆开后只剩碎片
        "阳王", "陵王", "于王", "兴王", "安王", "周王", "赵王", "楚王", "秦王", "齐王",
        "韩王", "魏王", "燕王", "代王", "梁王", "晋王", "陈王", "吴王", "越王", "鲁王",
        "武陵王", "始安", "始平", "南平", "万石", "太史", "后宫", "北面", "将何", "于王",
        // 「于X」是介词「于」被切开后的碎片，全部不是人
        "于义", "于朝", "于家", "于世", "于官", "于帝", "于市", "于民", "于地", "于天",
        "于张", "于王", "于太", "于京", "于此", "于是",
        // 其他虚词/泛称碎片
        "处士", "仪仗", "日者", "一行", "阳二", "安侯", "王出", "于王", "何以", "及诸",
    )

    /** 剥掉段落里的卷次与序号（顺序不能错：先尾、再头、后中段）。 */
    private fun stripSerial(seg: String): String {
        var t = seg.trim()
        t = t.replace(Regex("第[" + NUM_CN + "]+$"), "")
        t = t.replace(Regex("[" + NUM_CN + "]+$"), "")
        t = t.replace(Regex("^第?[" + NUM_CN + "]+卷"), "")
        t = t.replace(Regex("卷[" + NUM_CN + "]+"), "")
        t = t.replace(Regex("第[" + NUM_CN + "]+"), "")
        return t
    }

    /** 纯数字词（「二十」「十一」「二百」）不是人名，切出来只会污染词典。 */
    private fun isNumberWord(s: String): Boolean =
        s.isNotEmpty() && s.all { it in NUM_CN || it == '第' }

    /**
     * 篇主串 → 词条。
     *
     * 难点在「廉颇蔺相如」这种 5 字合传：整串留着没用（正文不会连写五个字），
     * 必须切；但 5 字怎么切都有歧义（廉颇/蔺相如，还是廉颇蔺/相如？）。
     * 做法是**两种切法都收**：多给几个候选，命中率远高于只押一种。
     * 反正词典只用于「提示这一篇讲谁」，多一个候选的代价远小于漏掉一个人。
     */
    private fun splitNames(raw: String): List<String> {
        val s = raw.filter { isCjk(it) }
        if (s.length < 2) return emptyList()
        if (s.length <= 4) return listOf(s)
        val out = LinkedHashSet<String>()
        if (s.length % 2 == 0) {
            var i = 0
            while (i + 2 <= s.length) {
                out.add(s.substring(i, i + 2))
                i += 2
            }
            return out.toList()
        }
        // 奇数长度：两种切法都收（从头切 / 从第二个字起切），再多留一份整串。
        // 「廉颇蔺相如」5 字，切法 A 给「廉颇/蔺相」，切法 B 给「颇蔺/相如」——都不完美，
        // 但正文里真正出现的是「廉颇」和「蔺相如」，A 能命中前者。多给候选远胜漏掉。
        var i = 0
        while (i + 2 <= s.length) {
            out.add(s.substring(i, i + 2))
            i += 2
        }
        i = 1
        while (i + 2 <= s.length) {
            out.add(s.substring(i, i + 2))
            i += 2
        }
        out.add(s)
        return out.toList()
    }

    fun search(
        book: Book,
        query: String,
        limit: Int = 12,
        perChapter: Int = 1,
        contextChars: Int = 260,
        scope: Pair<Int, Int>? = null,
    ): List<Hit> {
        val file = indexFile(book)
        if (!file.isFile) return emptyList()
        val plain = query.filter { isCjk(it) || it.isLetterOrDigit() }
        if (plain.isEmpty()) return emptyList()
        val db = open(file)
        return try {
            // 候选池两条路：
            //  A) 精确词命中实体表（人名）→ 该章所有块，快且准
            //  B) 否则走 bg LIKE（38112 行，手机 1~2 秒），再原文复核
            val rows = ArrayList<Array<Any>>()
            val entChapters = ArrayList<Int>()
            runCatching {
                db.rawQuery(
                    "SELECT DISTINCT cindex FROM idx_ent WHERE name=?",
                    arrayOf(plain)
                ).use { cur -> while (cur.moveToNext()) entChapters.add(cur.getInt(0)) }
            }
            val sql = StringBuilder("SELECT id,cindex,seq,title,text FROM idx_chunk WHERE ")
            val args = ArrayList<String>()
            if (entChapters.isNotEmpty() && entChapters.size <= 400) {
                sql.append("cindex IN (").append(entChapters.joinToString(",")).append(")")
            } else {
                // 直接对原文 LIKE：bg 是空格分隔的 bigram，跨字边界会伪匹配，不如扫原文准
                sql.append("text LIKE ?")
                args.add("%" + plain + "%")
            }
            if (scope != null) {
                sql.append(" AND cindex BETWEEN ? AND ?")
                args.add(scope.first.toString())
                args.add(scope.second.toString())
            }
            sql.append(" LIMIT ").append(limit * 40)
            db.rawQuery(sql.toString(), args.toTypedArray()).use { cur ->
                while (cur.moveToNext()) {
                    rows.add(
                        arrayOf<Any>(
                            cur.getLong(0), cur.getInt(1), cur.getInt(2),
                            cur.getString(3), cur.getString(4)
                        )
                    )
                }
            }
            // 实体路径拿到的章可能很多块，但若原文里没有整串，靠下面复核剔掉
            val scored = ArrayList<Hit>()
            for (r in rows) {
                val text = r[4] as String
                if (!text.contains(plain)) continue // 严格复核
                val id = r[0] as Long
                val cindex = r[1] as Int
                val seq = r[2] as Int
                val title = r[3] as String
                val hit = countOccur(text, plain)
                var score = hit / Math.sqrt((text.length / 600.0).coerceAtLeast(1.0))
                // 篇名命中者加权：搜「项羽」时《项羽本纪》整章应排最前，
                // 否则会被「某某传里顺口提一句项羽」的块按密度压下去。
                if (title.contains(plain)) score *= 2.5
                scored.add(
                    Hit(id, cindex, seq, title, snippet(text, plain, contextChars), score, hit)
                )
            }
            scored.sortByDescending { it.score }

            val out = ArrayList<Hit>(limit)
            val per = HashMap<Int, Int>()
            for (h in scored) {
                val used = per[h.cindex] ?: 0
                if (used >= perChapter) continue
                per[h.cindex] = used + 1
                out.add(h)
                if (out.size >= limit) break
            }
            out
        } catch (error: Exception) {
            emptyList()
        } finally {
            runCatching { db.close() }
        }
    }

    private fun countOccur(text: String, needle: String): Int {
        var from = 0
        var n = 0
        while (n < 500) {
            val at = text.indexOf(needle, from)
            if (at < 0) break
            n++
            from = at + needle.length
        }
        return n
    }

    private fun snippet(text: String, needle: String, width: Int): String {
        val i = text.indexOf(needle)
        if (i < 0) return text.take(width)
        val start = (i - width / 3).coerceAtLeast(0)
        val end = (i + needle.length + width).coerceAtMost(text.length)
        val pre = if (start > 0) "…" else ""
        val suf = if (end < text.length) "…" else ""
        return (pre + text.substring(start, end) + suf).replace('\n', ' ')
    }

    /** 取某章的史评段（太史公曰 / 赞曰 / 论曰 等）。 */
    fun comments(book: Book, from: Int, to: Int, limit: Int = 30): List<Comment> {
        val file = indexFile(book)
        if (!file.isFile) return emptyList()
        val db = open(file)
        return try {
            val out = ArrayList<Comment>()
            db.rawQuery(
                "SELECT cindex,title,marker,text FROM idx_comment " +
                    "WHERE cindex BETWEEN ? AND ? ORDER BY cindex LIMIT ?",
                arrayOf(from.toString(), to.toString(), limit.toString())
            ).use { cur ->
                while (cur.moveToNext()) {
                    out.add(Comment(cur.getInt(0), cur.getString(1), cur.getString(2), cur.getString(3)))
                }
            }
            out
        } catch (error: Exception) {
            emptyList()
        } finally {
            runCatching { db.close() }
        }
    }

    /** 全书索引概览。 */
    data class Stats(
        val chunks: Int,
        val comments: Int,
        val entities: Int,
        val chars: Int,
        val builtAt: Long,
        val bytes: Long,
    )

    fun stats(book: Book): Stats? {
        val file = indexFile(book)
        if (!file.isFile) return null
        val db = open(file)
        return try {
            fun one(sql: String): Int =
                db.rawQuery(sql, null).use { if (it.moveToFirst()) it.getInt(0) else 0 }

            val builtAt = db.rawQuery(
                "SELECT v FROM idx_meta WHERE k='builtAt'", null
            ).use { if (it.moveToFirst()) it.getString(0).toLongOrNull() ?: 0L else 0L }

            Stats(
                chunks = one("SELECT COUNT(*) FROM idx_chunk"),
                comments = one("SELECT COUNT(*) FROM idx_comment"),
                entities = one("SELECT COUNT(DISTINCT name) FROM idx_ent"),
                chars = one("SELECT IFNULL(SUM(cchar),0) FROM idx_chunk"),
                builtAt = builtAt,
                bytes = file.length(),
            )
        } catch (error: Exception) {
            null
        } finally {
            runCatching { db.close() }
        }
    }

    /** 索引里的实体热度榜（用于「谁值得讲」）。 */
    fun topEntities(book: Book, limit: Int = 30): List<Pair<String, Int>> {
        val file = indexFile(book)
        if (!file.isFile) return emptyList()
        val db = open(file)
        return try {
            val out = ArrayList<Pair<String, Int>>()
            db.rawQuery(
                "SELECT name, COUNT(*) AS n FROM idx_ent GROUP BY name ORDER BY n DESC LIMIT ?",
                arrayOf(limit.toString())
            ).use { cur ->
                while (cur.moveToNext()) out.add(cur.getString(0) to cur.getInt(1))
            }
            out
        } catch (error: Exception) {
            emptyList()
        } finally {
            runCatching { db.close() }
        }
    }

    /** 删索引（书删了、或想重建时用）。 */
    fun drop(book: Book): Boolean = runCatching {
        val dir = File(indexRoot, book.getFolderName())
        dir.deleteRecursively()
    }.getOrDefault(false)

    // ---------------------------------------------------------------- 后台任务

    /**
     * 建索引是长任务：二十四史 2912 万字、3223 章，真机实测远超 MCP 客户端 20 秒超时。
     * 若同步执行，客户端会先 abort，App 侧仍在写，留下半成品索引。
     * 因此改为「立即返回任务号 + 后台线程继续跑 + 进度可查」。
     */
    data class Job(
        @Volatile var running: Boolean = false,
        @Volatile var done: Int = 0,
        @Volatile var total: Int = 0,
        @Volatile var chunks: Int = 0,
        @Volatile var chars: Int = 0,
        @Volatile var message: String = "",
        @Volatile var startedAt: Long = 0L,
        @Volatile var finishedAt: Long = 0L,
        @Volatile var error: String? = null,
    )

    private val jobs = java.util.concurrent.ConcurrentHashMap<String, Job>()

    fun jobOf(bookUrl: String): Job? = jobs[bookUrl]

    /**
     * 启动后台建索引；同一本书若已在跑，直接返回现有任务，不重复启动。
     * @return 本次新建的 Job；已在跑则返回同一个 Job
     */
    fun startRebuild(
        book: Book,
        chapters: List<BookChapter>,
        read: (BookChapter) -> String?,
    ): Job {
        jobs[book.bookUrl]?.let { if (it.running) return it }
        val job = Job(
            running = true,
            total = chapters.size,
            startedAt = System.currentTimeMillis(),
            message = "准备中",
        )
        jobs[book.bookUrl] = job
        Thread {
            try {
                val r = rebuild(book, chapters, read) { d, t, c, ch ->
                    job.done = d
                    job.total = t
                    job.chunks = c
                    job.chars = ch
                    job.message = "已处理 $d / $t 章，$c 块，${ch} 字"
                }
                job.chunks = r.chunks
                job.chars = r.chars
                job.done = chapters.size
                job.message = "完成：${r.chunks} 块 / ${r.chars} 字 / 史评 ${r.comments} 段 / " +
                    "实体 ${r.entities} 个，耗时 ${r.millis / 1000} 秒"
            } catch (error: Throwable) {
                job.error = error.localizedMessage ?: error.toString()
                job.message = "失败：" + job.error
            } finally {
                job.running = false
                job.finishedAt = System.currentTimeMillis()
            }
        }.apply { isDaemon = true; name = "idx-" + book.name }.start()
        return job
    }
}
