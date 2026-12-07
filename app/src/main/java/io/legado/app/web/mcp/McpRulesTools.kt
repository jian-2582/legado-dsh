package io.legado.app.web.mcp

import io.legado.app.api.controller.ReplaceRuleController
import io.legado.app.data.appDb
import io.legado.app.data.entities.AutoTaskRule
import io.legado.app.data.entities.DictRule
import io.legado.app.data.entities.HighlightRule
import io.legado.app.data.entities.HttpTTS
import io.legado.app.data.entities.RuleSub
import io.legado.app.data.entities.Server
import io.legado.app.data.entities.TxtTocRule
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import io.modelcontextprotocol.kotlin.sdk.server.Server as McpServer
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * 各类「规则」的统一入口：Txt 目录规则、字典规则、替换规则、划线规则、
 * 规则订阅、朗读引擎(HttpTTS)、WebDAV 服务器、定时任务。
 *
 * 这些原本散落在七八个设置页里，AI 想「给本地书加一条分章规则」「把广告净化规则关掉」
 * 「加个每天早上更新书架的定时任务」就得知道七八套 DAO。这里用一个工具按 kind 分派，
 * 参数与 Legado 导入/导出的 JSON 完全一致，不确定时先 list 或 get 拿一份照着改。
 */
internal object McpRulesTools {

    private val KINDS = listOf(
        "replace", "txt_toc", "dict", "highlight", "http_tts", "auto_task", "rule_sub", "server",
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

    private fun pretty(value: Any?) = McpFormat.truncate(
        runCatching { McpFormat.prettyJson(GSON.toJson(value)) }.getOrDefault(value.toString()),
    )

    fun register(server: McpServer) {
        server.addTool(
            name = "legado_rules",
            description = "统一管理阅读 App 的各类规则。kind 取其一：replace(净化替换) / txt_toc(Txt 分章) / " +
                "dict(字典) / highlight(划线) / http_tts(朗读引擎) / auto_task(定时任务) / " +
                "rule_sub(规则订阅) / server(WebDAV 服务器)。" +
                "action：list（列出，含 id 与启用状态）/ get（按 id 取完整 JSON）/ " +
                "save（传 json 新增或更新，先 get 一份照着改最稳）/ delete（按 id 删）/ " +
                "toggle（启用或停用）。替换规则也可走 legado_api 的官方路由。" +
                "适合「加一条去掉广告的净化规则」「给本地书加分章规则」「关掉某条替换规则」" +
                "「加个每天更新书架的定时任务」。",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("action", stringProp("list / get / save / delete / toggle"))
                    put("kind", stringProp("replace / txt_toc / dict / highlight / http_tts / " +
                        "auto_task / rule_sub / server"))
                    put("id", stringProp("规则 id。dict 用 name；auto_task 用 id 字符串；其余多为 Long"))
                    put("json", stringProp("save 时的规则对象 JSON（与该类型导入格式一致）"))
                    put("enabled", stringProp("toggle 时传 true / false；不传则反选当前状态"))
                },
                required = listOf("action", "kind"),
            ),
            toolAnnotations = writeToolAnnotations,
        ) { request ->
            try {
                val action = strArg(request.arguments, "action") ?: "list"
                val kind = strArg(request.arguments, "kind")
                    ?: return@addTool err("参数 kind 不能为空，可选：${KINDS.joinToString(" / ")}")
                if (kind !in KINDS) {
                    return@addTool err("未知 kind=$kind，可选：${KINDS.joinToString(" / ")}")
                }
                val id = strArg(request.arguments, "id")
                val json = strArg(request.arguments, "json")
                when (action) {
                    "list" -> ok(listRules(kind))
                    "get" -> {
                        if (id == null) return@addTool err("get 需要 id")
                        ok(getRule(kind, id))
                    }
                    "save" -> {
                        if (json == null) return@addTool err("save 需要 json（规则对象）")
                        ok(saveRule(kind, json))
                    }
                    "delete" -> {
                        if (id == null) return@addTool err("delete 需要 id")
                        ok(deleteRule(kind, id))
                    }
                    "toggle" -> {
                        if (id == null) return@addTool err("toggle 需要 id")
                        // 同样兼容 JSON 布尔：contentOrNull 会把布尔丢掉，导致「设定启用」
                        // 被当成 null（切换）。这里直接读 JsonPrimitive.content。
                        val enabled = (request.arguments?.get("enabled") as? JsonPrimitive)
                            ?.content?.trim()?.let {
                                !it.equals("false", ignoreCase = true) && !it.equals("0")
                            }
                        ok(toggleRule(kind, id, enabled))
                    }
                    else -> err("action 只能是 list / get / save / delete / toggle")
                }
            } catch (error: Exception) {
                err(error.localizedMessage ?: error.toString())
            }
        }
    }

    // ---------------------------------------------------------------- list / get

    private fun listRules(kind: String): String = when (kind) {
        "replace" -> "净化替换规则 ${appDb.replaceRuleDao.all.size} 条\n" +
            pretty(appDb.replaceRuleDao.all.map {
                mapOf("id" to it.id, "name" to it.name, "pattern" to it.pattern,
                    "isEnabled" to it.isEnabled, "order" to it.order, "group" to it.group)
            })
        "txt_toc" -> "Txt 目录规则 ${appDb.txtTocRuleDao.all.size} 条\n" +
            pretty(appDb.txtTocRuleDao.all.map {
                mapOf("id" to it.id, "name" to it.name, "rule" to it.rule,
                    "enable" to it.enable, "serialNumber" to it.serialNumber)
            })
        "dict" -> "字典规则 ${appDb.dictRuleDao.all.size} 条\n" +
            pretty(appDb.dictRuleDao.all.map {
                mapOf("name" to it.name, "urlRule" to it.urlRule,
                    "enabled" to it.enabled, "sortNumber" to it.sortNumber)
            })
        "highlight" -> "划线规则 ${appDb.highlightRuleDao.all.size} 条\n" +
            pretty(appDb.highlightRuleDao.all.map {
                mapOf("id" to it.id, "name" to it.name, "pattern" to it.pattern,
                    "isEnabled" to it.isEnabled, "order" to it.order)
            })
        "http_tts" -> "朗读引擎 ${appDb.httpTTSDao.all.size} 个\n" +
            pretty(appDb.httpTTSDao.all.map {
                mapOf("id" to it.id, "name" to it.name, "url" to it.url)
            })
        "auto_task" -> "定时任务 ${appDb.autoTaskRuleDao.all().size} 条\n" +
            pretty(appDb.autoTaskRuleDao.all().map {
                mapOf("id" to it.id, "name" to it.name, "enable" to it.enable,
                    "cron" to it.cron, "lastRunAt" to it.lastRunAt, "lastResult" to it.lastResult)
            })
        "rule_sub" -> "规则订阅 ${appDb.ruleSubDao.all.size} 条\n" +
            pretty(appDb.ruleSubDao.all.map {
                mapOf("id" to it.id, "name" to it.name, "url" to it.url,
                    "autoUpdate" to it.autoUpdate, "type" to it.type)
            })
        "server" -> "WebDAV 服务器 ${appDb.serverDao.all.size} 个\n" +
            pretty(appDb.serverDao.all.map {
                mapOf("id" to it.id, "name" to it.name, "type" to it.type)
            })
        else -> "未知 kind"
    }

    private fun getRule(kind: String, id: String): String {
        val found: Any? = when (kind) {
            "replace" -> id.toLongOrNull()?.let { appDb.replaceRuleDao.findById(it) }
            "txt_toc" -> id.toLongOrNull()?.let { appDb.txtTocRuleDao.get(it) }
            "dict" -> appDb.dictRuleDao.getByName(id)
            "highlight" -> id.toLongOrNull()?.let { appDb.highlightRuleDao.findById(it) }
            "http_tts" -> id.toLongOrNull()?.let { appDb.httpTTSDao.get(it) }
            "auto_task" -> appDb.autoTaskRuleDao.getById(id)
            "rule_sub" -> appDb.ruleSubDao.all.firstOrNull {
                it.id.toString() == id || it.url == id || it.name == id
            }
            "server" -> id.toLongOrNull()?.let { appDb.serverDao.get(it) }
            else -> null
        } ?: return "没找到 $kind 规则 id=$id；可先 action=list 查 id。"
        return pretty(found)
    }

    // ---------------------------------------------------------------- save

    private fun saveRule(kind: String, json: String): String = when (kind) {
        "replace" -> {
            // 走官方 Controller：它会处理 order 默认值与预览样本，比直接 insert 稳
            val rd = ReplaceRuleController.saveRule(json)
            if (rd.isSuccess) "净化替换规则已保存" else "保存失败：${rd.errorMsg}"
        }
        "txt_toc" -> {
            val rule = GSON.fromJsonObject<TxtTocRule>(json).getOrElse {
                return "json 不是合法的 TxtTocRule：${it.localizedMessage}"
            }
            val exists = appDb.txtTocRuleDao.get(rule.id) != null
            if (!exists && rule.serialNumber < 0) {
                rule.serialNumber = appDb.txtTocRuleDao.maxOrder + 1
            }
            if (exists) appDb.txtTocRuleDao.update(rule) else appDb.txtTocRuleDao.insert(rule)
            "Txt 目录规则已${if (exists) "更新" else "新增"}：${rule.name}（id=${rule.id}）"
        }
        "dict" -> {
            val rule = GSON.fromJsonObject<DictRule>(json).getOrElse {
                return "json 不是合法的 DictRule：${it.localizedMessage}"
            }
            val exists = appDb.dictRuleDao.getByName(rule.name) != null
            if (exists) appDb.dictRuleDao.update(rule) else appDb.dictRuleDao.insert(rule)
            "字典规则已${if (exists) "更新" else "新增"}：${rule.name}"
        }
        "highlight" -> {
            val rule = GSON.fromJsonObject<HighlightRule>(json).getOrElse {
                return "json 不是合法的 HighlightRule：${it.localizedMessage}"
            }
            val exists = rule.id != 0L && appDb.highlightRuleDao.findById(rule.id) != null
            if (!exists && rule.order == Int.MIN_VALUE) {
                rule.order = appDb.highlightRuleDao.maxOrder + 1
            }
            if (exists) appDb.highlightRuleDao.update(rule) else appDb.highlightRuleDao.insert(rule)
            "划线规则已${if (exists) "更新" else "新增"}：${rule.name}"
        }
        "http_tts" -> {
            val rule = GSON.fromJsonObject<HttpTTS>(json).getOrElse {
                return "json 不是合法的 HttpTTS：${it.localizedMessage}"
            }
            val exists = appDb.httpTTSDao.get(rule.id) != null
            if (exists) appDb.httpTTSDao.update(rule) else appDb.httpTTSDao.insert(rule)
            "朗读引擎已${if (exists) "更新" else "新增"}：${rule.name}（id=${rule.id}）"
        }
        "auto_task" -> {
            val rule = GSON.fromJsonObject<AutoTaskRule>(json).getOrElse {
                return "json 不是合法的 AutoTaskRule：${it.localizedMessage}"
            }
            appDb.autoTaskRuleDao.upsert(rule)
            "定时任务已保存：${rule.name}（id=${rule.id}，cron=${rule.cron}）"
        }
        "rule_sub" -> {
            val rule = GSON.fromJsonObject<RuleSub>(json).getOrElse {
                return "json 不是合法的 RuleSub：${it.localizedMessage}"
            }
            val exists = appDb.ruleSubDao.findByUrl(rule.url) != null
            if (!exists && rule.customOrder == 0) {
                rule.customOrder = appDb.ruleSubDao.maxOrder + 1
            }
            if (exists) appDb.ruleSubDao.update(rule) else appDb.ruleSubDao.insert(rule)
            "规则订阅已${if (exists) "更新" else "新增"}：${rule.name}"
        }
        "server" -> {
            val rule = GSON.fromJsonObject<Server>(json).getOrElse {
                return "json 不是合法的 Server：${it.localizedMessage}"
            }
            val exists = appDb.serverDao.get(rule.id) != null
            if (exists) appDb.serverDao.update(rule) else appDb.serverDao.insert(rule)
            "服务器已${if (exists) "更新" else "新增"}：${rule.name}（id=${rule.id}）"
        }
        else -> "未知 kind"
    }

    // ---------------------------------------------------------------- delete

    private fun deleteRule(kind: String, id: String): String = when (kind) {
        "replace" -> {
            val rule = id.toLongOrNull()?.let { appDb.replaceRuleDao.findById(it) }
                ?: return "没找到替换规则 id=$id"
            ReplaceRuleController.delete(GSON.toJson(rule))
            "替换规则已删除：${rule.name}（id=$id）"
        }
        "txt_toc" -> {
            val rule = id.toLongOrNull()?.let { appDb.txtTocRuleDao.get(it) }
                ?: return "没找到 Txt 目录规则 id=$id"
            appDb.txtTocRuleDao.delete(rule)
            "Txt 目录规则已删除：${rule.name}"
        }
        "dict" -> {
            val rule = appDb.dictRuleDao.getByName(id) ?: return "没找到字典规则 name=$id"
            appDb.dictRuleDao.delete(rule)
            "字典规则已删除：${rule.name}"
        }
        "highlight" -> {
            val rule = id.toLongOrNull()?.let { appDb.highlightRuleDao.findById(it) }
                ?: return "没找到划线规则 id=$id"
            appDb.highlightRuleDao.delete(rule)
            "划线规则已删除：${rule.name}"
        }
        "http_tts" -> {
            val rule = id.toLongOrNull()?.let { appDb.httpTTSDao.get(it) }
                ?: return "没找到朗读引擎 id=$id"
            appDb.httpTTSDao.delete(rule)
            "朗读引擎已删除：${rule.name}"
        }
        "auto_task" -> {
            appDb.autoTaskRuleDao.getById(id) ?: return "没找到定时任务 id=$id"
            appDb.autoTaskRuleDao.deleteByIds(listOf(id))
            "定时任务已删除：id=$id"
        }
        "rule_sub" -> {
            val rule = appDb.ruleSubDao.all.firstOrNull {
                it.id.toString() == id || it.url == id || it.name == id
            } ?: return "没找到规则订阅 id=$id"
            appDb.ruleSubDao.delete(rule)
            "规则订阅已删除：${rule.name}"
        }
        "server" -> {
            val rule = id.toLongOrNull()?.let { appDb.serverDao.get(it) }
                ?: return "没找到服务器 id=$id"
            appDb.serverDao.delete(rule)
            "服务器已删除：${rule.name}"
        }
        else -> "未知 kind"
    }

    // ---------------------------------------------------------------- toggle

    private fun toggleRule(kind: String, id: String, enabled: Boolean?): String {
        val flip: (Boolean) -> Boolean = { old -> enabled ?: !old }
        return when (kind) {
            "replace" -> {
                val rule = id.toLongOrNull()?.let { appDb.replaceRuleDao.findById(it) }
                    ?: return "没找到替换规则 id=$id"
                appDb.replaceRuleDao.enable(rule.id, flip(rule.isEnabled))
                "替换规则 ${rule.name} 已切换启用状态"
            }
            "txt_toc" -> {
                val rule = id.toLongOrNull()?.let { appDb.txtTocRuleDao.get(it) }
                    ?: return "没找到 Txt 目录规则 id=$id"
                rule.enable = flip(rule.enable)
                appDb.txtTocRuleDao.update(rule)
                "Txt 目录规则 ${rule.name} 启用=${rule.enable}"
            }
            "dict" -> {
                val rule = appDb.dictRuleDao.getByName(id) ?: return "没找到字典规则 name=$id"
                rule.enabled = flip(rule.enabled)
                appDb.dictRuleDao.update(rule)
                "字典规则 ${rule.name} 启用=${rule.enabled}"
            }
            "highlight" -> {
                val rule = id.toLongOrNull()?.let { appDb.highlightRuleDao.findById(it) }
                    ?: return "没找到划线规则 id=$id"
                rule.isEnabled = flip(rule.isEnabled)
                appDb.highlightRuleDao.update(rule)
                "划线规则 ${rule.name} 启用=${rule.isEnabled}"
            }
            "http_tts" -> return "朗读引擎没有独立启停开关；要切换请改书或全局的 ttsEngine 设置。"
            "auto_task" -> {
                val rule = appDb.autoTaskRuleDao.getById(id) ?: return "没找到定时任务 id=$id"
                appDb.autoTaskRuleDao.updateEnabled(listOf(id), flip(rule.enable))
                "定时任务 ${rule.name} 已切换启用状态"
            }
            "rule_sub" -> {
                val rule = appDb.ruleSubDao.all.firstOrNull {
                    it.id.toString() == id || it.url == id || it.name == id
                } ?: return "没找到规则订阅 id=$id"
                rule.autoUpdate = flip(rule.autoUpdate)
                appDb.ruleSubDao.update(rule)
                "规则订阅 ${rule.name} 自动更新=${rule.autoUpdate}"
            }
            "server" -> return "WebDAV 服务器没有独立启停开关；可在 action=save 里改 config。"
            else -> "未知 kind"
        }
    }
}
