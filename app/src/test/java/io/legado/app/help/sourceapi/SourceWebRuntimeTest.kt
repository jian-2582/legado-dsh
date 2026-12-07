package io.legado.app.help.sourceapi

import com.script.buildScriptBindings
import com.script.rhino.RhinoModernCompiler
import com.script.rhino.RhinoScriptEngine
import io.legado.app.data.entities.BookSource
import io.legado.app.model.analyzeRule.AnalyzeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SourceWebRuntimeTest : SourceHttpFixture() {
    @get:Rule val temp = TemporaryFolder()
    private fun run(code: String, services: SourceServices = SourceServices(http = testHttp()), origin: String = "https://web.invalid"): Any? {
        val host = AnalyzeRule(source = BookSource(bookSourceUrl = origin, bookSourceName = "web"))
        val scope = RhinoScriptEngine.getRuntimeScope(buildScriptBindings { it["java"] = host })
        val bridge = SourceBridge.bind(scope, host, origin, services)
        val compiled = ModernSourceSession.compilation(code)
        return ModernSourceSession(scope, null, compiled, bridge::moduleSource).use { session ->
            session.evaluateMain()
            session.execute { RhinoScriptEngine.eval("search()", scope) }
        }
    }
    private fun call(body: String, services: SourceServices = SourceServices(http = testHttp())) = run("export async function search(){ $body }", services)

    @Test fun fetchReturnsJsonHeadersAndFinalUrl() {
        val url = server { ex -> ex.responseHeaders["X-Test"] = "yes"; ex.send("{\"n\":42}".toByteArray()) }
        assertEquals("200:true:yes:42:true", call("const r=await fetch('$url');return [r.status,r.ok,r.headers.get('X-Test'),(await r.json()).n,r.url.startsWith('$url')].join(':')"))
    }
    @Test fun fetchPostsFormAndBinaryBodies() {
        val url = server { it.send(it.requestBody) }
        assertEquals("q=%E9%98%85%E8%AF%BB&x=a+b:255", call("const a=await fetch('$url',{method:'POST',body:new URLSearchParams({q:'阅读',x:'a b'})});const b=await fetch('$url',{method:'POST',body:new Uint8Array([0,255])});return (await a.text())+':'+new Uint8Array(await b.arrayBuffer())[1]"))
    }
    @Test fun fetchSerializesTextFormDataWithMatchingBoundaryAndEscapedNames() {
        val contentType = java.util.concurrent.atomic.AtomicReference<String>()
        val requestBody = java.util.concurrent.atomic.AtomicReference<ByteArray>()
        val url = server { ex ->
            contentType.set(ex.requestHeaders["Content-Type"])
            requestBody.set(ex.requestBody)
            ex.send("ok".toByteArray())
        }
        assertEquals("ok", call("""
            const form = new FormData([['dup', 'first'], ['quote\"slash\\', '行1\r\n行2'], ['dup', 'second']]);
            const response = await fetch('$url', {method: 'POST', body: form});
            return await response.text();
        """))
        val header = contentType.get()
        assertTrue("Missing multipart Content-Type: $header", header.startsWith("multipart/form-data; boundary="))
        val boundary = header.substringAfter("boundary=")
        val body = requestBody.get().toString(Charsets.UTF_8)
        assertTrue(body.startsWith("--$boundary\r\n"))
        assertTrue(body.endsWith("--$boundary--\r\n"))
        assertTrue(body.contains("name=\"dup\"\r\n\r\nfirst\r\n"))
        assertTrue(body.contains("name=\"quote\\\"slash\\\\\"\r\n\r\n行1\r\n行2\r\n"))
        assertTrue(body.contains("name=\"dup\"\r\n\r\nsecond\r\n"))
        assertTrue(body.indexOf("first") < body.indexOf("行1") && body.indexOf("行1") < body.indexOf("second"))
    }

    @Test fun formDataPreservesDuplicateOrderAndRejectsHeaderInjectionNames() {
        assertEquals("a:4,b:3|4|true:false|a=4|true", call("""
            const form = new FormData([['a', 1], ['a', 2], ['b', 3]]);
            form.set('a', 4);
            const entries = Array.from(form.entries()).map(pair => pair[0] + ':' + pair[1]).join(',');
            const all = form.getAll('a').join(',');
            const before = form.has('b'); form.delete('b');
            let visited = [];
            form.forEach((value, name) => visited.push(name + '=' + value));
            function rejects(name) { try { form.append(name, 'x'); return false; } catch (e) { return e.name === 'TypeError'; } }
            return [entries, all, before + ':' + form.has('b'), visited.join(','), rejects('bad\r\nname') && rejects('bad\0name')].join('|');
        """))
    }

    @Test fun fetchReadsAtHeadersAndChunksBeforeTheResponseCompletes() {
        val firstRead = CountDownLatch(1)
        val url = server { ex ->
            if (ex.path == "/ack") { firstRead.countDown(); ex.send(byteArrayOf()); }
            else { ex.sendResponseHeaders(200, 10); ex.responseBody.write("first".toByteArray()); ex.responseBody.flush(); check(firstRead.await(2, TimeUnit.SECONDS)); ex.responseBody.write("later".toByteArray()) }
        }
        assertEquals("first:later", call("const r=await fetch('$url');const reader=r.body.getReader();const a=await reader.read();await (await fetch('$url/ack')).text();const b=await reader.read();await reader.cancel();return new TextDecoder().decode(a.value)+':'+new TextDecoder().decode(b.value)"))
    }
    @Test fun abortBeforeHeadersCancelsTheActualConnection() {
        val closed = CountDownLatch(1)
        val url = server { if (it.waitForClientClose()) closed.countDown() }
        assertEquals("AbortError", call("const c=new AbortController();setTimeout(()=>c.abort(),30);try{await fetch('$url',{signal:c.signal});return 'bad'}catch(e){return e.name}"))
        assertTrue(closed.await(2, TimeUnit.SECONDS))
    }
    @Test fun abortAfterHeadersClosesBodyAndRejectsPendingRead() {
        val closed = CountDownLatch(1)
        val url = server { it.sendResponseHeaders(200,100); if(it.waitForClientClose())closed.countDown() }
        val logs = mutableListOf<String>()
        val services = SourceServices(http = testHttp(), log = { _, _, message -> logs.add(message) })
        assertEquals("AbortError", call("const c=new AbortController();const r=await fetch('$url',{signal:c.signal});setTimeout(()=>c.abort(),20);try{await r.text();return 'bad'}catch(e){return e.name}", services))
        assertTrue(closed.await(2, TimeUnit.SECONDS))
        assertTrue(logs.toString(), logs.isEmpty())
    }
    @Test fun timeoutFactoryCancelsTheConnectionAndRejectsInvalidDurations() {
        val closed = CountDownLatch(1)
        val url = server { if(it.waitForClientClose())closed.countDown() }
        assertEquals("TimeoutError:false",call("let sent=false;let name;try{await withTimeout(signal=>fetch('$url',{signal}),40)}catch(e){name=e.name}try{await withTimeout(()=>{sent=true},-1)}catch(e){}return name+':'+sent"))
        assertTrue(closed.await(2,TimeUnit.SECONDS))
    }
    @Test fun sseHandlesSplitUnicodeCrLfMultilineAndCancellation() {
        val closed = CountDownLatch(1)
        val ack = CountDownLatch(1)
        val bytes = "id: 7\r\nevent: chapter\r\nretry: 1000\r\ndata: 阅读\r\ndata: next\r\n\r\n".toByteArray()
        val split = bytes.indexOf(0xE9.toByte()) + 1
        val url = server { ex ->
            if(ex.path=="/ack") { ack.countDown();ex.send(byteArrayOf()) }
            else { ex.sendResponseHeaders(200,bytes.size.toLong()+100);ex.responseBody.write(bytes,0,split);ex.responseBody.flush();check(ack.await(2,TimeUnit.SECONDS));ex.responseBody.write(bytes,split,bytes.size-split);ex.responseBody.flush();if(ex.waitForClientClose())closed.countDown() }
        }
        assertEquals("chapter:阅读|next:7:1000",call("const r=await fetch('$url');await (await fetch('$url/ack')).text();for await(const e of readSSE(r)){return [e.event,e.data.replace('\\n','|'),e.id,e.retry].join(':')}"))
        assertTrue(closed.await(2,TimeUnit.SECONDS))
    }
    @Test fun invocationClosesUnconsumedResponse() {
        val closed=CountDownLatch(1)
        val url=server { it.sendResponseHeaders(200,100);if(it.waitForClientClose())closed.countDown() }
        assertEquals("200",call("return String((await fetch('$url')).status)"))
        assertTrue(closed.await(2,TimeUnit.SECONDS))
    }
    @Test fun byteStreamsReadLargeBodiesAndEnforceKnownLengthLimit() {
        val data=ByteArray(1024*1024) { (it % 256).toByte() }
        val url=server { if(it.path=="/large")it.sendResponseHeaders(200,8L*1024*1024+1) else it.send(data) }
        assertEquals("1048576:true",call("let size=0;for await(const b of (await fetch('$url')).body)size+=b.length;let limited=false;try{await fetch('$url/large')}catch(e){limited=e.message.indexOf('8 MiB')>=0}return size+':'+limited"))
    }
    @Test fun readerClosedSettlesWithoutAnExtraRead() {
        assertEquals("closed",call("const s=new ReadableStream({start(c){c.close()}});const reader=s.getReader();await reader.closed;reader.releaseLock();return 'closed'"))
    }
    @Test fun preAbortedSignalDoesNotSendAnyRequest() {
        assertEquals("stop",call("try{await fetch('https://unused.invalid',{signal:AbortSignal.abort('stop')})}catch(e){return e}"))
    }
    @Test fun timeoutSignalsCancelNetworkAndCanBeCombined() {
        val closed = CountDownLatch(1)
        val url = server { if(it.waitForClientClose())closed.countDown() }
        assertEquals("TimeoutError",call("try{await fetch('$url',{signal:AbortSignal.any([new AbortController().signal,AbortSignal.timeout(30)])})}catch(e){return e.name}"))
        assertTrue(closed.await(2,TimeUnit.SECONDS))
    }
    @Test fun responseBodiesAreSingleUseAndHttpErrorsRemainResponses() {
        val url = server { it.send("missing".toByteArray(),404) }
        assertEquals("false:missing:TypeError",call("const r=await fetch('$url');const t=await r.text();try{await r.text()}catch(e){return r.ok+':'+t+':'+e.name}"))
    }
    @Test fun redirectsFollowManualAndErrorUseExistingTransportPolicies() {
        val url = server { if(it.path=="/end")it.send("ok".toByteArray())else{it.responseHeaders["Location"]="/end";it.send(byteArrayOf(),302)} }
        assertEquals("true:302:TypeError",call("const a=await fetch('$url');await a.text();const b=await fetch('$url',{redirect:'manual'});await b.text();try{await fetch('$url',{redirect:'error'})}catch(e){return a.redirected+':'+b.status+':'+e.name}"))
    }
    @Test fun byteStreamsSupportAsyncIterationAndReleaseOnBreak() {
        val closed = CountDownLatch(1)
        val url = server { it.sendResponseHeaders(200,100);it.responseBody.write("abc".toByteArray());it.responseBody.flush();if(it.waitForClientClose())closed.countDown() }
        assertEquals("abc",call("const r=await fetch('$url');for await(const chunk of r.body){return new TextDecoder().decode(chunk)}return 'empty'"))
        assertTrue(closed.await(2,TimeUnit.SECONDS))
    }
    @Test fun customByteStreamHasBackpressureAndReaderLocks() {
        assertEquals("0:3:true",call("let pulls=0;const stream=new ReadableStream({pull(c){pulls++;c.enqueue(new Uint8Array([3]));c.close()}});const before=pulls;const reader=stream.getReader();const first=await reader.read();const end=await reader.read();reader.releaseLock();return before+':'+first.value[0]+':'+(end.done&&!stream.locked)"))
    }
    @Test fun urlAndSearchParamsStaySynchronizedAndEncodeUnicode() {
        assertEquals("https://example.com/b?q=%E9%98%85%E8%AF%BB&x=a+b#part:阅读:2",call("const u=new URL('../b','https://example.com/a/c');u.searchParams.set('q','阅读');u.searchParams.append('x','a b');u.hash='part';return u.href+':'+u.searchParams.get('q')+':'+u.searchParams.size"))
    }
    @Test fun searchParamsHandleDuplicatesSortingAndOptionalValue() {
        assertEquals("a=3&x=2:true:false:2",call("const p=new URLSearchParams('x=1&a=3&x=2');p.delete('x','1');p.sort();return p+':'+p.has('x','2')+':'+p.has('x','9')+':'+p.getAll('x').join(',')"))
    }
    @Test fun textCodecsHandleUnicodeOffsetsAndMalformedInput() {
        assertEquals("阅读😀:239:1:1",call("const e=new TextEncoder();const b=e.encode('阅读😀');const wrapped=new Uint8Array(b.length+2);wrapped.set(b,1);const t=new TextDecoder().decode(wrapped.subarray(1,b.length+1));const bad=e.encode('\uD800');const dst=new Uint8Array(3);const n=e.encodeInto('a😀',dst);return t+':'+bad[0]+':'+n.read+':'+n.written").let { it })
    }
    @Test fun textDecoderStreamingPreservesSplitUtf8AndResetsAfterFlush() {
        assertEquals("true:阅:true",call("const d=new TextDecoder();const a=d.decode(new Uint8Array([0xE9,0x98]),{stream:true});const b=d.decode(new Uint8Array([0x85]));let failed=false;try{new TextDecoder('utf-8',{fatal:true}).decode(new Uint8Array([255]))}catch(e){failed=true}return (a==='')+':'+b+':'+failed"))
    }
    @Test fun sleepAndLimitedConcurrencyPreserveOrdering() {
        assertEquals("2:0,2,4,6",call("let active=0,peak=0;const values=await mapConcurrent([0,1,2,3],2,async v=>{active++;peak=Math.max(peak,active);await sleep(2);active--;return v*2});return peak+':'+values.join(',')"))
    }
    @Test fun topLevelAwaitWaitsForImportedModuleInitialization() {
        assertEquals("ready:legado:/lib.js",run("""
            export const config={modules:{'/lib.js':"await sleep(1);export const value='ready';export const url=import.meta.url"}};
            import {value,url} from './lib.js';
            const prefix=await Promise.resolve(value);
            export function search(){return prefix+':'+url}
        """))
    }
    @Test fun topLevelAwaitPreservesLegacyUnexportedEntryFunctions() {
        assertEquals("42",run("const value=await Promise.resolve('42');function search(){return value}"))
    }
    @Test fun asyncModuleCyclesFailWithTheDependencyPath() {
        val error=assertThrows(Exception::class.java){run("""
            export const config={modules:{
              '/a.js':"import './b.js'; await sleep(1); export const a=1",
              '/b.js':"import './a.js'; export const b=1"
            }};
            import './a.js';export function search(){return 'bad'}
        """)}
        assertTrue(error.message.orEmpty(),error.message.orEmpty().contains("Async module cycle"))
        assertTrue(error.message.orEmpty().contains("/a.js"))
    }
    @Test fun moduleAliasesAndExactVersionsAreChecked() {
        assertEquals("signed",run("""
            export const config={modules:{'/sign.js':"export default 'signed'"},moduleManifest:{aliases:{sign:'/sign.js'},versions:{'/sign.js':'1.0.0'},dependencies:{'/main.js':{'/sign.js':'1.0.0'}}}};
            import sign from 'sign';export function search(){return sign}
        """))
        val e=assertThrows(Exception::class.java){run("""
            export const config={modules:{'/sign.js':"export default 'signed'"},moduleManifest:{versions:{'/sign.js':'2'},dependencies:{'/main.js':{'/sign.js':'1'}}}};
            import sign from './sign.js';export function search(){return sign}
        """)}
        assertTrue(e.message.orEmpty().contains("requires /sign.js@1"))
    }
    @Test fun moduleBundlesAreValidatedPersistentAndSourceIsolated() {
        val store=SourceStore(temp.newFolder())
        val services=SourceServices(store={store},http=testHttp())
        assertEquals("bundle:1",call("const b={formatVersion:1,modules:{'/lib.js':\"export default 'bundle'\"},manifest:{versions:{'/lib.js':'1'}}};java.modules.validate(b);java.modules.importBundle(b);const m=await import('./lib.js');return m.default+':'+Object.keys(java.modules.exportBundle().modules).length",services))
        assertEquals("bundle",run("import x from './lib.js';export function search(){return x}",services))
        assertThrows(Exception::class.java){run("import x from './lib.js';export function search(){return x}",services,"https://other.invalid")}
        assertThrows(Exception::class.java){call("java.modules.importBundle({formatVersion:1,modules:{'/bad.js':\"import './missing.js'\"}})",services)}
        assertEquals("bundle",run("import x from './lib.js';export function search(){return x}",services))
    }
    @Test fun sourceMapsPointToOriginalModuleLines() {
        val e=assertThrows(Exception::class.java){run("""
            export const config={modules:{'/broken.js':"export async function crash(){\n await sleep(1);\n throw Error('mapped boom');\n}"}};
            import {crash} from './broken.js';export async function search(){return await crash()}
        """)}
        assertTrue(e.message.orEmpty(),e.message.orEmpty().contains("mapped boom"))
        assertTrue(e.message.orEmpty(),e.message.orEmpty().contains("/broken.js:3"))
    }
    @Test fun sourceMapsCoverSynchronousHooksAndTopLevelAwait() {
        val sync = assertThrows(Exception::class.java) { run("export function search(){\n throw Error('sync mapped');\n}") }
        assertTrue(sync.message.orEmpty(),sync.message.orEmpty().contains("/main.js:2"))
        val top = assertThrows(Exception::class.java) { run("await sleep(1);\nthrow Error('top mapped');\nexport function search(){return ''}") }
        assertTrue(top.message.orEmpty(),top.message.orEmpty().contains("/main.js:2"))
    }
    @Test fun falsyStreamErrorsRejectPendingReaders() {
        assertEquals("undefined",call("const s=new ReadableStream({pull(c){c.error(undefined)}});try{await s.getReader().read()}catch(e){return String(e)}"))
    }
    @Test fun unhandledRejectionsAreReportedButHandledOnesAreNot() {
        val logs=mutableListOf<String>()
        val services=SourceServices(http=testHttp(),log={_,_,message->logs.add(message)})
        assertEquals("done",call("Promise.reject(Error('unhandled-marker'));Promise.reject(Error('caught-marker')).catch(()=>{});await sleep(1);return 'done'",services))
        assertTrue(logs.toString(),logs.any{it.contains("unhandled-marker")})
        assertFalse(logs.toString(),logs.any{it.contains("caught-marker")})
    }
    @Test fun compilerCachesReportHitsAndCanBeReclaimed() {
        val code="export function search(){return 'cache-probe-unique'}"
        ModernSourceSession.compilation(code);val before=RhinoModernCompiler.stats().getValue("cacheHits")
        ModernSourceSession.compilation(code)
        assertEquals(before+1,RhinoModernCompiler.stats().getValue("cacheHits"))
        RhinoModernCompiler.clearCache(true)
        assertEquals(0L,RhinoModernCompiler.stats().getValue("cachedChars"))
        assertEquals(0L,RhinoModernCompiler.stats().getValue("compilerLoaded"))
    }
}
