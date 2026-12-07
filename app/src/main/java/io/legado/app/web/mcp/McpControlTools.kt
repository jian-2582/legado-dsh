package io.legado.app.web.mcp

import io.legado.app.api.ReturnData
import io.legado.app.api.controller.BookController
import io.legado.app.api.controller.BookSourceCheckController
import io.legado.app.api.controller.BookSourceController
import io.legado.app.api.controller.HttpLogController
import io.legado.app.api.controller.ReplaceRuleController
import io.legado.app.api.controller.ReviewController
import io.legado.app.api.controller.RssSourceController
import io.legado.app.utils.GSON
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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * 让 AI 能「一句话打理整个阅读 App」的工具。
 *
 * Legado 自带的 Web 服务(1122) 把书架、书源、替换规则、订阅、书评、目录、
 * 进度、正文等业务做成了 44 条路由，都由 `io.legado.app.api.controller.*` 的
 * object 实现。早期版本通过 loopback 调它们，有两个硬伤：
 *   1. 用户没在「我的」页打开 Web 服务开关时全部失效 —— 与「一句话打理」相悖；
 *   2. 要绕一圈 HTTP、还要带 token。
 * 现在直接在 MCP 进程内调用同一批 Controller：语义与官方 Web 端完全一致，
 * 但不依赖服务开关、不占端口、不需要凭据，AI 也不必知道端口或 token。
 *
 * 另外提供 `legado_capabilities`：AI 先查目录再动手，不必被用户交代「有哪些工具」。
 * 工具的限制（哪些 preset、哪些权限）交给 DSH 自带的模式选择，这里一概不碰。
 */
internal object McpControlTools {

    private const val MAX_RESULT = 30000

    private val readToolAnnotations = ToolAnnotations(
        readOnlyHint = true,
        openWorldHint = false,
    )
    private val writeToolAnnotations = ToolAnnotations(
        readOnlyHint = false,
        destructiveHint = true,
        idempotentHint = false,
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

    private fun strArg(arguments: JsonObject?, key: String): String? {
        val primitive = arguments?.get(key) as? JsonPrimitive ?: return null
        return primitive.contentOrNull?.ifBlank { null }
    }

    /** POST 路由：官方 Web 端把参数放在表单字段 postData 里。 */
    private val POST_PATHS = setOf(
        "/saveBookSource", "/saveBookSources", "/deleteBookSources",
        "/startBookSourceCheck", "/stopBookSourceCheck",
        "/saveBook", "/deleteBook", "/saveBookProgress", "/saveReadConfig",
        "/saveRssSource", "/saveRssSources", "/deleteRssSources",
        "/saveReplaceRule", "/deleteReplaceRule", "/testReplaceRule",
        "/openLegacyReview", "/runLegacyReview",
    )

    /** GET 路由：参数走 query。二进制 / 文件上传 / 页面类不放开。 */
    private val GET_PATHS = setOf(
        "/getBookshelf", "/getChapterList", "/refreshToc", "/getBookContent",
        "/getReadConfig", "/getBookSource", "/getBookSources",
        "/getBookSourcesForManagement", "/getBookSourceCheckStates",
        "/getJsSourceApiTokenRequired", "/getHttpLogs", "/getHttpLog",
        "/getRssSource", "/getRssSources", "/getReplaceRules",
        "/getReviewSummary", "/getReviewDetail", "/getReviewReplies",
    )

    private const val CAPABILITIES = """# 你可以控制这个「阅读」App 的哪些地方

先读本目录再动手。用户只需给一句自然语言指令，不必告诉你端口、bookUrl 或该用哪个工具。
涉及「当前在读哪本/哪一章」一律先调 get_reading_context，不要让用户重复报书名章号。
所有工具都在 App 进程内运行，不需要用户开启 Web 服务，也不需要 token。

## 一、读与改写正文（最常用）
- get_reading_context —— 此刻在读的书、章节序号/标题、章内位置、当前章正文
- get_bookshelf / get_chapter_list / get_book_content —— 书架、目录、任意章正文。
  get_book_content 返回的是**章节缓存原文**（含 AI 改写），**不过净化替换规则**，
  返回里附 expectedHash；patch_chapter 的锚点只认这个形态。
  legado_api 的 /getBookContent 与阅读页才过净化规则，别拿它的文本当锚点
- legado_read_chapters —— 一次读多章（通读全书、写大纲/人物表/摘要、校对）
- legado_search_book —— 全书检索关键词或正则，返回命中章节与上下文；
  **改某句前先用它定位章号、取原文片段当锚点**，别把整章读回来大海捞针
- legado_index_book / legado_index_status / legado_index_drop ——
  **【博览专用】建/查/删全文检索索引**。逐章线性扫描在 3000 章的大书上是几十秒级，
  建索引后查询是毫秒级。索引在 ai_index 目录（与 book_cache 平级），
  只写索引文件，不碰原书、不碰章节缓存、不碰改写备份，清缓存删不到。
  索引里只收**已缓存正文**的章节，未缓存的会如实列出章号
- legado_evidence —— **【旁征博引取料口】**按人名/关键词从索引取证，
  返回**分散在多处**的原文片段（非整章），按「命中密度 ÷ √篇幅」排序、同章只留 1 条，
  逼出跨篇跨书的散布。讲人物、讲事件、找「别处怎么记」时用它，
  不要用 legado_search_book 全量扫（那是线性扫描且容易一章霸占全部结果）
- legado_history_comments —— 取索引里的**史评段**：太史公曰 / 史臣曰 / 赞曰 / 论曰 /
  评曰 / 臣光曰 / 臣按。历代史家对同一人同一事的判断，讲「史识」、定立意、收尾全靠它；
  可按章节范围取，也可用 contains 按关键词过滤。只回议论段，不含叙事正文
- legado_evidence_pack —— **【讲稿专用】一次装配「证据包」**：本体骨架 + 本篇人物
  （篇名给出的篇主 + 正文候选）+ 互文（别的篇章怎么记）+ 史评 + 使用要求。
  注意：**篇名是书里唯一可靠的人名来源**（「项羽本纪」「张耳陈馀列传」），
  正文候选只认篇名建立的词典（已剔官职/地名/干支），只作线索；要查某人就直接传姓名。
  返回**素材而非成稿**；把整包交给模型写讲稿即可，上下文占用恒定 1~1.5 万字，
  与全书 2900 万字无关。这是把「某一篇做成百家讲坛式口语稿」的标准姿势
- **不要把整本书读进上下文来「博览」**：二十四史 2927 万字装不下，也不必要。
  正确顺序是 legado_index_book（一次）→ legado_evidence 取证 →
  legado_history_comments 取史评 → legado_evidence_pack 装配
- legado_book_stats —— 章节数、字数分布、空章/超短章、可选高频词
- legado_export_book —— 导出整本/范围为 UTF-8 txt（App 外部私有目录）
- patch_chapter —— 【局部改动首选】章首加标记 / 改某段 / 改某句 / 删某句，
  只传「哪段换成哪段」，原文由 App 自己读并拼接，不必复述整章、不浪费 token、不失真；
  支持 replace / prepend / append 与多补丁一次提交；锚点未命中或不唯一会拒绝写入。
- patch_chapters —— 一次对多章各做一组局部补丁，整批校验后落盘（校验失败一章不写）
- update_chapter —— 整章重写，仅确需全章新稿时用
- legado_batch_replace —— 全书字面替换（人物改名、术语统一），dryRun 预览，一次完成
- legado_batch_update_chapters —— 一次提交多章新正文（AI 生成式改写、批量润色），
  默认 dryRun；chapters 传 JSON 数组 [{"index":1,"content":"新正文"}]，**不能是空数组**，
  content 不能为空串。**只改正文、不改目录**，且 index 必须已存在于目录里；
  删章/插章/改名/拆章请用 legado_edit_toc，**整本扩写成 N 章请用 legado_expand_book**
- **legado_expand_book —— 【扩写整本 / 一章变 N 章，首选】**
  传 chapters=[{"title":"第一章 …","content":"正文…"}] 一次完成「重建整本目录 + 逐章写正文」，
  action 还有 status（只读看章节数/锁定/备份）与 revert（回退扩写前，需 confirm=true）。
  默认 dryRun，执行需 dryRun=false 且 confirm=true；会备份原目录与原第 0 章原稿。
  ⚠️ 原来只有 1 章想扩成 20 章，**必须用它**：legado_batch_update_chapters 会因
  「index 不在目录里」整批拒绝，legado_edit_toc insert 得插 19 次。
  执行后目录自动上锁，网络书不会被书源目录覆盖，本地 TXT 也不会被自动重新解析覆盖。
- legado_edit_toc —— 目录编辑 rename/delete/insert/split（一次一动），默认 dryRun，
  执行需 confirm=true；章序变化会自动迁移缓存与改写备份，改完同样自动上锁。
  大批量插章/整本重构请用 legado_expand_book，别循环调 19 次
- legado_toc_lock —— list/lock/unlock 目录锁。锁定后自动目录刷新只从数据库重载：
  网络书不联网覆盖，本地 TXT 不重新解析；想恢复源目录：先 unlock 再刷新目录
- legado_batch_edit_toc —— 目录批量治理：diagnose 纯读体检（章序跳号/index 错位、
  重名、空标题、标题内章号跳号、广告乱码、缓存缺失）、rename_regex 正则批量改标题、
  split_by_length 按字数自动拆长章（切点优先落在句末）。默认 dryRun + confirm=true
- list_changes / legado_snapshots / revert_chapter / revert_book —— 查哪些章被改过 /
  查版本栈 / 逐章回退 / 整本回退；revert 的 to=original 回最初原稿，
  to=previous 只撤销上一步，to=step:N 回第 N 次写入后的中间版本（先用 legado_snapshots 查）
- legado_diff_chapters —— 【纯读】对照 .aibak/.aiprev 与当前缓存，只回差异片段与统计，
  绝不回传整章正文；抽查「AI 到底改了什么」、核对有没有漏字时用，不要读回全文比对
- materialize_book —— 把改写固化导出成独立 txt 或新建纯文本 epub，永不覆盖原书
- 纪律：局部改动一律优先 patch_chapter / patch_chapters；update_chapter 需要整章新正文，
  逐字生成又慢又容易漏字、改词、截断，不要拿它做小改动。
- **改写持久性契约（必须如实告诉用户，不许含糊）**：
  所有格式（TXT/EPUB/MOBI/PDF/UMD 本地书与网络书）统一写**章节缓存**，源文件不动、
  目录与章序不变；.aibak 存首次原稿、.aiprev 存上一版，备份在 ai_backup 目录。
  ① legado_backup 的备份 zip **不含章节缓存**，换机/恢复备份后改写不会跟着走；
  ② legado_cache clear 会清掉改写正文，但会自动导出快照，且清前的最终改写稿已存入
    .aiprev，可用 revert_book to=previous 写回（此时 list_changes 的「当前字数」显示
    「缓存已清」，不是书空了）。在 App 界面里点「清除缓存」不走 MCP 快照，但同样有
    .aiprev 兜底；只有 legado_backup 的 zip 依然不含改写。
  ③ 要长期保存或带走改写，先调 materialize_book 导出固化，再重新导入书架。
  ④ 读不到原稿的章节（多为未缓存的网络书章节）一律整批拒绝写入：无备份即不可逆，
    先用 legado_cache download 缓存，或在应用内打开该章。
  ⑤ **写入前体检（只针对 AI 生成式整章新稿）**：update_chapter /
    legado_batch_update_chapters 会把新稿与缓存原文比对，查字数骤降、末尾截断、
    相似度异常（串章）、重复长行（复读）、XHTML 标签被吞；命中即整批拒绝、
    一个字节都不写。确属大幅删改/翻译须显式 force=true。patch_*、批量字面替换、
    机械变换是 App 自己拼正文，另有逐字校验，不套这层门禁。
  ⑥ **expectedHash 防并发覆盖**：带 dryRun 的工具预览时返回 expectedHash（缓存原文指纹），
    执行时把它带回来；若这期间正文被别处改动（另一会话、阅读页编辑、别的工具），
    写入会被拒绝而不是静默覆盖。不带这个参数即等于明确放弃这道校验。
    get_book_content 也返回单章 expectedHash，可直接用于 update_chapter / patch_chapter。
  ⑦ **版本栈**：每次写入后自动追加一份 step 快照，连改多次可回中间任意一版；
    legado_snapshots 列版本、revert_* 用 to=step:N 回退、legado_diff_chapters 用
    compare=step:N 对照。快照只增不减，反复改写会占空间。
  ⑧ **读写只认缓存原文，但读工具确实有两套形态**：MCP 的 get_book_content /
    get_reading_context / 机械变换 / 导出都读章节缓存原文（不过净化）；
    净化替换规则只在阅读页渲染、legado_api /getBookContent、
    以及 bridge 的 legado_read 默认通道生效。若 DSH 只接 bridge，取锚点时
    必须给 legado_read 传 source=cache 拿缓存原文；默认 web 通道拿的是净化后文本，
    净化规则改过标点/换行时片段会对不上 patch_chapter。导出文件里也不含净化结果。
  严禁绕过这些工具用 shell / 文件路径改书。update_chapter 不再需要 allowLocal。

## 一·补、机械正文变换（排版/清洗：AI 不许读回正文）
**铁律：凡「能用规则描述、不需要语义判断」的正文改动，AI 只传规则，正文永远不进模型上下文。**
不要用 legado_read_chapters 把整章读回来、再 update_chapter /
legado_batch_update_chapters 逐字传回新正文 —— 那是全量重写，费 token、费时间，
且必然漏字、改词、截断。典型场景：史书/古籍一大段重新分段、去广告水印行、
删多余空行、统一标点、去行首空格、给每段加标记、批量插分隔符。
- 【先想净化规则】只要改动是「看着干净就行、不必带走」，优先用
  legado_rules kind=replace 加一条替换规则：显示层全局即时生效、零 token、
  不改缓存、不用读正文、可随时 toggle 关掉，/testReplaceRule 能先试后存。
  去广告水印行、统一标点、书名号规范都走这条，比写进缓存轻得多。
  ⚠️ 契约：净化规则只在阅读页渲染时生效；legado_export_book 与 materialize_book
  读的是章节缓存原文，导出文件里不含净化结果，换机也不跟走。要真正去掉内容，
  须用 legado_regex_transform 写进缓存。
- legado_paragraph_stats —— 纯读诊断：段落数、平均段长、最长段、超长段分布与建议参数；
  **不回传正文**。分段前调一次、分段后再调一次对比效果
- legado_reflow_paragraphs —— 【重新分段首选】按句末标点断行；
  mode=sentence（默认，攒够 minLen 才断、超过 maxLen 硬断）/ length / normalize / custom；
  只增删空白且变换前后逐字校验（除空白外一个字都不许变），EPUB 的 XHTML 标签整块保护，
  幂等（标点后已有换行就不再插），scope 可只改一章，默认 dryRun=true
- legado_regex_transform —— 通用机械变换：正则 + 替换串（支持捕获组引用、命名捕获组、
  字面的 \n \t），lineMode 逐行、limit 限次数、ignoreCase / dotAll
- legado_join_broken_lines —— 【合并误断行】重新分段的反操作：PDF/EPUB 常把一句话
  硬切成两行，上行去掉首尾空白后以汉字/字母/数字收尾（句末无标点）就接回下一行；
  空行永远保留为段落分隔，章节标题不参与合并。只删空白、逐字校验、幂等，默认 dryRun。
  适合扫描书/PDF 导出的正文；纯诗歌、列表请先 dryRun 看样例再执行
- 四者都只回统计数字与极短样例（≤80 字），不回传正文；写入统一落章节缓存，
  .aibak/.aiprev 备份与 step 版本快照齐全，可 revert_book 回退。默认 dryRun，
  预览会返回整批 expectedHash，执行时带回可防并发覆盖，确认后显式 dryRun=false。
- 未缓存章节默认跳过并如实列出章号（requireComplete=true 则整批拒绝）。
  App 的「净化替换规则」在切段之前执行，若其中有处理换行的规则可能盖过本次分段，
  调 legado_paragraph_stats 复查；正则变换是否幂等由规则本身决定，执行前先 dryRun 两次。

## 二、书架与书
- legado_book_info —— get/update/progress/delete：书名作者封面简介标签、分组位掩码、
  手动排序、阅读进度、移出书架（delete 需 confirm=true）
- legado_groups —— 分组 list/create/rename/delete/set_book/set_sort/list_books
- legado_search_books —— 全网搜书 + 把结果加进书架（search / add）
- legado_add_local_books —— 按绝对路径批量导入本地 TXT/EPUB，无需系统文件选择器
- legado_api 的 /refreshToc —— 重新拉取目录（网络书换源后）；
  **目录已上锁的书只返回数据库目录、不重解析/不联网**，须先 legado_toc_lock action=unlock

## 三、书签、笔记、划线
- legado_bookmarks —— list/search/add/delete 书签（可附笔记内容）；
  **所有 action 都必须传 bookUrl**，不传会报「需要正确的 bookUrl」
- legado_notes —— memo_get/memo_set（整书备忘）、
  highlight_list/highlight_add/highlight_delete（划线与批注），同样需要 bookUrl

## 四、规则（八类，一个入口）
- legado_rules —— action=list/get/save/delete/toggle，kind 取：
  replace(净化替换) / txt_toc(Txt 分章) / dict(字典) / highlight(划线样式) /
  http_tts(朗读引擎) / auto_task(定时任务) / rule_sub(规则订阅) / server(WebDAV 服务器)
  不确定格式时先 action=list 或 get 拿一份 JSON 照着改再 save。

## 五、阅读行为与外观
- legado_navigate —— status/goto/next/prev/set_pos 控制阅读页跳章
- legado_read_aloud —— start/pause/resume/stop/上下段/上下章/timer/speed/status
- legado_read_config —— get/set **App 原生排版**：字号、行距、段距、边距、字体、字重、
  翻页动画、亮度、夜间模式、屏幕常亮、音量键翻页、自动刷新、预下载章数、朗读语速
  （注意：legado_api 的 /getReadConfig 只是 Web 阅读页的缓存字符串，不是这套）
- **调排版必须闭环，不要盲调**：
  · legado_layout_metrics —— 取当前页实测值（每页行数、每行字数、行高、溢出标记 exceed、
    可用宽度推断），调前取基线、调后再取一次对比
  · legado_render_view —— 把阅读页当前画面**直接截图成图片**交给你看真实观感
    （图片经工具结果回传，不经过文件系统，所以不受引擎与 App 的 uid 隔离影响）
  · 截图是**一次性**的：App 侧不落盘、不缓存，位图编码后立即回收，图只存在于这一轮对话；
    要看新一轮画面必须重新调用，每次都是实时截取。不要以为能反复翻看同一张旧图
  · 推荐顺序：legado_layout_metrics → legado_read_config set → legado_render_view
    → legado_layout_metrics 复查；不要只改数值就宣称「已调好」
- legado_cache —— status/download/clear/stop 章节缓存（离线下载）。
  **clear 会清掉缓存里的 AI 改写正文，但不会永久丢稿**：清前自动导出「原稿+改写稿」快照，
  最终改写稿同时存进 .aiprev，清完可用 revert_book to=previous 写回；
  .aibak/.aiprev/step 版本栈都在 ai_backup 目录，clear 删不到。
  只是要长期保存或换机，仍建议先 materialize_book 导出固化（备份 zip 不含缓存）

## 六、备份与状态
- legado_app_status —— 书架本数、在读书、MCP/Web 服务、朗读、缓存、排序、主题总览
- legado_backup —— export（生成备份 zip）/ restore（从 zip 恢复，需 confirm=true，
  会先自动生成一份保险备份）/ status。
  **zip 不含章节缓存，AI 改写正文不在备份里**，换机前先 materialize_book

## 七、书源工坊
list_sources / get_source / save_source / delete_sources / debug_source /
check_source / eval_js / get_cookies / set_cookie / clear_cookies /
get_http_logs / get_http_log / set_http_log_recording
- js_runtime_capabilities —— 查询 Rhino 能力与书源 modern 标记；无 url 查看完整现代模式上限
- call_js_source_function —— 在已保存书源 mainJs + 完整 java.* 扩展 API 环境调用任意顶层函数；modern 源的
  Promise、async/await、模块、定时器及异步请求会被等待。可用网络/流、crypto/protobuf、隔离 store、
  font/sign 插件、image/OCR、DOM、log/perf 等能力；详情通过 legado://help/jsHelp 查询。
  args 以 JSON 数组按函数声明顺序传参，例如 {"function":"search","args":["书名",1]}

## 八、legado_api：官方业务 Controller 的进程内通道（兜底）
传 path，可选 method（不传自动推断）、params（JSON 字符串）。
GET 时 params 键值变成 query；POST 时 params 原文作为 postData 传给 Controller。
返回官方 ReturnData 的 JSON（isSuccess / errorMsg / data）。
- 书架：/getBookshelf /saveBook /deleteBook /saveBookProgress /getChapterList /refreshToc /getBookContent
- 书源：/getBookSources /getBookSource /saveBookSource /saveBookSources /deleteBookSources /
  /startBookSourceCheck /stopBookSourceCheck /getBookSourceCheckStates /getBookSourcesForManagement
- 替换规则：/getReplaceRules /saveReplaceRule /deleteReplaceRule /testReplaceRule
- 订阅 RSS：/getRssSources /getRssSource /saveRssSource /saveRssSources /deleteRssSources
- 书评：/getReviewSummary /getReviewDetail /getReviewReplies /openLegacyReview /runLegacyReview
- 网络调试：/getHttpLogs /getHttpLog /getJsSourceApiTokenRequired
- Web 阅读页配置：/getReadConfig /saveReadConfig（**不是**原生排版）
常用参数名：url=bookUrl 或书源地址；index=章节序号。

## 九、确实做不到的（如实告诉用户，不要编造）
- 系统级 TTS 引擎安装、系统权限弹窗（通知/悬浮窗/电池优化/无障碍）
- 书源登录里的验证码、扫码、人工输入；需要用户确认的对话框
- 首次通过系统文件选择器授权书籍保存目录（但给定明确路径可直接导入）
- Flutter「AI 助手」自身的设置：模型渠道、外观、运行环境初始化
- 导出到公共 Download 目录（只导出到 App 外部私有目录，可用文件管理器/adb 取走）
- 把 AI 改写**原位写回原 EPUB 文件**：EPUB 章节正文是跨多个 XHTML、按 fragmentId
  切分后再格式化的片段，原位替换必然破坏包结构。materialize_book 只能导出
  新建的纯文本 txt / epub（不含原书封面、图片、样式），需重新导入书架
- 让改写自动跟着 legado_backup 的 zip 换机（zip 不含章节缓存），需先 materialize_book
- 让「净化替换规则」的结果进入导出文件：export_book / materialize_book 读的是章节缓存
  原文，不含显示层净化结果；要真正去掉内容须用 legado_regex_transform 写进缓存
- legado_edit_toc / legado_expand_book 改的是 App 内目录，不是源文件目录；
  **DSH 目录锁同时保护本地 TXT 与网络书的自动刷新**；手动 unlock/重新导入仍可恢复源目录
- 字体文件、主题包本身的安装（可以指定已安装字体名）
遇到这些请直说「需要你手动点一下」，不要用 shell 去改 App 私有目录或假装完成。
"""

    fun register(server: Server) {
        registerCapabilities(server)
        registerApi(server)
    }

    private fun registerCapabilities(server: Server) {
        server.addTool(
            name = "legado_capabilities",
            description = "列出你能控制这个阅读 App 的全部能力与参数（书架、书源、替换规则、订阅、" +
                "阅读配置、目录、正文、批量改写等）。打算执行没做过的操作时先查本目录，" +
                "不要让用户交代该用哪个工具或端口。",
            inputSchema = ToolSchema(
                properties = buildJsonObject { },
                required = emptyList(),
            ),
            toolAnnotations = readToolAnnotations,
        ) { _ -> ok(CAPABILITIES) }
    }

    private fun registerApi(server: Server) {
        server.addTool(
            name = "legado_api",
            description = "调用阅读 App 官方业务 Controller（书架、书源、替换规则、订阅、" +
                "Web 阅读配置、目录、正文、书评、HTTP 日志等）。" +
                "先调 legado_capabilities 查可用 path 与参数。" +
                "GET 用 params 传 query 键值，POST 用 params 传 postData 原文（JSON 字符串）。" +
                "不需要开 Web 服务、不需要 token，也不要自己去猜端口或拼 URL。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("path", stringProp("以 / 开头的路由，如 /getBookshelf、/saveBook"))
                    put("method", stringProp("GET 或 POST；不传则按 path 自动推断"))
                    put("params", stringProp("JSON 字符串：GET 时作 query 键值，POST 时作为 postData 原文"))
                },
                required = listOf("path"),
            ),
            toolAnnotations = writeToolAnnotations,
        ) { request ->
            try {
                val path = strArg(request.arguments, "path")
                    ?: return@addTool err("参数 path 不能为空")
                val explicitMethod = strArg(request.arguments, "method")?.uppercase()
                val isPost = when (explicitMethod) {
                    "POST" -> true
                    "GET" -> false
                    null -> path in POST_PATHS
                    else -> return@addTool err("method 只能是 GET 或 POST")
                }
                if (path !in POST_PATHS && path !in GET_PATHS) {
                    return@addTool err(
                        "路由 $path 未开放给 AI。可调 legado_capabilities 查看已开放清单；" +
                            "二进制、文件上传与页面类路由不走本工具。"
                    )
                }
                if (isPost != (path in POST_PATHS)) {
                    return@addTool err("$path 的请求方法与路由不符，请去掉 method 让它自动推断。")
                }
                val params = strArg(request.arguments, "params")
                ok(dispatch(path, params))
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    /**
     * 进程内分派到官方 Controller。
     *
     * 这些 object 与 HttpServer 用的是同一批方法，因此参数语义完全一致；
     * 差别只是省掉了 HTTP：不依赖 Web 服务开关，也不必处理 x-legado-token
     * （token 是 Web 服务对外部请求的防护，本调用发生在 App 内部，MCP 自身已有鉴权）。
     *
     * 注意 `saveBook` / `saveBookProgress` / `start` 是 suspend，addTool 的回调本身
     * 是 suspend lambda，所以可以直接调用，不需要再包 runBlocking。
     */
    private suspend fun dispatch(path: String, params: String?): String {
        val query = paramsToMap(params)
        val post = params ?: "{}"
        val rd: ReturnData = when (path) {
            // --- 书架 / 目录 / 正文 ---
            "/getBookshelf" -> BookController.bookshelf
            "/getChapterList" -> BookController.getChapterList(query)
            "/refreshToc" -> BookController.refreshToc(query)
            "/getBookContent" -> BookController.getBookContent(query)
            "/saveBook" -> BookController.saveBook(post)
            "/deleteBook" -> BookController.deleteBook(post)
            "/saveBookProgress" -> BookController.saveBookProgress(post)
            "/getReadConfig" -> BookController.getWebReadConfig()
            "/saveReadConfig" -> BookController.saveWebReadConfig(post)

            // --- 书源 ---
            "/getBookSource" -> BookSourceController.getSource(query)
            "/getBookSources" -> BookSourceController.sources
            "/saveBookSource" -> BookSourceController.saveSource(post)
            "/saveBookSources" -> BookSourceController.saveSources(post)
            "/deleteBookSources" -> BookSourceController.deleteSources(post)
            "/getJsSourceApiTokenRequired" -> BookSourceController.isJsSourceApiTokenRequired
            "/getBookSourcesForManagement" -> BookSourceCheckController.sources(query)
            "/getBookSourceCheckStates" -> BookSourceCheckController.states()
            "/startBookSourceCheck" -> BookSourceCheckController.start(post)
            "/stopBookSourceCheck" -> BookSourceCheckController.stop(post)

            // --- 替换规则 ---
            "/getReplaceRules" -> ReplaceRuleController.allRules
            "/saveReplaceRule" -> ReplaceRuleController.saveRule(post)
            "/deleteReplaceRule" -> ReplaceRuleController.delete(post)
            "/testReplaceRule" -> ReplaceRuleController.testRule(post)

            // --- 订阅 ---
            "/getRssSource" -> RssSourceController.getSource(query)
            "/getRssSources" -> RssSourceController.sources
            "/saveRssSource" -> RssSourceController.saveSource(post)
            "/saveRssSources" -> RssSourceController.saveSources(post)
            "/deleteRssSources" -> RssSourceController.deleteSources(post)

            // --- 书评 ---
            "/getReviewSummary" -> ReviewController.getSummary(query)
            "/getReviewDetail" -> ReviewController.getDetail(query)
            "/getReviewReplies" -> ReviewController.getReplies(query)
            "/openLegacyReview" -> ReviewController.openLegacyReview(post, null)
            "/runLegacyReview" -> ReviewController.runLegacyReview(post)

            // --- HTTP 调试 ---
            "/getHttpLogs" -> HttpLogController.getLogs(query)
            "/getHttpLog" -> HttpLogController.getLog(query)

            else -> return "路由 $path 没有对应的 Controller 实现"
        }
        val text = runCatching { GSON.toJson(rd) }
            .getOrElse { "{\"isSuccess\":${rd.isSuccess},\"errorMsg\":\"结果序列化失败: ${it.localizedMessage}\"}" }
        val result = buildString {
            appendLine(if (rd.isSuccess) "OK  $path" else "FAIL  $path")
            append(text)
        }
        return if (result.length > MAX_RESULT) {
            result.take(MAX_RESULT) + "\n…（结果过长已截断，可用参数缩小范围）"
        } else result.toString()
    }

    /** GET 参数：顶层 JSON 对象转成官方 Controller 期待的 Map<String, List<String>>。 */
    private fun paramsToMap(params: String?): Map<String, List<String>> {
        if (params.isNullOrBlank()) return emptyMap()
        val obj = runCatching { Json.parseToJsonElement(params).jsonObject }.getOrNull()
            ?: return emptyMap()
        return obj.entries.associate { (key, value) ->
            key to when (value) {
                is JsonPrimitive -> listOf(value.content)
                else -> listOf(value.toString())
            }
        }
    }
}
