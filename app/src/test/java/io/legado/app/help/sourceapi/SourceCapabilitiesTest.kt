package io.legado.app.help.sourceapi

import com.script.buildScriptBindings
import com.script.rhino.RhinoScriptEngine
import io.legado.app.data.entities.BookSource
import io.legado.app.model.analyzeRule.AnalyzeRule
import io.legado.app.model.jsSource.JsSourceEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SourceCapabilitiesTest {
    @Test fun reportsEngineHostApisAndTheEnforcedNetworkLimits() {
        assertEquals(true, evalApi("""
            var c=java.getCapabilities();
            c.apiVersion===1 && c.engine.name==='Rhino' && c.engine.languageMode==='ES6' &&
            c.engine.syntax.arrowFunctions && c.engine.syntax.templateLiterals &&
            c.engine.builtins.Uint8Array && c.engine.builtins.ArrayBuffer &&
            c.runtime.evaluation==='synchronous' && c.runtime.parallelRequests &&
            !c.runtime.awaitableRequests && !c.runtime.esModules && !c.runtime.timers &&
            Object.keys(c.apis).every(function(k){return c.apis[k]===true}) &&
            c.limits.maxRequestBytes===8388608 && c.limits.maxResponseBytes===8388608 &&
            c.limits.maxBatchRequests===32 && c.limits.maxBatchConcurrency===8 && c.limits.maxBatchBytes===16777216
        """))
    }

    @Test fun capabilitySnapshotCanDescribeTheModernModeCeilingWithoutAnActiveInvocation() {
        val modern = snapshotJson(modernMode = true)
        val legacy = snapshotJson(modernMode = false)

        assertTrue(modern.contains("\"modernMode\":true"))
        assertTrue(modern.contains("\"awaitableRequests\":true"))
        assertTrue(modern.contains("\"esModules\":true"))
        assertTrue(legacy.contains("\"modernMode\":false"))
        assertTrue(legacy.contains("\"awaitableRequests\":false"))
    }

    private fun snapshotJson(modernMode: Boolean): String {
        val scope = RhinoScriptEngine.getRuntimeScope(buildScriptBindings { })
        return RhinoScriptEngine.inScope(scope) {
            JsSourceEngine.normalizeJsResult(SourceCapabilities.snapshot(modernModeOverride = modernMode))
        }.orEmpty()
    }

    @Test fun unsupportedSyntaxDoesNotAbortCapabilityDetection() {
        assertEquals(true, evalApi("""
            var syntax=java.getCapabilities().engine.syntax;
            syntax.spread===false && syntax.classes===false && syntax.asyncAwait===false
        """))
    }

    @Test fun namespacesRemainExplicitWithoutCapturingLegacyWithLocals() {
        assertEquals(true, evalApi("""
            var localValues = (function() {
                with(java) {
                    return eval("var font='f', sign='s', image='i', dom='d', crypto='c', store='v'; " +
                        "[font,sign,image,dom,crypto,store].join('')");
                }
            })();
            localValues==='fsidcv' && typeof java.crypto.sha256==='function' &&
            typeof java.font.register==='function' && typeof java.store.get==='function' &&
            java.crypto.sha256('abc')==='ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad'
        """))
    }

    @Test fun allRuleEntrypointsExposeTheSameReport() {
        val src = BookSource(bookSourceUrl = "https://capabilities.invalid", bookSourceName = "corpus",
            mainJs = "function search(){return java.getCapabilities()}")
        val main = JsSourceEngine(src).callFunction("search", emptyList())
        assertEquals(main, AnalyzeRule(source = src).getString("@js:JSON.stringify(java.getCapabilities())", ""))
        assertEquals(main, src.evalJS("JSON.stringify(java.getCapabilities())"))
    }

    @Test fun sourceGlobalsAndMutatedReportsCannotForgeEngineCapabilities() {
        assertEquals(true, evalApi("""
            var Map=null, Uint8Array=null, TextEncoder=function(){};
            var a=java.getCapabilities(), before=JSON.stringify(a);
            a.engine.name='fake'; a.engine.builtins.Map=false; a.engine.syntax.arrowFunctions=false;
            a.limits.maxBatchRequests=999; a.apis.request=false;
            before===JSON.stringify(java.getCapabilities()) && java.getCapabilities().engine.builtins.Map
        """))
    }

    @Test fun probesRestoreTheOuterInvocationScopeAndPlugins() {
        assertEquals("outer:chapter", evalApi("""
            java.font.register('d',function(s){return 'outer:'+s});
            java.getCapabilities(); java.font.decode('chapter','d')
        """))
    }

    @Test fun concurrentSourcesGetIndependentReports() {
        val executor = Executors.newFixedThreadPool(4)
        try {
            val calls = executor.invokeAll((1..8).map { i -> Callable {
                evalApi("var c=java.getCapabilities(); c.engine.name='source$i'; JSON.stringify(java.getCapabilities())",
                    origin = "https://source$i.invalid")
            } })
            val reports = calls.map { it.get(10, TimeUnit.SECONDS) }
            assertEquals(1, reports.toSet().size)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun invalidArgumentsAreTypeErrorsAcrossReflectedAndNativeApis() {
        val cases = listOf(
            "java.request('GET','relative')",
            "java.request('GET','https://fixture.invalid',null,null,{timeoutMs:0})",
            "java.requestAll({})",
            "java.requestAll([],{concurrency:9})",
            "java.log('verbose','message')",
            "java.crypto.sha256({})",
            "java.store.set(42,1)",
            "java.dom.parse(42)",
        )
        cases.forEach { expression ->
            assertEquals(expression, true, evalApi("try {$expression; false} catch(e) {e instanceof TypeError && e.message.length>0}"))
        }
    }

    @Test fun cancelledRulesCannotTurnCancellationIntoAnApiError() {
        val job = Job().apply { cancel() }
        assertThrows(CancellationException::class.java) {
            evalApi("try{java.getCapabilities(); java.requestAll([])}catch(e){'swallowed'}", context = job)
        }
    }
}
