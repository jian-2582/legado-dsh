package io.legado.app.web.mcp

import android.os.Environment
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.BookHelp
import splitties.init.appCtx
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * AI 改写的备份、快照与固化导出。
 *
 * 关键边界：v16 及更早把 `.aibak` 放进 `book_cache/<book>/`，而「清除缓存」会删掉
 * 整个目录 —— 改写稿与原稿备份一起消失且不可逆。v17 起所有备份迁到与 book_cache
 * 平级的 `ai_backup/<book>/`，清缓存删不到；同时保留旧目录的读取兜底，兼容已有备份。
 *
 * 四类数据：
 * - `.aibak`：首次写入前的原稿，只写一次，绝不覆盖（revert 到最初）。
 * - `.aiprev`：每次写入前的当前正文，可覆盖（revert 撤销上一步）。
 * - `.step_NNNN.aibak`：v17.2 起每次写入**后**追加的一份版本快照，只增不减，
 *   可用 revert_* 的 to=step:N 回到中间任意一版（连改 5 次也不丢中间稿）。
 * - 快照 / 固化导出：写到 Documents，清缓存与备份 zip 都碰不到。
 */
internal object McpBackup {

    const val ORIGINAL_SUFFIX = ".aibak"
    const val PREVIOUS_SUFFIX = ".aiprev"
    /** 版本栈文件名：`<章缓存名>.step_0001.aibak`。 */
    private const val STEP_MARK = ".step_"
    private const val STEP_SUFFIX = ".aibak"
    private val STEP_RE = Regex("""\.step_(\d{4,})\.aibak${'$'}""")

    data class StepInfo(
        val step: Int,
        val length: Int,
        val hash: String,
        val timeMillis: Long,
        val path: String,
    )

    /** 与 book_cache 平级，绝不在清除缓存的范围内。 */
    private val root: File
        get() {
            val cacheDir = File(BookHelp.cachePath)
            val parent = cacheDir.parentFile ?: cacheDir
            return File(parent, "ai_backup")
        }

    fun dirFor(book: Book): File = File(root, book.getFolderName())

    /** 章节缓存所在目录（也是 v16 及更早的备份所在目录）。 */
    private fun legacyDirFor(book: Book): File = File(BookHelp.cachePath, book.getFolderName())

    fun fileFor(book: Book, chapter: BookChapter, suffix: String): File =
        File(dirFor(book), chapter.getFileName() + suffix)

    private fun legacyFileFor(book: Book, chapter: BookChapter, suffix: String): File =
        File(legacyDirFor(book), chapter.getFileName() + suffix)

    /** 新目录优先，旧目录兜底。 */
    fun findBackup(book: Book, chapter: BookChapter, suffix: String): File? {
        val fresh = fileFor(book, chapter, suffix)
        if (fresh.isFile) return fresh
        return legacyFileFor(book, chapter, suffix).takeIf { it.isFile }
    }

    fun readBackup(book: Book, chapter: BookChapter, suffix: String): String? = runCatching {
        findBackup(book, chapter, suffix)?.readText()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    /** 直接读缓存文件，不经过 BookHelp.getContent（后者对本地书会回落到源文件并顺手写缓存）。 */
    fun cachedText(book: Book, chapter: BookChapter): String? = runCatching {
        File(legacyDirFor(book), chapter.getFileName())
            .takeIf { it.isFile }?.readText()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    /** 每次写入前调用：首次原稿只留一份，同时把「写入前的当前正文」存成上一版。 */
    fun beforeWrite(book: Book, chapter: BookChapter, current: String?) {
        if (current.isNullOrEmpty()) return
        runCatching {
            val dir = dirFor(book)
            dir.mkdirs()
            val original = fileFor(book, chapter, ORIGINAL_SUFFIX)
            if (!original.exists() && findBackup(book, chapter, ORIGINAL_SUFFIX) == null) {
                original.writeText(current)
            }
            fileFor(book, chapter, PREVIOUS_SUFFIX).writeText(current)
        }
    }

    /** 列出某章的版本栈（写入后的各版正文），按 step 升序。 */
    fun listSteps(book: Book, chapter: BookChapter): List<StepInfo> {
        val prefix = chapter.getFileName() + STEP_MARK
        val dir = dirFor(book)
        return (dir.listFiles()?.filter { it.isFile && it.name.startsWith(prefix) } ?: emptyList())
            .mapNotNull { file ->
                val step = STEP_RE.find(file.name)?.groupValues?.get(1)?.toIntOrNull()
                    ?: return@mapNotNull null
                val text = try {
                    file.readText()
                } catch (error: Exception) {
                    return@mapNotNull null
                }
                StepInfo(
                    step = step,
                    length = text.length, // 字符数，不是字节数；中文按 UTF-8 会差 3 倍
                    hash = McpWriteGuard.hash(text),
                    timeMillis = file.lastModified(),
                    path = file.absolutePath,
                )
            }.sortedBy { it.step }
    }

    /** 只扫文件名取最大 step，绝不读全文——每次写入都会调它，大书也不能卡。 */
    private fun maxStep(book: Book, chapter: BookChapter): Int {
        val prefix = chapter.getFileName() + STEP_MARK
        return dirFor(book).listFiles()?.filter { it.isFile && it.name.startsWith(prefix) }
            ?.mapNotNull { STEP_RE.find(it.name)?.groupValues?.get(1)?.toIntOrNull() }
            ?.maxOrNull() ?: 0
    }

    /** 进程内 step 序号缓存：批量写几千章时不必每章都把备份目录重扫一遍。 */
    private val stepSeq = HashMap<String, Int>()

    /** 写入成功后追加一版快照；返回本次 step 号。只增不减，不覆盖任何旧版。 */
    fun recordStep(book: Book, chapter: BookChapter, text: String): Int {
        val dir = dirFor(book)
        dir.mkdirs()
        val key = book.getFolderName() + "/" + chapter.getFileName()
        // 首次按磁盘现状初始化；之后自增。章名/章序变了 key 就变，会重新核对磁盘。
        val next = synchronized(stepSeq) {
            val n = (stepSeq[key] ?: maxStep(book, chapter)) + 1
            stepSeq[key] = n
            n
        }
        val file = File(dir, chapter.getFileName() + STEP_MARK +
            next.toString().padStart(4, '0') + STEP_SUFFIX)
        file.writeText(text)
        return next
    }

    fun readStep(book: Book, chapter: BookChapter, step: Int): String? = runCatching {
        File(
            dirFor(book),
            chapter.getFileName() + STEP_MARK + step.toString().padStart(4, '0') + STEP_SUFFIX,
        ).takeIf { it.isFile }?.readText()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    data class ChangeInfo(
        val index: Int,
        val title: String,
        val originalLen: Int,
        val currentLen: Int,
        val hasPrevious: Boolean,
        val stepCount: Int,
        val backupPath: String,
    )

    /** 只扫备份目录，不触发本地书回落，避免为几百章凭空写缓存。 */
    fun listChanges(book: Book, chapters: List<BookChapter>): List<ChangeInfo> {
        val byIndex = chapters.associateBy { it.index }
        val seen = mutableSetOf<Int>()
        val out = mutableListOf<ChangeInfo>()
        // 一次扫描统计版本栈数量，避免每章再扫一遍目录
        val stepCounts = mutableMapOf<Int, Int>()
        for (dir in listOf(dirFor(book), legacyDirFor(book))) {
            dir.listFiles()?.forEach { file ->
                if (!STEP_RE.containsMatchIn(file.name)) return@forEach
                val idx = file.name.substringBefore('-').toIntOrNull() ?: return@forEach
                stepCounts[idx] = (stepCounts[idx] ?: 0) + 1
            }
        }
        for (dir in listOf(dirFor(book), legacyDirFor(book))) {
            dir.listFiles()?.forEach { file ->
                if (!file.name.endsWith(ORIGINAL_SUFFIX)) return@forEach
                if (STEP_RE.containsMatchIn(file.name)) return@forEach
                val index = file.name.substringBefore('-').toIntOrNull() ?: return@forEach
                if (!seen.add(index)) return@forEach
                val chapter = byIndex[index] ?: return@forEach
                out.add(
                    ChangeInfo(
                        index = index,
                        title = chapter.title,
                        originalLen = runCatching { file.readText().length }.getOrDefault(0),
                        // -1 表示章节缓存已被清掉；打印时不能显示成「0 字」让人以为书空了
                        currentLen = cachedText(book, chapter)?.length ?: -1,
                        hasPrevious = findBackup(book, chapter, PREVIOUS_SUFFIX) != null,
                        stepCount = stepCounts[index] ?: 0,
                        backupPath = file.absolutePath,
                    )
                )
            }
        }
        return out.sortedBy { it.index }
    }

    /** 清缓存前把「原稿 + 当前改写稿」导出成可人工恢复的快照。 */
    fun snapshotBeforeClear(book: Book, chapters: List<BookChapter>): String {
        val entries = chapters.mapNotNull { chapter ->
            val original = readBackup(book, chapter, ORIGINAL_SUFFIX) ?: return@mapNotNull null
            val current = cachedText(book, chapter) ?: return@mapNotNull null
            chapter to (original to current)
        }
        if (entries.isEmpty()) {
            return "本书没有 AI 改写备份，清缓存不会丢失改写稿。"
        }
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date())
        val safe = book.name.replace(Regex("""[/\\:*?"<>|]"""), "_").take(50).ifBlank { "book" }
        val target = File(documentsDir(), "$safe-改写快照-$ts.txt")
        target.writeText(buildString {
            appendLine("# 《${book.name}》 ${book.author}")
            appendLine("# bookUrl=${book.bookUrl}")
            appendLine("# 清缓存前自动快照 · 共 ${entries.size} 章")
            appendLine("# 每章依次列出【原稿】与【当前改写稿】，可人工比对恢复")
            entries.forEach { (chapter, pair) ->
                appendLine("\n===== [${chapter.index}] ${chapter.title} =====")
                appendLine("----- 原稿（${pair.first.length} 字） -----")
                appendLine(pair.first)
                appendLine("----- 当前改写稿（${pair.second.length} 字） -----")
                appendLine(pair.second)
            }
        }, Charsets.UTF_8)
        return "已导出改写快照：${target.absolutePath}（${entries.size} 章，含原稿与改写稿）"
    }

    /** 把改写固化成独立文件。永不覆盖原书，也不覆盖同名旧导出。 */
    fun materialize(
        book: Book,
        chapters: List<BookChapter>,
        format: String,
        fileName: String,
    ): String {
        val epub = format.equals("epub", ignoreCase = true)
        val ext = if (epub) "epub" else "txt"
        val base = fileName.ifBlank { book.name + "-改写版" }
            .replace(Regex("""[/\\:*?"<>|]"""), "_").take(70).ifBlank { "rewrite" }
        val dir = documentsDir()
        var target = File(dir, "$base.$ext")
        var n = 1
        while (target.exists()) {
            target = File(dir, "$base-$n.$ext")
            n++
        }
        val bodies = chapters.map { chapter ->
            chapter to (cachedText(book, chapter) ?: BookHelp.getContent(book, chapter) ?: "")
        }
        val present = bodies.count { it.second.isNotEmpty() }
        if (epub) writeEpub(target, book, bodies) else writeTxt(target, book, bodies)
        return buildString {
            appendLine("已固化导出：${target.absolutePath}")
            appendLine("格式：$ext；目录 ${bodies.size} 章，其中有正文 $present 章")
            appendLine("大小：${target.length()} 字节")
            appendLine("原书文件未改动；同名旧导出不会被覆盖。")
            if (epub) {
                appendLine("注意：这是按改写正文新建的纯文本 EPUB，不含原书封面/图片/样式/字体，")
                append("适合把改写文字永久带走后重新导入书架。")
            } else {
                append("提示：备份 zip 不含章节缓存，要长期保存改写请保留这个导出文件。")
            }
        }
    }

    private fun documentsDir(): File =
        appCtx.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: appCtx.filesDir

    private fun writeTxt(target: File, book: Book, bodies: List<Pair<BookChapter, String>>) {
        target.writeText(buildString {
            appendLine("《${book.name}》")
            appendLine("作者：${book.author}")
            appendLine("导出说明：正文取自章节缓存，含 AI 改写；未缓存章节回落到原稿。")
            bodies.forEach { (chapter, text) ->
                appendLine()
                appendLine("===== [${chapter.index}] ${chapter.title} =====")
                appendLine()
                if (text.isEmpty()) appendLine("（本章正文不可用）") else appendLine(text)
            }
        }, Charsets.UTF_8)
    }

    /**
     * 生成一份全新的、最小可用的 EPUB 2（纯文本）。
     * 刻意不原位改写原 EPUB：EpubFile 的章节正文是跨多个 XHTML、按 fragmentId
     * 切分后再格式化的片段，写回原 ZIP 必然破坏结构。新建包才不会毁书。
     */
    private fun writeEpub(target: File, book: Book, bodies: List<Pair<BookChapter, String>>) {
        val uid = "urn:uuid:" + UUID.randomUUID()
        val files = bodies.indices.map { "ch%05d.xhtml".format(it + 1) }
        ZipOutputStream(target.outputStream().buffered()).use { zip ->
            val mimetype = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            val stored = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mimetype.size.toLong()
                compressedSize = mimetype.size.toLong()
                crc = CRC32().apply { update(mimetype) }.value
            }
            zip.putNextEntry(stored)
            zip.write(mimetype)
            zip.closeEntry()

            zip.putText(
                "META-INF/container.xml",
                """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
<rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
</container>""",
            )
            zip.putText("OEBPS/content.opf", buildString {
                appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
                appendLine("""<package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="BookId">""")
                appendLine("""<metadata xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:opf="http://www.idpf.org/2007/opf">""")
                appendLine("<dc:title>${xml(book.name)}</dc:title>")
                appendLine("<dc:creator>${xml(book.author)}</dc:creator>")
                appendLine("<dc:language>zh-CN</dc:language>")
                appendLine("<dc:identifier id=\"BookId\">$uid</dc:identifier>")
                appendLine("</metadata><manifest>")
                appendLine("""<item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>""")
                files.forEachIndexed { i, f ->
                    appendLine("""<item id="ch$i" href="$f" media-type="application/xhtml+xml"/>""")
                }
                appendLine("</manifest>")
                appendLine("""<spine toc="ncx">""")
                files.indices.forEach { i -> appendLine("""<itemref idref="ch$i"/>""") }
                appendLine("</spine></package>")
            })
            zip.putText("OEBPS/toc.ncx", buildString {
                appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
                appendLine("""<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">""")
                appendLine("<head><meta name=\"dtb:uid\" content=\"$uid\"/></head>")
                appendLine("<docTitle><text>${xml(book.name)}</text></docTitle>")
                appendLine("<navMap>")
                bodies.forEachIndexed { i, (chapter, _) ->
                    appendLine("""<navPoint id="nav$i" playOrder="${i + 1}">""")
                    appendLine("<navLabel><text>${xml(chapter.title)}</text></navLabel>")
                    appendLine("""<content src="${files[i]}"/></navPoint>""")
                }
                appendLine("</navMap></ncx>")
            })
            bodies.forEachIndexed { i, (chapter, text) ->
                val paras = plainText(text).lines().filter { it.isNotBlank() }
                zip.putText("OEBPS/${files[i]}", buildString {
                    appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
                    appendLine("""<html xmlns="http://www.w3.org/1999/xhtml" xml:lang="zh-CN"><head><title>${xml(chapter.title)}</title></head><body>""")
                    appendLine("<h1>${xml(chapter.title)}</h1>")
                    if (paras.isEmpty()) appendLine("<p>（本章正文不可用）</p>")
                    else paras.forEach { appendLine("<p>${xml(it)}</p>") }
                    appendLine("</body></html>")
                })
            }
        }
    }

    private fun ZipOutputStream.putText(path: String, text: String) {
        putNextEntry(ZipEntry(path))
        write(text.toByteArray(Charsets.UTF_8))
        closeEntry()
    }

    /** 把 XHTML 片段降成纯文本，再按行拆段落；图片/样式会丢，但绝不会产出坏 XML。 */
    private fun plainText(html: String): String = html
        .replace(Regex("""<[^>]*>"""), "\n")
        .replace("&nbsp;", " ").replace("&amp;", "&")
        .replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&#39;", "'")
        .lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")

    private fun xml(text: String): String = text
        .replace("&", "&amp;").replace("<", "&lt;")
        .replace(">", "&gt;").replace("\"", "&quot;")

    /**
     * 章序 / 章名变化后迁移缓存与备份文件。
     * getFileName() = index + titleMD5(title)，两者任一变化都会让缓存对不上号。
     * 两阶段重命名（全部先搬去临时名）避免 1→2、2→3 这类链式覆盖。
     */
    fun migrateCacheFiles(
        book: Book,
        oldList: List<BookChapter>,
        newList: List<BookChapter>,
    ): Pair<Int, Int> {
        val cacheDir = legacyDirFor(book)
        val backupDir = dirFor(book)
        val byUrl = oldList.associateBy { it.url }
        val jobs = mutableListOf<Pair<File, File>>()
        for (newChapter in newList) {
            val oldChapter = byUrl[newChapter.url] ?: continue
            val oldName = oldChapter.getFileName()
            val newName = newChapter.getFileName()
            if (oldName == newName) continue
            // 后缀按实际文件动态收集：v17.2 的版本栈是 .step_NNNN.aibak，
            // 数量不固定，写死两张后缀表会把中间版本留在旧章名下、回退时找不到。
            val cacheSuffixes = mutableSetOf("", ".resources", ".reversed", ORIGINAL_SUFFIX, PREVIOUS_SUFFIX)
            val backupSuffixes = mutableSetOf(ORIGINAL_SUFFIX, PREVIOUS_SUFFIX)
            cacheDir.listFiles()?.filter { it.isFile && it.name.startsWith(oldName) }?.forEach {
                val suffix = it.name.removePrefix(oldName)
                if (suffix.isEmpty() || suffix.startsWith(".")) cacheSuffixes.add(suffix)
            }
            backupDir.listFiles()?.filter { it.isFile && it.name.startsWith(oldName) }?.forEach {
                val suffix = it.name.removePrefix(oldName)
                if (suffix.startsWith(".")) backupSuffixes.add(suffix)
            }
            cacheSuffixes.forEach { suffix ->
                val src = File(cacheDir, oldName + suffix)
                if (src.isFile) jobs.add(src to File(cacheDir, newName + suffix))
            }
            backupSuffixes.forEach { suffix ->
                val src = File(backupDir, oldName + suffix)
                if (src.isFile) jobs.add(src to File(backupDir, newName + suffix))
            }
        }
        if (jobs.isEmpty()) return 0 to 0
        val staged = jobs.mapIndexed { i, (src, dst) ->
            val tmp = File(src.parentFile, ".mig_${i}_${System.nanoTime()}")
            runCatching { src.renameTo(tmp) }
            tmp to dst
        }
        var moved = 0
        var kept = 0
        staged.forEach { (tmp, dst) ->
            if (!tmp.isFile) return@forEach
            // 目标名已被占用时不覆盖、更不删除：另起 .mig_keep_* 保留，
            // 交还人工核对。宁可留下多余文件，也不能丢 AI 改写正文。
            val conflict = dst.exists()
            val target = if (conflict) {
                File(dst.parentFile, dst.name + ".mig_keep_" + System.nanoTime())
            } else dst
            if (runCatching { tmp.renameTo(target) }.getOrDefault(false)) {
                if (conflict) kept++ else moved++
            } else {
                runCatching {
                    target.writeText(tmp.readText())
                    tmp.delete()
                    kept++
                }
            }
        }
        // moved = 正常迁移数，kept = 冲突另存数
        return moved to kept
    }
}
