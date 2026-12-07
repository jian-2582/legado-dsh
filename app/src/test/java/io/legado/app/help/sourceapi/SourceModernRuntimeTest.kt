package io.legado.app.help.sourceapi

import com.script.buildScriptBindings
import com.script.rhino.RhinoAsyncRuntime
import com.script.rhino.RhinoModernCompiler
import com.script.rhino.RhinoScriptEngine
import io.legado.app.data.entities.BookSource
import io.legado.app.model.analyzeRule.AnalyzeRule
import io.legado.app.model.jsSource.JsSourceConfig
import io.legado.app.model.jsSource.JsSourceEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SourceModernRuntimeTest : SourceHttpFixture() {
    @get:Rule val temp = TemporaryFolder()

    private fun modern(body: String) = "// @legado-js: modern\n$body"
    private fun call(body: String): String? = JsSourceEngine(BookSource(
        bookSourceUrl = "https://modern.invalid", bookSourceName = "modern", mainJs = modern(body)
    )).callFunction("search", emptyList())

    private fun api(script: String, origin: String = "https://modern.invalid", services: SourceServices = SourceServices(http = testHttp()),
                    context: kotlin.coroutines.CoroutineContext? = null, timeout: Long = RhinoAsyncRuntime.TIMEOUT_MS): Any? {
        val host = AnalyzeRule(source = BookSource(bookSourceUrl = origin, bookSourceName = "modern"))
        val scope = RhinoScriptEngine.getRuntimeScope(buildScriptBindings { it["java"] = host })
        SourceBridge.bind(scope, host, origin, services)
        return RhinoAsyncRuntime.install(scope, context, timeout).use { runtime ->
            val raw = RhinoScriptEngine.eval(script, scope, context)
            runtime.await(raw)
        }
    }

    @Test fun asyncMainJsWaitsAcrossTimersAndReturnsObjects() {
        assertEquals("{\"value\":42,\"order\":\"ab\"}", call("""
            export async function search() {
                let order = 'a';
                const value = await new Promise(resolve => setTimeout(resolve, 5, 42));
                order += 'b';
                return {value, order};
            }
        """))
    }

    @Test fun parallelRequestsActuallyOverlapAndPromiseAllPreservesInputOrder() {
        val barrier = CountDownLatch(2)
        val hits = AtomicInteger()
        val url = server { ex ->
            hits.incrementAndGet(); barrier.countDown()
            check(barrier.await(2, TimeUnit.SECONDS)) { "Requests were serialized" }
            if (ex.path == "/first") Thread.sleep(30)
            ex.send(ex.path.toByteArray())
        }
        assertEquals("/first,/second", api("""
            Promise.all([
                java.requestAsync('GET','$url/first'),
                java.requestAsync('GET','$url/second')
            ]).then(function(r){return r.map(function(v){return v.body}).join(',')})
        """, url))
        assertEquals(2, hits.get())
    }

    @Test fun asyncMainJsCanAwaitRealHttpAndAsyncSetupBeforeReturning() {
        val url = server { it.send("chapter".toByteArray()) }
        val origin = "https://modern.invalid"
        val host = AnalyzeRule(source = BookSource(bookSourceUrl = origin, bookSourceName = "modern"))
        val scope = RhinoScriptEngine.getRuntimeScope(buildScriptBindings { it["java"] = host })
        val bridge = SourceBridge.bind(scope, host, origin, SourceServices(http = testHttp()))
        val code = ModernSourceSession.compilation("""
            export async function search() {
                const r = await java.requestAsync('GET', '$url');
                return r.body + ':' + r.status;
            }
        """)
        ModernSourceSession(scope, null, code, bridge::moduleSource).use { session ->
            session.evaluateMain()
            assertEquals("chapter:200", session.await(RhinoScriptEngine.eval("search()", scope)))
        }
        assertEquals("ready", call("""
            export const config={sourceApiVersion:1};
            let ready=false;
            export async function setup(){await new Promise(r=>setTimeout(r,1));ready=true}
            export async function search(){return ready?'ready':'early'}
        """))
    }

    @Test fun asyncRequestsRespectTheAppThreadLimit() {
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val url = server {
            val n = active.incrementAndGet()
            peak.updateAndGet { old -> maxOf(old, n) }
            Thread.sleep(20)
            active.decrementAndGet()
            it.send("ok".toByteArray())
        }
        assertEquals(4.0, api("""
            Promise.all([1,2,3,4].map(function(){return java.requestAsync('GET','$url')}))
                .then(function(r){return r.length})
        """, url, SourceServices(http = testHttp(threadLimit = 1))))
        assertEquals(1, peak.get())
    }

    @Test fun requestBodyIsSnapshottedAndBytesStayOnTheJsThread() {
        val url = server { it.send(it.requestBody) }
        assertEquals(true, api("""
            var data=new Uint8Array([0,255]);
            var p=java.requestAsync('POST','$url',null,data,{responseType:'bytes'});
            data[1]=1;
            p.then(function(r){return r.bytes instanceof Uint8Array && r.bytes[0]===0 && r.bytes[1]===255})
        """, url))
    }

    @Test fun requestFailuresCanBeCaughtAsPromiseRejections() {
        assertEquals(true, api("""
            java.requestAsync('GET','http://127.0.0.1:1',null,null,{timeoutMs:100})
                .then(function(){return false},function(e){return typeof e.message==='string'})
        """))
    }

    @Test fun intervalCanCancelItselfAndTimeoutArgumentsAreForwarded() {
        assertEquals(3.0, api("""
            new Promise(function(resolve){
                var n=0, id=setInterval(function(step){n+=step;if(n===3){clearInterval(id);resolve(n)}},1,1);
                var cancelled=setTimeout(function(){throw Error('cancelled timer ran')},0);
                clearTimeout(cancelled);
            })
        """))
    }

    @Test fun microtasksRunBeforeTimersAndTimersHaveNoStringEval() {
        assertEquals("promise,microtask,timer", api("""
            var order=[];
            Promise.resolve().then(function(){order.push('promise')});
            queueMicrotask(function(){order.push('microtask')});
            new Promise(function(resolve){setTimeout(function(){order.push('timer');resolve(order.join(','))},0)})
        """))
        assertThrows(Exception::class.java) { api("setTimeout('while(true){}',0)") }
    }

    @Test fun pendingPromiseWithoutWorkFailsClearlyAndRuntimeTimesOut() {
        val pending = assertThrows(Exception::class.java) { api("new Promise(function(){})") }
        assertTrue(pending.message.orEmpty().contains("pending without"))
        val timed = assertThrows(Throwable::class.java) {
            api("new Promise(function(resolve){setTimeout(resolve,200)})", timeout = 40)
        }
        assertTrue((timed.message.orEmpty() + timed.cause?.message.orEmpty()).contains("time budget"))
    }

    @Test fun timerLimitsAndInvocationCleanupAreEnforced() {
        assertEquals(true, api("""
            var error=false;
            try {for(var i=0;i<65;i++)setTimeout(function(){},1000)}catch(e){error=e instanceof RangeError}
            Promise.resolve(error)
        """))
        assertEquals("clean", api("Promise.resolve(typeof leaked==='undefined'?'clean':'dirty')"))
        assertEquals("finished", api("setInterval(function(){throw Error('must be cleaned')},1000);Promise.resolve('finished')"))
    }

    @Test fun modernClassSpreadAndOptionalSyntaxAreTranspiledWithoutPolyfillClaims() {
        assertEquals("book:3", call("""
            export async function search(){
                class Book { constructor(name){this.name=name} label(){return this.name} }
                const values=[1,...[2,3]];
                const info={...(null ?? {}),name:'book'};
                const book=new Book(info?.name);
                await Promise.resolve();
                return `${'$'}{book.label()}:${'$'}{Math.max(...values)}`;
            }
        """))
    }

    @Test fun rejectedAsyncFunctionsReachTheCaller() {
        val error = assertThrows(Exception::class.java) { call("""
            export async function search(){await Promise.resolve();throw new Error('async fixture')}
        """) }
        assertTrue(error.message.orEmpty().contains("async fixture"))
        assertEquals("recovered", call("""
            async function fail(){throw Error('fixture')}
            async function search(){try{await fail()}catch(e){return 'recovered'}}
        """))
    }

    @Test fun relativeStaticAndDynamicModulesShareTheInvocationCache() {
        assertEquals("{\"a\":1,\"b\":2,\"label\":\"book\"}", call("""
            import { next } from './lib/counter.js';
            export const config={modules:{
                './lib/counter.js': "let n=0; export function next(){return ++n}",
                './lib/label.js': "export {default} from './value.js'",
                './lib/value.js': "export default 'book'"
            }};
            export async function search(){
                const a=next();
                const counter=await import('./lib/counter.js');
                const label=await import('./lib/label.js');
                return {a,b:counter.next(),label:label.default};
            }
        """))
    }

    @Test fun storedModulesAreSourceIsolated() {
        val store = SourceStore(temp.newFolder())
        store.set("https://a.invalid", "module:/lib.js", "\"export default 'A'\"", 0)
        val services = SourceServices(store = { store }, http = testHttp())
        fun run(origin: String): Any? {
            val host = AnalyzeRule(source = BookSource(bookSourceUrl=origin, bookSourceName="modern"))
            val scope = RhinoScriptEngine.getRuntimeScope(buildScriptBindings { it["java"] = host })
            val bridge = SourceBridge.bind(scope, host, origin, services)
            val code = ModernSourceSession.compilation("import x from './lib.js'; export async function search(){return x}")
            return ModernSourceSession(scope, null, code, bridge::moduleSource).use { session ->
                session.evaluateMain()
                session.await(RhinoScriptEngine.eval("search()", scope))
            }
        }
        assertEquals("A", run("https://a.invalid"))
        assertThrows(Exception::class.java) { run("https://b.invalid") }
    }

    @Test fun modulePathsCannotEscapeAndUnsupportedModuleSyntaxFailsExplicitly() {
        assertEquals("/lib/book.js", ModernSourceSession.resolve("../book.js", "/lib/deep/index.js"))
        assertThrows(IllegalArgumentException::class.java) { ModernSourceSession.resolve("../../x.js", "/main.js") }
        assertThrows(IllegalArgumentException::class.java) { ModernSourceSession.resolve("https://example.com/x.js", "/main.js") }
        val top = ModernSourceSession.compilation("export const value=await Promise.resolve(1)")
        assertTrue(top.getAsJsonObject("metadata").get("topLevelAwait").asBoolean)
        assertEquals("legado:/main.js", call("export function search(){return import.meta.url}"))
    }

    @Test fun modernConfigImportDoesNotExecuteSourceOrLoadImports() {
        val source = JsSourceConfig.extract(modern("""
            import value from './not-installed.js';
            export const config={bookSourceUrl:'https://import.invalid',bookSourceName:'import',lastUpdateTime:1};
            throw Error('must never run during import');
            export async function search(){return []}
            export async function getChapters(){return []}
            export async function getContent(){return ''}
        """))
        assertEquals("import", source.bookSourceName)
        assertTrue(source.mainJs.orEmpty().startsWith("// @legado-js: modern"))
        val stamped = JsSourceConfig.stampLastUpdateTime(source.mainJs!!, 1234)!!
        assertTrue(stamped.contains("lastUpdateTime:1234"))
    }

    @Test fun modernSyntaxDoesNotModifyStringsAndStaticMetadataIsRequired() {
        assertEquals("async await import export", call("""
            async function search(){const text='async await import export';return text}
        """))
        val error = assertThrows(Exception::class.java) { JsSourceConfig.extract(modern("""
            export const config={bookSourceUrl:'https://bad.invalid',bookSourceName:Date.now()};
            export function search(){} export function getChapters(){} export function getContent(){}
        """)) }
        assertTrue(error.message.orEmpty().contains("static literal"))
        assertFalse(RhinoModernCompiler.isModern("var text='// @legado-js: modern'"))
        assertTrue(RhinoModernCompiler.isModern("\uFEFF // @legado-js: modern\r\nasync function search(){}"))
    }

    @Test fun modernCapabilitiesDescribeTranspilationWithoutClaimingNativeAsyncSyntax() {
        assertEquals("true,true,true,true,false", call("""
            export async function search(){
                const c=java.getCapabilities();
                return [c.runtime.modernMode,c.runtime.transpiledAsyncAwait,c.runtime.awaitableRequests,
                    c.runtime.timers,c.engine.syntax.asyncAwait].join(',');
            }
        """))
        assertEquals(false, evalApi("java.getCapabilities().runtime.modernMode"))
    }

    @Test fun cancellationStopsTheEventLoopAndCpuCallbacks() {
        val job = Job()
        val url = server { ex -> job.cancel(); Thread.sleep(100); ex.send("late".toByteArray()) }
        assertThrows(CancellationException::class.java) {
            api("java.requestAsync('GET','$url')", url, context = job)
        }
        val loop = assertThrows(Throwable::class.java) {
            api("new Promise(function(resolve){setTimeout(function(){while(true){}},0)})", timeout = 40)
        }
        assertTrue((loop.message.orEmpty()+loop.cause?.message.orEmpty()).contains("time budget"))
    }
}
