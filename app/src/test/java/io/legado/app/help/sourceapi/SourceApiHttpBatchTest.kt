package io.legado.app.help.sourceapi

import com.script.rhino.rhinoContext
import io.legado.app.help.ConcurrentRateLimiter
import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger

class SourceApiHttpBatchTest : SourceHttpFixture() {
    @Test fun concurrentSocketsReturnInInputOrderAndRespectTheAppLimit() {
        val firstPair = CountDownLatch(2)
        val releaseMiddle = CountDownLatch(1)
        val thirdStarted = CountDownLatch(1)
        val url = server { ex ->
            when (ex.path) {
                "/first" -> {
                    firstPair.countDown()
                    if (thirdStarted.await(5, SECONDS)) ex.send("first".toByteArray())
                }
                "/middle" -> {
                    firstPair.countDown()
                    if (releaseMiddle.await(5, SECONDS)) {
                        ex.responseHeaders.add("X-Repeat", "one"); ex.responseHeaders.add("X-Repeat", "two")
                        val valid = ex.requestMethod == "POST" && ex.requestHeaders["X-Source"] == "rule" &&
                            ex.requestHeaders.values("X-Input") == listOf("a", "b")
                        ex.send(ex.requestBody, if (valid) 201 else 400)
                    }
                }
                "/third" -> { thirdStarted.countDown(); ex.send("third".toByteArray()) }
            }
        }
        val http = SourceHttp({ base }, { _, _ -> rhinoContext.ensureActive(); mapOf("X-Source" to "rule") }, { 2 })
        val result = pool.submit(Callable { js(url, """
            var bytes = new Uint8Array([9,0,255]);
            var post = {url:url+'/middle', method:'POST', headers:{'X-Input':['a','b']},
                        body:bytes.subarray(1), opts:{responseType:'bytes'}};
            var last = {get url() { bytes[1]=8; return url+'/third'; }};
            var r = java.requestAll([url+'/first', post, last], {concurrency:8, responseType:'text'});
            Array.isArray(r) && r.length===3 && r.every(function(x){return x.error===null;}) &&
            r[0].body==='first' && !('bytes' in r[0]) && r[1].status===201 && !('body' in r[1]) &&
            r[1].bytes.toString()==='0,255' && r[1].headers['x-repeat'].join(',')==='one,two' && r[2].body==='third'
        """, http) })
        try {
            assertTrue("First two requests never overlapped", firstPair.await(5, SECONDS))
            assertFalse("Third request exceeded the app limit", thirdStarted.await(150, MILLISECONDS))
            releaseMiddle.countDown()
            assertEquals(true, result.get(5, SECONDS))
        } finally { releaseMiddle.countDown() }
    }

    @Test fun oneFailureDoesNotHideOtherResponsesAndHttpErrorsKeepTheirBodies() {
        val hits = AtomicInteger()
        val url = server { ex ->
            hits.incrementAndGet()
            when (ex.path) {
                "/reset" -> Unit // Close socket without a response.
                "/huge" -> ex.sendResponseHeaders(200, MAX_BYTES + 1L)
                "/missing" -> ex.send("missing".toByteArray(), 404)
                else -> ex.send("ok".toByteArray())
            }
        }
        assertEquals(true, js(url, """
            var r = java.requestAll([url+'/reset', 'not-an-http-url', url+'/huge', url+'/missing',
                                     {url:url,opts:{responseType:'invalid'}}, url]);
            function failed(i, code) { var v=r[i]; return v.status===0 && v.error.code===code &&
                !!v.error.message && !('body' in v) && !('bytes' in v) && Object.keys(v.headers).length===0; }
            failed(0,'network_error') && failed(1,'invalid_request') && failed(2,'response_too_large') &&
            failed(4,'invalid_request') && r[3].error===null && r[3].status===404 && r[3].body==='missing' &&
            r[5].error===null && r[5].body==='ok' && r[5].bytes instanceof Uint8Array
        """))
        assertEquals(4, hits.get())
    }

    @Test fun batchArgumentsAndAggregateUploadAreCheckedBeforeDispatch() {
        val hits = AtomicInteger()
        val url = server { hits.incrementAndGet(); it.send(byteArrayOf()) }
        assertEquals(true, js(url, """
            function rejected(fn) { try { fn(); return false; } catch(e) { return true; } }
            var touched=false, tooMany=new Array(33);
            Object.defineProperty(tooMany,0,{get:function(){touched=true;return url;}});
            var big={method:'POST',url:url,body:new Uint8Array(8*1024*1024)};
            Array.isArray(java.requestAll([])) && java.requestAll(new Array(32)).length===32 &&
            rejected(function(){java.requestAll(tooMany);}) && !touched &&
            rejected(function(){java.requestAll({url:url});}) &&
            [{concurrency:0},{concurrency:9},{concurrency:1.5},{maxTotalBytes:0},
             {maxTotalBytes:16777217},{responseType:'invalid'},{retries:4}].every(function(opts){
                return rejected(function(){java.requestAll([],opts);});
            }) && rejected(function(){java.requestAll([big,big,{method:'POST',url:url,body:'x'}]);})
        """))
        assertEquals(0, hits.get())
    }

    @Test fun aggregateBudgetIncludesUnknownLengthsAndRetriesWithoutDoubleChargingLengthHeaders() {
        val attempts = AtomicInteger()
        val url = server { ex ->
            val data = "abc".toByteArray()
            when (ex.path) {
                "/unknown" -> ex.sendWithoutLength(data)
                "/retry" -> ex.send(data, if (attempts.incrementAndGet() == 1) 503 else 200)
                else -> ex.send(data)
            }
        }
        assertEquals(true, js(url, """
            function batch(list, limit) { return java.requestAll(list,{concurrency:1,maxTotalBytes:limit,retries:1,responseType:'text'}); }
            function exceeds(list) { try { batch(list,5); return false; } catch(e) { return String(e).indexOf('maxTotalBytes')!==-1; } }
            var list=[url,url+'/unknown'];
            batch(list,6).map(function(x){return x.body;}).join('')==='abcabc' && exceeds(list) && exceeds([url+'/retry'])
        """))
        assertEquals(2, attempts.get())
    }

    @Test fun exceedingBatchBudgetAbortsAnInFlightSiblingAndSkipsQueuedRequests() {
        val ready = CountDownLatch(1); val closed = CountDownLatch(1); val queued = AtomicInteger()
        val url = server { ex -> when (ex.path) {
            "/hold" -> {
                ex.sendResponseHeaders(200, 2); ex.responseBody.write(1); ex.responseBody.flush()
                ready.countDown(); if (ex.waitForClientClose()) closed.countDown()
            }
            "/over" -> if (ready.await(3, SECONDS)) ex.sendWithoutLength(ByteArray(5))
            else -> { queued.incrementAndGet(); ex.send(byteArrayOf()) }
        } }
        assertEquals(true, js(url, """
            try { java.requestAll([url+'/hold',url+'/over',url+'/queued'],{concurrency:2,maxTotalBytes:4}); false; }
            catch(e) { String(e).indexOf('maxTotalBytes')!==-1; }
        """))
        assertTrue("Sibling socket did not close", closed.await(2, SECONDS)); assertEquals(0, queued.get())
    }

    @Test fun perItemDeadlineIncludesWaitingForABatchPermit() {
        val queued = AtomicInteger()
        val url = server { ex ->
            if (ex.path == "/slow") Thread.sleep(450) else queued.incrementAndGet()
            ex.send("ok".toByteArray())
        }
        assertEquals(true, js(url, """
            var r=java.requestAll([url+'/slow',{url:url,opts:{timeoutMs:100}}],{concurrency:1});
            r[0].body==='ok' && r[1].status===0 && r[1].error.code==='timeout'
        """))
        assertEquals(0, queued.get())
    }

    @Test fun rateLimitIsSharedWithSingleRequests() {
        val hits = AtomicInteger()
        val url = server { hits.incrementAndGet(); it.send(byteArrayOf()) }
        try {
            assertEquals(true, evalApi("""
                java.request('GET',url,null,null,{});
                java.requestAll([url,url],{timeoutMs:150}).every(function(x){return x.error.code==='timeout';})
            """, SourceServices(http = testHttp()), url, mapOf("url" to url), concurrentRate = "1/60000"))
            assertEquals(1, hits.get())
        } finally { ConcurrentRateLimiter.concurrentRecordMap.remove(url) }
    }

    @Test fun cancellingRuleClosesAllOpenSocketsAndNeverStartsQueuedWork() {
        val ready = CountDownLatch(2); val closed = CountDownLatch(2); val hits = AtomicInteger()
        val url = server { ex ->
            hits.incrementAndGet(); ex.sendResponseHeaders(200, 5); ex.responseBody.write(1); ex.responseBody.flush()
            ready.countDown(); if (ex.waitForClientClose()) closed.countDown()
        }
        val job = Job()
        val result = pool.submit(Callable { runCatching { evalApi("""
            try { java.requestAll([url,url,url],{concurrency:2,retries:2}); 'returned'; } catch(e) { 'swallowed'; }
        """, SourceServices(http = testHttp()), url, mapOf("url" to url), job) } })
        try {
            assertTrue(ready.await(5, SECONDS)); job.cancel()
            val cause = result.get(4, SECONDS).exceptionOrNull()
            assertTrue("Expected rule cancellation, got $cause", generateSequence(cause) { it.cause }.any { it is CancellationException })
            assertTrue("In-flight sockets were not closed", closed.await(2, SECONDS)); assertEquals(2, hits.get())
        } finally { job.cancel() }
    }
}
