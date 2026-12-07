package io.legado.app.help.sourceapi

import com.script.rhino.rhinoContext
import io.legado.app.data.entities.BaseSource
import io.legado.app.help.ConcurrentRateLimiter
import io.legado.app.help.config.AppConfig
import io.legado.app.help.http.CookieManager.cookieJarHeader
import io.legado.app.help.http.Cronet
import io.legado.app.help.http.getProxyClient
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okio.Buffer
import okio.BufferedSink
import org.htmlunit.corejs.javascript.ScriptableObject
import java.io.IOException
import java.net.Proxy
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private val platformTls by lazy { OkHttpClient() }
internal class SourceHttp(
    private val clientForProxy: (String?) -> OkHttpClient = { proxy ->
        getProxyClient(proxy).newBuilder().apply {
            // Cronet follows redirects itself; this API needs to inspect each hop. Use platform TLS.
            interceptors().remove(Cronet.interceptor)
            sslSocketFactory(platformTls.sslSocketFactory, checkNotNull(platformTls.x509TrustManager))
            hostnameVerifier(platformTls.hostnameVerifier)
        }.build()
    },
    private val sourceHeaders: (BaseSource?, Boolean) -> Map<String, String> = { s, login -> s?.getHeaderMap(login).orEmpty() },
    internal val threadLimit: () -> Int = { AppConfig.threadCount },
) {
    private val evaluatingHeaders = ThreadLocal<MutableSet<String>>()

    // A header rule can itself fetch data. Do not recursively evaluate the same header rule.
    private fun headersFor(source: BaseSource?, key: String?, login: Boolean): Map<String, String> {
        if (source == null || key == null || source.getKey() != key) return emptyMap()
        val active = evaluatingHeaders.get() ?: mutableSetOf<String>().also(evaluatingHeaders::set)
        if (!active.add(key)) return emptyMap()
        return try {
            sourceHeaders(source, login)
        } finally {
            active.remove(key)
            if (active.isEmpty()) evaluatingHeaders.remove()
        }
    }

    fun request(source: BaseSource?, sourceKey: String?, method: String, url: String, headers: Any?, body: Any?, options: Any?): ScriptableObject {
        val plan = prepare(source, sourceKey, method, url, headers, body, HttpOptions.parse(options.fields()))
        return runRuleHttp { plan.execute() }.toJs()
    }

    // Resolve JS options, body and potentially scripted source headers on the calling Rhino thread.
    internal fun prepare(
        source: BaseSource?, sourceKey: String?, method: String, url: String,
        headers: Any?, body: Any?, opts: HttpOptions,
    ): SourceHttpPlan {
        val initial = url.toHttpUrlOrNull() ?: throw IllegalArgumentException("Expected absolute HTTP(S) URL")
        val sameOrigin = sourceKey?.toHttpUrlOrNull()?.sameOrigin(initial) == true
        val inherited = headersFor(source, sourceKey, sameOrigin)
        val baseProxy = inherited.entries.find { it.key.equals("proxy", true) }?.value
        val proxy = if (opts.direct) null else opts.proxyUrl ?: baseProxy
        val client = clientForProxy(proxy).newBuilder().apply {
            if (opts.direct) proxy(Proxy.NO_PROXY)
            opts.timeoutMs?.let {
                connectTimeout(it, TimeUnit.MILLISECONDS); readTimeout(it, TimeUnit.MILLISECONDS)
                writeTimeout(it, TimeUnit.MILLISECONDS); callTimeout(it, TimeUnit.MILLISECONDS)
            }
            addNetworkInterceptor(explicitRetryPolicy)
            followRedirects(false); followSslRedirects(false); retryOnConnectionFailure(false)
        }.build()
        val verb = method.uppercase()
        val idempotent = verb in setOf("GET", "HEAD", "OPTIONS", "PUT", "DELETE", "TRACE")
        val retries = if (idempotent || opts.retryNonIdempotent) opts.retries else 0
        val hb = Headers.Builder()
        if (sameOrigin) inherited.filterKeys { !it.equals("proxy", true) }.forEach { (k, v) -> hb[k] = v }
        headers.fields().forEach { (name, value) ->
            hb.removeAll(name)
            for (v in value as? List<*> ?: listOf(value)) hb.add(name, v.string("header value"))
        }
        hb.removeAll(cookieJarHeader)
        if (source?.enabledCookieJar == true) hb[cookieJarHeader] = "1"
        val input = body.plain()
        val data = input?.bytes()?.let { if (input is ByteArray) it.copyOf() else it } ?: if (verb in setOf("POST", "PUT", "PATCH", "PROPPATCH", "REPORT")) byteArrayOf() else null
        val media = hb["Content-Type"]?.toMediaType() ?: (if (input is CharSequence) "text/plain; charset=utf-8" else "application/octet-stream").toMediaType()
        val payload = data?.let { bytes -> object : RequestBody() {
            override fun contentType() = media
            override fun contentLength() = bytes.size.toLong()
            override fun isOneShot() = !idempotent
            override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
        } }
        val request = Request.Builder().url(initial).headers(hb.build()).method(verb, payload).build()
        return SourceHttpPlan(client, request, ConcurrentRateLimiter(source), source?.enabledCookieJar == true,
            opts.followRedirects, retries, opts.timeoutMs, opts.responseType)
    }
}

internal class HttpOptions private constructor(
    val timeoutMs: Long?, val retries: Int, val retryNonIdempotent: Boolean, val followRedirects: Boolean,
    val direct: Boolean, val proxyUrl: String?, val responseType: HttpResponseType,
) {
    companion object {
        fun parse(opts: Map<String, Any?>): HttpOptions {
            val proxy = opts["proxy"]
            val url = when (proxy) {
                null, is Boolean -> null
                is CharSequence -> proxy.toString().also { require(it.isNotBlank()) { "Empty proxy" } }
                else -> throw IllegalArgumentException("proxy must be true, false or a proxy URL")
            }
            return HttpOptions(
                opts["timeoutMs"]?.integer(1L..Int.MAX_VALUE, "timeoutMs"),
                opts["retries"]?.integer(0L..3L, "retries")?.toInt() ?: 0,
                opts.flag("retryNonIdempotent", false), opts.flag("followRedirects", true),
                proxy == false, url, HttpResponseType.parse(opts["responseType"]),
            )
        }
    }
}

internal enum class HttpResponseType {
    TEXT, BYTES, BOTH;

    companion object {
        fun parse(value: Any?): HttpResponseType = when (value?.string("responseType")) {
            null, "both" -> BOTH
            "text" -> TEXT
            "bytes" -> BYTES
            else -> throw IllegalArgumentException("responseType must be text, bytes or both")
        }
    }
}

internal fun <T> runRuleHttp(block: suspend CoroutineScope.() -> T): T {
    val cx = rhinoContext
    cx.ensureActive()
    try {
        return runBlocking(cx.coroutineContext?.get(Job) ?: EmptyCoroutineContext, block).also { cx.ensureActive() }
    } catch (e: CancellationException) {
        cx.ensureActive() // Leaving a rule is not a transport error that its JS can swallow.
        throw e
    }
}

/** Immutable transport inputs. No JS object or mutable source is accessed from network callbacks. */
internal class SourceHttpPlan(
    private val client: OkHttpClient, private val request: Request, private val limiter: ConcurrentRateLimiter,
    private val sendCookies: Boolean, private val follow: Boolean, private val retries: Int,
    private val timeoutMs: Long?, private val responseType: HttpResponseType,
) {
    val uploadBytes: Long get() = request.body?.contentLength() ?: 0L

    suspend fun execute(gate: Semaphore? = null, budget: BatchResponseBudget? = null): HttpResult {
        suspend fun run() = if (gate == null) fetch(budget) else gate.withPermit { fetch(budget) }
        return if (timeoutMs == null) run() else withTimeoutOrNull(timeoutMs) { run() }
            ?: throw SocketTimeoutException("Source request timed out")
    }

    /** Resolve headers without buffering the body; the caller owns and closes the returned lease. */
    suspend fun openStream(gate: Semaphore, budget: BatchResponseBudget): SourceHttpStream {
        gate.acquire()
        val start = System.nanoTime()
        try {
            var next = request
            var redirects = 0
            var attempts = 0
            while (true) {
                budget.checkFits(0)
                limiter.getConcurrentRecord()
                currentCoroutineContext().ensureActive()
                val remaining = timeoutMs?.let { it - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) }
                if (remaining != null && remaining <= 0) throw SocketTimeoutException("Source request timed out")
                val opened = try {
                    if (remaining == null) client.openResponse(next) else withTimeoutOrNull(remaining) { client.openResponse(next) }
                        ?: throw SocketTimeoutException("Source request timed out")
                } catch (e: IOException) {
                    currentCoroutineContext().ensureActive()
                    if (attempts++ < retries) continue
                    throw e
                }
                val (call, r) = opened
                val target = if (follow && r.code in setOf(301, 302, 303, 307, 308))
                    r.header("Location")?.let { r.request.url.resolve(it) } else null
                if (target != null) {
                    r.close()
                    require(++redirects <= 10) { "Too many redirects" }
                    val builder = next.newBuilder().url(target)
                    if (!next.url.sameOrigin(target)) {
                        builder.headers(Headers.EMPTY)
                        if (sendCookies) builder.header(cookieJarHeader, "1")
                    }
                    if ((r.code == 303 && next.method != "HEAD") || (r.code in 301..302 && next.method == "POST"))
                        builder.get().removeHeader("Content-Type").removeHeader("Content-Length").removeHeader("Transfer-Encoding")
                    next = builder.build()
                    continue
                }
                val retryAfter = r.header("Retry-After")
                if (r.code in setOf(502, 503, 504) && (retryAfter == null || retryAfter.toLongOrNull() == 0L) && attempts++ < retries) {
                    r.close(); continue
                }
                if (r.body.contentLength() > MAX_BYTES) { r.close(); throw ResponseTooLarge() }
                return SourceHttpStream(call, r, redirects > 0, budget, gate,
                    timeoutMs?.let { start + TimeUnit.MILLISECONDS.toNanos(it) })
            }
        } catch (e: Throwable) { gate.release(); throw e }
    }

    private suspend fun fetch(budget: BatchResponseBudget?): HttpResult {
        var next = request
        var redirects = 0
        var attempts = 0
        while (true) {
            budget?.checkFits(0)
            limiter.getConcurrentRecord()
            currentCoroutineContext().ensureActive()
            budget?.checkFits(0)
            val r = try { client.readResponse(next, follow, responseType, budget) } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                if (attempts++ < retries) continue
                throw e
            }
            val target = r.redirect
            if (target != null) {
                require(++redirects <= 10) { "Too many redirects" }
                val builder = next.newBuilder().url(target)
                if (!next.url.sameOrigin(target)) {
                    // Custom source login headers may use ANY name, not just Authorization.
                    builder.headers(Headers.EMPTY)
                    if (sendCookies) builder.header(cookieJarHeader, "1")
                }
                if ((r.status == 303 && next.method != "HEAD") || (r.status in 301..302 && next.method == "POST")) {
                    builder.get().removeHeader("Content-Type").removeHeader("Content-Length").removeHeader("Transfer-Encoding")
                }
                next = builder.build()
                continue
            }
            val retryAfter = r.headers["Retry-After"]
            if (r.status in setOf(502, 503, 504) && (retryAfter == null || retryAfter.toLongOrNull() == 0L) && attempts++ < retries) continue
            return r
        }
    }
}

private fun Map<String, Any?>.flag(key: String, default: Boolean): Boolean = this[key]?.let {
    it as? Boolean ?: throw IllegalArgumentException("$key must be boolean")
} ?: default
private fun HttpUrl.sameOrigin(other: HttpUrl) = scheme == other.scheme && host == other.host && port == other.port
internal class HttpResult(
    val status: Int, val headers: Headers, private val text: String?,
    private val bytes: ByteArray?, val redirect: HttpUrl?,
) {
    fun toJs(): ScriptableObject = jsObject().apply {
        field("status", status)
        text?.let { field("body", it) }
        bytes?.let { field("bytes", it.jsBytes()) }
        field("headers", jsObject().apply {
            headers.names().forEach { name -> field(name.lowercase(), jsArray(headers.values(name))) }
        })
    }
}

internal class ResponseTooLarge : IllegalArgumentException("Response exceeds 8 MiB")

private fun ResponseBody.readLimited(budget: BatchResponseBudget?): Buffer {
    val length = contentLength()
    if (length > MAX_BYTES) throw ResponseTooLarge()
    if (length >= 0) budget?.checkFits(length)
    val input = source()
    val out = Buffer()
    while (true) {
        val count = input.read(out, minOf(8192L, MAX_BYTES + 1L - out.size))
        if (count == -1L) return out
        budget?.consume(count)
        if (out.size > MAX_BYTES) throw ResponseTooLarge()
    }
}

// OkHttp automatically replays an HTTP 503 with Retry-After: 0 even when connection retries are off.
// Keep the original field per attempt; only the rule's explicit retry budget may replay this response.
private class AttemptHeaders(var retryAfter: List<String> = emptyList())
private val explicitRetryPolicy = Interceptor { chain ->
    val r = chain.proceed(chain.request())
    val attempt = chain.request().tag(AttemptHeaders::class.java)
    if (r.code == 503 && attempt != null && r.header("Retry-After") != null) {
        attempt.retryAfter = r.headers.values("Retry-After")
        r.newBuilder().removeHeader("Retry-After").build()
    } else r
}
private suspend fun OkHttpClient.readResponse(
    req: Request, follow: Boolean, type: HttpResponseType, budget: BatchResponseBudget?,
): HttpResult = suspendCancellableCoroutine { cont ->
    val attempt = AttemptHeaders()
    val call = newCall(req.newBuilder().tag(AttemptHeaders::class.java, attempt).build())
    cont.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) { cont.resumeWithException(e) }
        override fun onResponse(call: Call, response: Response) {
            val result = try {
                response.use { r ->
                    if (!cont.isActive) return
                    val redirect = if (follow && r.code in setOf(301, 302, 303, 307, 308)) r.header("Location")?.let { r.request.url.resolve(it) } else null
                    val buffer = if (redirect == null) r.body.readLimited(budget) else null
                    val bytes = if (type != HttpResponseType.TEXT) buffer?.readByteArray() else null
                    val text = if (buffer != null && type != HttpResponseType.BYTES) {
                        val charset = r.body.contentType()?.charset() ?: Charsets.UTF_8
                        bytes?.toString(charset) ?: buffer.readString(charset)
                    } else null
                    val headers = if (attempt.retryAfter.isEmpty()) r.headers else r.headers.newBuilder().apply {
                        attempt.retryAfter.forEach { add("Retry-After", it) }
                    }.build()
                    HttpResult(r.code, headers, text, bytes, redirect)
                }
            } catch (t: Throwable) {
                cont.resumeWithException(t)
                return
            }
            cont.resume(result)
        }
    })
}

/** A response lease. Only one read may run at a time; no JS values cross onto IO threads. */
internal class SourceHttpStream(
    private val call: Call, private val response: Response, val redirected: Boolean,
    private val budget: BatchResponseBudget, private val gate: Semaphore, private val deadline: Long?,
) : AutoCloseable {
    val status = response.code
    val statusText = response.message
    val headers = response.headers
    val url = response.request.url.toString()
    private val closed = java.util.concurrent.atomic.AtomicBoolean()
    private val ioLock = Any()
    private var total = 0L
    suspend fun read(): ByteArray? {
        currentCoroutineContext().ensureActive()
        check(!closed.get()) { "Response stream is closed" }
        if (deadline != null && System.nanoTime() >= deadline) { close(); throw SocketTimeoutException("Source request timed out") }
        try {
            val out = Buffer()
            val n = synchronized(ioLock) {
                check(!closed.get()) { "Response stream is closed" }
                response.body.source().read(out, minOf(8192L, MAX_BYTES + 1L - total))
            }
            currentCoroutineContext().ensureActive()
            if (n == -1L) { close(); return null }
            total += n
            budget.consume(n)
            if (total > MAX_BYTES) throw ResponseTooLarge()
            return out.readByteArray()
        } catch (e: Throwable) { close(); throw e }
    }
    override fun close() {
        if (closed.compareAndSet(false, true)) {
            call.cancel()
            // Cancel first to interrupt a blocked read, then serialize Okio source cleanup.
            // Closing the buffered source concurrently with read can corrupt AsyncTimeout state.
            try { synchronized(ioLock) { response.close() } } finally { gate.release() }
        }
    }
}

private suspend fun OkHttpClient.openResponse(req: Request): Pair<Call, Response> = suspendCancellableCoroutine { cont ->
    val attempt = AttemptHeaders()
    val call = newCall(req.newBuilder().tag(AttemptHeaders::class.java, attempt).build())
    cont.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) { if (cont.isActive) cont.resumeWithException(e) }
        override fun onResponse(call: Call, response: Response) {
            val r = if (attempt.retryAfter.isEmpty()) response else response.newBuilder().apply {
                attempt.retryAfter.forEach { addHeader("Retry-After", it) }
            }.build()
            cont.resume(call to r) { _, value, _ -> value.first.cancel(); value.second.close() }
        }
    })
}
