package io.legado.app.help.source

import com.script.rhino.runScriptWithContext
import io.legado.app.constant.BookSourceType
import io.legado.app.constant.BookType
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.data.entities.rule.ExploreKind
import io.legado.app.ui.main.explore.ExploreAdapter.Companion.exploreInfoMapList
import io.legado.app.utils.ACache
import io.legado.app.utils.GSON
import io.legado.app.utils.InfoMap
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.fromJsonArray
import io.legado.app.utils.isJsonArray
import io.legado.app.utils.printOnDebug
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * 采用md5作为key可以在分类修改后自动重新计算,不需要手动刷新
 */

private val mutexMap by lazy { hashMapOf<String, Mutex>() }
private val exploreKindsMap by lazy { ConcurrentHashMap<String, List<ExploreKind>>() }
private val aCache by lazy { ACache.get("explore") }

private fun BookSource.getExploreKindsKey(): String {
    return MD5Utils.md5Encode(bookSourceUrl + exploreUrl)
}

private fun BookSourcePart.getExploreKindsKey(): String {
    return getBookSource()!!.getExploreKindsKey()
}

suspend fun BookSourcePart.exploreKinds(): List<ExploreKind> {
    return getBookSource()!!.exploreKinds()
}

suspend fun BookSource.exploreKinds(): List<ExploreKind> {
    val exploreKindsKey = getExploreKindsKey()
    exploreKindsMap[exploreKindsKey]?.let { return it }
    val exploreUrl = exploreUrl
    if (exploreUrl.isNullOrBlank()) {
        return emptyList()
    }
    val mutex = mutexMap[bookSourceUrl] ?: Mutex().apply { mutexMap[bookSourceUrl] = this }
    mutex.withLock {
        exploreKindsMap[exploreKindsKey]?.let { return it }
        val kinds = arrayListOf<ExploreKind>()
        withContext(Dispatchers.IO) {
            kotlin.runCatching {
                val ruleStr = when {
                    exploreUrl.startsWith("@js:", true) -> {
                        aCache.getAsString(exploreKindsKey)?.takeIf { it.isNotBlank() } ?: run {
                            val exploreInfoMap = exploreInfoMapList[bookSourceUrl] ?: InfoMap(bookSourceUrl).also {
                                exploreInfoMapList.put(bookSourceUrl, it)
                            }
                            runScriptWithContext {
                                evalJS(exploreUrl.substring(4)) {
                                    put("infoMap", exploreInfoMap)
                                }.toString().trim()
                            }.also {
                                aCache.put(exploreKindsKey, it)
                            }
                        }
                    }
                    exploreUrl.startsWith("<js>", true) -> {
                        aCache.getAsString(exploreKindsKey)?.takeIf { it.isNotBlank() } ?: run {
                            val exploreInfoMap = exploreInfoMapList[bookSourceUrl] ?: InfoMap(bookSourceUrl).also {
                                exploreInfoMapList.put(bookSourceUrl, it)
                            }
                            runScriptWithContext {
                                evalJS(exploreUrl.substring(4, exploreUrl.lastIndexOf("<"))) {
                                    put("infoMap", exploreInfoMap)
                                }.toString().trim()
                            }.also {
                                aCache.put(exploreKindsKey, it)
                            }
                        }
                    }
                    else -> exploreUrl
                }
                if (ruleStr.isJsonArray()) {
                    GSON.fromJsonArray<ExploreKind>(ruleStr).getOrThrow().let {
                        kinds.addAll(it)
                    }
                } else {
                    kinds.addAll(parseExploreKindTree(ruleStr))
                }
            }.onFailure {
                kinds.add(ExploreKind("ERROR:${it.localizedMessage}", it.stackTraceToString()))
                it.printOnDebug()
            }
        }
        exploreKindsMap[exploreKindsKey] = kinds
        return kinds
    }
}

suspend fun BookSourcePart.clearExploreKindsCache() {
    withContext(Dispatchers.IO) {
        val exploreKindsKey = getExploreKindsKey()
        aCache.remove(exploreKindsKey)
        exploreKindsMap.remove(exploreKindsKey)
    }
}

suspend fun BookSource.clearExploreKindsCache() {
    withContext(Dispatchers.IO) {
        val exploreKindsKey = getExploreKindsKey()
        aCache.remove(exploreKindsKey)
        exploreKindsMap.remove(exploreKindsKey)
    }
}

/**
 * 把纯文本发现规则解析成树。
 *
 * 语法（`>` 的个数即层级，单行 `&&` 同样适用）：
 * ```
 * 玄幻::https://a.com/x
 * >异世::https://a.com/y
 * >>少年::https://a.com/z
 * 都市::https://a.com/d
 * ```
 * - 没有 `>` 的行是一级分类；
 * - `>` 后面不写 `::url` 时，该节点就是纯分组；
 * - 标题本身要以 `>` 开头时写 `\>`；
 * - 老书源（一个 `>` 都没有）解析结果与旧逻辑完全一致，`children` 全为 null。
 *
 * 层级跳跃（如从一级直接写 `>>`）按「挂到最近父级」容错，不生成空壳节点。
 */
private val exploreKindPrefixRegex = Regex("^(>+)\\s*(.*)$")

private fun parseExploreKindTree(rule: String): List<ExploreKind> {
    class MutableKind(val title: String, val url: String?) {
        val children = mutableListOf<MutableKind>()
        fun build(): ExploreKind = ExploreKind(
            title = title,
            url = url,
            type = if (url.isNullOrBlank()) ExploreKind.Type.group else ExploreKind.Type.url,
            children = children.takeIf { it.isNotEmpty() }?.map { it.build() }
        )
    }

    val roots = mutableListOf<MutableKind>()
    val stack = ArrayDeque<MutableKind>()
    rule.split("(&&|\n)+".toRegex()).forEach { raw ->
        val line = raw.trim()
        if (line.isEmpty()) return@forEach
        val match = exploreKindPrefixRegex.find(line)
        val level = match?.groupValues?.get(1)?.length ?: 0
        val body = (match?.groupValues?.get(2) ?: line).trim()
        if (body.isEmpty()) return@forEach
        // 标题真的以 > 开头时用 \> 转义
        val text = if (body.startsWith("\\>")) body.substring(1) else body
        val cfg = text.split("::")
        val title = cfg.first().trim()
        if (title.isEmpty()) return@forEach
        val url = cfg.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
        val node = MutableKind(title, url)
        val target = level.coerceAtMost(stack.size)
        while (stack.size > target) stack.removeLast()
        if (stack.isEmpty()) roots.add(node) else stack.last().children.add(node)
        stack.addLast(node)
    }
    return roots.map { it.build() }
}

fun BookSource.exploreKindsJson(): String {
    val exploreKindsKey = getExploreKindsKey()
    return aCache.getAsString(exploreKindsKey)?.takeIf { it.isJsonArray() }
        ?: exploreUrl.takeIf { it.isJsonArray() }
        ?: ""
}

fun BookSource.getBookType(): Int {
    return when (bookSourceType) {
        BookSourceType.file -> BookType.text or BookType.webFile
        BookSourceType.image -> BookType.image
        BookSourceType.audio -> BookType.audio
        BookSourceType.video -> BookType.video
        else -> BookType.text
    }
}
