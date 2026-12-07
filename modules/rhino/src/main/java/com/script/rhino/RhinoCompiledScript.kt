package com.script.rhino

import com.script.CompiledScript
import com.script.ScriptException
import kotlinx.coroutines.withContext
import org.htmlunit.corejs.javascript.Context
import org.htmlunit.corejs.javascript.ContinuationPending
import org.htmlunit.corejs.javascript.RhinoException
import org.htmlunit.corejs.javascript.Script
import org.htmlunit.corejs.javascript.VarScope
import java.io.IOException
import kotlin.coroutines.CoroutineContext

internal class RhinoCompiledScript(
    private val script: Script,
    private val source: String,
    private val sourceName: String,
) : CompiledScript() {

    override fun eval(scope: VarScope, coroutineContext: CoroutineContext?): Any? {
        val cx = Context.enter() as RhinoContext
        return try {
            cx.withEvaluation(scope, coroutineContext) {
                RhinoScriptEngine.unwrapReturnValue(script.exec(cx, scope, RhinoScriptEngine.topLevelThis(scope)))
            }
        } catch (re: RhinoException) {
            throw RhinoScriptEngine.createScriptException(re, source, sourceName)
        } finally {
            Context.exit()
        }
    }

    override suspend fun evalSuspend(scope: VarScope): Any? {
        val cx = Context.enter() as RhinoContext
        Context.exit()
        return withContext(RhinoContextElement(cx)) {
            try {
                cx.withEvaluation(scope, coroutineContext) {
                    RhinoScriptEngine.unwrapReturnValue(cx.runContinuations(script, scope))
                }
            } catch (re: RhinoException) {
                throw RhinoScriptEngine.createScriptException(re, source, sourceName)
            } catch (e: IOException) {
                throw ScriptException(e)
            }
        }
    }
}

internal suspend fun RhinoContext.runContinuations(script: Script, scope: VarScope): Any? {
    var pending = try {
        return executeScriptWithContinuations(script, scope)
    } catch (e: ContinuationPending) {
        e
    }
    while (true) {
        try {
            @Suppress("UNCHECKED_CAST")
            val resume = pending.applicationState as suspend () -> Any?
            return resumeContinuation(pending.continuation, scope, resume())
        } catch (e: ContinuationPending) {
            pending = e
        }
    }
}
