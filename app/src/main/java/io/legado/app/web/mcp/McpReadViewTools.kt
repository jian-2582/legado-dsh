package io.legado.app.web.mcp

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.view.PixelCopy
import android.view.View
import io.legado.app.help.LifecycleHelp
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.model.ReadBook
import io.legado.app.ui.book.read.ReadBookActivity
import io.legado.app.ui.book.read.page.ReadView
import io.legado.app.ui.book.read.page.entities.TextPage
import io.legado.app.utils.GSON
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import splitties.init.appCtx
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

/**
 * 让 AI「看得见」自己调完排版之后的结果。
 *
 * ## 为什么需要这一层
 * AI 改字号、行距、边距这类排版参数时，原本只能凭数值猜，改完看不到效果，
 * 于是反复失准（盲调）。而它又没法用无障碍截自己所在 App 的图，原因有两层：
 *   1. 引擎（PRoot 里的 node）与阅读 App 是**两个 uid**：node 是独立 uid，
 *      读不到 App 的私有目录；即便 app 把图写进 filesDir，引擎也拿不到。
 *   2. 无障碍/录屏属于系统级权限，同进程内也不该让它去截自己的界面。
 *
 * ## 解决思路
 * 由 **App 侧自己截图**，把图片以 MCP `ImageContent`（base64）直接塞回工具结果。
 * 这条路完全不经过文件系统，因此不受跨 uid 与 scoped storage 限制；
 * 模型拿到的是货真价实的当前页面像素，而不是文字描述。
 *
 * 同时提供 [registerLayoutMetrics]：把排版的关键量算成结构化文本。
 * 数值比看图更利于精确定位问题（哪一行溢出、每页几行、行宽是否超限），
 * 图和数值互补，缺一不可。
 *
 * ## 边界（如实告知模型）
 * - 只能截**当前正在显示的**阅读页；读者不在阅读页时返回明确提示。
 * - 截图是 App 自己的窗口内容，不含系统状态栏与通知栏。
 * - 只读能力，不改任何数据。
 */
internal object McpReadViewTools {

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

    private fun strArg(arguments: JsonObject?, key: String): String? {
        val primitive = arguments?.get(key) as? JsonPrimitive ?: return null
        return primitive.contentOrNull?.ifBlank { null }
    }

    private fun intArg(arguments: JsonObject?, key: String): Int? {
        val primitive = arguments?.get(key) as? JsonPrimitive ?: return null
        return primitive.content.trim().toIntOrNull()
    }

    fun register(server: Server) {
        registerRenderView(server)
        registerLayoutMetrics(server)
    }

    // ------------------------------------------------------------ 1. 截图回传

    /**
     * 把阅读页当前画面截成 PNG，以 ImageContent 交给模型。
     *
     * 优先用 PixelCopy：它能拿到硬件渲染下的真实像素；
     * 旧系统或取不到窗口时回退到 View.draw(Canvas)，保证总能出图。
     */
    private fun registerRenderView(server: Server) {
        server.addTool(
            name = "legado_render_view",
            description = "读取读者**此刻正在看的阅读页画面**：手机阅读页返回 PNG，网页阅读页返回当前可见阅读区域的真实 PNG 截图与度量。" +
                "调完字号/行距/边距/字体/翻页动画之后，用本工具确认实际观感，不要凭数值猜。" +
                "需要精确判断溢出、每页行数时配合 legado_layout_metrics 一起看。" +
                "只截 App 自己的阅读窗口（不含系统状态栏/通知栏）；读者不在阅读页时会明确提示。" +
                "**图片是一次性的**：App 侧不落盘、不缓存，编码成 base64 交给本次工具结果后立刻回收位图；" +
                "它只存在于这一轮对话里。请在同一轮里就把结论看完，不要指望之后还能重新查看同一张图；" +
                "要再看请重新调用（每次都是当前实时画面）。" +
                "可选 maxWidth 控制返回图宽（默认 720；网页快照会自动缩小以控制传输大小）。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("maxWidth", intProp("返回图片的最大宽度像素，默认 720；网页端为保证可传输会自动压缩"))
                },
                required = emptyList(),
            ),
            toolAnnotations = readToolAnnotations,
        ) { request ->
            try {
                val maxWidth = intArg(request.arguments, "maxWidth") ?: 720
                val reader = McpReaderContext.current()
                if (reader?.isWeb == true) {
                    val result = McpReaderContext.command(reader, "view", action = "render", maxWidth = maxWidth.coerceIn(160, 1200))
                        ?: return@addTool err("网页阅读视图暂未响应，请确认网页阅读页与 DSH 仍保持连接。")
                    if (!result.success) return@addTool err(result.message)
                    val payload = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(result.value.orEmpty()).jsonObject }
                        .getOrElse { return@addTool err("网页截图响应格式无效：${it.localizedMessage}") }
                    val imageData = payload["data"]?.jsonPrimitive?.contentOrNull
                        ?: return@addTool err("网页阅读页没有返回截图数据")
                    val mimeType = payload["mimeType"]?.jsonPrimitive?.contentOrNull ?: "image/png"
                    if (mimeType != "image/png" || imageData.length > 190_000) return@addTool err("网页截图格式或大小无效")
                    val caption = "${result.message}\n" + McpFormat.toPrettyJson(payload["metrics"] ?: buildJsonObject { })
                    return@addTool CallToolResult(content = listOf(
                        TextContent(caption),
                        ImageContent(data = imageData, mimeType = mimeType),
                    ))
                }
                val (activity, isForeground) = resolveReadActivity()
                    ?: return@addTool err(
                        "读者此刻没有打开任何阅读页，无法截图。" +
                            "请先让读者在应用内打开一本书（阅读页必须曾创建过）；" +
                            "若只是想看排版参数，用 legado_read_config get。"
                    )
                val readView = readViewOf(activity)
                    ?: return@addTool err("阅读页还没准备好（视图未就绪），请稍后再试。")

                // 位图与 base64 都是「用完即弃」：不写文件、不存静态字段、不留缓存。
                // 整个流程包在 useShot 里，任何分支失败都保证回收，避免像素缓冲区滞留在内存里。
                val encoded = withContext(Dispatchers.Main) {
                    captureView(readView, maxWidth, preferPixelCopy = isForeground)?.let { bitmap ->
                        try {
                            encodePngBase64(bitmap)?.let { data ->
                                EncodedShot(data, bitmap.width, bitmap.height)
                            }
                        } finally {
                            if (!bitmap.isRecycled) bitmap.recycle()
                        }
                    }
                } ?: return@addTool err("截图失败：视图尚未绘制或尺寸为 0，请稍后再试。")

                val chapter = ReadBook.curTextChapter?.chapter
                val caption = buildString {
                    appendLine(
                        if (isForeground) "已截取阅读页当前画面（${encoded.width}×${encoded.height} 像素，PNG）。"
                        else "阅读页当前在后台（读者已切到 AI 界面），以下是从它自己的 View 树重绘出的画面" +
                            "（${encoded.width}×${encoded.height} 像素，PNG）—— 版式与排版参数一致，但不会包含悬浮动画等非绘制层。"
                    )
                    ReadBook.book?.let { appendLine("书名：${it.name}") }
                    chapter?.let {
                        appendLine("章节：[${it.index}] ${it.title}")
                    }
                    appendLine("章内位置：${ReadBook.durChapterPos}")
                    appendLine("以下是真实渲染结果，请据此判断排版是否合意。")
                    append("本图是一次性快照：App 侧不落盘、不缓存，位图已在返回前回收。")
                }
                CallToolResult(
                    content = listOf(
                        TextContent(caption),
                        ImageContent(data = encoded.base64, mimeType = "image/png"),
                    )
                )
            } catch (error: Exception) {
                err("截图失败：${error.localizedMessage ?: error.toString()}")
            }
        }
    }

    /** 一次截图产物：只有 base64 与尺寸，位图本身在生成它之后立即回收。 */
    private class EncodedShot(val base64: String, val width: Int, val height: Int)

    // ------------------------------------------------------------ 2. 排版度量

    /**
     * 把当前页的排版算成结构化数值。
     *
     * 这些量是「眼睛」之外的尺子：模型能据此判断
     * 每页行数是否过少（字号过大）、行宽是否过窄（边距过大）、
     * 是否有行溢出（exceed）、标题与正文比例是否失衡。
     */
    private fun registerLayoutMetrics(server: Server) {
        server.addTool(
            name = "legado_layout_metrics",
            description = "读取当前阅读页的**排版度量**：手机端返回分页行数据；网页端返回可见区域宽高、滚动位置、字号、行距与页面文字。" +
                "页边距、标题行、以及是否有行溢出标记（exceed）。" +
                "调排版前先取一次基线，调完再取一次对比，比凭感觉更准；" +
                "配合 legado_render_view 看实际画面。只读，不改任何配置。",
            inputSchema = ToolSchema(
                properties = buildJsonObject { },
                required = emptyList(),
            ),
            toolAnnotations = readToolAnnotations,
        ) { _ ->
            try {
                val reader = McpReaderContext.current()
                if (reader?.isWeb == true) {
                    val result = McpReaderContext.command(reader, "view", action = "metrics")
                        ?: return@addTool err("网页阅读视图暂未响应，请确认网页阅读页与 DSH 仍保持连接。")
                    if (!result.success) return@addTool err(result.message)
                    return@addTool ok(result.value.orEmpty())
                }
                val (activity, _) = resolveReadActivity()
                    ?: return@addTool err(
                        "读者此刻没有打开任何阅读页，取不到页面度量。可先用 legado_read_config get 看配置值。"
                    )
                val readView = readViewOf(activity)
                    ?: return@addTool err("阅读页还没准备好（视图未就绪），请稍后再试。")

                val metrics = withContext(Dispatchers.Main) { collectMetrics(readView) }
                ok(McpFormat.toPrettyJson(metrics))
            } catch (error: Exception) {
                err("读取排版度量失败：${error.localizedMessage ?: error.toString()}")
            }
        }
    }

    // ------------------------------------------------------------ 内部实现

    /**
     * 找到阅读页，并告诉调用方它在前台还是后台。
     *
     * 后台是**常态**，不是异常：读者从阅读页点进 AI 界面后，阅读页 onPause，
     * 栈顶变成 AI 界面，但阅读页的 View 树仍在内存里 —— 这正是「AI 要看自己改的排版」
     * 这一场景最常见的情形，必须支持，否则每次都得让读者手动退回阅读页。
     *
     * 返回 null 只代表「这次进程里根本没打开过阅读页」。
     */
    private fun resolveReadActivity(): Pair<ReadBookActivity, Boolean>? {
        val top = LifecycleHelp.getTopActivity()
        if (top is ReadBookActivity) return top to true
        // 前台不是阅读页：从全栈里找仍存活（可能已 paused）的那个
        val alive = LifecycleHelp.findActivity(ReadBookActivity::class.java) as? ReadBookActivity
        return alive?.let { it to false }
    }

    private fun readViewOf(activity: ReadBookActivity): ReadView? =
        runCatching {
            activity.findViewById<ReadView>(io.legado.app.R.id.read_view)
        }.getOrNull()

    /**
     * 截取一个 View 的当前像素。
     *
     * PixelCopy 需要窗口已 attach；失败时回退到软件绘制，
     * 两条路都拿不到就返回 null，由调用方给出明确提示，不假装成功。
     */
    /**
     * 截取一个 View 的当前像素（调用方负责 recycle）。
     *
     * 内存纪律：这里每个失败分支都必须先 recycle 再返回 null。
     * 一帧阅读页在 1080×2400 上约 10 MB（ARGB_8888），
     * 若失败时把位图丢掉不管，反复调用就会把像素缓冲区堆在堆外内存里，
     * 直到 GC 才释放 —— 这正是「截图用完没用、却一直占着内存」的根源。
     */
    private suspend fun captureView(
        view: View,
        maxWidth: Int,
        preferPixelCopy: Boolean = true,
    ): Bitmap? {
        if (view.width <= 0 || view.height <= 0) return null
        // 阅读页在后台时 PixelCopy.request 会因窗口不可见而失败/超时，
        // 直接用 View.draw 重绘它的 View 树，得到的就是离开时那套版式的真实渲染。
        val raw = if (preferPixelCopy) {
            captureWithPixelCopy(view) ?: captureWithDraw(view)
        } else {
            captureWithDraw(view) ?: captureWithPixelCopy(view)
        } ?: return null
        if (maxWidth <= 0 || raw.width <= maxWidth) return raw
        val ratio = maxWidth.toFloat() / raw.width
        val targetH = (raw.height * ratio).toInt().coerceAtLeast(1)
        val scaled = runCatching {
            Bitmap.createScaledBitmap(raw, maxWidth, targetH, true)
        }.getOrNull()
        // 缩放失败或原样返回时继续用 raw；成功换出小图后立刻回收原图，避免两份像素同时驻留
        if (scaled == null || scaled === raw) return raw
        raw.recycle()
        return scaled
    }

    private suspend fun captureWithPixelCopy(view: View): Bitmap? {
        val window = (view.context as? android.app.Activity)?.window ?: return null
        if (!view.isAttachedToWindow) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        val bitmap = runCatching {
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        }.getOrNull() ?: return null

        // useBitmap 保证位图恰好被处置一次：成功交出，失败就地回收。
        var handedOff = false
        val result = runCatching {
            suspendCancellableCoroutine { cont ->
                PixelCopy.request(
                    window,
                    android.graphics.Rect(0, 0, view.width, view.height),
                    bitmap,
                    { status ->
                        val success = status == PixelCopy.SUCCESS
                        if (!success) runCatching { bitmap.recycle() }
                        else handedOff = true
                        if (cont.isActive) cont.resume(if (success) bitmap else null)
                    },
                    android.os.Handler(android.os.Looper.getMainLooper()),
                )
            }
        }.getOrNull()
        if (!handedOff) runCatching { if (!bitmap.isRecycled) bitmap.recycle() }
        return result
    }

    private fun captureWithDraw(view: View): Bitmap? {
        val bitmap = runCatching {
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        }.getOrNull() ?: return null
        return runCatching {
            view.draw(Canvas(bitmap))
            bitmap
        }.getOrElse {
            runCatching { bitmap.recycle() }
            null
        }
    }

    /** 编码为 base64；调用方随后立即 recycle 位图，这里不持有任何引用。 */
    private fun encodePngBase64(bitmap: Bitmap): String? = runCatching {
        val bytes = ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
        android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
    }.getOrNull()

    private fun collectMetrics(readView: ReadView): Map<String, Any?> {
        val page = readView.curPage.textPage as? TextPage
        val lines = page?.lines.orEmpty()
        val bodyLines = lines.filter { !it.isTitle && !it.isImage }
        val titleLines = lines.filter { it.isTitle }
        val exceedLines = lines.withIndex()
            .filter { it.value.exceed }
            .map { it.index }
        val lineHeights = bodyLines.mapNotNull { line ->
            val h = line.lineBottom - line.lineTop
            if (h > 0f) h else null
        }
        val charPerLine = bodyLines.mapNotNull { line ->
            line.text.length.takeIf { it > 0 }
        }
        return linkedMapOf(
            "注" to "当前显示页的实测值；改排版后可再取一次对比",
            "书名" to ReadBook.book?.name,
            "章节" to ReadBook.curTextChapter?.chapter?.let { "[${it.index}] ${it.title}" },
            "渲染尺寸px" to linkedMapOf(
                "视图宽" to readView.width,
                "视图高" to readView.height,
                "页面高" to page?.height,
            ),
            "排版配置" to linkedMapOf(
                "字号textSize" to ReadBookConfig.textSize,
                "字距letterSpacing" to ReadBookConfig.letterSpacing,
                "行距lineSpacingExtra" to ReadBookConfig.lineSpacingExtra,
                "段距paragraphSpacing" to ReadBookConfig.paragraphSpacing,
                "标题字号titleSize" to ReadBookConfig.titleSize,
                "标题模式titleMode" to ReadBookConfig.titleMode,
                "首行缩进paragraphIndent" to ReadBookConfig.paragraphIndent,
                "左内边距" to ReadBookConfig.paddingLeft,
                "右内边距" to ReadBookConfig.paddingRight,
                "上内边距" to ReadBookConfig.paddingTop,
                "下内边距" to ReadBookConfig.paddingBottom,
                "翻页动画pageAnim" to ReadBookConfig.pageAnim,
                "背景透明度bgAlpha" to ReadBookConfig.bgAlpha,
                "夜间模式" to AppConfig.isNightTheme,
            ),
            "本页统计" to linkedMapOf(
                "总行数" to lines.size,
                "正文行数" to bodyLines.size,
                "标题行数" to titleLines.size,
                "本页字数" to (page?.charSize ?: 0),
                "段落数" to bodyLines.map { it.paragraphNum }.distinct().size,
                "行高均值px" to lineHeights.takeIf { it.isNotEmpty() }?.average()?.toInt(),
                "行高范围px" to if (lineHeights.isEmpty()) null
                else "${lineHeights.min().toInt()}~${lineHeights.max().toInt()}",
                "每行字数均值" to charPerLine.takeIf { it.isNotEmpty() }?.average()?.toInt(),
                "每行字数范围" to if (charPerLine.isEmpty()) null
                else "${charPerLine.min()}~${charPerLine.max()}",
                "溢出标记行号" to excludeEmpty(exceedLines),
                "溢出标记数" to exceedLines.size,
                "首行缩进px" to bodyLines.firstOrNull()?.indentWidth,
            ),
            "行宽推断" to lineWidthHint(readView, bodyLines.size, charPerLine),
        )
    }

    private fun excludeEmpty(list: List<Int>): List<Int>? = list.takeIf { it.isNotEmpty() }

    /**
     * 由「视图宽 - 左右内边距」与「每行字数」反推每字可用宽度，
     * 用来判断字号是否被边距挤得过窄。
     */
    private fun lineWidthHint(
        readView: ReadView,
        bodyLineCount: Int,
        charPerLine: List<Int>,
    ): Map<String, Any?>? {
        if (charPerLine.isEmpty()) return null
        val usable = readView.width -
            ReadBookConfig.paddingLeft - ReadBookConfig.paddingRight
        if (usable <= 0) return null
        val avgChars = charPerLine.average()
        val perChar = usable / avgChars
        return linkedMapOf(
            "可用宽度px" to usable,
            "每字均宽px" to perChar.toInt(),
            "推断可容行数" to if (bodyLineCount > 0) {
                (readView.height /
                    (ReadBookConfig.textSize + ReadBookConfig.lineSpacingExtra)
                    .coerceAtLeast(1))
            } else null,
            "提示" to when {
                avgChars < 12 -> "每行字数偏少，可能是字号过大或左右边距过宽"
                avgChars > 30 -> "每行字数偏多，阅读时视线跨度可能偏长"
                else -> "每行字数在常见区间"
            },
        )
    }
}