package io.legado.app.help.book

import android.content.Context
import splitties.init.appCtx

/**
 * 「目录已被外部通道接管」的持久化登记。
 *
 * 网络书的目录原本由书源解析：App 打开阅读页 / 书籍详情页、收到
 * [io.legado.app.constant.EventBus.REFRESH_BOOK_TOC]、或走 /refreshToc 时，
 * 都会联网重拉目录并 `delByBook()` 覆盖 chapters 表。
 * AI 通道（legado_expand_book / legado_edit_toc / legado_batch_edit_toc）
 * 刚建好的章节会被这一次刷新当场冲掉 —— 这就是「正文改了、目录还是 1 章」的根因。
 *
 * 登记过的 bookUrl：所有自动目录刷新一律改为「从数据库重载」。网络书不再联网，
 * 本地书（尤其 TXT）也不再从源文件重新解析，以免覆盖 DSH 接管后的章节边界。
 * 要恢复源文件/书源目录，显式调 `legado_toc_lock action=unlock` 后再刷新目录。
 *
 * 用独立 SharedPreferences 文件而不是 AppConfig 的偏好键，避免与备份/恢复、
 * 用户设置混在一起；bookUrl 里可能含换行以外的任意字符，这里按 \n 分隔，
 * 与 URL 字符集不冲突。
 */
object TocLock {
    private const val PREF = "mcp_toc_lock"
    private const val KEY = "bookUrls"

    private val sp by lazy {
        appCtx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
    }

    @Synchronized
    fun all(): Set<String> = sp.getString(KEY, "").orEmpty()
        .split('\n')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toSet()

    fun isLocked(bookUrl: String): Boolean =
        bookUrl.isNotEmpty() && bookUrl in all()

    @Synchronized
    fun lock(bookUrl: String) {
        if (bookUrl.isEmpty()) return
        val set = all().toMutableSet()
        if (set.add(bookUrl)) {
            sp.edit().putString(KEY, set.joinToString("\n")).apply()
        }
    }

    @Synchronized
    fun unlock(bookUrl: String): Boolean {
        val set = all().toMutableSet()
        if (!set.remove(bookUrl)) return false
        sp.edit().putString(KEY, set.joinToString("\n")).apply()
        return true
    }
}
