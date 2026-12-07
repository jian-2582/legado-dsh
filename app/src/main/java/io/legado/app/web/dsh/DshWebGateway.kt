package io.legado.app.web.dsh

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.*
import io.github.ccch1mneyyy.dsh_app.runtime.RuntimeController
import io.legado.app.api.ReturnData
import io.legado.app.api.controller.BookSourceController
import io.legado.app.help.config.AppConfig
import io.legado.app.service.WebService
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import splitties.init.appCtx
import java.io.FilterInputStream
import java.net.Proxy
import java.util.concurrent.TimeUnit

/** Shares the existing runtime over the WebSocket port, including its complete web UI. */
internal object DshWebGateway {
    private val access = DshWebAccess()
    val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
        .connectTimeout(5, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS).pingInterval(15, TimeUnit.SECONDS)
        .followRedirects(false).build()
    private var launchToken: String? = null
    private var engineCookie: String? = null
    private fun runtime() = RuntimeController.get(appCtx)
    private fun policy() = "${AppConfig.jsSourceApiTokenRequired}:${AppConfig.jsSourceApiToken.orEmpty()}"

    fun control(session: IHTTPSession): Response {
        if (!BookSourceController.hasValidJsSourceApiToken(session.headers)) {
            return json(Response.Status.FORBIDDEN, ReturnData().setErrorMsg("Web 与 MCP 访问令牌未配置或不正确"))
        }
        return try {
            val controller = runtime()
            when (session.uri) {
                "/dsh/status" -> {
                    if (session.method != Method.GET) return error(Response.Status.METHOD_NOT_ALLOWED, "请使用 GET")
                    val state = controller.status()
                    json(Response.Status.OK, ReturnData().setData(mapOf(
                        "phase" to state["phase"], "error" to state["error"],
                        "version" to state["dshVersion"], "port" to (WebService.portOf(appCtx) + 1),
                    )))
                }
                "/dsh/start" -> {
                    if (session.method != Method.POST) return error(Response.Status.METHOD_NOT_ALLOWED, "请使用 POST")
                    if (controller.phase == RuntimeController.Phase.NOT_INSTALLED ||
                        controller.phase == RuntimeController.Phase.INSTALLING) {
                        return error(Response.Status.CONFLICT, "请先在手机端 AI 助手中完成运行环境安装")
                    }
                    controller.startFromWeb()
                    json(Response.Status.OK, ReturnData().setData(mapOf("accepted" to true)))
                }
                "/dsh/connect" -> {
                    if (session.method != Method.POST) return error(Response.Status.METHOD_NOT_ALLOWED, "请使用 POST")
                    if (controller.phase != RuntimeController.Phase.RUNNING) {
                        return error(Response.Status.CONFLICT, "DSH 尚未启动，请先启动后重试")
                    }
                    val parent = DshWebAccess.origin(session.headers["origin"])
                        ?: DshWebAccess.origin("http://${session.headers["host"]}")
                        ?: return error(Response.Status.BAD_REQUEST, "网页来源地址无效")
                    val ticket = access.issue(parent, policy())
                    json(Response.Status.OK, ReturnData().setData(mapOf(
                        "path" to "/legado/login?ticket=$ticket",
                        "port" to (WebService.portOf(appCtx) + 1),
                    )))
                }
                "/dsh/reading-context" -> {
                    if (session.method != Method.POST) return error(Response.Status.METHOD_NOT_ALLOWED, "请使用 POST")
                    val contentLength = session.headers["content-length"]?.toLongOrNull()
                        ?: return error(Response.Status.LENGTH_REQUIRED, "请提供 Content-Length")
                    if (contentLength !in 1..MAX_READING_CONTEXT_BYTES ||
                        session.headers["transfer-encoding"] != null
                    ) {
                        return error(Response.Status.BAD_REQUEST, "网页阅读上下文请求格式无效")
                    }
                    val files = HashMap<String, String>()
                    session.parseBody(files)
                    val update = GSON.fromJsonObject<DshWebReadingContext.Update>(files["postData"]).getOrNull()
                        ?: return error(Response.Status.BAD_REQUEST, "网页阅读上下文数据无效")
                    val result = DshWebReadingContext.sync(update)
                        ?: return error(Response.Status.BAD_REQUEST, "网页阅读位置无效")
                    json(Response.Status.OK, ReturnData().setData(result))
                }
                else -> error(Response.Status.NOT_FOUND, "接口不存在")
            }
        } catch (_: Exception) {
            error(Response.Status.SERVICE_UNAVAILABLE, "DSH 连接失败，请检查手机端运行状态")
        }
    }

    fun authorized(session: IHTTPSession): Boolean {
        if (access.find(session.headers["cookie"], policy()) == null) return false
        val origin = session.headers["origin"] ?: return session.method == Method.GET || session.method == Method.HEAD
        return DshWebAccess.origin(origin) == "http://${session.headers["host"]}"
    }

    fun serve(session: IHTTPSession): Response {
        WebService.serve()
        if (session.uri == "/legado/login" && session.method == Method.GET) {
            val key = access.redeem(session.parameters["ticket"]?.firstOrNull().orEmpty(), policy())
                ?: return error(Response.Status.FORBIDDEN, "连接凭证已过期，请回到阅读网页重新连接")
            return newFixedLengthResponse(status(303), "text/plain", "").apply {
                addHeader("Set-Cookie", "${DshWebAccess.COOKIE}=$key; Path=/; HttpOnly; SameSite=Strict; Max-Age=${DshWebAccess.SESSION_MILLIS / 1000}")
                addHeader("Location", "/")
                addHeader("Referrer-Policy", "no-referrer")
                addHeader("Cache-Control", "no-store")
            }
        }
        if (!authorized(session)) return error(Response.Status.UNAUTHORIZED, "连接已失效，请回到阅读网页重新连接 DSH")
        val currentAccess = access.find(session.headers["cookie"], policy())
            ?: return error(Response.Status.UNAUTHORIZED, "连接已失效")
        if (session.uri == "/legado/bridge.js") {
            return newFixedLengthResponse(Response.Status.OK, "application/javascript; charset=utf-8",
                appCtx.assets.open("web/dsh/bridge.js").bufferedReader().use { it.readText() })
                .apply { addHeader("Cache-Control", "no-store") }
        }
        return try {
            val request = upstream(session)
            val response = client.newCall(request).execute()
            val body = response.body
            val type = body?.contentType()?.toString() ?: "application/octet-stream"
            val result = if (type.substringBefore(';') == "text/html" && session.uri in setOf("/", "/index.html")) {
                val html = body?.string().orEmpty()
                response.close()
                val origin = currentAccess.parentOrigin.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;")
                val script = "<script src=\"/legado/bridge.js\" data-parent-origin=\"$origin\"></script>"
                val head = Regex("<head(?:\\s[^>]*)?>", RegexOption.IGNORE_CASE).find(html)
                val at = head?.range?.last?.plus(1) ?: 0
                newFixedLengthResponse(status(response.code), type, html.substring(0, at) + script + html.substring(at))
            } else {
                val stream = object : FilterInputStream(body?.byteStream()) {
                    override fun close() { response.close() }
                }
                newChunkedResponse(status(response.code), type, stream)
            }
            // Never expose the engine cookie, runtime authority, or stale frame restrictions.
            response.headers.forEach { (name, value) ->
                if (name.lowercase() in setOf("content-type", "content-disposition", "content-range", "accept-ranges", "etag", "last-modified", "x-content-type-options", "referrer-policy", "permissions-policy")) result.addHeader(name, value)
                if (session.uri !in setOf("/", "/index.html") && name.lowercase() in setOf("content-security-policy", "x-frame-options")) result.addHeader(name, value)
            }
            response.header("Location")?.let { location ->
                val target = request.url.resolve(location)
                if (target != null && target.host == request.url.host && target.port == request.url.port) {
                    result.addHeader("Location", target.encodedPath + (target.encodedQuery?.let { "?$it" } ?: ""))
                }
            }
            result.apply {
                addHeader("Cache-Control", "no-store")
                addHeader("X-Content-Type-Options", "nosniff")
                addHeader("Referrer-Policy", "no-referrer")
                addHeader("Content-Security-Policy", "frame-ancestors 'self' ${currentAccess.parentOrigin}")
            }
        } catch (_: Exception) {
            error(Response.Status.SERVICE_UNAVAILABLE, "手机上的 DSH 暂不可用，请返回阅读网页重新连接")
        }
    }

    @Synchronized private fun engine(): Pair<HttpUrl, String> {
        val state = runtime().status()
        check(state["phase"] == "running")
        val base = (state["baseUrl"] as String).toHttpUrl()
        check(base.scheme == "http" && base.host in setOf("127.0.0.1", "localhost"))
        val token = state["token"] as String
        if (launchToken != token || engineCookie == null) {
            client.newCall(Request.Builder().url(base.newBuilder().encodedPath("/").addQueryParameter("token", token).build()).build()).execute().use { response ->
                check(response.code in setOf(302, 303))
                engineCookie = response.headers("Set-Cookie").firstOrNull { it.startsWith("dsh-auth-") }?.substringBefore(';')
                check(!engineCookie.isNullOrEmpty())
                launchToken = token
            }
        }
        return base to requireNotNull(engineCookie)
    }

    fun upstream(session: IHTTPSession, websocket: Boolean = false): Request {
        val (base, cookie) = engine()
        val path = session.uri
        require(path.startsWith('/') && !path.startsWith("//"))
        val url = base.newBuilder().encodedPath(path).encodedQuery(session.queryParameterString).build()
        val builder = Request.Builder().url(url).header("Cookie", cookie)
        // The runtime's origin fence must see its own authority, never the LAN browser's.
        if (session.headers.containsKey("origin")) builder.header("Origin", "${base.scheme}://${base.host}:${base.port}")
        for (name in listOf("accept", "accept-language", "range", "content-type", "if-none-match", "if-modified-since")) {
            session.headers[name]?.let { builder.header(name, it) }
        }
        if (websocket) return builder.build()
        val method = session.method.name
        val requestBody = if (method in setOf("POST", "PUT", "PATCH", "DELETE")) {
            val length = session.headers["content-length"]?.toLongOrNull() ?: 0L
            require(length in 0..MAX_UPLOAD_BYTES && session.headers["transfer-encoding"] == null)
            object : RequestBody() {
                override fun contentType() = session.headers["content-type"]?.toMediaTypeOrNull()
                override fun contentLength() = length
                override fun writeTo(sink: BufferedSink) {
                    val buffer = ByteArray(16 * 1024)
                    var remaining = length
                    while (remaining > 0) {
                        val count = session.inputStream.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                        check(count > 0) { "Incomplete upload" }
                        sink.write(buffer, 0, count)
                        remaining -= count
                    }
                }
            }
        } else null
        return builder.method(method, requestBody).build()
    }

    private fun status(code: Int): Response.IStatus = object : Response.IStatus {
        override fun getRequestStatus() = code
        override fun getDescription() = "$code ${Response.Status.lookup(code)?.description?.substringAfter(' ') ?: "DSH"}"
    }
    private fun json(status: Response.Status, data: ReturnData) = newFixedLengthResponse(status, "application/json; charset=utf-8", GSON.toJson(data)).apply {
        addHeader("Cache-Control", "no-store")
        addHeader("X-Content-Type-Options", "nosniff")
    }
    fun error(status: Response.Status, message: String) = json(status, ReturnData().setErrorMsg(message)).apply {
        closeConnection(true)
    }
    private const val MAX_UPLOAD_BYTES = 200L * 1024 * 1024
    private const val MAX_READING_CONTEXT_BYTES = 256 * 1024L
}
