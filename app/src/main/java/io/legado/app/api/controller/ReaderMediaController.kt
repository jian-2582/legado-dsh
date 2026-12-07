package io.legado.app.api.controller

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.Response
import io.legado.app.api.ReturnData
import io.legado.app.data.appDb
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.isLocal
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.model.webBook.WebBook
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean

/** Media credentials stay on the phone. At most 8 sessions and 12 upstream streams. */
object ReaderMediaController {
    private const val TTL = 6 * 60 * 60 * 1000L
    private const val MAX_MANIFEST = 2 * 1024 * 1024L
    private class MediaSession(
        val analyzer: AnalyzeUrl,
        val root: String,
        val inlineMpd: String?,
        val base: String,
        @Volatile var touched: Long = System.currentTimeMillis(),
    ) {
        val streams = ConcurrentHashMap.newKeySet<java.io.InputStream>()
        @Volatile var closed = false
        fun close() {
            val pending = synchronized(this) { closed = true; streams.toList() }
            pending.forEach { runCatching { it.close() } }
        }
    }
    private val sessions = LinkedHashMap<String, MediaSession>()
    private val chapterSlots = Semaphore(2)
    private val streamSlots = Semaphore(12)

    fun chapter(parameters: Map<String, List<String>>): ReturnData {
        val result = ReturnData()
        val bookUrl = parameters["url"]?.firstOrNull()
            ?: return result.setErrorMsg("请指定书籍地址")
        val index = parameters["index"]?.firstOrNull()?.toIntOrNull()?.takeIf { it >= 0 }
            ?: return result.setErrorMsg("章节序号无效")
        if (!chapterSlots.tryAcquire()) return result.setErrorMsg("正在解析章节，请稍后重试")
        return try {
            runBlocking(Dispatchers.IO) {
                withTimeout(60000) {
                    val book = appDb.bookDao.getBook(bookUrl) ?: error("未找到书籍")
                    val chapter = appDb.bookChapterDao.getChapter(bookUrl, index) ?: error("未找到章节")
                    val kind = readerMediaKind(book.type)
                    val data = linkedMapOf<String, Any>(
                        "kind" to kind, "index" to chapter.index, "title" to chapter.title,
                        "isVolume" to chapter.isVolume,
                    )
                    if (kind != "text" && chapter.isVolume) return@withTimeout result.setData(data)
                    if (kind == "text") {
                        val content = BookController.getBookContent(parameters)
                        if (!content.isSuccess) return@withTimeout content
                        data["content"] = content.data ?: ""
                    } else {
                        val source = appDb.bookSourceDao.getBookSource(book.origin)
                        val raw = BookHelp.getContent(book, chapter) ?: run {
                            require(!book.isLocal) { "本地章节内容未就绪" }
                            WebBook.getContentAwait(source ?: error("未找到书源"), book, chapter)
                        }
                        require(raw.isNotBlank()) { "章节内容为空" }
                        require(raw.length <= 8 * 1024 * 1024) { "媒体章节内容过大" }
                        if (kind == "manga") {
                            val images = BookHelp.flowImages(chapter, raw).distinctUntilChanged().toList()
                            require(images.isNotEmpty()) { "章节没有可阅读的漫画图片" }
                            require(images.size <= 3000) { "章节图片过多，请在手机端阅读" }
                            data["images"] = images
                        } else {
                            val mpd = raw.trim().takeIf { it.startsWith("<") }
                            val analyze = AnalyzeUrl(
                                if (mpd == null) raw else chapter.url,
                                baseUrl = chapter.baseUrl, source = source, ruleData = book, chapter = chapter,
                                readTimeout = 30000,
                            )
                            val root = requireMediaUrl(analyze.url)
                            val token = UUID.randomUUID().toString()
                            val media = MediaSession(analyze, root, mpd, chapter.url)
                            synchronized(sessions) {
                                prune()
                                while (sessions.size >= 8) {
                                    val oldest = sessions.keys.first()
                                    sessions.remove(oldest)?.close()
                                }
                                sessions[token] = media
                            }
                            data[if (kind == "audio") "audio" else "video"] = mapOf(
                                "token" to token, "url" to root,
                                "mime" to (if (mpd != null) "application/dash+xml" else readerMediaMime(root, null).orEmpty()),
                            )
                        }
                    }
                    result.setData(data)
                }
            }
        } catch (_: TimeoutCancellationException) {
            result.setErrorMsg("解析章节超时，请重试")
        } catch (error: Exception) {
            result.setErrorMsg(error.message ?: "解析章节失败")
        } finally { chapterSlots.release() }
    }

    private fun prune() {
        val now = System.currentTimeMillis()
        val expired = sessions.filterValues { now - it.touched > TTL }.keys.toList()
        expired.forEach { sessions.remove(it)?.close() }
    }

    fun close(parameters: Map<String, List<String>>): ReturnData {
        val token = parameters["token"]?.firstOrNull()
        synchronized(sessions) { sessions.remove(token)?.close() }
        return ReturnData().setData("")
    }

    fun stream(request: NanoHTTPD.IHTTPSession): Response {
        val token = request.parameters["token"]?.firstOrNull()
        val media = synchronized(sessions) {
            prune()
            sessions[token]?.also { it.touched = System.currentTimeMillis() }
        } ?: return errorResponse(Response.Status.GONE, "播放会话已过期，请重新加载本集")
        val url = try { requireMediaUrl(request.parameters["src"]?.firstOrNull() ?: media.root) }
        catch (_: Exception) { return errorResponse(Response.Status.BAD_REQUEST, "媒体地址无效") }
        val head = request.method == NanoHTTPD.Method.HEAD
        if (media.inlineMpd != null && url == media.root) {
            return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/dash+xml", media.inlineMpd)
                .apply { addHeader("X-Legado-Media-Url", media.base) }
        }
        if (!streamSlots.tryAcquire()) return errorResponse(Response.Status.SERVICE_UNAVAILABLE, "媒体请求过多")
        var ownsPermit = true
        var upstream: okhttp3.Response? = null
        try {
            val rangeHeaders = request.headers.filterKeys { it in setOf("range", "if-range") }
            upstream = runBlocking(Dispatchers.IO) { media.analyzer.openMediaResponse(url, rangeHeaders, head) }
            val response = upstream
            val body = response.body
            val finalUrl = response.request.url.toString()
            val detected = readerMediaMime(finalUrl, response.header("Content-Type"))
                ?: if (!head && response.isSuccessful) body.source().peek().use { peek ->
                    peek.request(512)
                    sniffReaderMediaMime(peek.readByteArray(minOf(512L, peek.buffer.size)))
                } else null
            val mime = detected ?: response.header("Content-Type") ?: "application/octet-stream"
            val status = Response.Status.lookup(response.code) ?: GatewayStatus
            if (!head && response.isSuccessful && response.code != 206 && mime.contains("mpegurl", true)) {
                require(body.contentLength() <= MAX_MANIFEST) { "播放列表过大" }
                val bytes = body.byteStream().readBytesBounded(MAX_MANIFEST.toInt())
                val rewritten = rewriteReaderHls(String(bytes, Charsets.UTF_8), finalUrl, token!!)
                response.close()
                return NanoHTTPD.newFixedLengthResponse(status, mime, rewritten).apply {
                    addHeader("X-Legado-Media-Url", finalUrl)
                }
            }
            val closed = AtomicBoolean(false)
            val stream = object : FilterInputStream(if (head) ByteArrayInputStream(byteArrayOf()) else body.byteStream()) {
                override fun close() {
                    if (!closed.compareAndSet(false, true)) return
                    try { super.close() } finally {
                        response.close()
                        media.streams.remove(this)
                        streamSlots.release()
                    }
                }
            }
            synchronized(media) {
                check(!media.closed) { "播放会话已关闭" }
                media.streams.add(stream)
            }
            ownsPermit = false
            val length = if (head) response.header("Content-Length")?.toLongOrNull()?.takeIf { it >= 0 } ?: 0L
                else body.contentLength()
            val outgoing = if (length >= 0) NanoHTTPD.newFixedLengthResponse(status, mime, stream, length)
                else NanoHTTPD.newChunkedResponse(status, mime, stream)
            listOf("Content-Range", "Accept-Ranges", "ETag", "Last-Modified").forEach { name ->
                response.header(name)?.let { outgoing.addHeader(name, it) }
            }
            outgoing.addHeader("X-Legado-Media-Url", finalUrl)
            return outgoing
        } catch (_: Exception) {
            upstream?.close()
            return errorResponse(GatewayStatus, "媒体读取失败，请检查书源或重新加载本集")
        } finally { if (ownsPermit) { upstream?.close(); streamSlots.release() } }
    }

    private fun java.io.InputStream.readBytesBounded(limit: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            require(output.size() + count <= limit) { "播放列表过大" }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private object GatewayStatus : Response.IStatus {
        override fun getRequestStatus() = 502
        override fun getDescription() = "502 Bad Gateway"
    }

    private fun errorResponse(status: Response.IStatus, message: String) =
        NanoHTTPD.newFixedLengthResponse(status, "text/plain; charset=utf-8", message)
}
