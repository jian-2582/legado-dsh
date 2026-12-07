package io.legado.app.help.sourceapi

import kotlinx.coroutines.Job
import okhttp3.Headers
import okio.buffer
import okio.source
import java.net.ServerSocket
import java.net.Socket
import java.io.IOException
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

abstract class SourceHttpFixture {
    protected val pool = Executors.newCachedThreadPool()
    private val servers = mutableListOf<ServerSocket>()
    protected val base = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
    protected class Exchange(val socket: Socket) {
        private val input = socket.getInputStream().source().buffer()
        private val requestLine = input.readUtf8LineStrict().split(' ', limit = 3)
        val requestMethod = requestLine[0]
        val path = requestLine[1]
        val requestHeaders = Headers.Builder().apply {
            while (true) {
                val line = input.readUtf8LineStrict(); if (line.isEmpty()) break
                add(line.substringBefore(':'), line.substringAfter(':').trim())
            }
        }.build()
        val requestBody = input.readByteArray(requestHeaders["Content-Length"]?.toLong() ?: 0L)
        val responseHeaders = Headers.Builder()
        val responseBody = socket.getOutputStream()
        fun sendResponseHeaders(status: Int, size: Long) {
            responseHeaders["Content-Length"] = size.toString(); responseHeaders["Connection"] = "close"
            val lines = responseHeaders.build().joinToString("\r\n") { (k,v) -> "$k: $v" }
            responseBody.write("HTTP/1.1 $status Fixture\r\n$lines\r\n\r\n".toByteArray()); responseBody.flush()
        }
        fun send(bytes: ByteArray, status: Int = 200) { sendResponseHeaders(status, bytes.size.toLong()); responseBody.write(bytes) }
        fun sendWithoutLength(bytes: ByteArray) {
            responseBody.write("HTTP/1.1 200 Fixture\r\nConnection: close\r\n\r\n".toByteArray()); responseBody.write(bytes)
        }
        fun waitForClientClose() = try { input.exhausted() } catch (_: java.net.SocketException) { true }
    }
    protected fun server(block: (Exchange) -> Unit): String {
        val server = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }
        servers.add(server)
        pool.execute {
            try { while (!server.isClosed) {
                val conn = server.accept()
                pool.submit { conn.use { it.soTimeout = 3000; block(Exchange(it)) } }
            } } catch (e: IOException) { if (!server.isClosed) throw e }
        }
        return "http://127.0.0.1:${server.localPort}"
    }
    internal fun testHttp(threadLimit: Int = 8) = SourceHttp({ base }, { _, _ -> emptyMap() }, { threadLimit })
    internal fun js(url: String, script: String, http: SourceHttp = testHttp()) =
        evalApi(script, SourceServices(http = http), url, mapOf("url" to url))
    @After fun close() { servers.forEach { it.close() }; pool.shutdownNow(); base.connectionPool.evictAll(); base.dispatcher.executorService.shutdownNow() }
}

class SourceApiHttpTest : SourceHttpFixture() {

    @Test fun shortRequestOverloadsPreserveHeadersBodiesAndExistingFiveArgumentCalls() {
        val url = server { ex ->
            ex.responseHeaders["X-Method"] = ex.requestMethod
            ex.responseHeaders["X-Input"] = ex.requestHeaders["X-Input"] ?: "missing"
            ex.send(ex.requestBody)
        }
        assertEquals(true, js(url, """
            var a=java.request('GET',url);
            var b=java.request('GET',url,{'X-Input':'three'});
            var c=java.request('POST',url,{'X-Input':'four'},'阅读');
            var d=java.request('POST',url,{'X-Input':'five'},new Uint8Array([0,255]),{responseType:'bytes'});
            a.status===200 && a.body==='' && a.bytes.length===0 &&
            b.headers['x-input'][0]==='three' && b.headers['x-method'][0]==='GET' &&
            c.body==='阅读' && c.headers['x-input'][0]==='four' &&
            d.headers['x-input'][0]==='five' && !('body' in d) && d.bytes[1]===255
        """))
    }

    @Test fun responseTypeControlsWhichPropertiesExistEvenForAnEmptyBody() {
        val hits = AtomicInteger()
        val url = server { ex ->
            hits.incrementAndGet()
            ex.responseHeaders["Content-Type"] = "text/plain;charset=ISO-8859-1"
            ex.send(if (ex.path == "/empty") byteArrayOf() else byteArrayOf(0, -1))
        }
        assertEquals(true, js(url, """
            function get(path, opts) { return java.request('GET', url + path, null, null, opts); }
            var both = [get('/', null), get('/', {responseType:'both'})];
            var t = get('/', {responseType:'text'}), b = get('/', {responseType:'bytes'});
            var emptyText = get('/empty', {responseType:'text'}), emptyBytes = get('/empty', {responseType:'bytes'});
            both.every(function(r) { return r.status===200 && r.body.charCodeAt(1)===255 && r.bytes[1]===255; }) &&
            t.body.charCodeAt(1)===255 && !('bytes' in t) && b.bytes instanceof Uint8Array && b.bytes[1]===255 && !('body' in b) &&
            emptyText.body==='' && !('bytes' in emptyText) && emptyBytes.bytes.length===0 && !('body' in emptyBytes) &&
            ['json', 1].every(function(type) { try { get('/', {responseType:type}); return false; } catch(e) { return true; } })
        """))
        assertEquals(6, hits.get())
    }

    @Test fun binaryPostDuplicateHeadersAndErrorStatus() {
        val url = server { ex ->
            ex.responseHeaders.add("X-Repeat", "first"); ex.responseHeaders.add("X-Repeat", "second")
            ex.responseHeaders.add("Content-Type", "text/plain;charset=ISO-8859-1")
            val expected = ex.requestMethod == "POST" && ex.requestHeaders.values("X-Test") == listOf("a", "b")
            ex.send(ex.requestBody, if (expected) 422 else 400)
        }
        assertEquals(true, js(url,"""
            var r=java.request('POST',url,{'X-Test':['a','b']},new Uint8Array([9,0,255,128,65]).subarray(1),{});
            r.status===422 && r.headers['x-repeat'].join(',')==='first,second' && r.bytes instanceof Uint8Array &&
            r.bytes.toString()==='0,255,128,65' && r.body.charCodeAt(1)===255
        """))
    }
    @Test fun redirectPolicyAndHeadersDoNotCrossOrigin() {
        val dest = server { it.send((it.requestHeaders["X-Login"] ?: "clean").toByteArray()) }
        val url = server { it.responseHeaders["Location"] = dest; it.send("here".toByteArray(), 302) }
        val http = SourceHttp({ base }, { _, login -> if (login) mapOf("X-Login" to "source-only") else emptyMap() })
        assertEquals(true, js(url,"""
            var r=java.request('GET',url,null,null,{followRedirects:false});
            r.status===302 && r.body==='here' && java.request('GET',url,null,null,{}).body==='clean'
        """,http))
    }
    @Test fun requestFromAHeaderRuleDoesNotReenterTheSameRule() {
        val headerRuns = AtomicInteger()
        val url = server { ex -> ex.send((ex.requestHeaders["X-Source"] ?: "nested").toByteArray()) }
        lateinit var http: SourceHttp
        http = SourceHttp({ base }, { _, _ ->
            check(headerRuns.incrementAndGet() == 1) { "Reentered the header rule" }
            val token = js(url, "java.request('GET',url,null,null,{}).body", http)
            mapOf("X-Source" to "value-$token")
        })
        assertEquals("value-nested", js(url, "java.request('GET',url,null,null,{}).body", http))
        assertEquals(1, headerRuns.get())
    }
    @Test fun oversizedResponseIsRejectedWithoutReadingIt() {
        val url = server { it.sendResponseHeaders(200, MAX_BYTES + 1L) }
        assertEquals("large", js(url, "try{java.request('GET',url,null,null,{});'bad'}catch(e){'large'}"))
    }
    @Test fun retriesAreBoundedAndPostRequiresOptIn() {
        val count = AtomicInteger()
        val url = server { it.send("ok".toByteArray(), if (count.incrementAndGet()==1) 503 else 200) }
        fun check(expectedStatus: Int, expectedAttempts: Int, expression: String) {
            count.set(0)
            assertEquals(true, js(url, "$expression.status === $expectedStatus"))
            assertEquals(expectedAttempts, count.get())
        }
        check(200, 2, "java.request('GET',url,null,null,{retries:1})")
        check(503, 1, "java.request('POST',url,null,'中',{retries:1})")
        check(200, 2, "java.request('POST',url,null,'中',{retries:1,retryNonIdempotent:true})")
    }
    @Test fun retryAfterCannotOverrideAttemptBudget() {
        val count = AtomicInteger()
        val after = java.util.concurrent.atomic.AtomicReference("0")
        val url = server { ex ->
            count.incrementAndGet(); ex.responseHeaders["Retry-After"] = after.get(); ex.send(byteArrayOf(),503)
        }
        fun check(retries: Int, expectedAttempts: Int) {
            count.set(0)
            assertEquals(true, js(url,"var r=java.request('GET',url,null,null,{retries:$retries}); r.status===503 && r.headers['retry-after'][0]==='${after.get()}'"))
            assertEquals(expectedAttempts, count.get())
        }
        check(0, 1); check(2, 3)
        after.set("120"); check(2, 1)
    }
    @Test fun cancellingRuleClosesSocketWhileResponseBodyIsPending() {
        val ready = CountDownLatch(1); val closed = CountDownLatch(1)
        val url = server { ex ->
            ex.sendResponseHeaders(200, 5); ex.responseBody.write(1); ex.responseBody.flush()
            ready.countDown()
            try {
                if (ex.socket.getInputStream().read() == -1) closed.countDown()
            } catch (_: java.net.SocketException) { closed.countDown() }
        }
        val job = Job()
        val services = SourceServices(http = SourceHttp({ base }, { _, _ -> emptyMap() }))
        val rule = pool.submit(java.util.concurrent.Callable {
            runCatching { evalApi("try{java.request('GET',url,null,null,{retries:2})}catch(e){'swallowed'}", services, url, mapOf("url" to url), job) }
        })
        try {
            assertTrue(ready.await(4, TimeUnit.SECONDS)); job.cancel()
            val error = rule.get(3, TimeUnit.SECONDS).exceptionOrNull()
            assertTrue("Expected cancellation, got $error", generateSequence(error) { it.cause }.any { it is java.util.concurrent.CancellationException })
            assertTrue("Request socket was not closed", closed.await(2, TimeUnit.SECONDS))
        } finally { job.cancel() }
    }
    @Test fun timeoutDuringBodyIsCatchable() {
        val url = server { it.sendResponseHeaders(200,2); it.responseBody.write(1); it.responseBody.flush(); Thread.sleep(350); it.responseBody.write(2) }
        assertEquals("caught",js(url,"var res=''; try{java.request('GET',url,null,null,{timeoutMs:80})}catch(e){res='caught'} res"))
    }
    @Test fun proxyInheritDisableAndExplicitActuallyRouteDifferently() {
        val dest = server { it.send("direct".toByteArray()) }
        val inherit = server { it.send("inherited".toByteArray()) }
        val explicit = server { it.send("explicit".toByteArray()) }
        val http = SourceHttp({ proxy ->
            val uri = java.net.URI(proxy ?: inherit)
            base.newBuilder().proxy(Proxy(Proxy.Type.HTTP,InetSocketAddress(uri.host,uri.port))).build()
        }, { _, _ -> mapOf("proxy" to inherit) })
        assertEquals("inherited,direct,explicit",js(dest,"""
            [true,false,'$explicit'].map(function(p){return java.request('GET',url,null,null,{proxy:p}).body}).join(',')
        """,http))
    }
}
