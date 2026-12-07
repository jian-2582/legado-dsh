package io.legado.app.help.sourceapi

import com.script.ScriptException
import com.script.buildScriptBindings
import com.script.rhino.RhinoScriptEngine
import com.script.rhino.RhinoAsyncRuntime
import kotlinx.coroutines.CancellationException
import org.htmlunit.corejs.javascript.ScriptableObject

/** Probe the bundled engine in clean realms, never a source's globals or polyfills. */
internal object SourceCapabilities {
    internal val syntaxProbes = linkedMapOf(
        "letConst" to "let a=1; const b=2; a+b===3",
        "arrowFunctions" to "((a) => a+1)(2)===3",
        "templateLiterals" to "`book:${'$'}{1+1}`==='book:2'",
        "destructuring" to "var [a,b]=[1,2]; var {c}={c:3}; a+b+c===6",
        "defaultParameters" to "function f(a=3){return a} f()===3",
        "restParameters" to "function f(...a){return a.length} f(1,2)===2",
        "spread" to "var a=[1,2]; Math.max(...a)===2 && [0,...a].length===3",
        "forOf" to "var n=0; for (var v of [1,2]) n+=v; n===3",
        "classes" to "class A { value(){return 3} } new A().value()===3",
        "optionalChaining" to "var a=null; a?.value===undefined",
        "nullishCoalescing" to "(null ?? 3)===3 && (0 ?? 3)===0",
        // Parse the declaration without creating promises or scheduling work.
        "asyncAwait" to "async function f(){return await 1} true",
    )
    private val builtinNames = listOf("Promise", "Map", "Set", "Uint8Array", "ArrayBuffer", "TextEncoder", "TextDecoder")
    private val syntax by lazy { syntaxProbes.mapValues { (_, expression) -> probe(expression) } }
    private val builtins by lazy { builtinNames.associateWith { probe("typeof $it === 'function'") } }

    private fun probe(expression: String): Boolean = try {
        RhinoScriptEngine.eval(expression, RhinoScriptEngine.getRuntimeScope(buildScriptBindings { })) == true
    } catch (e: CancellationException) {
        throw e
    } catch (_: ScriptException) {
        false
    } catch (_: RuntimeException) {
        // This fork also rejects some parsed syntax in its bytecode generator.
        false
    }

    /** Each call builds new JS objects; mutating a report cannot affect another source or call. */
    fun snapshot(modernModeOverride: Boolean? = null): ScriptableObject = jsObject().apply {
        field("apiVersion", 1)
        field("engine", jsObject().apply {
            field("name", "Rhino")
            field("languageMode", "ES6")
            field("syntax", flags(syntax))
            field("builtins", flags(builtins))
        })
        field("runtime", jsObject().apply {
            val modern = modernModeOverride ?: (RhinoAsyncRuntime.current(scope) != null)
            field("evaluation", if (modern) "eventLoop" else "synchronous")
            field("modernMode", modern)
            field("modernAvailable", true)
            field("transpiledAsyncAwait", modern)
            field("awaitableRequests", modern)
            field("esModules", modern)
            field("moduleImplementation", if (modern) "local-commonjs-transform" else "disabled")
            field("topLevelAwait", modern)
            field("importMetaUrl", modern)
            field("fetch", modern)
            field("abortController", modern)
            field("byteStreams", modern)
            field("asyncIteration", modern)
            field("sourceMaps", modern)
            field("sse", modern)
            field("abortableTimeout", modern)
            field("urlAndTextEncoding", modern)
            field("moduleBundles", true)
            field("webApiCompatibility", if (modern) "bounded-http-byte-streams" else "disabled")
            field("timers", modern)
            field("parallelRequests", true)
        })
        field("apis", flags(listOf("request", "requestAsync", "requestAll", "crypto", "store", "font", "sign", "image", "dom", "log", "perf", "modules").associateWith { true }))
        field("limits", jsObject().apply {
            field("maxRequestBytes", MAX_BYTES)
            field("maxResponseBytes", MAX_BYTES)
            field("maxBatchRequests", MAX_REQUESTS)
            field("maxBatchConcurrency", MAX_CONCURRENCY)
            field("maxBatchBytes", MAX_BATCH_BYTES.toDouble())
            field("maxAsyncRequests", RhinoAsyncRuntime.MAX_TASKS)
            field("maxAsyncConcurrency", RhinoAsyncRuntime.MAX_CONCURRENCY)
            field("maxTimers", RhinoAsyncRuntime.MAX_TIMERS)
            field("maxTimerCallbacks", RhinoAsyncRuntime.MAX_CALLBACKS)
            field("modernTimeoutMs", RhinoAsyncRuntime.TIMEOUT_MS.toDouble())
        })
    }

    private fun flags(values: Map<String, Boolean>) = jsObject().apply {
        values.forEach { (name, supported) -> field(name, supported) }
    }
}
